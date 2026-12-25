package io.github.duzzl.flashbackmcp.spatial;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlockChangeDiffTest {

	@Test
	void clustersNearbyPlacedBrokenAndReplacedBlocksWithGapOfTwo() {
		int[] box = {0, 60, 0, 30, 75, 30};
		BlockChangeDiff.Snapshot before = new BlockChangeDiff.Snapshot(box);
		BlockChangeDiff.Snapshot after = new BlockChangeDiff.Snapshot(box);
		before.fillAir();
		after.fillAir();

		// Pre-existing stone floor that stays unchanged, plus one stone block broken and one replaced.
		for (int x = 2; x <= 6; x++) {
			before.setBlock(x, 63, 2, "minecraft:stone");
			after.setBlock(x, 63, 2, "minecraft:stone");
		}
		// Cluster A (gingerbread house): blocks at x=2..5, y=64..67, z=2..4, plus a chimney at x=7 (2-block gap: x=5 -> x=7 is distance 2 <= 3).
		for (int x = 2; x <= 5; x++) {
			for (int y = 64; y <= 65; y++) {
				after.setBlock(x, y, 2, "minecraft:brown_terracotta");
			}
		}
		after.setBlock(7, 65, 2, "minecraft:white_concrete"); // 2 blocks away from (5,65,2) -> merged!
		after.setBlock(3, 63, 2, "minecraft:air"); // broken stone (adjacent to placed house)
		after.setBlock(4, 63, 2, "minecraft:oak_planks"); // replaced stone -> oak_planks

		// Cluster B: far away at x=20..21 (distance 13 > 3 -> separate cluster).
		after.setBlock(20, 64, 20, "minecraft:spruce_log");
		after.setBlock(21, 64, 20, "minecraft:spruce_log");

		BlockChangeDiff.DiffResult result = BlockChangeDiff.diff(before, after, 2, 10);
		assertEquals(13, result.totalChanged());
		assertEquals(11, result.placed());
		assertEquals(1, result.broken());
		assertEquals(1, result.replaced());
		assertEquals(2, result.totalClusters());
		assertEquals(2, result.clusters().size());

		// Largest cluster first (Cluster A = 11 changes).
		BlockChangeDiff.Cluster house = result.clusters().getFirst();
		assertEquals(11, house.changedBlocks());
		assertEquals(9, house.placed());
		assertEquals(1, house.broken());
		assertEquals(1, house.replaced());
		assertArrayEquals(new int[]{2, 63, 2, 7, 65, 2}, house.bounds());
		assertEquals(5.0, house.center()[0], 1e-9);
		assertEquals(64.5, house.center()[1], 1e-9);
		assertEquals(2.5, house.center()[2], 1e-9);
		assertEquals("minecraft:brown_terracotta", house.topBlocks().getFirst().block());
		assertEquals(8, house.topBlocks().getFirst().count());

		// Smaller cluster second (Cluster B = 2 changes).
		BlockChangeDiff.Cluster tree = result.clusters().get(1);
		assertEquals(2, tree.changedBlocks());
		assertArrayEquals(new int[]{20, 64, 20, 21, 64, 20}, tree.bounds());
		assertEquals("minecraft:spruce_log", tree.topBlocks().getFirst().block());
	}

	@Test
	void gapBoundarySeparatesBlocksMoreThanGapPlusOneApart() {
		int[] box = {0, 64, 0, 10, 64, 0};
		BlockChangeDiff.Snapshot before = new BlockChangeDiff.Snapshot(box);
		BlockChangeDiff.Snapshot after = new BlockChangeDiff.Snapshot(box);
		before.fillAir();
		after.fillAir();

		// x=0 and x=3 have 2 empty blocks between them (x=1, x=2) -> Chebyshev distance 3 <= gap+1 (3) -> SAME cluster.
		// x=7 has 3 empty blocks after x=3 (x=4, x=5, x=6) -> Chebyshev distance 4 > 3 -> SEPARATE cluster.
		after.setBlock(0, 64, 0, "minecraft:oak_planks");
		after.setBlock(3, 64, 0, "minecraft:oak_planks");
		after.setBlock(7, 64, 0, "minecraft:birch_planks");

		BlockChangeDiff.DiffResult result = BlockChangeDiff.diff(before, after, 2, 10);
		assertEquals(2, result.totalClusters());
		assertEquals(2, result.clusters().getFirst().changedBlocks());
		assertEquals(1, result.clusters().get(1).changedBlocks());
	}

	@Test
	void skipsUnloadedBlocksAndCanonicalizesAirTypes() {
		int[] box = {0, 64, 0, 3, 64, 0};
		BlockChangeDiff.Snapshot before = new BlockChangeDiff.Snapshot(box);
		BlockChangeDiff.Snapshot after = new BlockChangeDiff.Snapshot(box);

		// x=0: unloaded in before, stone in after -> must be skipped (not a false change).
		after.setBlock(0, 64, 0, "minecraft:stone");
		// x=1: cave_air -> void_air -> both canonical air -> no change.
		before.setBlock(1, 64, 0, "minecraft:cave_air");
		after.setBlock(1, 64, 0, "minecraft:void_air");
		// x=2: air -> dirt -> 1 real placement.
		before.setBlock(2, 64, 0, "minecraft:air");
		after.setBlock(2, 64, 0, "minecraft:dirt");
		// x=3: stone in before, unloaded in after -> skipped.
		before.setBlock(3, 64, 0, "minecraft:stone");

		BlockChangeDiff.DiffResult result = BlockChangeDiff.diff(before, after, 2, 10);
		assertEquals(2, result.comparedBlocks());
		assertEquals(2, result.skippedUnloadedBlocks());
		assertEquals(1, result.totalChanged());
		assertEquals(1, result.placed());
		assertEquals(1, result.totalClusters());
		assertTrue(result.clusters().getFirst().topBlocks().stream()
				.anyMatch(b -> b.block().equals("minecraft:dirt") && b.count() == 1));
	}

	@Test
	void emptySnapshotProducesZeroComparedAndZeroSkippedBlocks() {
		BlockChangeDiff.Snapshot emptyA = BlockChangeDiff.Snapshot.empty("minecraft:overworld");
		BlockChangeDiff.Snapshot emptyB = BlockChangeDiff.Snapshot.empty("minecraft:overworld");
		assertTrue(emptyA.isEmpty());
		assertEquals(0, emptyA.volume());
		emptyA.fillAir();
		emptyA.fillAirBox(0, 0, 0, 10, 10, 10);
		emptyA.setBlock(0, 0, 0, "minecraft:stone");

		BlockChangeDiff.DiffResult bothEmpty = BlockChangeDiff.diff(emptyA, emptyB, 2, 10);
		assertEquals(0, bothEmpty.comparedBlocks());
		assertEquals(0, bothEmpty.skippedUnloadedBlocks());
		assertEquals(0, bothEmpty.totalChanged());
		assertEquals(0, bothEmpty.totalClusters());

		BlockChangeDiff.Snapshot normal = new BlockChangeDiff.Snapshot(new int[]{-10, 60, -10, -5, 65, -5});
		normal.fillAir();
		BlockChangeDiff.DiffResult oneEmpty = BlockChangeDiff.diff(normal, emptyB, 2, 10);
		assertEquals(0, oneEmpty.comparedBlocks());
		assertEquals(0, oneEmpty.skippedUnloadedBlocks());
		assertEquals(0, oneEmpty.totalChanged());

		// Snapshot constructor itself must also guard against long overflow.
		assertThrows(IllegalArgumentException.class,
				() -> new BlockChangeDiff.Snapshot(new int[]{0, -18_000, 0, 22_593_088, 18_137, 22_593_316}));
	}

	@Test
	void skipsDiffCompletelyOnDimensionChange() {
		int[] box = {0, 0, 0, 19, 19, 19};
		BlockChangeDiff.Snapshot before = new BlockChangeDiff.Snapshot(box);
		BlockChangeDiff.Snapshot after = new BlockChangeDiff.Snapshot(box);
		before.dimension = "minecraft:overworld";
		after.dimension = "minecraft:the_nether";
		before.fillAir();
		after.fillAir();
		after.setBlock(5, 5, 5, "minecraft:netherrack");

		BlockChangeDiff.DiffResult result = BlockChangeDiff.diff(before, after, 2, 10);
		assertEquals(0, result.comparedBlocks());
		assertEquals(0, result.totalChanged());
		assertEquals(0, result.totalClusters());
		assertFalse(result.truncated());
	}

	@Test
	void cellClusteringMatchesExactBruteForceAcrossNegativeCoordsEdgeAndCornerCases() {
		Random rng = new Random(42L);
		int[] gaps = {0, 1, 2, 3, 5};
		for (int gap : gaps) {
			int maxStep = gap + 1;
			int[] box = {-15, -10, -15, 15, 10, 15};
			BlockChangeDiff.Snapshot before = new BlockChangeDiff.Snapshot(box);
			BlockChangeDiff.Snapshot after = new BlockChangeDiff.Snapshot(box);
			before.fillAir();
			after.fillAir();

			List<int[]> points = new ArrayList<>();
			// Place random points spanning negative and positive cell boundaries.
			for (int k = 0; k < 180; k++) {
				int x = -15 + rng.nextInt(31);
				int y = -10 + rng.nextInt(21);
				int z = -15 + rng.nextInt(31);
				if (after.rawAt(x, y, z) == BlockChangeDiff.AIR) {
					after.setBlock(x, y, z, "minecraft:stone");
					points.add(new int[]{x, y, z});
				}
			}

			BlockChangeDiff.DiffResult actual = BlockChangeDiff.diff(before, after, gap, 500);
			List<int[]> expectedClusters = bruteForceClusters(points, maxStep);
			assertEquals(expectedClusters.size(), actual.totalClusters(), "cluster count mismatch for gap=" + gap);
			assertEquals(expectedClusters.size(), actual.clusters().size());
			for (int i = 0; i < expectedClusters.size(); i++) {
				int[] exp = expectedClusters.get(i);
				BlockChangeDiff.Cluster act = actual.clusters().get(i);
				assertEquals(exp[0], act.changedBlocks(), "size mismatch gap=" + gap + " idx=" + i);
				assertArrayEquals(Arrays.copyOfRange(exp, 1, 7), act.bounds(), "bounds mismatch gap=" + gap + " idx=" + i);
			}
		}
	}

	private static List<int[]> bruteForceClusters(List<int[]> pts, int maxStep) {
		int n = pts.size();
		boolean[] vis = new boolean[n];
		List<int[]> out = new ArrayList<>();
		ArrayDeque<Integer> q = new ArrayDeque<>();
		for (int i = 0; i < n; i++) {
			if (vis[i]) continue;
			vis[i] = true;
			q.add(i);
			int cnt = 0;
			int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
			int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
			while (!q.isEmpty()) {
				int u = q.poll();
				int[] p = pts.get(u);
				cnt++;
				minX = Math.min(minX, p[0]); minY = Math.min(minY, p[1]); minZ = Math.min(minZ, p[2]);
				maxX = Math.max(maxX, p[0]); maxY = Math.max(maxY, p[1]); maxZ = Math.max(maxZ, p[2]);
				for (int v = 0; v < n; v++) {
					if (vis[v]) continue;
					int[] o = pts.get(v);
					if (Math.abs(o[0] - p[0]) <= maxStep
							&& Math.abs(o[1] - p[1]) <= maxStep
							&& Math.abs(o[2] - p[2]) <= maxStep) {
						vis[v] = true;
						q.add(v);
					}
				}
			}
			out.add(new int[]{cnt, minX, minY, minZ, maxX, maxY, maxZ});
		}
		out.sort(Comparator.<int[]>comparingInt(a -> a[0]).reversed()
				.thenComparingInt(a -> a[1])
				.thenComparingInt(a -> a[2])
				.thenComparingInt(a -> a[3]));
		return out;
	}

	@Test
	void capsClusteredChangesAndReportsTruncationWhileCountingAllTotals() {
		int[] box = {0, 0, 0, 9, 9, 0}; // 100 blocks
		BlockChangeDiff.Snapshot before = new BlockChangeDiff.Snapshot(box);
		BlockChangeDiff.Snapshot after = new BlockChangeDiff.Snapshot(box);
		before.fillAir();
		after.fillAir();
		int stone = after.intern("minecraft:stone");
		for (int y = 0; y < 10; y++) {
			for (int x = 0; x < 10; x++) {
				after.set(x, y, 0, stone);
			}
		}

		BlockChangeDiff.DiffResult result = BlockChangeDiff.diff(before, after, 0, 10, 25, null);
		assertEquals(100, result.totalChanged());
		assertEquals(100, result.placed());
		assertEquals(25, result.clusteredChanges());
		assertTrue(result.truncated());
		assertEquals(1, result.totalClusters());
		assertEquals(25, result.clusters().getFirst().changedBlocks());
	}

	@Test
	void checksCancellationPeriodicallyDuringDiffAndClustering() {
		int[] box = {0, 0, 0, 31, 31, 31}; // 32,768 blocks
		BlockChangeDiff.Snapshot before = new BlockChangeDiff.Snapshot(box);
		BlockChangeDiff.Snapshot after = new BlockChangeDiff.Snapshot(box);
		before.fillAir();
		after.fillAir();
		int stone = after.intern("minecraft:stone");
		for (int y = 0; y < 32; y++) {
			for (int z = 0; z < 32; z++) {
				for (int x = 0; x < 32; x++) {
					after.set(x, y, z, stone);
				}
			}
		}

		AtomicInteger polls = new AtomicInteger();
		assertThrows(CancellationException.class,
				() -> BlockChangeDiff.diff(before, after, 16, 10, () -> polls.incrementAndGet() >= 2));
		assertTrue(polls.get() >= 2);
	}

	@Test
	void handlesTwoMillionChangedBlocksWithMaxClusterGapQuickly() {
		// Worst-case 2,000,000 changed blocks with cluster_gap = 16 (maxStep = 17).
		int[] box = {0, 0, 0, 99, 99, 199};
		BlockChangeDiff.Snapshot before = new BlockChangeDiff.Snapshot(box);
		BlockChangeDiff.Snapshot after = new BlockChangeDiff.Snapshot(box);
		before.fillAir();
		int stone = after.intern("minecraft:stone");
		for (int y = 0; y < 100; y++) {
			for (int z = 0; z < 200; z++) {
				for (int x = 0; x < 100; x++) {
					after.set(x, y, z, stone);
				}
			}
		}

		long startNs = System.nanoTime();
		BlockChangeDiff.DiffResult result = BlockChangeDiff.diff(before, after, 16, 20);
		long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

		assertEquals(2_000_000, result.comparedBlocks());
		assertEquals(2_000_000, result.totalChanged());
		assertEquals(2_000_000, result.placed());
		assertTrue(result.truncated());
		assertEquals(BlockChangeDiff.MAX_CLUSTERED_CHANGES, result.clusteredChanges());
		assertEquals(1, result.totalClusters());
		assertTrue(elapsedMs < 5_000, "2M diff + clustering took too long: " + elapsedMs + " ms");
	}
}
