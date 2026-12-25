package io.github.duzzl.flashbackmcp.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.duzzl.flashbackmcp.spatial.BlockChangeDiff;
import io.github.duzzl.mcpcore.jobs.JobContext;
import io.github.duzzl.mcpcore.tools.ToolException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import io.github.duzzl.replaycore.check.ShotChecks;
import io.github.duzzl.replaycore.spatial.CameraFraming;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Security regression tests for SpatialTools post-seek volume enforcement. */
class SpatialToolsSecurityTest {
	@Test
	void rejectsBoxThatFitsInShortDimensionWhenCheckedInTallerDimension() throws Exception {
		int[] nether = {0, 127};
		int[] overworld = {-64, 319};

		// Open space radius 44 (89 x height x 89): 1,013,888 in nether (<= 2M), 3,041,664 in overworld (> 2M).
		int[] openBox = ShotChecks.searchBox(0, null, 0, 44, null, null);
		int[] netherClamped = SpatialTools.clampAndCheckVolume(openBox, nether, SpatialTools.MAX_SPACE_VOLUME);
		assertArrayEquals(new int[]{-44, 0, -44, 44, 127, 44}, netherClamped);
		assertThrows(ToolException.class,
				() -> SpatialTools.clampAndCheckVolume(openBox, overworld, SpatialTools.MAX_SPACE_VOLUME));

		// Block search radius 256, y -64..62: fits in nether (0..62), exceeds 16M in overworld (-64..62).
		int[] blockBox = ShotChecks.searchBox(0, null, 0, 256, -64, 62);
		int[] blockNether = SpatialTools.clampAndCheckVolume(blockBox, nether, SpatialTools.MAX_SEARCH_VOLUME);
		assertArrayEquals(new int[]{-256, 0, -256, 256, 62, 256}, blockNether);
		assertThrows(ToolException.class,
				() -> SpatialTools.clampAndCheckVolume(blockBox, overworld, SpatialTools.MAX_SEARCH_VOLUME));
	}

	@Test
	void rejectsOversizedBoxesInTallCustomDimension() {
		int[] tall = {-2032, 2031}; // height 4064 (vanilla codec max)
		int[] openBox = ShotChecks.searchBox(0, null, 0, 96, null, null);
		int[] blockBox = ShotChecks.searchBox(0, null, 0, 256, null, null);

		assertThrows(ToolException.class,
				() -> SpatialTools.clampAndCheckVolume(openBox, tall, SpatialTools.MAX_SPACE_VOLUME));
		assertThrows(ToolException.class,
				() -> SpatialTools.clampAndCheckVolume(blockBox, tall, SpatialTools.MAX_SEARCH_VOLUME));
	}

	@Test
	void returnedClampedBoxCannotExpandIfWorldLaterGetsTaller() throws Exception {
		int[] shortWorld = {0, 47};
		int[] tallWorld = {-2032, 2031};
		int[] raw = ShotChecks.searchBox(0, null, 0, 96, null, null);

		int[] checked = SpatialTools.clampAndCheckVolume(raw, shortWorld, SpatialTools.MAX_SPACE_VOLUME);
		assertEquals(0, checked[1]);
		assertEquals(47, checked[4]);
		// Even if re-clamped against a taller world later, y stays pinned to 0..47.
		long rechecked = SpatialTools.clampedVolume(checked, tallWorld);
		assertTrue(rechecked <= SpatialTools.MAX_SPACE_VOLUME, "rechecked=" + rechecked);
		assertEquals(SpatialTools.clampedVolume(checked, shortWorld), rechecked);
	}

	@Test
	void clampedVolumeSaturatesInsteadOfOverflowing() {
		int[] huge = {Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE};
		int[] tall = {-2032, 2031};
		assertEquals(Long.MAX_VALUE, SpatialTools.clampedVolume(huge, tall));
		assertThrows(ToolException.class,
				() -> SpatialTools.clampAndCheckVolume(huge, tall, SpatialTools.MAX_SEARCH_VOLUME));
	}

	@Test
	void parseBlockDiffAreaRejectsLongOverflowAndAcceptsExactLimit() throws Exception {
		// Concrete overflow case: mathematical product mod 2^64 is +613,778 <= 2,000,000.
		JsonObject overflow = new JsonObject();
		overflow.addProperty("min_x", 0);
		overflow.addProperty("max_x", 22_593_088);
		overflow.addProperty("min_y", -18_000);
		overflow.addProperty("max_y", 18_137);
		overflow.addProperty("min_z", 0);
		overflow.addProperty("max_z", 22_593_316);
		assertThrows(ToolException.class, () -> SpatialTools.parseBlockDiffArea(overflow));

		// Exact 2,000,000 blocks (100 x 100 x 200) is allowed; 100 x 100 x 201 is rejected.
		JsonObject exact = new JsonObject();
		exact.addProperty("min_x", 0);
		exact.addProperty("max_x", 99);
		exact.addProperty("min_y", 0);
		exact.addProperty("max_y", 99);
		exact.addProperty("min_z", 0);
		exact.addProperty("max_z", 199);
		assertArrayEquals(new int[]{0, 0, 0, 99, 99, 199}, SpatialTools.parseBlockDiffArea(exact));

		exact.addProperty("max_z", 200);
		assertThrows(ToolException.class, () -> SpatialTools.parseBlockDiffArea(exact));
	}

	@Test
	void validateBlockDiffHeightRejectsOutOfWorldYRangesBeforeJobStart() throws Exception {
		int[] overworld = {-64, 319};
		assertThrows(ToolException.class,
				() -> SpatialTools.validateBlockDiffHeight(new int[]{0, 1000, 0, 999, 1001, 999}, overworld));
		assertThrows(ToolException.class,
				() -> SpatialTools.validateBlockDiffHeight(new int[]{0, 320, 0, 10, 350, 10}, overworld));
		assertThrows(ToolException.class,
				() -> SpatialTools.validateBlockDiffHeight(new int[]{0, -100, 0, 10, -65, 10}, overworld));

		// Touching or overlapping build limits is allowed.
		SpatialTools.validateBlockDiffHeight(new int[]{0, 319, 0, 10, 350, 10}, overworld);
		SpatialTools.validateBlockDiffHeight(new int[]{0, -100, 0, 10, -64, 10}, overworld);
	}

	@Test
	void alreadyAtTargetTickDoesNotSkipOneTickIntervals() {
		// 10.00 s = tick 200; 10.05 s = tick 201 (50 ms = 1 game tick).
		assertTrue(SpatialTools.alreadyAtTargetTick(true, true, 200, 10_000));
		assertFalse(SpatialTools.alreadyAtTargetTick(true, true, 200, 10_050),
				"1-tick interval must not be skipped");
		assertFalse(SpatialTools.alreadyAtTargetTick(true, true, 200, 9_950),
				"1-tick backward interval must not be skipped");
		assertFalse(SpatialTools.alreadyAtTargetTick(false, true, 200, 10_000));
		assertFalse(SpatialTools.alreadyAtTargetTick(true, false, 200, 10_000));
	}

	@Test
	void runBlockDiffJobRestoresViewerTimeAfterCancellationAndPreservesInterruptFlag() {
		int[] area = {0, 64, 0, 1, 64, 1};
		// 1. Cancelled BEFORE first seek: restore must NOT be invoked.
		List<Integer> seeksBefore = new ArrayList<>();
		JobContext preCancelled = new JobContext() {
			@Override public void progress(double fraction, String message) {}
			@Override public boolean isCancelled() { return true; }
		};
		assertThrows(CancellationException.class, () -> SpatialTools.runBlockDiffJob(
				preCancelled, area, 10.0, 20.0, 10_000, 20_000, 2, 10,
				() -> 5_000, seeksBefore::add, BlockChangeDiff.Snapshot::new));
		assertTrue(seeksBefore.isEmpty(), "must not restore viewer time if no seek happened");

		// 2. Cancelled AFTER first seek with thread interrupt set (as Job.cancel does):
		//    restore must run with interrupt cleared (so blocking calls succeed) and re-set interrupt afterwards.
		AtomicBoolean cancelled = new AtomicBoolean(false);
		AtomicBoolean interruptSeenDuringRestore = new AtomicBoolean(true);
		AtomicInteger currentTime = new AtomicInteger(5_000);
		List<Integer> seeks = new ArrayList<>();
		JobContext cancelAfterFirst = new JobContext() {
			@Override public void progress(double fraction, String message) {}
			@Override public boolean isCancelled() { return cancelled.get(); }
		};
		try {
			assertThrows(CancellationException.class, () -> SpatialTools.runBlockDiffJob(
					cancelAfterFirst, area, 10.0, 20.0, 10_000, 20_000, 2, 10,
					currentTime::get,
					targetMs -> {
						seeks.add(targetMs);
						if (targetMs == 5_000) {
							// Simulate a blocking ClientThread.call/future.get during restore.
							interruptSeenDuringRestore.set(Thread.currentThread().isInterrupted());
							Thread.sleep(1);
						}
						currentTime.set(targetMs);
					},
					box -> {
						// Simulate Job.cancel() firing right after the first snapshot.
						cancelled.set(true);
						Thread.currentThread().interrupt();
						BlockChangeDiff.Snapshot snap = new BlockChangeDiff.Snapshot(box);
						snap.fillAir();
						return snap;
					}));
			assertEquals(List.of(10_000, 5_000), seeks, "must restore viewer time back to 5_000 ms");
			assertFalse(interruptSeenDuringRestore.get(), "interrupt flag must be cleared during restore");
			assertTrue(Thread.currentThread().isInterrupted(), "interrupt flag must be restored afterwards");
		} finally {
			Thread.interrupted(); // Clear test thread interrupt state.
		}
	}

	@Test
	void aTargetWithoutASizeIsAPoint() throws Exception {
		JsonObject target = JsonParser.parseString("{\"target\":{\"x\":5,\"y\":-58,\"z\":5}}").getAsJsonObject();
		for (CameraFraming.Box box : new CameraFraming.Box[]{SpatialTools.parseFramingBox(target, null),
				SpatialTools.parseFramingBox(new JsonObject(), target), SpatialTools.parseFramingBox(target, new JsonObject())}) {
			assertTrue(box.isPoint());
		}
	}

	@Test
	void parseFramingBoxRespectsPerCameraRadiusAndHeightWithTopLevelTarget() throws Exception {
		JsonObject fallback = new JsonObject();
		com.google.gson.JsonArray target = new com.google.gson.JsonArray();
		target.add(10.0);
		target.add(64.0);
		target.add(20.0);
		fallback.add("target", target);
		fallback.addProperty("target_radius", 2.0);
		fallback.addProperty("target_height", 4.0);

		JsonObject primary = new JsonObject();
		primary.addProperty("target_radius", 6.0);
		primary.addProperty("target_height", 12.0);

		CameraFraming.Box box = SpatialTools.parseFramingBox(primary, fallback);
		assertEquals(12.0, box.width(), 1e-9);
		assertEquals(12.0, box.height(), 1e-9);
		assertEquals(12.0, box.depth(), 1e-9);
		assertEquals(10.0, box.center()[0], 1e-9);
		assertEquals(64.0, box.center()[1], 1e-9);
		assertEquals(20.0, box.center()[2], 1e-9);
	}
}
