package io.github.duzzl.flashbackmcp.spatial;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * Pure block-snapshot diffing and 3D clustering for {@code find_block_changes}.
 * Compares two block-type snapshots over the same world box, skips positions that were unloaded at either time,
 * and groups changed blocks using exact single-linkage 3D clustering (Chebyshev distance <= {@code clusterGap + 1}).
 */
public final class BlockChangeDiff {
	public static final int UNLOADED = 0;
	public static final int AIR = 1;
	public static final int DEFAULT_CLUSTER_GAP = 2;
	public static final int MAX_TOP_BLOCKS = 8;
	/** Maximum individual changed blocks retained for 3D clustering; totals still count all changed blocks. */
	public static final int MAX_CLUSTERED_CHANGES = 200_000;

	private static final byte KIND_PLACED = 1;
	private static final byte KIND_BROKEN = 2;
	private static final byte KIND_REPLACED = 3;
	private static final int CANCEL_CHECK_MASK = 4095;
	private static final int EXACT_SUFFIX_MAX_STEP = 64;

	private static final int[][] EDGE_OFFSETS = {
			{1, 1, 0}, {-1, 1, 0},
			{1, 0, 1}, {-1, 0, 1},
			{0, 1, 1}, {0, -1, 1}
	};
	private static final int[][] CORNER_OFFSETS = {
			{1, 1, 1}, {-1, 1, 1}, {1, -1, 1}, {-1, -1, 1}
	};

	private BlockChangeDiff() {
	}

	/** Compact block-type snapshot over an inclusive 3D block box {@code [minX..maxX] x [minY..maxY] x [minZ..maxZ]}. */
	public static final class Snapshot {
		private final int minX;
		private final int minY;
		private final int minZ;
		private final int sizeX;
		private final int sizeY;
		private final int sizeZ;
		private final int[] blocks;
		private final List<String> palette;
		private final Map<String, Integer> ids;
		public String dimension = "unknown";
		public int chunkColumns;
		public int unloadedColumns;

		private Snapshot(String dimension) {
			this.minX = 0;
			this.minY = 0;
			this.minZ = 0;
			this.sizeX = 0;
			this.sizeY = 0;
			this.sizeZ = 0;
			this.blocks = new int[0];
			this.palette = new ArrayList<>();
			this.ids = new HashMap<>();
			this.palette.add("<unloaded>");
			this.palette.add("minecraft:air");
			this.ids.put("minecraft:air", AIR);
			this.dimension = dimension != null ? dimension : "unknown";
		}

		/** Returns an empty zero-volume snapshot (used when a requested box lies outside build limits). */
		public static Snapshot empty(String dimension) {
			return new Snapshot(dimension);
		}

		public Snapshot(int[] box) {
			if (box == null || box.length != 6) {
				throw new IllegalArgumentException("box must have 6 coordinates");
			}
			this.minX = Math.min(box[0], box[3]);
			this.minY = Math.min(box[1], box[4]);
			this.minZ = Math.min(box[2], box[5]);
			int maxX = Math.max(box[0], box[3]);
			int maxY = Math.max(box[1], box[4]);
			int maxZ = Math.max(box[2], box[5]);
			long sx = (long) maxX - minX + 1L;
			long sy = (long) maxY - minY + 1L;
			long sz = (long) maxZ - minZ + 1L;
			if (sx <= 0 || sy <= 0 || sz <= 0
					|| sx > Integer.MAX_VALUE
					|| sy > Integer.MAX_VALUE / sx
					|| sz > Integer.MAX_VALUE / (sx * sy)) {
				throw new IllegalArgumentException("invalid snapshot volume: " + sx + "x" + sy + "x" + sz);
			}
			this.sizeX = (int) sx;
			this.sizeY = (int) sy;
			this.sizeZ = (int) sz;
			this.blocks = new int[(int) (sx * sy * sz)];
			this.palette = new ArrayList<>();
			this.ids = new HashMap<>();
			this.palette.add("<unloaded>");
			this.palette.add("minecraft:air");
			this.ids.put("minecraft:air", AIR);
		}

		public boolean isEmpty() {
			return blocks.length == 0;
		}

		public int minX() {
			return minX;
		}

		public int minY() {
			return minY;
		}

		public int minZ() {
			return minZ;
		}

		public int maxX() {
			return minX + sizeX - 1;
		}

		public int maxY() {
			return minY + sizeY - 1;
		}

		public int maxZ() {
			return minZ + sizeZ - 1;
		}

		public int volume() {
			return blocks.length;
		}

		/** Interns a block registry name into this snapshot's palette ({@link #AIR} for air). */
		public int intern(String blockName) {
			if (blockName == null || "minecraft:air".equals(blockName)
					|| "minecraft:cave_air".equals(blockName) || "minecraft:void_air".equals(blockName)) {
				return AIR;
			}
			return ids.computeIfAbsent(blockName, name -> {
				int id = palette.size();
				palette.add(name);
				return id;
			});
		}

		/** Marks world block {@code (x, y, z)} with palette ID {@code id} (e.g. from {@link #intern} or {@link #AIR}). */
		public void set(int x, int y, int z, int id) {
			if (x < minX || y < minY || z < minZ || x >= minX + sizeX || y >= minY + sizeY || z >= minZ + sizeZ) {
				return;
			}
			blocks[index(x, y, z)] = id;
		}

		/** Convenience helper for tests: interns {@code blockName} and stores it at {@code (x, y, z)}. */
		public void setBlock(int x, int y, int z, String blockName) {
			set(x, y, z, intern(blockName));
		}

		/** Marks the entire snapshot as loaded air (useful when a section is air-only or in tests). */
		public void fillAir() {
			Arrays.fill(blocks, AIR);
		}

		/** Marks an axis-aligned sub-box as loaded air. */
		public void fillAirBox(int x0, int y0, int z0, int x1, int y1, int z1) {
			if (blocks.length == 0) {
				return;
			}
			int ax = Math.max(minX, x0);
			int ay = Math.max(minY, y0);
			int az = Math.max(minZ, z0);
			int bx = Math.min(maxX(), x1);
			int by = Math.min(maxY(), y1);
			int bz = Math.min(maxZ(), z1);
			for (int y = ay; y <= by; y++) {
				for (int z = az; z <= bz; z++) {
					int base = ((y - minY) * sizeZ + (z - minZ)) * sizeX;
					for (int x = ax; x <= bx; x++) {
						blocks[base + (x - minX)] = AIR;
					}
				}
			}
		}

		int rawAt(int x, int y, int z) {
			if (x < minX || y < minY || z < minZ || x >= minX + sizeX || y >= minY + sizeY || z >= minZ + sizeZ) {
				return UNLOADED;
			}
			return blocks[index(x, y, z)];
		}

		String nameOf(int id) {
			return id >= 0 && id < palette.size() ? palette.get(id) : "<unloaded>";
		}

		private int index(int x, int y, int z) {
			return ((y - minY) * sizeZ + (z - minZ)) * sizeX + (x - minX);
		}
	}

	/** One top block type entry in a cluster. */
	public record BlockCount(String block, int count) {
	}

	/** One spatial cluster of changed blocks. */
	public record Cluster(int[] bounds, double[] center, int changedBlocks,
						  int placed, int broken, int replaced, List<BlockCount> topBlocks) {
	}

	/** Summary of comparing two snapshots. */
	public record DiffResult(int comparedBlocks, int skippedUnloadedBlocks,
							 int totalChanged, int placed, int broken, int replaced,
							 int totalClusters, List<Cluster> clusters,
							 int clusteredChanges, boolean truncated) {
		public static DiffResult empty() {
			return new DiffResult(0, 0, 0, 0, 0, 0, 0, List.of(), 0, false);
		}
	}

	/**
	 * Compares {@code before} and {@code after} over their intersecting box and clusters changed blocks with
	 * single-linkage Chebyshev gap {@code clusterGap} (gap 2 joins blocks up to 3 blocks apart on each axis).
	 */
	public static DiffResult diff(Snapshot before, Snapshot after, int clusterGap, int limit) {
		return diff(before, after, clusterGap, limit, MAX_CLUSTERED_CHANGES, null);
	}

	/**
	 * Same as {@link #diff(Snapshot, Snapshot, int, int)}, checking {@code cancelled} periodically and throwing
	 * {@link CancellationException} if cancelled.
	 */
	public static DiffResult diff(Snapshot before, Snapshot after, int clusterGap, int limit, BooleanSupplier cancelled) {
		return diff(before, after, clusterGap, limit, MAX_CLUSTERED_CHANGES, cancelled);
	}

	static DiffResult diff(Snapshot before, Snapshot after, int clusterGap, int limit,
						   int maxClusteredChanges, BooleanSupplier cancelled) {
		// Comparing snapshots from different dimensions is meaningless and would diff the entire box.
		if (!Objects.equals(before.dimension, after.dimension)) {
			return DiffResult.empty();
		}
		int gap = Math.max(0, clusterGap);
		int maxStep = gap + 1;
		int maxClusters = Math.max(1, limit);
		int clusterCap = Math.max(1, maxClusteredChanges);

		int minX = Math.max(before.minX(), after.minX());
		int minY = Math.max(before.minY(), after.minY());
		int minZ = Math.max(before.minZ(), after.minZ());
		int maxX = Math.min(before.maxX(), after.maxX());
		int maxY = Math.min(before.maxY(), after.maxY());
		int maxZ = Math.min(before.maxZ(), after.maxZ());

		if (before.isEmpty() || after.isEmpty() || minX > maxX || minY > maxY || minZ > maxZ) {
			return DiffResult.empty();
		}

		// Map after palette IDs to before palette IDs for O(1) comparison and build a unified block-name table.
		int[] afterToBefore = new int[after.palette.size()];
		Arrays.fill(afterToBefore, -1);
		afterToBefore[UNLOADED] = UNLOADED;
		afterToBefore[AIR] = AIR;
		List<String> unifiedNames = new ArrayList<>(before.palette.size() + after.palette.size());
		int[] beforeToUnified = new int[before.palette.size()];
		int[] afterToUnified = new int[after.palette.size()];
		for (int i = 0; i < before.palette.size(); i++) {
			beforeToUnified[i] = unifiedNames.size();
			unifiedNames.add(before.palette.get(i));
		}
		afterToUnified[UNLOADED] = beforeToUnified[UNLOADED];
		afterToUnified[AIR] = beforeToUnified[AIR];
		for (int i = 2; i < after.palette.size(); i++) {
			String name = after.palette.get(i);
			Integer mapped = before.ids.get(name);
			if (mapped != null) {
				afterToBefore[i] = mapped;
				afterToUnified[i] = beforeToUnified[mapped];
			} else {
				afterToUnified[i] = unifiedNames.size();
				unifiedNames.add(name);
			}
		}

		int compared = 0;
		int skippedUnloaded = 0;
		int totalChanged = 0;
		int totalPlaced = 0;
		int totalBroken = 0;
		int totalReplaced = 0;

		int cap = 256;
		int kept = 0;
		int[] xs = new int[cap];
		int[] ys = new int[cap];
		int[] zs = new int[cap];
		int[] blockIds = new int[cap];
		byte[] kinds = new byte[cap];

		int steps = 0;
		for (int y = minY; y <= maxY; y++) {
			for (int z = minZ; z <= maxZ; z++) {
				for (int x = minX; x <= maxX; x++) {
					if ((++steps & CANCEL_CHECK_MASK) == 0) {
						checkCancelled(cancelled);
					}
					int bId = before.rawAt(x, y, z);
					int aId = after.rawAt(x, y, z);
					if (bId == UNLOADED || aId == UNLOADED) {
						skippedUnloaded++;
						continue;
					}
					compared++;
					if (afterToBefore[aId] == bId) {
						continue;
					}
					byte kind;
					int unifiedBlock;
					if (bId == AIR) {
						totalPlaced++;
						kind = KIND_PLACED;
						unifiedBlock = afterToUnified[aId];
					} else if (aId == AIR) {
						totalBroken++;
						kind = KIND_BROKEN;
						unifiedBlock = beforeToUnified[bId];
					} else {
						totalReplaced++;
						kind = KIND_REPLACED;
						unifiedBlock = afterToUnified[aId];
					}
					totalChanged++;
					if (kept < clusterCap) {
						if (kept == cap) {
							cap = Math.min(clusterCap, cap * 2);
							xs = Arrays.copyOf(xs, cap);
							ys = Arrays.copyOf(ys, cap);
							zs = Arrays.copyOf(zs, cap);
							blockIds = Arrays.copyOf(blockIds, cap);
							kinds = Arrays.copyOf(kinds, cap);
						}
						xs[kept] = x;
						ys[kept] = y;
						zs[kept] = z;
						blockIds[kept] = unifiedBlock;
						kinds[kept] = kind;
						kept++;
					}
				}
			}
		}

		if (totalChanged == 0) {
			return new DiffResult(compared, skippedUnloaded, 0, 0, 0, 0, 0, List.of(), 0, false);
		}

		boolean truncated = totalChanged > kept;
		ClusterSummary clustered = clusterChanges(kept, xs, ys, zs, blockIds, kinds, unifiedNames, maxStep, maxClusters, cancelled);
		return new DiffResult(compared, skippedUnloaded, totalChanged, totalPlaced, totalBroken, totalReplaced,
				clustered.totalClusters(), clustered.topClusters(), kept, truncated);
	}

	private record ClusterSummary(int totalClusters, List<Cluster> topClusters) {
	}

	private static void checkCancelled(BooleanSupplier cancelled) {
		if (cancelled != null && cancelled.getAsBoolean()) {
			throw new CancellationException("Block change diff cancelled");
		}
	}

	/**
	 * Exact single-linkage 3D clustering using cells of side {@code maxStep = gap + 1}.
	 * All blocks within one cell have pairwise Chebyshev distance <= {@code maxStep - 1} and always belong to the
	 * same cluster, so Union-Find operates on occupied cells rather than individual blocks.
	 */
	private static ClusterSummary clusterChanges(int count, int[] xs, int[] ys, int[] zs, int[] blockIds, byte[] kinds,
												 List<String> blockNames, int maxStep, int maxClusters,
												 BooleanSupplier cancelled) {
		// Phase 1: hash occupied cells in primitive arrays with per-cell bounding boxes and counts.
		CellGrid grid = new CellGrid(Math.min(count, 1024));
		int[] changeCell = new int[count];
		for (int i = 0; i < count; i++) {
			if ((i & CANCEL_CHECK_MASK) == 0) {
				checkCancelled(cancelled);
			}
			int x = xs[i];
			int y = ys[i];
			int z = zs[i];
			int cx = Math.floorDiv(x, maxStep);
			int cy = Math.floorDiv(y, maxStep);
			int cz = Math.floorDiv(z, maxStep);
			changeCell[i] = grid.addBlock(cx, cy, cz, x, y, z);
		}

		int cellCount = grid.size;
		int[] cellStart = null;
		int[] cellBlocks = null;
		if (maxStep > 1) {
			// Phase 2: build CSR index of changes per cell for exact edge/corner checks.
			cellStart = new int[cellCount + 1];
			for (int c = 0; c < cellCount; c++) {
				cellStart[c + 1] = cellStart[c] + grid.cellSize[c];
			}
			int[] cursor = Arrays.copyOf(cellStart, cellCount);
			cellBlocks = new int[count];
			for (int i = 0; i < count; i++) {
				if ((i & CANCEL_CHECK_MASK) == 0) {
					checkCancelled(cancelled);
				}
				cellBlocks[cursor[changeCell[i]]++] = i;
			}
		}

		// Phase 3: Union-Find across the 13 positive-halfspace neighbor directions (face -> edge -> corner).
		int[] parent = new int[cellCount];
		byte[] rank = new byte[cellCount];
		for (int c = 0; c < cellCount; c++) {
			parent[c] = c;
		}

		// Pass 3a: 3 face neighbors — exact in O(1) using per-cell min/max bounds.
		for (int a = 0; a < cellCount; a++) {
			if ((a & CANCEL_CHECK_MASK) == 0) {
				checkCancelled(cancelled);
			}
			int cx = grid.cx[a];
			int cy = grid.cy[a];
			int cz = grid.cz[a];

			int bx = grid.find(cx + 1, cy, cz);
			if (bx >= 0 && grid.minX[bx] - grid.maxX[a] <= maxStep) {
				union(parent, rank, a, bx);
			}
			int by = grid.find(cx, cy + 1, cz);
			if (by >= 0 && grid.minY[by] - grid.maxY[a] <= maxStep) {
				union(parent, rank, a, by);
			}
			int bz = grid.find(cx, cy, cz + 1);
			if (bz >= 0 && grid.minZ[bz] - grid.maxZ[a] <= maxStep) {
				union(parent, rank, a, bz);
			}
		}

		int[] edgeScratch = maxStep > 1 ? new int[maxStep] : null;
		int[] cornerScratch = maxStep > 1 && maxStep <= EXACT_SUFFIX_MAX_STEP ? new int[maxStep * maxStep] : null;

		// Pass 3b: 6 edge neighbors.
		for (int a = 0; a < cellCount; a++) {
			if ((a & CANCEL_CHECK_MASK) == 0) {
				checkCancelled(cancelled);
			}
			int cx = grid.cx[a];
			int cy = grid.cy[a];
			int cz = grid.cz[a];
			for (int[] off : EDGE_OFFSETS) {
				int dx = off[0];
				int dy = off[1];
				int dz = off[2];
				int b = grid.find(cx + dx, cy + dy, cz + dz);
				if (b < 0 || find(parent, a) == find(parent, b)) {
					continue;
				}
				if (maxStep == 1) {
					union(parent, rank, a, b);
					continue;
				}
				if (boxesTooFar(grid, a, b, dx, dy, dz, maxStep)) {
					continue;
				}
				if (boxesFullyWithin(grid, a, b, maxStep)
						|| cellsConnectEdge(a, b, dx, dy, dz, maxStep, cellStart, cellBlocks, xs, ys, zs, edgeScratch)) {
					union(parent, rank, a, b);
				}
			}
		}

		// Pass 3c: 4 corner neighbors.
		for (int a = 0; a < cellCount; a++) {
			if ((a & CANCEL_CHECK_MASK) == 0) {
				checkCancelled(cancelled);
			}
			int cx = grid.cx[a];
			int cy = grid.cy[a];
			int cz = grid.cz[a];
			for (int[] off : CORNER_OFFSETS) {
				int dx = off[0];
				int dy = off[1];
				int dz = off[2];
				int b = grid.find(cx + dx, cy + dy, cz + dz);
				if (b < 0 || find(parent, a) == find(parent, b)) {
					continue;
				}
				if (maxStep == 1) {
					union(parent, rank, a, b);
					continue;
				}
				if (boxesTooFar(grid, a, b, dx, dy, dz, maxStep)) {
					continue;
				}
				if (boxesFullyWithin(grid, a, b, maxStep)
						|| cellsConnectCorner(a, b, dx, dy, dz, maxStep, cellStart, cellBlocks, xs, ys, zs, cornerScratch)) {
					union(parent, rank, a, b);
				}
			}
		}

		// Phase 4: aggregate cluster bounds & counts into primitive arrays, then tally topBlocks only for returned clusters.
		int[] rootToCluster = new int[cellCount];
		Arrays.fill(rootToCluster, -1);
		int clusterCount = 0;
		for (int c = 0; c < cellCount; c++) {
			int r = find(parent, c);
			if (rootToCluster[r] < 0) {
				rootToCluster[r] = clusterCount++;
			}
			rootToCluster[c] = rootToCluster[r];
		}

		int[] cMinX = new int[clusterCount];
		int[] cMinY = new int[clusterCount];
		int[] cMinZ = new int[clusterCount];
		int[] cMaxX = new int[clusterCount];
		int[] cMaxY = new int[clusterCount];
		int[] cMaxZ = new int[clusterCount];
		Arrays.fill(cMinX, Integer.MAX_VALUE);
		Arrays.fill(cMinY, Integer.MAX_VALUE);
		Arrays.fill(cMinZ, Integer.MAX_VALUE);
		Arrays.fill(cMaxX, Integer.MIN_VALUE);
		Arrays.fill(cMaxY, Integer.MIN_VALUE);
		Arrays.fill(cMaxZ, Integer.MIN_VALUE);
		int[] cCount = new int[clusterCount];
		int[] cPlaced = new int[clusterCount];
		int[] cBroken = new int[clusterCount];
		int[] cReplaced = new int[clusterCount];

		for (int c = 0; c < cellCount; c++) {
			int cid = rootToCluster[c];
			if (grid.minX[c] < cMinX[cid]) cMinX[cid] = grid.minX[c];
			if (grid.minY[c] < cMinY[cid]) cMinY[cid] = grid.minY[c];
			if (grid.minZ[c] < cMinZ[cid]) cMinZ[cid] = grid.minZ[c];
			if (grid.maxX[c] > cMaxX[cid]) cMaxX[cid] = grid.maxX[c];
			if (grid.maxY[c] > cMaxY[cid]) cMaxY[cid] = grid.maxY[c];
			if (grid.maxZ[c] > cMaxZ[cid]) cMaxZ[cid] = grid.maxZ[c];
		}

		for (int i = 0; i < count; i++) {
			if ((i & CANCEL_CHECK_MASK) == 0) {
				checkCancelled(cancelled);
			}
			int cid = rootToCluster[changeCell[i]];
			cCount[cid]++;
			byte k = kinds[i];
			if (k == KIND_PLACED) {
				cPlaced[cid]++;
			} else if (k == KIND_BROKEN) {
				cBroken[cid]++;
			} else {
				cReplaced[cid]++;
			}
		}

		Integer[] order = new Integer[clusterCount];
		for (int cid = 0; cid < clusterCount; cid++) {
			order[cid] = cid;
		}
		Arrays.sort(order, (a, b) -> {
			int cmp = Integer.compare(cCount[b], cCount[a]);
			if (cmp != 0) return cmp;
			cmp = Integer.compare(cMinX[a], cMinX[b]);
			if (cmp != 0) return cmp;
			cmp = Integer.compare(cMinY[a], cMinY[b]);
			if (cmp != 0) return cmp;
			return Integer.compare(cMinZ[a], cMinZ[b]);
		});

		int topCount = Math.min(clusterCount, maxClusters);
		int[] clusterToTop = new int[clusterCount];
		Arrays.fill(clusterToTop, -1);
		for (int t = 0; t < topCount; t++) {
			clusterToTop[order[t]] = t;
		}

		int[][] topBlockCounts = new int[topCount][blockNames.size()];
		for (int i = 0; i < count; i++) {
			if ((i & CANCEL_CHECK_MASK) == 0) {
				checkCancelled(cancelled);
			}
			int topIdx = clusterToTop[rootToCluster[changeCell[i]]];
			if (topIdx >= 0) {
				topBlockCounts[topIdx][blockIds[i]]++;
			}
		}

		List<Cluster> topClusters = new ArrayList<>(topCount);
		for (int t = 0; t < topCount; t++) {
			int cid = order[t];
			int[] countsByBlock = topBlockCounts[t];
			List<BlockCount> blockList = new ArrayList<>();
			for (int b = 0; b < countsByBlock.length; b++) {
				if (countsByBlock[b] > 0) {
					blockList.add(new BlockCount(blockNames.get(b), countsByBlock[b]));
				}
			}
			blockList.sort(Comparator.comparingInt(BlockCount::count).reversed().thenComparing(BlockCount::block));
			if (blockList.size() > MAX_TOP_BLOCKS) {
				blockList = new ArrayList<>(blockList.subList(0, MAX_TOP_BLOCKS));
			}
			int[] bounds = {cMinX[cid], cMinY[cid], cMinZ[cid], cMaxX[cid], cMaxY[cid], cMaxZ[cid]};
			double[] center = {(cMinX[cid] + cMaxX[cid] + 1) / 2.0,
					(cMinY[cid] + cMaxY[cid] + 1) / 2.0,
					(cMinZ[cid] + cMaxZ[cid] + 1) / 2.0};
			topClusters.add(new Cluster(bounds, center, cCount[cid], cPlaced[cid], cBroken[cid], cReplaced[cid], blockList));
		}
		return new ClusterSummary(clusterCount, topClusters);
	}

	private static boolean boxesTooFar(CellGrid grid, int a, int b, int dx, int dy, int dz, int maxStep) {
		if (dx == 1 && grid.minX[b] - grid.maxX[a] > maxStep) return true;
		if (dx == -1 && grid.minX[a] - grid.maxX[b] > maxStep) return true;
		if (dy == 1 && grid.minY[b] - grid.maxY[a] > maxStep) return true;
		if (dy == -1 && grid.minY[a] - grid.maxY[b] > maxStep) return true;
		if (dz == 1 && grid.minZ[b] - grid.maxZ[a] > maxStep) return true;
		if (dz == -1 && grid.minZ[a] - grid.maxZ[b] > maxStep) return true;
		return false;
	}

	private static boolean boxesFullyWithin(CellGrid grid, int a, int b, int maxStep) {
		return Math.max(grid.maxX[a], grid.maxX[b]) - Math.min(grid.minX[a], grid.minX[b]) <= maxStep
				&& Math.max(grid.maxY[a], grid.maxY[b]) - Math.min(grid.minY[a], grid.minY[b]) <= maxStep
				&& Math.max(grid.maxZ[a], grid.maxZ[b]) - Math.min(grid.minZ[a], grid.minZ[b]) <= maxStep;
	}

	private static int localCoord(int coord, int dir, int maxStep) {
		int mod = Math.floorMod(coord, maxStep);
		return dir > 0 ? mod : (maxStep - 1 - mod);
	}

	/**
	 * Exact O(|A| + |B| + maxStep) connectivity check between two edge-adjacent cells.
	 * Along the shared axis all pairs are within {@code maxStep - 1}. Along the two differing axes (U, V),
	 * oriented so {@code bU <= aU && bV <= aV} iff distance <= {@code maxStep}, we compute a 1D suffix max over A.
	 */
	private static boolean cellsConnectEdge(int a, int b, int dx, int dy, int dz, int maxStep,
											int[] cellStart, int[] cellBlocks, int[] xs, int[] ys, int[] zs,
											int[] maxAV) {
		int[] uCoords;
		int[] vCoords;
		int du;
		int dv;
		if (dz == 0) {
			uCoords = xs;
			vCoords = ys;
			du = dx;
			dv = dy;
		} else if (dy == 0) {
			uCoords = xs;
			vCoords = zs;
			du = dx;
			dv = dz;
		} else {
			uCoords = ys;
			vCoords = zs;
			du = dy;
			dv = dz;
		}
		Arrays.fill(maxAV, -1);
		for (int idx = cellStart[a], end = cellStart[a + 1]; idx < end; idx++) {
			int bi = cellBlocks[idx];
			int u = localCoord(uCoords[bi], du, maxStep);
			int v = localCoord(vCoords[bi], dv, maxStep);
			if (v > maxAV[u]) {
				maxAV[u] = v;
			}
		}
		for (int u = maxStep - 2; u >= 0; u--) {
			if (maxAV[u + 1] > maxAV[u]) {
				maxAV[u] = maxAV[u + 1];
			}
		}
		for (int idx = cellStart[b], end = cellStart[b + 1]; idx < end; idx++) {
			int bi = cellBlocks[idx];
			int u = localCoord(uCoords[bi], du, maxStep);
			int v = localCoord(vCoords[bi], dv, maxStep);
			if (v <= maxAV[u]) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Exact O(|A| + |B| + maxStep^2) connectivity check between two corner-adjacent cells via a 2D suffix max over A
	 * (falls back to direct pairwise check only for synthetic {@code maxStep > 64}).
	 */
	private static boolean cellsConnectCorner(int a, int b, int dx, int dy, int dz, int maxStep,
											  int[] cellStart, int[] cellBlocks, int[] xs, int[] ys, int[] zs,
											  int[] maxAZ) {
		if (maxAZ == null) {
			for (int ia = cellStart[a], endA = cellStart[a + 1]; ia < endA; ia++) {
				int ba = cellBlocks[ia];
				int ax = xs[ba], ay = ys[ba], az = zs[ba];
				for (int ib = cellStart[b], endB = cellStart[b + 1]; ib < endB; ib++) {
					int bb = cellBlocks[ib];
					if (Math.abs(xs[bb] - ax) <= maxStep
							&& Math.abs(ys[bb] - ay) <= maxStep
							&& Math.abs(zs[bb] - az) <= maxStep) {
						return true;
					}
				}
			}
			return false;
		}
		Arrays.fill(maxAZ, -1);
		for (int idx = cellStart[a], end = cellStart[a + 1]; idx < end; idx++) {
			int bi = cellBlocks[idx];
			int lx = localCoord(xs[bi], dx, maxStep);
			int ly = localCoord(ys[bi], dy, maxStep);
			int lz = localCoord(zs[bi], dz, maxStep);
			int pos = lx * maxStep + ly;
			if (lz > maxAZ[pos]) {
				maxAZ[pos] = lz;
			}
		}
		for (int lx = maxStep - 1; lx >= 0; lx--) {
			int row = lx * maxStep;
			int nextRow = row + maxStep;
			for (int ly = maxStep - 1; ly >= 0; ly--) {
				int best = maxAZ[row + ly];
				if (lx + 1 < maxStep && maxAZ[nextRow + ly] > best) {
					best = maxAZ[nextRow + ly];
				}
				if (ly + 1 < maxStep && maxAZ[row + ly + 1] > best) {
					best = maxAZ[row + ly + 1];
				}
				maxAZ[row + ly] = best;
			}
		}
		for (int idx = cellStart[b], end = cellStart[b + 1]; idx < end; idx++) {
			int bi = cellBlocks[idx];
			int lx = localCoord(xs[bi], dx, maxStep);
			int ly = localCoord(ys[bi], dy, maxStep);
			int lz = localCoord(zs[bi], dz, maxStep);
			if (lz <= maxAZ[lx * maxStep + ly]) {
				return true;
			}
		}
		return false;
	}

	private static int find(int[] parent, int x) {
		while (parent[x] != x) {
			parent[x] = parent[parent[x]];
			x = parent[x];
		}
		return x;
	}

	private static void union(int[] parent, byte[] rank, int a, int b) {
		int ra = find(parent, a);
		int rb = find(parent, b);
		if (ra == rb) {
			return;
		}
		if (rank[ra] < rank[rb]) {
			parent[ra] = rb;
		} else if (rank[ra] > rank[rb]) {
			parent[rb] = ra;
		} else {
			parent[rb] = ra;
			rank[ra]++;
		}
	}

	/** Primitive open-addressed hash map from 3D cell coordinates {@code (cx, cy, cz)} to dense cell IDs. */
	private static final class CellGrid {
		int size;
		int[] cx;
		int[] cy;
		int[] cz;
		int[] minX;
		int[] maxX;
		int[] minY;
		int[] maxY;
		int[] minZ;
		int[] maxZ;
		int[] cellSize;
		private int[] table;
		private int mask;
		private int resizeAt;

		CellGrid(int initialCells) {
			int cap = Math.max(16, initialCells);
			this.cx = new int[cap];
			this.cy = new int[cap];
			this.cz = new int[cap];
			this.minX = new int[cap];
			this.maxX = new int[cap];
			this.minY = new int[cap];
			this.maxY = new int[cap];
			this.minZ = new int[cap];
			this.maxZ = new int[cap];
			this.cellSize = new int[cap];
			int tableLen = 32;
			while (tableLen < cap * 2) {
				tableLen <<= 1;
			}
			this.table = new int[tableLen];
			Arrays.fill(this.table, -1);
			this.mask = tableLen - 1;
			this.resizeAt = tableLen >>> 1;
		}

		private static int hash(int x, int y, int z) {
			int h = x * 0x9E3779B9 ^ y * 0x85EBCA6B ^ z * 0xC2B2AE35;
			h ^= (h >>> 16);
			return h;
		}

		int find(int x, int y, int z) {
			int slot = hash(x, y, z) & mask;
			while (true) {
				int id = table[slot];
				if (id < 0) {
					return -1;
				}
				if (cx[id] == x && cy[id] == y && cz[id] == z) {
					return id;
				}
				slot = (slot + 1) & mask;
			}
		}

		int addBlock(int cellX, int cellY, int cellZ, int bx, int by, int bz) {
			if (size >= resizeAt) {
				rehash(table.length << 1);
			}
			int slot = hash(cellX, cellY, cellZ) & mask;
			while (true) {
				int id = table[slot];
				if (id < 0) {
					if (size == cx.length) {
						growArrays(cx.length << 1);
					}
					id = size++;
					table[slot] = id;
					cx[id] = cellX;
					cy[id] = cellY;
					cz[id] = cellZ;
					minX[id] = bx;
					maxX[id] = bx;
					minY[id] = by;
					maxY[id] = by;
					minZ[id] = bz;
					maxZ[id] = bz;
					cellSize[id] = 1;
					return id;
				}
				if (cx[id] == cellX && cy[id] == cellY && cz[id] == cellZ) {
					if (bx < minX[id]) minX[id] = bx;
					if (bx > maxX[id]) maxX[id] = bx;
					if (by < minY[id]) minY[id] = by;
					if (by > maxY[id]) maxY[id] = by;
					if (bz < minZ[id]) minZ[id] = bz;
					if (bz > maxZ[id]) maxZ[id] = bz;
					cellSize[id]++;
					return id;
				}
				slot = (slot + 1) & mask;
			}
		}

		private void growArrays(int newCap) {
			cx = Arrays.copyOf(cx, newCap);
			cy = Arrays.copyOf(cy, newCap);
			cz = Arrays.copyOf(cz, newCap);
			minX = Arrays.copyOf(minX, newCap);
			maxX = Arrays.copyOf(maxX, newCap);
			minY = Arrays.copyOf(minY, newCap);
			maxY = Arrays.copyOf(maxY, newCap);
			minZ = Arrays.copyOf(minZ, newCap);
			maxZ = Arrays.copyOf(maxZ, newCap);
			cellSize = Arrays.copyOf(cellSize, newCap);
		}

		private void rehash(int newTableLen) {
			int[] newTable = new int[newTableLen];
			Arrays.fill(newTable, -1);
			int newMask = newTableLen - 1;
			for (int id = 0; id < size; id++) {
				int slot = hash(cx[id], cy[id], cz[id]) & newMask;
				while (newTable[slot] >= 0) {
					slot = (slot + 1) & newMask;
				}
				newTable[slot] = id;
			}
			this.table = newTable;
			this.mask = newMask;
			this.resizeAt = newTableLen >>> 1;
		}
	}
}
