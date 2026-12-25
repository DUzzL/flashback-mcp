package io.github.duzzl.flashbackmcp.integration;

import io.github.duzzl.flashbackmcp.analysis.decode.McTestBootstrap;
import io.github.duzzl.replaycore.spatial.CameraGeometry;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldProbeTest {
	@BeforeAll
	static void bootstrap() {
		McTestBootstrap.init();
	}

	private static BlockGetter singleBlockWorld(BlockPos pos, BlockState state) {
		Map<BlockPos, BlockState> map = Map.of(pos.immutable(), state);
		return new BlockGetter() {
			@Override
			public BlockEntity getBlockEntity(BlockPos p) {
				return null;
			}

			@Override
			public BlockState getBlockState(BlockPos p) {
				return map.getOrDefault(p, Blocks.AIR.defaultBlockState());
			}

			@Override
			public FluidState getFluidState(BlockPos p) {
				return Fluids.EMPTY.defaultFluidState();
			}

			@Override
			public int getHeight() {
				return 384;
			}

			@Override
			public int getMinY() {
				return -64;
			}
		};
	}

	@Test
	void clipForegroundDetectsTintedGlassAndLeavesButPassesRegularGlass() {
		BlockPos blockPos = new BlockPos(0, 64, 2);
		Vec3 from = new Vec3(0.5, 64.5, 0.5);
		Vec3 to = new Vec3(0.5, 64.5, 3.5);

		BlockHitResult tintedHit = WorldProbe.clipForeground(
				singleBlockWorld(blockPos, Blocks.TINTED_GLASS.defaultBlockState()), from, to, null);
		assertEquals(HitResult.Type.BLOCK, tintedHit.getType(), "tinted glass must block foreground");
		assertEquals(blockPos, tintedHit.getBlockPos());

		BlockHitResult leavesHit = WorldProbe.clipForeground(
				singleBlockWorld(blockPos, Blocks.OAK_LEAVES.defaultBlockState()), from, to, null);
		assertEquals(HitResult.Type.BLOCK, leavesHit.getType(), "leaves must block foreground");
		assertEquals(blockPos, leavesHit.getBlockPos());

		BlockHitResult glassHit = WorldProbe.clipForeground(
				singleBlockWorld(blockPos, Blocks.GLASS.defaultBlockState()), from, to, null);
		assertEquals(HitResult.Type.MISS, glassHit.getType(), "regular glass is see-through");

		BlockHitResult stoneHit = WorldProbe.clipForeground(
				singleBlockWorld(blockPos, Blocks.STONE.defaultBlockState()), from, to, null);
		assertEquals(HitResult.Type.BLOCK, stoneHit.getType());

		// Target bounds exclude the target itself from foreground blocking.
		BlockHitResult insideTarget = WorldProbe.clipForeground(
				singleBlockWorld(blockPos, Blocks.TINTED_GLASS.defaultBlockState()), from, to,
				new int[]{0, 64, 2, 0, 64, 2});
		assertEquals(HitResult.Type.MISS, insideTarget.getType());
	}

	@Test
	void maxYIsInclusiveAndChecksTargetAndDownwardForegroundAboveBuildHeight() {
		// Overworld maxY = 319: block at y=319 occupies [319.0, 320.0).
		assertFalse(WorldProbe.isAboveBuildLimit(319.0, 319));
		assertFalse(WorldProbe.isAboveBuildLimit(319.5, 319));
		assertFalse(WorldProbe.isAboveBuildLimit(319.99, 319));
		assertTrue(WorldProbe.isAboveBuildLimit(320.0, 319));
		assertTrue(WorldProbe.isAboveBuildLimit(325.0, 319));

		// Camera at y = 319.5 is inside the top build layer -> must NOT skip insideBlock/fluid/clearance checks.
		AtomicBoolean insideCalled = new AtomicBoolean();
		CameraGeometry.PathSample insideTopLayer = WorldProbe.evaluateCameraPathSample(
				319.5, -64, 319, true, 1.5, true,
				() -> {
					insideCalled.set(true);
					return "inside_block";
				},
				() -> false,
				() -> new WorldProbe.ForegroundResult(0.0, false, null, null),
				() -> "ok",
				() -> false, () -> false, () -> false, () -> 2.0);
		assertTrue(insideCalled.get(), "y=319.5 must still run insideBlock check when maxY=319");
		assertEquals("inside_block", insideTopLayer.status());

		// Camera well above build height (y = 330) skips insideBlock/fluid/clearance, but still checks targetStatus!
		AtomicBoolean insideAbove = new AtomicBoolean();
		AtomicBoolean clearanceAbove = new AtomicBoolean();
		AtomicBoolean targetChecked = new AtomicBoolean();
		CameraGeometry.PathSample overheadHidden = WorldProbe.evaluateCameraPathSample(
				330.0, -64, 319, true, 1.5, true,
				() -> {
					insideAbove.set(true);
					return "inside_block";
				},
				() -> true,
				() -> new WorldProbe.ForegroundResult(1.0, true, "minecraft:stone", 0.5),
				() -> {
					targetChecked.set(true);
					return "target_hidden";
				},
				() -> true, () -> false, () -> false,
				() -> {
					clearanceAbove.set(true);
					return 0.1;
				});
		assertFalse(insideAbove.get(), "above build height must skip insideBlock");
		assertFalse(clearanceAbove.get(), "above build height must skip wallClearance");
		assertTrue(targetChecked.get(), "above build height must still check targetStatus");
		assertEquals("target_hidden", overheadHidden.status());

		// Camera just above build height (y = 320.5) within foreground probe distance (1.5) still runs foregroundProbe.
		assertTrue(WorldProbe.shouldProbeForeground(320.5, 319, 1.5));
		assertFalse(WorldProbe.shouldProbeForeground(325.0, 319, 1.5));
		CameraGeometry.PathSample roofBelow = WorldProbe.evaluateCameraPathSample(
				320.5, -64, 319, true, 1.5, true,
				() -> null, () -> false,
				() -> new WorldProbe.ForegroundResult(0.6, true, "minecraft:oak_planks", 0.5),
				() -> "ok",
				() -> false, () -> false, () -> false, () -> 2.0);
		assertEquals("foreground_blocked", roofBelow.status());
		assertEquals("minecraft:oak_planks", roofBelow.blockerBlock());
	}

	@Test
	void clampSnapshotBoxReturnsNullWhenOutsideBuildLimits() {
		// Completely above Overworld maxY (319): must return null instead of inverted Y bounds.
		assertNull(WorldProbe.clampSnapshotBox(new int[]{0, 1000, 0, 999, 1001, 999}, -64, 319));
		assertNull(WorldProbe.clampSnapshotBox(new int[]{0, 350, 0, 9, 351, 9}, -64, 319));
		assertNull(WorldProbe.clampSnapshotBox(new int[]{0, 320, 0, 10, 400, 10}, -64, 319));
		// Completely below Overworld minY (-64).
		assertNull(WorldProbe.clampSnapshotBox(new int[]{0, -200, 0, 10, -65, 10}, -64, 319));
		// Boundary touching maxY / minY or overlapping with reversed coordinates.
		assertArrayEquals(new int[]{0, 319, 0, 10, 319, 10},
				WorldProbe.clampSnapshotBox(new int[]{10, 400, 10, 0, 319, 0}, -64, 319));
		assertArrayEquals(new int[]{-5, -64, -5, 5, -64, 5},
				WorldProbe.clampSnapshotBox(new int[]{-5, -100, -5, 5, -64, 5}, -64, 319));
	}

	@Test
	void checksInsideBlockAndWallClearanceWithinMarginsJustAboveTopBlock() {
		// Top block at maxY = 319 occupies [319.0, 320.0).
		// Camera at y = 320.02 is within NEAR_MARGIN (0.08) -> must still run insideBlock (and skip inFluid).
		assertTrue(WorldProbe.shouldCheckInsideBlock(320.02, 319));
		assertFalse(WorldProbe.shouldCheckInsideBlock(320.08, 319));
		AtomicBoolean fluidChecked = new AtomicBoolean();
		CameraGeometry.PathSample nearTop = WorldProbe.evaluateCameraPathSample(
				320.02, -64, 319, true, 1.5, false,
				() -> "inside_block",
				() -> {
					fluidChecked.set(true);
					return true;
				},
				() -> new WorldProbe.ForegroundResult(0.0, false, null, null),
				() -> "ok",
				() -> false, () -> false, () -> false, () -> 0.02);
		assertEquals("inside_block", nearTop.status());
		assertFalse(fluidChecked.get(), "inFluid is skipped above maxY+1");

		// Camera at y = 320.2 is beyond NEAR_MARGIN (0.08) but within WALL_CLEARANCE_WARN_BLOCKS (0.5) -> must detect too_close_to_wall.
		assertFalse(WorldProbe.shouldCheckInsideBlock(320.2, 319));
		assertTrue(WorldProbe.shouldCheckWallClearance(320.2, 319, CameraGeometry.WALL_CLEARANCE_WARN_BLOCKS));
		assertFalse(WorldProbe.shouldCheckWallClearance(320.5, 319, CameraGeometry.WALL_CLEARANCE_WARN_BLOCKS));
		assertTrue(WorldProbe.shouldCheckWallClearance(321.5, 319, CameraGeometry.WALL_CLEARANCE_SEARCH_BLOCKS));
		assertFalse(WorldProbe.shouldCheckWallClearance(322.0, 319, CameraGeometry.WALL_CLEARANCE_SEARCH_BLOCKS));
		CameraGeometry.PathSample lowClearance = WorldProbe.evaluateCameraPathSample(
				320.2, -64, 319, true, 1.5, false,
				() -> "inside_block", // must be skipped at 320.2
				() -> false,
				() -> new WorldProbe.ForegroundResult(0.0, false, null, null),
				() -> "ok",
				() -> false, () -> false, () -> false, () -> 0.2);
		assertEquals("too_close_to_wall", lowClearance.status());
	}
}
