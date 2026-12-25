package io.github.duzzl.flashbackmcp.analysis;

import io.github.duzzl.replaycore.analysis.AnalysisPaths;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HotspotFinderTest {
	@Test
	void analysisPathsRefusesInterpolationAcrossDespawnGap() {
		List<double[]> samples = List.of(
				new double[]{0, 0, 64, 0},
				new double[]{4_000, 8, 64, 0},
				new double[]{10_000, 20, 64, 0},
				new double[]{14_000, 28, 64, 0});
		List<int[]> presence = List.of(new int[]{0, 4_000}, new int[]{10_000, 14_000});

		double[] at2 = AnalysisPaths.interpolate(samples, presence, 2_000);
		assertNotNull(at2);
		assertEquals(4.0, at2[0], 1e-6);

		// Inside gap [4s..10s]: must return null and describe the despawn gap
		assertNull(AnalysisPaths.interpolate(samples, presence, 7_000));
		String gapDesc = AnalysisPaths.describeGap(presence, 7_000);
		assertNotNull(gapDesc);
		assertTrue(gapDesc.contains("despawn gap"), gapDesc);
		assertTrue(gapDesc.contains("4.00"), gapDesc);
		assertTrue(gapDesc.contains("10.00"), gapDesc);

		assertTrue(AnalysisPaths.isStale(samples, presence, 0, 14_000, 7_000));
		assertFalse(AnalysisPaths.isStale(samples, presence, 0, 14_000, 2_000));

		List<AnalysisPaths.Gap> gaps = AnalysisPaths.gapsInRange(presence, 0, 14_000, 0, 16_000);
		assertEquals(2, gaps.size());
		assertEquals("despawned", gaps.get(0).reason());
		assertEquals(4_000, gaps.get(0).startMs());
		assertEquals(10_000, gaps.get(0).endMs());
		assertEquals("after_despawn", gaps.get(1).reason());
	}

	@Test
	void hotspotFinderExcludesRecorderByDefaultAndIncludesWhenDisabled() {
		ReplayAnalysis a = new ReplayAnalysis();
		a.durationMs = 10_000;
		a.recordingPlayerUuid = "rec";

		ReplayAnalysis.Player rec = new ReplayAnalysis.Player();
		rec.uuid = "rec";
		rec.name = "Camera";
		rec.firstSeenMs = 0;
		rec.lastSeenMs = 10_000;
		rec.presence.add(new int[]{0, 10_000});
		a.players.add(rec);
		// Recorder moves a lot at x = 0..50, z = 0
		a.playerPaths.put("rec", List.of(
				new double[]{0, 0, 70, 0},
				new double[]{2_000, 20, 70, 0},
				new double[]{4_000, 40, 70, 0}));

		// Villager moving across lane at x = 100, z = 50
		ReplayAnalysis.EntityTrack villager = new ReplayAnalysis.EntityTrack();
		villager.actorId = "minecraft:villager#7";
		villager.entityId = 7;
		villager.uuid = "v-uuid";
		villager.type = "minecraft:villager";
		villager.living = true;
		villager.firstSeenMs = 1_000;
		villager.lastSeenMs = 5_000;
		villager.movedBlocks = 16.0;
		villager.presence.add(new int[]{1_000, 5_000});
		villager.samples.add(new double[]{1_000, 100, 64, 50});
		villager.samples.add(new double[]{3_000, 108, 64, 50});
		villager.samples.add(new double[]{5_000, 116, 64, 50});
		a.entityPaths.add(villager);

		// Recorder's own sound should be ignored when excludeRecorder=true
		ReplayAnalysis.Event recSound = new ReplayAnalysis.Event();
		recSound.timeMs = 2_000;
		recSound.type = "sound";
		recSound.actor = "rec";
		recSound.x = 20.0;
		recSound.y = 70.0;
		recSound.z = 0.0;
		recSound.detail = "minecraft:entity.player.step";
		a.sounds.add(recSound);
		ReplayAnalysis.Event throwSound = new ReplayAnalysis.Event();
		throwSound.timeMs = 3_000;
		throwSound.type = "sound";
		throwSound.x = 108.0;
		throwSound.y = 64.0;
		throwSound.z = 50.0;
		throwSound.detail = "minecraft:entity.snowball.throw";
		a.sounds.add(throwSound);

		List<HotspotFinder.Hotspot> excluded = HotspotFinder.find(a, HotspotFinder.Query.defaults(a));
		assertEquals(1, excluded.size());
		assertTrue(excluded.getFirst().center()[0] > 95.0);
		assertEquals("minecraft:villager", excluded.getFirst().dominantEntities().getFirst().entityType());
		assertEquals("minecraft:entity.snowball.throw", excluded.getFirst().dominantSounds().getFirst().soundId());
		assertNotNull(excluded.getFirst().distanceFromRecorder());

		List<HotspotFinder.Hotspot> included = HotspotFinder.find(a,
				new HotspotFinder.Query(0, 10_000, false, List.of(), List.of(), 2.0, 12.0, 15));
		assertTrue(included.size() >= 2, "including recorder should add recorder hotspot");
	}

	@Test
	void analysisPathsBinarySearchMatchesBoundaryAndDuplicateCases() {
		List<double[]> samples = List.of(
				new double[]{1_000, 10, 64, 0},
				new double[]{2_000, 20, 64, 0},
				new double[]{2_000, 25, 64, 0},
				new double[]{4_000, 45, 64, 0},
				new double[]{10_000, 100, 64, 0});
		List<int[]> presence = List.of(new int[]{1_000, 4_000}, new int[]{10_000, 12_000});

		// Exact timestamp on duplicate returns first matching sample (x=20)
		assertEquals(20.0, AnalysisPaths.interpolate(samples, presence, 2_000)[0], 1e-6);
		// Midpoint between duplicate's second entry (2000, 25) and (4000, 45) -> 35
		assertEquals(35.0, AnalysisPaths.interpolate(samples, presence, 3_000)[0], 1e-6);
		// Past last sample in active interval clamps to last sample in that interval
		assertEquals(100.0, AnalysisPaths.interpolate(samples, presence, 11_500)[0], 1e-6);
		// Tie in nearestSample prefers earlier sample
		double[] tie = AnalysisPaths.nearestSample(samples, 3_000, 1_000, 4_000);
		assertNotNull(tie);
		assertEquals(2_000, tie[0], 1e-6);
		assertTrue(AnalysisPaths.samePresenceInterval(presence, 1_000, 4_000));
		assertFalse(AnalysisPaths.samePresenceInterval(presence, 4_000, 10_000));
	}

	@Test
	void largeSyntheticHotspotAndPathQueriesFinishQuickly() {
		ReplayAnalysis a = new ReplayAnalysis();
		a.durationMs = 200_000;
		a.recordingPlayerUuid = "rec";

		ReplayAnalysis.Player rec = new ReplayAnalysis.Player();
		rec.uuid = "rec";
		rec.name = "Camera";
		rec.firstSeenMs = 0;
		rec.lastSeenMs = 200_000;
		rec.presence.add(new int[]{0, 200_000});
		a.players.add(rec);

		int pathCount = 200_000;
		List<double[]> recPath = new ArrayList<>(pathCount);
		for (int i = 0; i < pathCount; i++) {
			recPath.add(new double[]{i, i * 0.01, 64, 0});
		}
		a.playerPaths.put("rec", recPath);

		// 25,000 spatially spread sounds in the same time bucket (worst-case O(N^2) without spatial hash)
		// plus one dense burst of 100 sounds that must win rank 1.
		int spreadSounds = 25_000;
		for (int i = 0; i < spreadSounds; i++) {
			ReplayAnalysis.Event s = new ReplayAnalysis.Event();
			s.timeMs = 1_000;
			s.type = "sound";
			s.x = (double) (i * 20);
			s.y = 64.0;
			s.z = (double) ((i % 17) * 20);
			s.detail = "minecraft:block.stone.break";
			a.sounds.add(s);
		}
		for (int i = 0; i < 100; i++) {
			ReplayAnalysis.Event s = new ReplayAnalysis.Event();
			s.timeMs = 1_000 + (i % 10);
			s.type = "sound";
			s.x = -500.0 + (i % 3);
			s.y = 64.0;
			s.z = -500.0;
			s.detail = "minecraft:entity.generic.explode";
			a.sounds.add(s);
		}

		long startNs = System.nanoTime();
		List<HotspotFinder.Hotspot> hotspots = HotspotFinder.find(a,
				new HotspotFinder.Query(0, 200_000, true, List.of(), List.of(), 2.0, 4.0, 15));
		for (int i = 0; i < 2_000; i++) {
			long t = i * 100L;
			assertNotNull(AnalysisPaths.interpolate(recPath, rec.presence, t));
			assertFalse(AnalysisPaths.isStale(recPath, rec.presence, 0, 200_000, t));
		}
		long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

		assertEquals(15, hotspots.size());
		assertEquals("minecraft:entity.generic.explode", hotspots.getFirst().dominantSounds().getFirst().soundId());
		assertNotNull(hotspots.getFirst().distanceFromRecorder());
		assertTrue(elapsedMs < 5_000, "Expected fast spatial-hash + binary-search execution, took " + elapsedMs + " ms");
	}
}
