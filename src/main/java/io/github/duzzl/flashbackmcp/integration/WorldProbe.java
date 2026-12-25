package io.github.duzzl.flashbackmcp.integration;

import io.github.duzzl.replaycore.spatial.CameraGeometry;
import io.github.duzzl.replaycore.spatial.EnvironmentSample;
import io.github.duzzl.replaycore.spatial.Landmarks;
import io.github.duzzl.replaycore.spatial.LoadedArea;
import io.github.duzzl.replaycore.spatial.MapGrid;
import io.github.duzzl.replaycore.spatial.OpenSpace;
import io.github.duzzl.replaycore.spatial.RayProbe;
import io.github.duzzl.replaycore.spatial.WorldLimits;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.TintedGlassBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/**
 * Reads the replay world at its current time. Every method runs on the client thread, copies plain data
 * out and keeps the number of block reads bounded. Chunks the recording never received are reported as
 * unloaded, never as air.
 */
public final class WorldProbe {
	private static final Duration TIMEOUT = Duration.ofSeconds(20);
	/** Upper bound for block reads in one call, to keep the frame stall short. */
	static final int MAX_READS = 120_000;

	private WorldProbe() {
	}

	public static EnvironmentSample environment(double x, double y, double z, int radius) throws Exception {
		return ClientThread.call(() -> {
			ClientLevel level = level();
			BlockPos center = BlockPos.containing(x, y, z);
			boolean loaded = loaded(level, center);
			String biome = loaded ? level.getBiome(center).unwrapKey().map(k -> k.identifier().toString()).orElse("unknown") : "unknown";
			Integer ground = null;
			Integer ceiling = null;
			if (loaded) {
				for (int dy = 0; dy <= 64 && center.getY() - dy >= level.getMinY(); dy++) {
					if (solid(level.getBlockState(center.below(dy)))) {
						ground = center.getY() - dy;
						break;
					}
				}
				for (int dy = 1; dy <= 64 && center.getY() + dy <= level.getMaxY(); dy++) {
					if (solid(level.getBlockState(center.above(dy)))) {
						ceiling = dy;
						break;
					}
				}
			}
			boolean sky = loaded && level.canSeeSky(center.above());

			int rays = 0;
			int blocked = 0;
			int unknown = 0;
			Vec3 from = new Vec3(x, y, z);
			for (int dx = -1; dx <= 1; dx++) {
				for (int dy = -1; dy <= 1; dy++) {
					for (int dz = -1; dz <= 1; dz++) {
						if (dx == 0 && dy == 0 && dz == 0) {
							continue;
						}
						rays++;
						Vec3 dir = new Vec3(dx, dy, dz).normalize().scale(16);
						RayProbe.Result result = ray(level, from, from.add(dir), null);
						if (result == RayProbe.Result.UNKNOWN) {
							unknown++;
						} else if (result == RayProbe.Result.BLOCKED) {
							blocked++;
						}
					}
				}
			}

			int step = Math.max(1, (int) Math.ceil(Math.cbrt(Math.pow(2 * radius + 1, 3) / MAX_READS)));
			int samples = 0;
			int unloaded = 0;
			int water = 0;
			int lava = 0;
			int air = 0;
			Map<String, Integer> blocks = new HashMap<>();
			BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
			for (int bx = -radius; bx <= radius; bx += step) {
				for (int bz = -radius; bz <= radius; bz += step) {
					pos.set(center.getX() + bx, center.getY(), center.getZ() + bz);
					boolean columnLoaded = loaded(level, pos);
					for (int by = -radius; by <= radius; by += step) {
						int py = center.getY() + by;
						if (py < level.getMinY() || py > level.getMaxY()) {
							continue;
						}
						samples++;
						if (!columnLoaded) {
							unloaded++;
							continue;
						}
						pos.setY(py);
						BlockState state = level.getBlockState(pos);
						if (state.isAir()) {
							air++;
						} else if (state.getFluidState().is(FluidTags.WATER)) {
							water++;
						} else if (state.getFluidState().is(FluidTags.LAVA)) {
							lava++;
						} else {
							blocks.merge(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(), 1, Integer::sum);
						}
					}
				}
			}
			return new EnvironmentSample(level.dimension().identifier().toString(), biome, level.getMinY(), level.getMaxY(), loaded,
					ground, ceiling, sky, rays, blocked, unknown, samples, unloaded, water, lava, air, blocks);
		}, TIMEOUT);
	}

	/** Top-down grid: surface height and map color per column, at most maxSize x maxSize columns. */
	public static MapGrid map(int minX, int minZ, int maxX, int maxZ, int maxSize) throws Exception {
		return ClientThread.call(() -> {
			ClientLevel level = level();
			int step = Math.max(1, (int) Math.ceil(Math.max(maxX - minX + 1, maxZ - minZ + 1) / (double) maxSize));
			int width = (maxX - minX) / step + 1;
			int height = (maxZ - minZ) / step + 1;
			int[] heights = new int[width * height];
			int[] colors = new int[width * height];
			boolean[] loaded = new boolean[width * height];
			BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
			for (int iz = 0; iz < height; iz++) {
				for (int ix = 0; ix < width; ix++) {
					int x = minX + ix * step;
					int z = minZ + iz * step;
					int index = iz * width + ix;
					pos.set(x, 0, z);
					if (!loaded(level, pos)) {
						continue;
					}
					int top = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
					pos.setY(top);
					BlockState state = level.getBlockState(pos);
					loaded[index] = true;
					heights[index] = top;
					colors[index] = state.getMapColor(level, pos).col;
				}
			}
			return new MapGrid(minX, minZ, step, width, height, heights, colors, loaded);
		}, TIMEOUT);
	}

	/** Which chunks exist in the square of {@code radiusChunks} around a block position. */
	public static LoadedArea loadedArea(double centerX, double centerZ, int radiusChunks) throws Exception {
		return ClientThread.call(() -> {
			ClientLevel level = level();
			int cx = (int) Math.floor(centerX) >> 4;
			int cz = (int) Math.floor(centerZ) >> 4;
			int size = 2 * radiusChunks + 1;
			boolean[] loaded = new boolean[size * size];
			for (int iz = 0; iz < size; iz++) {
				for (int ix = 0; ix < size; ix++) {
					loaded[iz * size + ix] = level.getChunkSource().getChunk(cx - radiusChunks + ix, cz - radiusChunks + iz, ChunkStatus.FULL, false) != null;
				}
			}
			return new LoadedArea(cx - radiusChunks, cz - radiusChunks, size, size, loaded);
		}, TIMEOUT);
	}

	/** Where the chunks of the replay are centered: a recorded player other than the camera, else the camera. */
	public static double[] viewCenter() throws Exception {
		return viewCenter(null);
	}

	/**
	 * Where the chunks of the replay are centered: the recording player (if {@code recordingPlayerUuid} is known and
	 * present in the level), else another recorded player other than the camera, else the camera.
	 */
	public static double[] viewCenter(String recordingPlayerUuid) throws Exception {
		return ClientThread.call(() -> {
			ClientLevel level = level();
			net.minecraft.world.entity.Entity camera = Minecraft.getInstance().getCameraEntity();
			net.minecraft.world.entity.player.Player firstOther = null;
			for (net.minecraft.world.entity.player.Player player : level.players()) {
				if (player == camera || player == Minecraft.getInstance().player) {
					continue;
				}
				if (recordingPlayerUuid != null && recordingPlayerUuid.equalsIgnoreCase(player.getUUID().toString())) {
					return new double[]{player.getX(), player.getY(), player.getZ()};
				}
				if (firstOther == null) {
					firstOther = player;
				}
			}
			if (firstOther != null) {
				return new double[]{firstOther.getX(), firstOther.getY(), firstOther.getZ()};
			}
			net.minecraft.world.entity.Entity fallback = camera != null ? camera : Minecraft.getInstance().player;
			return fallback == null ? new double[]{0, 64, 0} : new double[]{fallback.getX(), fallback.getY(), fallback.getZ()};
		}, TIMEOUT);
	}

	/**
	 * Top-down sample for landmark search: per cell the biome at the surface and the top block of the surface and
	 * of the sea floor.
	 *
	 * @param biomes  biome ID per cell, null where not loaded
	 * @param surface block ID of the highest block per cell
	 * @param floor   block ID of the highest block below water per cell (same as surface on land)
	 * @param heights surface height per cell
	 */
	public record SurfaceSample(int minX, int minZ, int step, int width, int height, String[] biomes, String[] surface,
								String[] floor, int[] heights, boolean[] loaded) {
	}

	/** How deep below the water surface the sea floor is looked for. */
	static final int MAX_WATER_DEPTH = 48;

	public static SurfaceSample surface(int minX, int minZ, int maxX, int maxZ, int maxSize) throws Exception {
		return ClientThread.call(() -> {
			ClientLevel level = level();
			int step = Math.max(1, (int) Math.ceil(Math.max(maxX - minX + 1, maxZ - minZ + 1) / (double) maxSize));
			int width = (maxX - minX) / step + 1;
			int height = (maxZ - minZ) / step + 1;
			String[] biomes = new String[width * height];
			String[] surface = new String[width * height];
			String[] floor = new String[width * height];
			int[] heights = new int[width * height];
			boolean[] loaded = new boolean[width * height];
			BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
			for (int iz = 0; iz < height; iz++) {
				for (int ix = 0; ix < width; ix++) {
					// Sample the middle of the cell.
					int x = minX + ix * step + step / 2;
					int z = minZ + iz * step + step / 2;
					int index = iz * width + ix;
					pos.set(x, 0, z);
					if (!loaded(level, pos)) {
						continue;
					}
					loaded[index] = true;
					int top = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
					heights[index] = top;
					pos.setY(top);
					surface[index] = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).toString();
					biomes[index] = level.getBiome(pos).unwrapKey().map(k -> k.identifier().toString()).orElse("unknown");
					// The client has no sea floor heightmap, so walk down through the water (bounded).
					BlockState state = level.getBlockState(pos);
					int y = top;
					while (!state.getFluidState().isEmpty() && y > level.getMinY() && top - y < MAX_WATER_DEPTH) {
						pos.setY(--y);
						state = level.getBlockState(pos);
					}
					floor[index] = state.getFluidState().isEmpty() ? BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString() : null;
				}
			}
			return new SurfaceSample(minX, minZ, step, width, height, biomes, surface, floor, heights, loaded);
		}, TIMEOUT);
	}

	/** Living entities other than players in the replay world right now (at most {@code limit}). */
	public static List<Landmarks.Entity> mobs(int limit) throws Exception {
		return ClientThread.call(() -> {
			ClientLevel level = level();
			List<Landmarks.Entity> list = new java.util.ArrayList<>();
			for (net.minecraft.world.entity.Entity entity : level.entitiesForRendering()) {
				if (list.size() >= limit) {
					break;
				}
				if (entity instanceof net.minecraft.world.entity.LivingEntity && !(entity instanceof net.minecraft.world.entity.player.Player)) {
					list.add(new Landmarks.Entity(
							BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString(), entity.getX(), entity.getY(), entity.getZ()));
				}
			}
			return list;
		}, TIMEOUT);
	}

	/**
	 * Share of the picture that shows places the replay has no chunks for. Rays through a 5 x 5 grid of the view
	 * are followed down to the given ground height; a ray that reaches the ground in a missing chunk counts.
	 * Rays that point at the sky are not counted at all.
	 *
	 * @param poses    camera poses [x, y, z, yaw, pitch]
	 * @param halfFovX half of the horizontal field of view in degrees
	 * @param halfFovY half of the vertical field of view in degrees
	 * @return per pose the share 0..1 of ground rays that end in missing chunks
	 */
	public static double[] unloadedInView(List<double[]> poses, double halfFovX, double halfFovY, double maxDistance) throws Exception {
		return ClientThread.call(() -> {
			ClientLevel level = level();
			double[] result = new double[poses.size()];
			BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
			for (int i = 0; i < poses.size(); i++) {
				double[] p = poses.get(i);
				result[i] = unloadedInViewForPose(level, pos, p[0], p[1], p[2], p[3], p[4], halfFovX, halfFovY, maxDistance);
			}
			return result;
		}, TIMEOUT);
	}

	private static double unloadedInViewForPose(ClientLevel level, BlockPos.MutableBlockPos pos,
												double px, double py, double pz, double yawDeg, double pitchDeg,
												double halfFovX, double halfFovY, double maxDistance) {
		int ground = 0;
		int missing = 0;
		for (int gy = -2; gy <= 2; gy++) {
			for (int gx = -2; gx <= 2; gx++) {
				double yaw = Math.toRadians(yawDeg + gx / 2.0 * halfFovX);
				double pitch = Math.toRadians(Math.max(-89, Math.min(89, pitchDeg + gy / 2.0 * halfFovY)));
				double dy = -Math.sin(pitch);
				if (dy >= -0.02) {
					continue;
				}
				double dx = -Math.sin(yaw) * Math.cos(pitch);
				double dz = Math.cos(yaw) * Math.cos(pitch);
				boolean reached = false;
				boolean hole = false;
				for (double d = 16; d <= maxDistance; d += 16) {
					double x = px + dx * d;
					double y = py + dy * d;
					double z = pz + dz * d;
					pos.set((int) Math.floor(x), 0, (int) Math.floor(z));
					if (!loaded(level, pos)) {
						// Above a missing chunk nothing is drawn, so the ray ends on empty ground here or further on.
						if (y <= level.getSeaLevel() + 48) {
							reached = true;
							hole = true;
							break;
						}
						continue;
					}
					if (y <= level.getHeight(Heightmap.Types.WORLD_SURFACE, pos.getX(), pos.getZ())) {
						reached = true;
						break;
					}
				}
				if (reached) {
					ground++;
					if (hole) {
						missing++;
					}
				}
			}
		}
		return ground == 0 ? 0 : (double) missing / ground;
	}

	/** Raycast-based checks for camera candidates, all in one client-thread call. */
	public static RayProbe rayProbe() {
		return new RayProbe() {
			@Override
			public List<CandidateCheck> check(List<double[]> positions, List<double[]> targets, int[] targetBounds) throws Exception {
				return ClientThread.call(() -> {
					ClientLevel level = level();
					List<CandidateCheck> checks = new java.util.ArrayList<>();
					for (double[] p : positions) {
						BlockPos eye = BlockPos.containing(p[0], p[1], p[2]);
						if (p[1] < level.getMinY() + 1 || p[1] > level.getMaxY() - 1) {
							checks.add(new CandidateCheck(false, true, false, 0, 0, false));
							continue;
						}
						if (!loaded(level, eye)) {
							checks.add(new CandidateCheck(true, false, false, 0, 0, false));
							continue;
						}
						BlockState at = level.getBlockState(eye);
						BlockState above = level.getBlockState(eye.above());
						boolean free = !solid(at) && !solid(above) && at.getFluidState().isEmpty();
						int visible = 0;
						int unknown = 0;
						Vec3 from = new Vec3(p[0], p[1], p[2]);
						for (double[] t : targets) {
							RayProbe.Result result = ray(level, from, new Vec3(t[0], t[1], t[2]), targetBounds);
							if (result == RayProbe.Result.CLEAR) {
								visible++;
							} else if (result == RayProbe.Result.UNKNOWN) {
								unknown++;
							}
						}
						checks.add(new CandidateCheck(true, true, free, visible, unknown, level.canSeeSky(eye.above())));
					}
					return checks;
				}, TIMEOUT);
			}
		};
	}

	/** Lowest and highest block y of the replay world. */
	public static int[] heightRange() throws Exception {
		return ClientThread.call(() -> {
			ClientLevel level = level();
			return new int[]{level.getMinY(), level.getMaxY()};
		}, TIMEOUT);
	}

	/**
	 * A block predicate from IDs and tags: "chest" or "minecraft:chest" for a block, "#minecraft:logs" for a tag as
	 * the replay's world knows it.
	 *
	 * @throws BridgeException naming unknown blocks and tags without blocks
	 */
	public static java.util.function.Predicate<BlockState> blockMatcher(java.util.List<String> names) throws Exception {
		return ClientThread.call(() -> {
			java.util.Set<net.minecraft.world.level.block.Block> blocks = new java.util.HashSet<>();
			java.util.List<String> unknown = new java.util.ArrayList<>();
			for (String name : names) {
				boolean tag = name.startsWith("#");
				net.minecraft.resources.Identifier id = net.minecraft.resources.Identifier.tryParse(tag ? name.substring(1) : name);
				if (id == null) {
					unknown.add(name);
				} else if (tag) {
					int before = blocks.size();
					net.minecraft.tags.TagKey<net.minecraft.world.level.block.Block> key =
							net.minecraft.tags.TagKey.create(net.minecraft.core.registries.Registries.BLOCK, id);
					BuiltInRegistries.BLOCK.getTagOrEmpty(key).forEach(holder -> blocks.add(holder.value()));
					if (blocks.size() == before) {
						unknown.add(name);
					}
				} else if (BuiltInRegistries.BLOCK.containsKey(id)) {
					blocks.add(BuiltInRegistries.BLOCK.getValue(id));
				} else {
					unknown.add(name);
				}
			}
			if (!unknown.isEmpty()) {
				throw new FlashbackBridge.BridgeException("Unknown block or tag without blocks: " + String.join(", ", unknown)
						+ ". Use block IDs like minecraft:chest or tags like #minecraft:logs.");
			}
			return (java.util.function.Predicate<BlockState>) state -> blocks.contains(state.getBlock());
		}, TIMEOUT);
	}

	/** Chunk sections of the loaded chunks that overlap the box, with their world origin; counts the chunk columns. */
	private interface SectionVisitor {
		void visit(net.minecraft.world.level.chunk.LevelChunkSection section, int baseX, int baseY, int baseZ);
	}

	/** @return chunk columns in the box and how many of them are not loaded */
	private static int[] sections(ClientLevel level, int[] box, SectionVisitor visitor) {
		int columns = 0;
		int unloaded = 0;
		for (int cx = box[0] >> 4; cx <= box[3] >> 4; cx++) {
			for (int cz = box[2] >> 4; cz <= box[5] >> 4; cz++) {
				columns++;
				var chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
				if (chunk == null) {
					unloaded++;
					continue;
				}
				var all = chunk.getSections();
				for (int index = 0; index < all.length; index++) {
					int baseY = level.getSectionYFromSectionIndex(index) << 4;
					if (baseY + 15 < box[1] || baseY > box[4]) {
						continue;
					}
					visitor.visit(all[index], cx << 4, baseY, cz << 4);
				}
			}
		}
		return new int[]{columns, unloaded};
	}

	/** Every block in the box that matches; sections whose palette cannot contain a match are skipped. */
	public static io.github.duzzl.mcpcore.world.BlockSearch findBlocks(int[] box, double[] center,
			java.util.function.Predicate<BlockState> match) throws Exception {
		return ClientThread.call(() -> {
			ClientLevel level = level();
			int[] clamped = {box[0], Math.max(box[1], level.getMinY()), box[2], box[3], Math.min(box[4], level.getMaxY()), box[5]};
			var search = new io.github.duzzl.mcpcore.world.BlockSearch(clamped, center);
			Map<BlockState, String> names = new HashMap<>();
			int[] counts = sections(level, clamped, (section, bx, by, bz) -> {
				if (section.hasOnlyAir() || !section.maybeHas(match)) {
					return;
				}
				for (int y = Math.max(by, clamped[1]); y <= Math.min(by + 15, clamped[4]); y++) {
					for (int z = Math.max(bz, clamped[2]); z <= Math.min(bz + 15, clamped[5]); z++) {
						for (int x = Math.max(bx, clamped[0]); x <= Math.min(bx + 15, clamped[3]); x++) {
							BlockState state = section.getBlockState(x & 15, y & 15, z & 15);
							if (match.test(state)) {
								search.add(x, y, z, names.computeIfAbsent(state, st -> BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString()));
							}
						}
					}
				}
			});
			search.chunkColumns = counts[0];
			search.unloadedColumns = counts[1];
			return search;
		}, Duration.ofSeconds(30));
	}

	/**
	 * Air a camera can be in (no collision, not opaque, no fluid) in the box; with {@code underground} only below the
	 * surface of its column (caves, buildings in the ground).
	 */
	public static OpenSpace openSpace(int[] box, boolean underground) throws Exception {
		return ClientThread.call(() -> {
			ClientLevel level = level();
			int minY = Math.max(box[1], level.getMinY());
			int maxY = Math.min(box[4], level.getMaxY());
			var space = new OpenSpace(new int[]{box[0], minY, box[2]}, box[3] - box[0] + 1,
					Math.max(1, maxY - minY + 1), box[5] - box[2] + 1);
			int[] clamped = {box[0], minY, box[2], box[3], maxY, box[5]};
			BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
			int[] counts = sections(level, clamped, (section, bx, by, bz) -> {
				for (int y = Math.max(by, minY); y <= Math.min(by + 15, maxY); y++) {
					for (int z = Math.max(bz, clamped[2]); z <= Math.min(bz + 15, clamped[5]); z++) {
						for (int x = Math.max(bx, clamped[0]); x <= Math.min(bx + 15, clamped[3]); x++) {
							BlockState state = section.getBlockState(x & 15, y & 15, z & 15);
							if (!state.isAir()) {
								if (state.canOcclude() || !state.getFluidState().isEmpty()
										|| !state.getCollisionShape(level, pos.set(x, y, z)).isEmpty()) {
									continue;
								}
							}
							if (underground && y >= level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z)) {
								continue;
							}
							space.setAir(x - clamped[0], y - minY, z - clamped[2]);
						}
					}
				}
			});
			space.chunkColumns = counts[0];
			space.unloadedColumns = counts[1];
			return space;
		}, Duration.ofSeconds(30));
	}

	/**
	 * Captures a compact block-type snapshot of every loaded block in {@code box} at the current replay time.
	 * Unloaded chunk columns remain marked {@link io.github.duzzl.flashbackmcp.spatial.BlockChangeDiff#UNLOADED}.
	 */
	/**
	 * Clamps {@code box} to the vertical build limits {@code [levelMinY, levelMaxY]}.
	 * Returns {@code null} when the clamped Y range is empty so callers never allocate an inverted box.
	 */
	static int[] clampSnapshotBox(int[] box, int levelMinY, int levelMaxY) {
		int minY = Math.max(Math.min(box[1], box[4]), levelMinY);
		int maxY = Math.min(Math.max(box[1], box[4]), levelMaxY);
		if (minY > maxY) {
			return null;
		}
		return new int[]{
				Math.min(box[0], box[3]), minY, Math.min(box[2], box[5]),
				Math.max(box[0], box[3]), maxY, Math.max(box[2], box[5])
		};
	}

	public static io.github.duzzl.flashbackmcp.spatial.BlockChangeDiff.Snapshot snapshotBlocks(int[] box) throws Exception {
		return ClientThread.call(() -> {
			ClientLevel level = level();
			String dimension = level.dimension().identifier().toString();
			int[] clamped = clampSnapshotBox(box, level.getMinY(), level.getMaxY());
			if (clamped == null) {
				return io.github.duzzl.flashbackmcp.spatial.BlockChangeDiff.Snapshot.empty(dimension);
			}
			var snapshot = new io.github.duzzl.flashbackmcp.spatial.BlockChangeDiff.Snapshot(clamped);
			snapshot.dimension = dimension;
			Map<net.minecraft.world.level.block.Block, Integer> blockIds = new HashMap<>();
			int[] counts = sections(level, clamped, (section, bx, by, bz) -> {
				int x0 = Math.max(bx, clamped[0]);
				int y0 = Math.max(by, clamped[1]);
				int z0 = Math.max(bz, clamped[2]);
				int x1 = Math.min(bx + 15, clamped[3]);
				int y1 = Math.min(by + 15, clamped[4]);
				int z1 = Math.min(bz + 15, clamped[5]);
				if (section.hasOnlyAir()) {
					snapshot.fillAirBox(x0, y0, z0, x1, y1, z1);
					return;
				}
				for (int y = y0; y <= y1; y++) {
					for (int z = z0; z <= z1; z++) {
						for (int x = x0; x <= x1; x++) {
							BlockState state = section.getBlockState(x & 15, y & 15, z & 15);
							if (state.isAir()) {
								snapshot.set(x, y, z, io.github.duzzl.flashbackmcp.spatial.BlockChangeDiff.AIR);
							} else {
								int id = blockIds.computeIfAbsent(state.getBlock(),
										blk -> snapshot.intern(BuiltInRegistries.BLOCK.getKey(blk).toString()));
								snapshot.set(x, y, z, id);
							}
						}
					}
				}
			});
			snapshot.chunkColumns = counts[0];
			snapshot.unloadedColumns = counts[1];
			return snapshot;
		}, Duration.ofSeconds(30));
	}

	/**
	 * Status of one sampled camera position: ok, inside_block (in or within a few hundredths of an opaque block's
	 * shape: the near plane cuts into it), in_see_through_block (inside leaves, glass, plants), in_fluid, dark (no
	 * light at the camera and at the target: near black in the render), unloaded, outside_world, target_hidden (most
	 * of the rays to the target and points around it are blocked) or target_behind_leaves.
	 */
	/**
	 * True when {@code y} lies strictly above the highest placeable block column ({@code maxY} is inclusive,
	 * occupying {@code [maxY, maxY + 1)}).
	 */
	static boolean isAboveBuildLimit(double y, int maxY) {
		return y >= maxY + 1.0;
	}

	/** True when {@code y} is within {@link #NEAR_MARGIN} of the highest build layer {@code [maxY, maxY + 1)}. */
	static boolean shouldCheckInsideBlock(double y, int maxY) {
		return y < maxY + 1.0 + NEAR_MARGIN;
	}

	/** True when {@code y} is within {@code margin} blocks of the highest build layer {@code [maxY, maxY + 1)}. */
	static boolean shouldCheckWallClearance(double y, int maxY, double margin) {
		return y < maxY + 1.0 + margin;
	}

	/** True when a foreground ray of length {@code probeDist} from {@code y} can still intersect blocks at or below {@code maxY}. */
	static boolean shouldProbeForeground(double y, int maxY, double probeDist) {
		return !isAboveBuildLimit(y, maxY) || y - probeDist < maxY + 1.0;
	}

	static CameraGeometry.PathSample evaluateCameraPathSample(double y, int minY, int maxY, boolean chunkLoaded,
															  double probeDist, boolean hasTarget,
															  Supplier<String> insideCheck, BooleanSupplier fluidCheck,
															  Supplier<ForegroundResult> foregroundCheck,
															  Supplier<String> targetCheck,
															  BooleanSupplier eyeDarkCheck, BooleanSupplier aboveSkyDarkCheck,
															  BooleanSupplier targetDarkCheck, DoubleSupplier clearanceCheck) {
		if (y < minY) {
			return new CameraGeometry.PathSample("outside_world", null, null, null);
		}
		if (!chunkLoaded) {
			return new CameraGeometry.PathSample("unloaded", null, null, null);
		}
		boolean aboveWorld = isAboveBuildLimit(y, maxY);
		if (shouldCheckInsideBlock(y, maxY)) {
			String inside = insideCheck.get();
			if (inside != null) {
				return new CameraGeometry.PathSample(inside, null, null, null);
			}
		}
		if (!aboveWorld && fluidCheck.getAsBoolean()) {
			return new CameraGeometry.PathSample("in_fluid", null, null, null);
		}
		if (foregroundCheck != null && shouldProbeForeground(y, maxY, probeDist)) {
			ForegroundResult fg = foregroundCheck.get();
			if (CameraGeometry.isForegroundBlocked(fg.blockedShare(), fg.centerBlocked())) {
				return new CameraGeometry.PathSample("foreground_blocked", fg.blockId(), fg.distance(), null);
			}
		}
		if (hasTarget) {
			String targetState = targetCheck.get();
			if (!"ok".equals(targetState)) {
				return new CameraGeometry.PathSample(targetState, null, null, null);
			}
		}
		boolean eyeDark = aboveWorld ? aboveSkyDarkCheck.getAsBoolean() : eyeDarkCheck.getAsBoolean();
		if (eyeDark && (!hasTarget || targetDarkCheck.getAsBoolean())) {
			return new CameraGeometry.PathSample("dark", null, null, null);
		}
		if (shouldCheckWallClearance(y, maxY, CameraGeometry.WALL_CLEARANCE_WARN_BLOCKS) && clearanceCheck != null) {
			double clearance = clearanceCheck.getAsDouble();
			if (clearance < CameraGeometry.WALL_CLEARANCE_WARN_BLOCKS) {
				return new CameraGeometry.PathSample("too_close_to_wall", null, null, clearance);
			}
		}
		return CameraGeometry.PathSample.ok();
	}

	public static java.util.List<String> checkCameraPath(java.util.List<double[]> positions, double[] lookTarget, int[] targetBounds)
			throws Exception {
		return ClientThread.call(() -> {
			ClientLevel level = level();
			java.util.List<double[]> targets = lookTarget == null ? java.util.List.of() : targetPoints(lookTarget, targetBounds);
			java.util.List<String> result = new java.util.ArrayList<>();
			for (double[] p : positions) {
				BlockPos eye = BlockPos.containing(p[0], p[1], p[2]);
				Vec3 point = new Vec3(p[0], p[1], p[2]);
				CameraGeometry.PathSample sample = evaluateCameraPathSample(
						p[1], level.getMinY(), level.getMaxY(), loaded(level, eye),
						0.0, !targets.isEmpty(),
						() -> insideBlock(level, eye, point),
						() -> inFluid(level, eye, point),
						null,
						() -> targetStatus(level, point, targets, targetBounds),
						() -> dark(level, eye),
						() -> CameraGeometry.isDark(CameraGeometry.effectiveLight(15, level.getSkyDarken(), 0)),
						() -> lookTarget == null || dark(level, BlockPos.containing(lookTarget[0], lookTarget[1], lookTarget[2])),
						null);
				result.add(sample.status());
			}
			return result;
		}, TIMEOUT);
	}

	/**
	 * Rich camera-path check for shot validation: checks collisions, fluids, foreground frustum occlusion, target line
	 * of sight, effective light, and wall clearance for each pose {@code {x, y, z, yaw, pitch[, roll]}}.
	 */
	public static java.util.List<CameraGeometry.PathSample> checkCameraPath(java.util.List<double[]> poses,
																		   double verticalFov, double aspect,
																		   double[] lookTarget, int[] targetBounds) throws Exception {
		java.util.List<double[]> targets = lookTarget == null ? java.util.List.of() : targetPoints(lookTarget, targetBounds);
		return ClientThread.call(() -> {
			ClientLevel level = level();
			java.util.List<CameraGeometry.PathSample> result = new java.util.ArrayList<>(poses.size());
			for (double[] p : poses) {
				BlockPos eye = BlockPos.containing(p[0], p[1], p[2]);
				Vec3 point = new Vec3(p[0], p[1], p[2]);
				double yaw = p.length > 3 ? p[3] : 0.0;
				double pitch = p.length > 4 ? p[4] : 0.0;
				double roll = p.length > 5 ? p[5] : 0.0;
				Double targetDist = lookTarget == null ? null : point.distanceTo(new Vec3(lookTarget[0], lookTarget[1], lookTarget[2]));
				double probeDist = CameraGeometry.foregroundProbeDistance(targetDist);
				result.add(evaluateCameraPathSample(
						p[1], level.getMinY(), level.getMaxY(), loaded(level, eye),
						probeDist, !targets.isEmpty(),
						() -> insideBlock(level, eye, point),
						() -> inFluid(level, eye, point),
						() -> foregroundProbe(level, point, yaw, pitch, roll, verticalFov, aspect, probeDist, targetBounds),
						() -> targetStatus(level, point, targets, targetBounds),
						() -> dark(level, eye),
						() -> CameraGeometry.isDark(CameraGeometry.effectiveLight(15, level.getSkyDarken(), 0)),
						() -> lookTarget == null || dark(level, BlockPos.containing(lookTarget[0], lookTarget[1], lookTarget[2])),
						() -> wallClearance(level, eye, point, 1)));
			}
			return result;
		}, TIMEOUT);
	}

	/** Input for one camera in {@code check_camera}. */
	public record CameraCheckInput(double x, double y, double z, double yaw, double pitch, double roll,
								   double fov, double aspect, double[] lookAt) {
	}

	/** Nearest blocking block reported by {@code check_camera}. */
	public record Blocker(String block, double distance) {
	}

	/** Full read-only diagnostic report for one camera in {@code check_camera}. */
	public record CameraCheckResult(String status, java.util.List<String> issues, Double clearanceBlocks,
									double foregroundBlockedShare, Blocker blocker, Boolean targetVisible,
									Integer effectiveLight, double unloadedShare) {
	}

	/** Evaluates one or more cameras at the current replay time in a single client-thread call (no rendering). */
	public static java.util.List<CameraCheckResult> checkCameras(java.util.List<CameraCheckInput> cameras,
																 double viewDistance) throws Exception {
		return ClientThread.call(() -> {
			ClientLevel level = level();
			BlockPos.MutableBlockPos scratch = new BlockPos.MutableBlockPos();
			java.util.List<CameraCheckResult> results = new java.util.ArrayList<>(cameras.size());
			for (CameraCheckInput cam : cameras) {
				java.util.List<String> issues = new java.util.ArrayList<>();
				BlockPos eye = BlockPos.containing(cam.x(), cam.y(), cam.z());
				double halfFovY = cam.fov() / 2.0;
				double halfFovX = CameraGeometry.halfFovX(cam.fov(), cam.aspect());
				if (cam.y() < level.getMinY()) {
					issues.add("outside_world");
					results.add(new CameraCheckResult(CameraGeometry.classifyStatus(issues), issues, null, 0.0, null,
							cam.lookAt() != null ? Boolean.FALSE : null, null, 0.0));
					continue;
				}
				if (!loaded(level, eye)) {
					issues.add("unloaded");
					double unloaded = unloadedInViewForPose(level, scratch, cam.x(), cam.y(), cam.z(),
							cam.yaw(), cam.pitch(), halfFovX, halfFovY, viewDistance);
					results.add(new CameraCheckResult(CameraGeometry.classifyStatus(issues), issues, null, 0.0, null,
							cam.lookAt() != null ? Boolean.FALSE : null, null, unloaded));
					continue;
				}
				boolean aboveWorld = isAboveBuildLimit(cam.y(), level.getMaxY());
				boolean checkInside = shouldCheckInsideBlock(cam.y(), level.getMaxY());
				boolean checkClearance = shouldCheckWallClearance(cam.y(), level.getMaxY(), CameraGeometry.WALL_CLEARANCE_SEARCH_BLOCKS);
				Vec3 point = new Vec3(cam.x(), cam.y(), cam.z());
				Blocker blocker = null;
				String inside = checkInside ? insideBlock(level, eye, point) : null;
				if (inside != null) {
					issues.add(inside);
					String insideId = insideBlockId(level, eye, point);
					if (insideId != null) {
						blocker = new Blocker(insideId, 0.0);
					}
				}
				if (!aboveWorld && inFluid(level, eye, point)) {
					issues.add("in_fluid");
				}
				double clearance = !checkClearance ? CameraGeometry.WALL_CLEARANCE_SEARCH_BLOCKS
						: "inside_block".equals(inside) ? 0.0 : wallClearance(level, eye, point, 2);
				if (checkClearance && !"inside_block".equals(inside) && clearance < CameraGeometry.WALL_CLEARANCE_WARN_BLOCKS) {
					issues.add("too_close_to_wall");
				}
				Double targetDist = cam.lookAt() == null ? null : point.distanceTo(new Vec3(cam.lookAt()[0], cam.lookAt()[1], cam.lookAt()[2]));
				double probeDist = CameraGeometry.foregroundProbeDistance(targetDist);
				ForegroundResult fg = shouldProbeForeground(cam.y(), level.getMaxY(), probeDist)
						? foregroundProbe(level, point, cam.yaw(), cam.pitch(), cam.roll(),
						cam.fov(), cam.aspect(), probeDist, null)
						: new ForegroundResult(0.0, false, null, null);
				if (CameraGeometry.isForegroundBlocked(fg.blockedShare(), fg.centerBlocked())) {
					issues.add("foreground_blocked");
					if (blocker == null && fg.blockId() != null && fg.distance() != null) {
						blocker = new Blocker(fg.blockId(), fg.distance());
					}
				} else if (blocker == null && fg.blockId() != null && fg.distance() != null) {
					blocker = new Blocker(fg.blockId(), fg.distance());
				}
				Boolean targetVisible = null;
				if (cam.lookAt() != null) {
					java.util.List<double[]> targets = targetPoints(cam.lookAt(), null);
					String ts = targetStatus(level, point, targets, null);
					targetVisible = !"target_hidden".equals(ts);
					if (!"ok".equals(ts)) {
						issues.add(ts);
					}
					if ("target_hidden".equals(ts) && blocker == null) {
						Vec3 to = new Vec3(cam.lookAt()[0], cam.lookAt()[1], cam.lookAt()[2]);
						BlockHitResult hit = clipOpaque(level, point, to, null);
						if (hit.getType() == HitResult.Type.BLOCK) {
							BlockState hitState = level.getBlockState(hit.getBlockPos());
							blocker = new Blocker(BuiltInRegistries.BLOCK.getKey(hitState.getBlock()).toString(),
									hit.getLocation().distanceTo(point));
						}
					}
				}
				int eyeLight = aboveWorld ? CameraGeometry.effectiveLight(15, level.getSkyDarken(), 0) : effectiveLight(level, eye);
				boolean isDark = CameraGeometry.isDark(eyeLight)
						&& (cam.lookAt() == null || dark(level, BlockPos.containing(cam.lookAt()[0], cam.lookAt()[1], cam.lookAt()[2])));
				if (isDark) {
					issues.add("dark");
				}
				double unloaded = unloadedInViewForPose(level, scratch, cam.x(), cam.y(), cam.z(),
						cam.yaw(), cam.pitch(), halfFovX, halfFovY, viewDistance);
				if (unloaded >= CameraGeometry.UNLOADED_VIEW_WARN_SHARE) {
					issues.add("unloaded_view");
				}
				results.add(new CameraCheckResult(CameraGeometry.classifyStatus(issues), issues, clearance,
						fg.blockedShare(), blocker, targetVisible, eyeLight, unloaded));
			}
			return results;
		}, TIMEOUT);
	}

	/** Distance at which an opaque block face is in the picture although the camera is outside it (near plane 0.05). */
	static final double NEAR_MARGIN = 0.08;
	/** Light level (sky or block, 0-15) below which a place renders close to black. */
	static final int DARK_LIGHT = 4;

	/** "inside_block", "in_see_through_block" or null: the camera point against the shapes of the blocks around it. */
	private static String insideBlock(ClientLevel level, BlockPos eye, Vec3 point) {
		String found = null;
		for (int dx = -1; dx <= 1; dx++) {
			for (int dy = -1; dy <= 1; dy++) {
				for (int dz = -1; dz <= 1; dz++) {
					BlockPos pos = eye.offset(dx, dy, dz);
					BlockState state = level.getBlockState(pos);
					if (state.isAir()) {
						continue;
					}
					boolean own = dx == 0 && dy == 0 && dz == 0;
					boolean opaque = state.getBlock() instanceof TintedGlassBlock
							|| (state.canOcclude() && !seeThrough(state) && !leaves(state));
					// Only opaque neighbours matter: a camera next to glass or leaves sees through them anyway.
					if (!own && !opaque) {
						continue;
					}
					for (net.minecraft.world.phys.AABB box : state.getShape(level, pos).toAabbs()) {
						if (box.move(pos).inflate(own ? 0 : NEAR_MARGIN).contains(point)) {
							if (opaque) {
								return "inside_block";
							}
							found = "in_see_through_block";
						}
					}
				}
			}
		}
		return found;
	}

	/** The camera is below the surface of a fluid (water, lava); the block itself may be anything waterlogged. */
	private static boolean inFluid(ClientLevel level, BlockPos eye, Vec3 point) {
		var fluid = level.getFluidState(eye);
		return !fluid.isEmpty() && point.y <= eye.getY() + fluid.getHeight(level, eye) + 0.01;
	}

	private static String insideBlockId(ClientLevel level, BlockPos eye, Vec3 point) {
		String seeThroughMatch = null;
		for (int dx = -1; dx <= 1; dx++) {
			for (int dy = -1; dy <= 1; dy++) {
				for (int dz = -1; dz <= 1; dz++) {
					BlockPos pos = eye.offset(dx, dy, dz);
					BlockState state = level.getBlockState(pos);
					if (state.isAir()) {
						continue;
					}
					boolean own = dx == 0 && dy == 0 && dz == 0;
					boolean opaque = state.getBlock() instanceof TintedGlassBlock
							|| (state.canOcclude() && !seeThrough(state) && !leaves(state));
					if (!own && !opaque) {
						continue;
					}
					for (net.minecraft.world.phys.AABB box : state.getShape(level, pos).toAabbs()) {
						if (box.move(pos).inflate(own ? 0 : NEAR_MARGIN).contains(point)) {
							String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
							if (opaque) {
								return id;
							}
							seeThroughMatch = id;
						}
					}
				}
			}
		}
		return seeThroughMatch;
	}

	/** Shortest distance from {@code point} to any nearby opaque block shape within {@code searchRadius} blocks. */
	private static double wallClearance(ClientLevel level, BlockPos eye, Vec3 point, int searchRadius) {
		double minDist = CameraGeometry.WALL_CLEARANCE_SEARCH_BLOCKS;
		for (int dx = -searchRadius; dx <= searchRadius; dx++) {
			for (int dy = -searchRadius; dy <= searchRadius; dy++) {
				for (int dz = -searchRadius; dz <= searchRadius; dz++) {
					BlockPos pos = eye.offset(dx, dy, dz);
					if (!loaded(level, pos)) {
						continue;
					}
					BlockState state = level.getBlockState(pos);
					if (state.isAir()) {
						continue;
					}
					boolean opaque = state.getBlock() instanceof TintedGlassBlock
							|| (state.canOcclude() && !seeThrough(state) && !leaves(state));
					if (!opaque) {
						continue;
					}
					for (net.minecraft.world.phys.AABB box : state.getShape(level, pos).toAabbs()) {
						double d = CameraGeometry.pointToBoxDistance(point.x, point.y, point.z,
								box.minX + pos.getX(), box.minY + pos.getY(), box.minZ + pos.getZ(),
								box.maxX + pos.getX(), box.maxY + pos.getY(), box.maxZ + pos.getZ());
						if (d < minDist) {
							minDist = d;
						}
					}
				}
			}
		}
		return minDist;
	}

	record ForegroundResult(double blockedShare, boolean centerBlocked, String blockId, Double distance) {
	}

	/** Probes a small ray grid inside the view frustum up to {@code probeDistance} blocks for foreground blockers. */
	private static ForegroundResult foregroundProbe(ClientLevel level, Vec3 eye, double yaw, double pitch, double roll,
													double verticalFov, double aspect, double probeDistance, int[] targetBounds) {
		if (probeDistance <= 0.05) {
			return new ForegroundResult(0.0, false, null, null);
		}
		java.util.List<double[]> rays = CameraGeometry.frustumRays(yaw, pitch, roll, verticalFov, aspect,
				CameraGeometry.FOREGROUND_GRID_COLS, CameraGeometry.FOREGROUND_GRID_ROWS, CameraGeometry.FOREGROUND_GRID_MARGIN);
		int centerIndex = rays.size() / 2;
		int blocked = 0;
		boolean centerBlocked = false;
		String nearestBlock = null;
		double nearestDist = Double.POSITIVE_INFINITY;
		for (int i = 0; i < rays.size(); i++) {
			double[] dir = rays.get(i);
			Vec3 to = eye.add(dir[0] * probeDistance, dir[1] * probeDistance, dir[2] * probeDistance);
			BlockHitResult hit = clipForeground(level, eye, to, targetBounds);
			if (hit.getType() == HitResult.Type.BLOCK) {
				blocked++;
				if (i == centerIndex) {
					centerBlocked = true;
				}
				double dist = hit.getLocation().distanceTo(eye);
				if (dist < nearestDist) {
					nearestDist = dist;
					BlockState state = level.getBlockState(hit.getBlockPos());
					nearestBlock = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
				}
			}
		}
		double share = rays.isEmpty() ? 0.0 : (double) blocked / rays.size();
		return new ForegroundResult(share, centerBlocked, nearestBlock, Double.isFinite(nearestDist) ? nearestDist : null);
	}

	/** First foreground blocker along a short frustum ray: opaque blocks, tinted glass and leaves block, glass/panes do not. */
	static BlockHitResult clipForeground(BlockGetter level, Vec3 from, Vec3 to, int[] targetBounds) {
		ClipContext visual = new ClipContext(from, to, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, CollisionContext.empty());
		return BlockGetter.traverseBlocks(from, to, level, (blocks, pos) -> {
			if (targetBounds != null && pos.getX() >= targetBounds[0] && pos.getX() <= targetBounds[3]
					&& pos.getY() >= targetBounds[1] && pos.getY() <= targetBounds[4]
					&& pos.getZ() >= targetBounds[2] && pos.getZ() <= targetBounds[5]) {
				return null;
			}
			BlockState state = blocks.getBlockState(pos);
			if (state.isAir() || seeThrough(state)) {
				return null;
			}
			boolean occupiedShape = state.getBlock() instanceof TintedGlassBlock || leaves(state);
			if (!occupiedShape && !state.canOcclude()) {
				return null;
			}
			// Leaves and tinted glass may have no visual shape; use the occupied shape for this test.
			var shape = occupiedShape ? state.getCollisionShape(blocks, pos) : visual.getBlockShape(state, blocks, pos);
			return blocks.clipWithInteractionOverride(from, to, pos, shape, state);
		}, blocks -> {
			Vec3 diff = from.subtract(to);
			return BlockHitResult.miss(to, net.minecraft.core.Direction.getApproximateNearest(diff.x, diff.y, diff.z), BlockPos.containing(to));
		});
	}

	private static int effectiveLight(ClientLevel level, BlockPos pos) {
		int sky = level.getBrightness(net.minecraft.world.level.LightLayer.SKY, pos);
		int block = level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, pos);
		return CameraGeometry.effectiveLight(sky, level.getSkyDarken(), block);
	}

	/** Effective light at {@code pos}, checking open face neighbors when {@code pos} is inside an occluding block. */
	private static int surfaceEffectiveLight(ClientLevel level, BlockPos pos) {
		if (!loaded(level, pos)) {
			return 15;
		}
		BlockState state = level.getBlockState(pos);
		if (!state.canOcclude()) {
			return effectiveLight(level, pos);
		}
		int best = -1;
		for (net.minecraft.core.Direction dir : net.minecraft.core.Direction.values()) {
			BlockPos neighbor = pos.relative(dir);
			if (loaded(level, neighbor) && !level.getBlockState(neighbor).canOcclude()) {
				best = Math.max(best, effectiveLight(level, neighbor));
			}
		}
		return best >= 0 ? best : effectiveLight(level, pos);
	}

	private static boolean dark(ClientLevel level, BlockPos pos) {
		if (!loaded(level, pos)) {
			return false;
		}
		return CameraGeometry.isDark(surfaceEffectiveLight(level, pos));
	}

	/**
	 * Points the target check aims at: the target and four points around it (the top corners of its bounds, or
	 * 1.5 blocks to each side), so that one block on a single line does not count as hiding the whole target.
	 */
	static java.util.List<double[]> targetPoints(double[] target, int[] bounds) {
		java.util.List<double[]> points = new java.util.ArrayList<>();
		points.add(target);
		if (bounds != null) {
			double top = bounds[4] + 0.5;
			points.add(new double[]{bounds[0] + 0.5, top, bounds[2] + 0.5});
			points.add(new double[]{bounds[3] + 0.5, top, bounds[2] + 0.5});
			points.add(new double[]{bounds[0] + 0.5, top, bounds[5] + 0.5});
			points.add(new double[]{bounds[3] + 0.5, top, bounds[5] + 0.5});
		} else {
			points.add(new double[]{target[0] + 1.5, target[1] + 0.5, target[2]});
			points.add(new double[]{target[0] - 1.5, target[1] + 0.5, target[2]});
			points.add(new double[]{target[0], target[1] + 0.5, target[2] + 1.5});
			points.add(new double[]{target[0], target[1] + 0.5, target[2] - 1.5});
		}
		return points;
	}

	/** target_hidden if more than half of the rays are blocked, target_behind_leaves if leaves are in most of them. */
	private static String targetStatus(ClientLevel level, Vec3 from, java.util.List<double[]> targets, int[] bounds) {
		int blocked = 0;
		int throughLeaves = 0;
		for (double[] t : targets) {
			boolean[] leaves = new boolean[1];
			if (hidden(level, from, new Vec3(t[0], t[1], t[2]), bounds, leaves)) {
				blocked++;
			} else if (leaves[0]) {
				throughLeaves++;
			}
		}
		if (blocked * 2 > targets.size()) {
			return "target_hidden";
		}
		return (blocked + throughLeaves) * 2 > targets.size() ? "target_behind_leaves" : "ok";
	}

	/** Tolerance for a look target that lies on or slightly inside the ground: blocks, and share of the distance. */
	static final double TARGET_TOLERANCE_BLOCKS = 4;
	static final double TARGET_TOLERANCE_SHARE = 0.05;

	/**
	 * True if something opaque stands between the camera and its look target (glass and leaves do not count; leaves on
	 * the line set {@code leaves[0]}). A target on the ground, on the sea floor or just inside a hill is still what the
	 * camera shows, so a hit close to the target does not count.
	 */
	private static boolean hidden(ClientLevel level, Vec3 from, Vec3 to, int[] targetBounds, boolean[] leaves) {
		if (ray(level, from, to, targetBounds, leaves) != RayProbe.Result.BLOCKED) {
			return false;
		}
		BlockHitResult hit = clipOpaque(level, from, to, null);
		if (hit.getLocation().distanceTo(to) <= CameraGeometry.targetTolerance(from.distanceTo(to))) {
			return false;
		}
		// A target below the surface (a guessed height, the sea floor) stands for the ground above it. At a flat
		// angle the ray enters the ground far from such a target, so ask for the surface point instead.
		BlockPos column = BlockPos.containing(to);
		if (loaded(level, column)) {
			int top = level.getHeight(Heightmap.Types.WORLD_SURFACE, column.getX(), column.getZ());
			if (to.y < top) {
				Vec3 surface = new Vec3(to.x, top + 0.5, to.z);
				if (ray(level, from, surface, targetBounds, leaves) != RayProbe.Result.BLOCKED) {
					return false;
				}
				BlockHitResult surfaceHit = clipOpaque(level, from, surface, null);
				return surfaceHit.getLocation().distanceTo(surface) > CameraGeometry.targetTolerance(from.distanceTo(surface));
			}
		}
		return true;
	}

	/** Glass, stained glass and panes: blocks one sees through. Tinted glass is not one of them. */
	private static boolean seeThrough(BlockState state) {
		net.minecraft.world.level.block.Block block = state.getBlock();
		return !(block instanceof TintedGlassBlock)
				&& (block == Blocks.GLASS || block instanceof StainedGlassBlock
				|| state.is(net.minecraft.tags.BlockTags.IMPERMEABLE) || block instanceof net.minecraft.world.level.block.IronBarsBlock);
	}

	private static boolean leaves(BlockState state) {
		return state.is(net.minecraft.tags.BlockTags.LEAVES) || state.getBlock() instanceof net.minecraft.world.level.block.LeavesBlock;
	}

	/**
	 * The first hit on the line that hides what is behind it: glass and panes are passed, leaves too (setting
	 * {@code leaves[0]} if given). A miss if nothing opaque is on the line.
	 */
	static BlockHitResult clipOpaque(BlockGetter level, Vec3 from, Vec3 to, boolean[] leaves) {
		ClipContext visual = new ClipContext(from, to, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, CollisionContext.empty());
		return BlockGetter.traverseBlocks(from, to, level, (blocks, pos) -> {
			BlockState state = blocks.getBlockState(pos);
			if (state.isAir() || seeThrough(state)) {
				return null;
			}
			boolean leaf = leaves(state);
			// Leaves and tinted glass may have no visual shape; use the occupied shape for this test.
			var shape = leaf || state.getBlock() instanceof TintedGlassBlock
					? state.getCollisionShape(blocks, pos) : visual.getBlockShape(state, blocks, pos);
			BlockHitResult hit = blocks.clipWithInteractionOverride(from, to, pos, shape, state);
			if (!leaf) {
				return hit;
			}
			if (leaves != null && hit != null) {
				leaves[0] = true;
			}
			return null;
		}, blocks -> BlockHitResult.miss(to, Direction.UP, BlockPos.containing(to)));
	}

	static RayProbe.Result ray(ClientLevel level, Vec3 from, Vec3 to, int[] targetBounds) {
		return ray(level, from, to, targetBounds, null);
	}

	/**
	 * Clear if nothing opaque blocks the line (a hit inside the target bounds, grown by one block, counts as visible;
	 * glass and leaves are seen through, leaves set {@code leaves[0]}).
	 */
	static RayProbe.Result ray(ClientLevel level, Vec3 from, Vec3 to, int[] targetBounds, boolean[] leaves) {
		double length = from.distanceTo(to);
		// Both the sampling below and level.clip walk the whole line; far or broken targets would block the game.
		if (!Double.isFinite(length) || length > WorldLimits.MAX_RAY) {
			return RayProbe.Result.UNKNOWN;
		}
		for (double d = 0; d <= length; d += 8) {
			Vec3 point = from.add(to.subtract(from).scale(length == 0 ? 0 : d / length));
			if (!loaded(level, BlockPos.containing(point))) {
				return RayProbe.Result.UNKNOWN;
			}
		}
		if (!loaded(level, BlockPos.containing(to))) {
			return RayProbe.Result.UNKNOWN;
		}
		BlockHitResult hit = clipOpaque(level, from, to, leaves);
		if (hit.getType() == HitResult.Type.MISS) {
			return RayProbe.Result.CLEAR;
		}
		BlockPos at = hit.getBlockPos();
		if (targetBounds != null && at.getX() >= targetBounds[0] - 1 && at.getX() <= targetBounds[3] + 1
				&& at.getY() >= targetBounds[1] - 1 && at.getY() <= targetBounds[4] + 1
				&& at.getZ() >= targetBounds[2] - 1 && at.getZ() <= targetBounds[5] + 1) {
			return RayProbe.Result.CLEAR;
		}
		return RayProbe.Result.BLOCKED;
	}

	/**
	 * ClientLevel.hasChunk always returns true and missing chunks read as air, so ask the chunk cache directly:
	 * it returns null for chunks the client does not have.
	 */
	private static boolean loaded(ClientLevel level, BlockPos pos) {
		return level.getChunkSource().getChunk(pos.getX() >> 4, pos.getZ() >> 4, ChunkStatus.FULL, false) != null;
	}

	private static boolean solid(BlockState state) {
		return !state.isAir() && (state.isSolid() || state.isSolidRender());
	}

	private static ClientLevel level() throws FlashbackBridge.BridgeException {
		ClientLevel level = Minecraft.getInstance().level;
		if (level == null) {
			throw new FlashbackBridge.BridgeException("No replay world is loaded. Use open_replay first.");
		}
		return level;
	}
}
