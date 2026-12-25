package io.github.duzzl.flashbackmcp.timeline;

import io.github.duzzl.replaycore.shots.CameraKey;
import io.github.duzzl.replaycore.shots.Plan;
import io.github.duzzl.replaycore.shots.PlanCompiler;
import io.github.duzzl.replaycore.shots.Shot;
import io.github.duzzl.replaycore.shots.ShotMath;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TimelineCompilerTest {
	private static final ShotMath.ActorPaths NO_ACTORS = new ShotMath.ActorPaths() {
		@Override
		public double[] at(String actor, long replayMs) {
			return null;
		}

		@Override
		public Double heading(String actor, long replayMs) {
			return null;
		}
	};

	private static Shot dolly(String id, long replayStartMs, long replayEndMs, long durationMs, String transition,
							  double fromX, double toX, double eyeY) {
		Shot s = new Shot();
		s.id = id;
		s.replayId = "r1";
		s.type = "dolly";
		s.transition = transition;
		s.replayStartMs = replayStartMs;
		s.replayEndMs = replayEndMs;
		s.durationMs = durationMs;
		s.from = new double[]{fromX, eyeY, 0};
		s.to = new double[]{toX, eyeY, 0};
		s.lookAt = new double[]{0, 64, 20};
		s.keys = ShotMath.keys(s, NO_ACTORS);
		return s;
	}

	private static Shot staticShot(String id, long replayStartMs, long replayEndMs, long durationMs, String transition,
								   double x, double eyeY, double z) {
		Shot s = new Shot();
		s.id = id;
		s.replayId = "r1";
		s.type = "static";
		s.transition = transition;
		s.replayStartMs = replayStartMs;
		s.replayEndMs = replayEndMs;
		s.durationMs = durationMs;
		s.position = new double[]{x, eyeY, z};
		s.target = new double[]{x, eyeY - 2, z + 10};
		s.keys = ShotMath.keys(s, NO_ACTORS);
		return s;
	}

	private static Shot customKeys(String id, long replayStartMs, long replayEndMs, long durationMs, String transition,
								   List<CameraKey> keys) {
		Shot s = new Shot();
		s.id = id;
		s.replayId = "r1";
		s.type = "static";
		s.transition = transition;
		s.replayStartMs = replayStartMs;
		s.replayEndMs = replayEndMs;
		s.durationMs = durationMs;
		s.keys = new ArrayList<>(keys);
		return s;
	}

	@Test
	void constantOneXSpeedMapsOneToOne() throws Exception {
		Plan plan = new Plan();
		plan.shots.add(dolly("sh1", 1000, 4000, 3000, "cut", 0, 30, 70.0));

		List<TimelinePart> parts = TimelineCompiler.compile(plan, 1.62);
		assertEquals(1, parts.size());
		TimelinePart part = parts.getFirst();

		assertEquals(0, part.index());
		assertEquals("r1", part.replayId());
		assertEquals(20, part.replayStartTick());
		assertEquals(80, part.replayEndTick());
		assertEquals(0L, part.videoStartMs());
		assertEquals(60, part.videoLengthTicks());
		assertEquals(3000L, part.videoLengthMs());
		assertEquals(List.of(new TimelapsePoint(20, 0), new TimelapsePoint(80, 60)), part.timelapsePoints());
		assertTrue(part.cutTimesMs().isEmpty());
		assertTrue(part.fovPoints().isEmpty());
		assertTrue(part.warnings().isEmpty());

		// ShotMath generates keys every 500 ms (7 keys: 0..3000 ms -> replay ticks 20, 30, ..., 80).
		assertEquals(7, part.cameraPoints().size());
		assertEquals(List.of(20, 30, 40, 50, 60, 70, 80),
				part.cameraPoints().stream().map(CameraPoint::replayTick).toList());
		for (int i = 0; i < part.cameraPoints().size() - 1; i++) {
			assertEquals(Interp.SMOOTH, part.cameraPoints().get(i).interp());
		}
		assertEquals(Interp.HOLD, part.cameraPoints().getLast().interp());
	}

	@Test
	void slowMotionQuarterSpeedMapsInverseCorrectly() throws Exception {
		// 1 s of replay (ticks 20..40) stretched into 4 s of video (80 video ticks) -> 0.25x speed.
		Plan plan = new Plan();
		plan.shots.add(dolly("sh1", 1000, 2000, 4000, "cut", 0, 16, 70.0));

		List<TimelinePart> parts = TimelineCompiler.compile(plan, 1.62);
		assertEquals(1, parts.size());
		TimelinePart part = parts.getFirst();

		assertEquals(20, part.replayStartTick());
		assertEquals(40, part.replayEndTick());
		assertEquals(80, part.videoLengthTicks());
		assertEquals(List.of(new TimelapsePoint(20, 0), new TimelapsePoint(40, 80)), part.timelapsePoints());
		assertEquals(40.0, part.videoTickAt(30.0), 1e-9);
		assertEquals(30.0, part.replayTickAt(40.0), 1e-9);

		// 9 keys spaced every 500 ms (10 video ticks -> 2.5 replay ticks):
		// exact replay ticks: 20, 22.5, 25, 27.5, 30, 32.5, 35, 37.5, 40 -> rounded: 20, 23, 25, 28, 30, 33, 35, 38, 40.
		assertEquals(List.of(20, 23, 25, 28, 30, 33, 35, 38, 40),
				part.cameraPoints().stream().map(CameraPoint::replayTick).toList());
		assertTrue(part.warnings().isEmpty());
	}

	@Test
	void timelapseTenXWithDenseKeysThinsToNearestVideoTimeAndKeepsAnchors() throws Exception {
		// 10x timelapse: 10 s of replay (ticks 0..200) in 1 s of video (20 video ticks).
		// 1 replay tick = 5 ms of video. Supply dense keys spaced 1-2 ms apart around tick 10 (50 ms) and tick 0/200.
		List<CameraKey> keys = List.of(
				new CameraKey(0, 100, 70, 0, 0, 0, 0),      // exact tick 0 (shot-first anchor -> MUST stay)
				new CameraKey(1, 101, 70, 0, 0, 0, 0),      // exact tick 0.2 -> rounds to 0 (interior -> dropped for anchor)
				new CameraKey(48, 10, 70, 0, 0, 0, 0),      // exact tick 9.6 -> rounds to 10 (dist 2 ms)
				new CameraKey(50, 20, 70, 0, 0, 0, 0),      // exact tick 10.0 -> rounds to 10 (dist 0 ms -> WINNER)
				new CameraKey(52, 30, 70, 0, 0, 0, 0),      // exact tick 10.4 -> rounds to 10 (dist 2 ms)
				new CameraKey(999, 199, 70, 0, 0, 0, 0),    // exact tick 199.8 -> rounds to 200 (interior -> dropped for anchor)
				new CameraKey(1000, 200, 70, 0, 0, 0, 0)    // exact tick 200 (shot-last anchor -> MUST stay)
		);
		Plan plan = new Plan();
		plan.shots.add(customKeys("sh1", 0, 10_000, 1000, "cut", keys));

		List<TimelinePart> parts = TimelineCompiler.compile(plan, 1.62);
		assertEquals(1, parts.size());
		TimelinePart part = parts.getFirst();

		assertEquals(List.of(new TimelapsePoint(0, 0), new TimelapsePoint(200, 20)), part.timelapsePoints());
		assertEquals(List.of(0, 10, 200), part.cameraPoints().stream().map(CameraPoint::replayTick).toList());
		assertEquals(100.0, part.cameraPoints().get(0).x(), 1e-9, "shot-first anchor preserved");
		assertEquals(20.0, part.cameraPoints().get(1).x(), 1e-9, "interior key nearest to tick 10's exact video time kept");
		assertEquals(200.0, part.cameraPoints().get(2).x(), 1e-9, "shot-last anchor preserved");
		assertEquals(Interp.HOLD, part.cameraPoints().getLast().interp());

		assertEquals(1, part.warnings().size());
		assertTrue(part.warnings().getFirst().contains("thinned 4 camera keyframes"), part.warnings().getFirst());
	}

	@Test
	void ultraSlowMotionThinsStandardKeysAndReportsWarning() throws Exception {
		// 0.05x slow motion: 1 s of replay (20 ticks) in 20 s of video (400 ticks).
		// Standard 500 ms keys map every 0.5 replay ticks -> half of them collide and must be thinned.
		Plan plan = new Plan();
		plan.shots.add(dolly("sh1", 0, 1000, 20_000, "cut", 0, 20, 70.0));

		List<TimelinePart> parts = TimelineCompiler.compile(plan, 1.62);
		TimelinePart part = parts.getFirst();

		for (int i = 1; i < part.cameraPoints().size(); i++) {
			assertTrue(part.cameraPoints().get(i).replayTick() > part.cameraPoints().get(i - 1).replayTick(),
					"camera ticks must be strictly increasing");
		}
		assertEquals(0, part.cameraPoints().getFirst().replayTick());
		assertEquals(20, part.cameraPoints().getLast().replayTick());
		assertEquals(0.0, part.cameraPoints().getFirst().x(), 1e-9, "shot-first kept");
		assertEquals(20.0, part.cameraPoints().getLast().x(), 1e-9, "shot-last kept");
		assertFalse(part.warnings().isEmpty(), "thinning must produce a warning");
	}

	@Test
	void hardCutWithinPartUsesHoldAndLaterTickForNextShot() throws Exception {
		// Continuous replay time (0..3000, then 3000..6000) with a hard cut in between: stays in one part.
		Plan plan = new Plan();
		plan.shots.add(staticShot("sh1", 0, 3000, 3000, "cut", 10, 70, 10));
		plan.shots.add(staticShot("sh2", 3000, 6000, 3000, "cut", 50, 80, 50));

		List<TimelinePart> parts = TimelineCompiler.compile(plan, 1.62);
		assertEquals(1, parts.size());
		TimelinePart part = parts.getFirst();

		assertEquals(0, part.replayStartTick());
		assertEquals(120, part.replayEndTick());
		assertEquals(120, part.videoLengthTicks());
		assertEquals(List.of(3000L), part.cutTimesMs());

		// Shot 1: tick 0 (SMOOTH), tick 59 (HOLD). Shot 2: tick 60 (SMOOTH), tick 120 (HOLD).
		assertEquals(4, part.cameraPoints().size());
		CameraPoint aLast = part.cameraPoints().get(1);
		CameraPoint bFirst = part.cameraPoints().get(2);
		assertEquals(59, aLast.replayTick());
		assertEquals(10.0, aLast.x(), 1e-9);
		assertEquals(Interp.HOLD, aLast.interp(), "outgoing shot's last key must be HOLD");

		assertEquals(60, bFirst.replayTick());
		assertTrue(bFirst.replayTick() > aLast.replayTick(), "incoming shot must start on a later tick");
		assertEquals(50.0, bFirst.x(), 1e-9);
		assertEquals(Interp.SMOOTH, bFirst.interp());

		assertEquals(Interp.HOLD, part.cameraPoints().getLast().interp());
	}

	@Test
	void oneTickShotBeforeCutSplitsIntoSeparatePart() throws Exception {
		// A 1-replay-tick shot before a hard cut has no separate tick for its pre-cut HOLD key, so it splits.
		Plan plan = new Plan();
		plan.shots.add(staticShot("sh1", 0, 50, 50, "cut", 10, 70, 10));
		plan.shots.add(staticShot("sh2", 50, 1000, 950, "cut", 40, 70, 40));

		List<TimelinePart> parts = TimelineCompiler.compile(plan, 1.62);
		assertEquals(2, parts.size());

		TimelinePart first = parts.get(0);
		assertEquals(0, first.replayStartTick());
		assertEquals(1, first.replayEndTick());
		assertEquals(0L, first.videoStartMs());
		assertEquals(1, first.videoLengthTicks());
		assertEquals(List.of(0, 1), first.cameraPoints().stream().map(CameraPoint::replayTick).toList());
		assertEquals(Interp.HOLD, first.cameraPoints().getLast().interp());

		TimelinePart second = parts.get(1);
		assertEquals(1, second.replayStartTick());
		assertEquals(20, second.replayEndTick());
		assertEquals(50L, second.videoStartMs());
		assertEquals(19, second.videoLengthTicks());
		assertEquals(List.of(1, 20), second.cameraPoints().stream().map(CameraPoint::replayTick).toList());
		assertEquals(Interp.HOLD, second.cameraPoints().getLast().interp());
	}

	@Test
	void smoothTransitionSharesBoundaryWithSmoothInterpAndPreservesSpeedChange() throws Exception {
		// Shot 1: 1x speed (0..2000 ms in 2000 ms), yaw 175 -> 175.
		// Shot 2 (smooth): 0.5x speed (2000..4000 ms in 4000 ms), yaw -175 -> -170 (unwraps to 185 -> 190).
		Shot a = customKeys("sh1", 0, 2000, 2000, "cut", List.of(
				new CameraKey(0, 0, 70, 0, 175, 0, 0),
				new CameraKey(2000, 10, 70, 0, 175, 0, 0)
		));
		Shot b = customKeys("sh2", 2000, 4000, 4000, "smooth", List.of(
				new CameraKey(0, 10, 70, 0, -175, 0, 0),
				new CameraKey(4000, 30, 70, 0, -170, 0, 0)
		));
		Plan plan = new Plan();
		plan.shots.addAll(List.of(a, b));

		List<TimelinePart> parts = TimelineCompiler.compile(plan, 1.62);
		assertEquals(1, parts.size());
		TimelinePart part = parts.getFirst();

		assertTrue(part.cutTimesMs().isEmpty());
		assertEquals(List.of(
				new TimelapsePoint(0, 0),
				new TimelapsePoint(40, 40),
				new TimelapsePoint(80, 120)
		), part.timelapsePoints(), "speed change preserves the middle timelapse breakpoint");

		assertEquals(List.of(0, 40, 80), part.cameraPoints().stream().map(CameraPoint::replayTick).toList());
		assertEquals(Interp.SMOOTH, part.cameraPoints().get(0).interp());
		assertEquals(Interp.SMOOTH, part.cameraPoints().get(1).interp(), "smooth join uses SMOOTH");
		assertEquals(Interp.HOLD, part.cameraPoints().get(2).interp());
		assertEquals(185f, part.cameraPoints().get(1).yaw(), 1e-4f, "yaw unwrapped smoothly across join");
		assertEquals(190f, part.cameraPoints().get(2).yaw(), 1e-4f);
	}

	@Test
	void splitsPartWhenReplayGoesBackwards() throws Exception {
		Plan plan = new Plan();
		plan.shots.add(staticShot("sh1", 2000, 6000, 4000, "cut", 0, 70, 0));
		plan.shots.add(staticShot("sh2", 1000, 4000, 3000, "cut", 10, 70, 10));

		List<TimelinePart> parts = TimelineCompiler.compile(plan, 1.62);
		assertEquals(2, parts.size());

		assertEquals(0, parts.get(0).index());
		assertEquals(40, parts.get(0).replayStartTick());
		assertEquals(120, parts.get(0).replayEndTick());
		assertEquals(0L, parts.get(0).videoStartMs());
		assertEquals(80, parts.get(0).videoLengthTicks());

		assertEquals(1, parts.get(1).index());
		assertEquals(20, parts.get(1).replayStartTick());
		assertEquals(80, parts.get(1).replayEndTick());
		assertEquals(4000L, parts.get(1).videoStartMs());
		assertEquals(60, parts.get(1).videoLengthTicks());
	}

	@Test
	void splitsPartOnForwardGapInReplayTime() throws Exception {
		// Even a small 1-tick gap (3000 -> 3050) or a large gap (3000 -> 8000) must start a new part.
		Plan plan = new Plan();
		plan.shots.add(staticShot("sh1", 0, 3000, 3000, "cut", 0, 70, 0));
		plan.shots.add(staticShot("sh2", 3050, 5050, 2000, "cut", 10, 70, 10));
		plan.shots.add(staticShot("sh3", 10_000, 12_000, 2000, "cut", 20, 70, 20));

		List<TimelinePart> parts = TimelineCompiler.compile(plan, 1.62);
		assertEquals(3, parts.size());

		assertEquals(0, parts.get(0).replayStartTick());
		assertEquals(60, parts.get(0).replayEndTick());
		assertEquals(0L, parts.get(0).videoStartMs());
		assertEquals(List.of(new TimelapsePoint(0, 0), new TimelapsePoint(60, 60)), parts.get(0).timelapsePoints());

		assertEquals(61, parts.get(1).replayStartTick());
		assertEquals(101, parts.get(1).replayEndTick());
		assertEquals(3000L, parts.get(1).videoStartMs());
		assertEquals(List.of(new TimelapsePoint(61, 0), new TimelapsePoint(101, 40)), parts.get(1).timelapsePoints());

		assertEquals(200, parts.get(2).replayStartTick());
		assertEquals(240, parts.get(2).replayEndTick());
		assertEquals(5000L, parts.get(2).videoStartMs());
		assertEquals(List.of(new TimelapsePoint(200, 0), new TimelapsePoint(240, 40)), parts.get(2).timelapsePoints());
	}

	@Test
	void rejectsStandingStillAndBackwardReplayWithinShot() {
		Plan still = new Plan();
		still.shots.add(staticShot("sh1", 3000, 3000, 2000, "cut", 0, 70, 0));
		PlanCompiler.PlanException e1 = assertThrows(PlanCompiler.PlanException.class, () -> TimelineCompiler.compile(still, 1.62));
		assertTrue(e1.getMessage().contains("stand still") || e1.getMessage().contains("1 replay tick"), e1.getMessage());

		// Also rejects sub-tick replay span that rounds to 0 replay ticks (standing still after quantisation).
		Plan subTick = new Plan();
		subTick.shots.add(staticShot("sh1", 1000, 1020, 1000, "cut", 0, 70, 0));
		assertThrows(PlanCompiler.PlanException.class, () -> TimelineCompiler.compile(subTick, 1.62));

		// Rejects replay time running backwards inside a single shot.
		Plan backwards = new Plan();
		backwards.shots.add(staticShot("sh1", 5000, 3000, 2000, "cut", 0, 70, 0));
		PlanCompiler.PlanException e2 = assertThrows(PlanCompiler.PlanException.class, () -> TimelineCompiler.compile(backwards, 1.62));
		assertTrue(e2.getMessage().contains("backwards"), e2.getMessage());
	}

	@Test
	void splitsAtReplayChangeLookChangeAndEveryCut() throws Exception {
		Shot a = staticShot("sh1", 0, 2000, 2000, "cut", 0, 70, 0);
		a.fov = 70;
		Shot b = staticShot("sh2", 2000, 4000, 2000, "cut", 10, 70, 10);
		b.fov = 90;
		Shot c = staticShot("sh3", 4000, 6000, 2000, "cut", 20, 70, 20);
		c.fov = 90;
		c.replayId = "r2";

		Plan plan = new Plan();
		plan.shots.addAll(List.of(a, b, c));
		List<TimelinePart> parts = TimelineCompiler.compile(plan, 1.62);
		assertEquals(3, parts.size());
		assertEquals(List.of(new FovPoint(0, 70f, Interp.HOLD)), parts.get(0).fovPoints());
		assertEquals(List.of(new FovPoint(40, 90f, Interp.HOLD)), parts.get(1).fovPoints());
		assertEquals("r2", parts.get(2).replayId());

		// everyCut = true splits even continuous same-look same-replay cuts.
		Plan continuous = new Plan();
		continuous.shots.add(staticShot("sh1", 0, 2000, 2000, "cut", 0, 70, 0));
		continuous.shots.add(staticShot("sh2", 2000, 4000, 2000, "cut", 10, 70, 10));
		assertEquals(1, TimelineCompiler.compile(continuous, 1.62, false).size());
		assertEquals(2, TimelineCompiler.compile(continuous, 1.62, true).size());
	}

	@Test
	void roundingHasNoDriftAcrossManyShotsAndParts() throws Exception {
		// 10 shots with durations not divisible by 50 ms: alternating 1020 ms (20 ticks) and 1030 ms (21 ticks).
		// Mix continuous cuts (in-part) and forward gaps (split parts).
		Plan plan = new Plan();
		long expectedTotalTicks = 0;
		long replay = 0;
		for (int i = 0; i < 10; i++) {
			long dur = (i % 2 == 0) ? 1020 : 1030;
			long roundedTicks = Math.round(dur / 50.0);
			expectedTotalTicks += roundedTicks;
			if (i == 4 || i == 7) {
				replay += 1000; // force a part split via forward gap
			}
			plan.shots.add(staticShot("sh" + i, replay, replay + 1000, dur, "cut", i * 5, 70, 0));
			replay += 1000;
		}

		List<TimelinePart> parts = TimelineCompiler.compile(plan, 1.62);
		assertEquals(3, parts.size());

		long totalTicks = 0;
		long expectedStartMs = 0;
		for (TimelinePart part : parts) {
			assertEquals(expectedStartMs, part.videoStartMs(), "contiguous videoStartMs without drift");
			assertEquals(part.timelapsePoints().getLast().videoTick(), part.videoLengthTicks());
			totalTicks += part.videoLengthTicks();
			expectedStartMs = part.videoEndMs();
		}
		assertEquals(expectedTotalTicks, totalTicks, "total video ticks must equal exact sum of rounded shot lengths");
		assertEquals(expectedTotalTicks * 50L, parts.getLast().videoEndMs());
	}

	@Test
	void subtractsEyeHeightForFeetPosition() throws Exception {
		Plan plan = new Plan();
		plan.shots.add(staticShot("sh1", 0, 2000, 2000, "cut", 12.5, 71.62, -4.25));

		TimelinePart standard = TimelineCompiler.compile(plan, 1.62).getFirst();
		for (CameraPoint p : standard.cameraPoints()) {
			assertEquals(12.5, p.x(), 1e-9);
			assertEquals(70.0, p.y(), 1e-9);
			assertEquals(-4.25, p.z(), 1e-9);
		}

		TimelinePart custom = TimelineCompiler.compile(plan, 0.5).getFirst();
		for (CameraPoint p : custom.cameraPoints()) {
			assertEquals(71.12, p.y(), 1e-9);
		}
	}

	@Test
	void lastCameraKeyAndLastFovKeyAlwaysUseHold() throws Exception {
		Shot s = dolly("sh1", 0, 3000, 3000, "cut", 0, 20, 70);
		s.fov = 65;
		Plan plan = new Plan();
		plan.shots.add(s);

		TimelinePart part = TimelineCompiler.compile(plan, 1.62).getFirst();
		assertEquals(Interp.HOLD, part.cameraPoints().getLast().interp());
		assertEquals(1, part.fovPoints().size());
		assertEquals(0, part.fovPoints().getFirst().replayTick());
		assertEquals(65f, part.fovPoints().getFirst().fov(), 1e-6f);
		assertEquals(Interp.HOLD, part.fovPoints().getLast().interp());
	}

	@Test
	void validatesInvalidInputsWithClearMessages() {
		assertThrows(PlanCompiler.PlanException.class, () -> TimelineCompiler.compile(null, 1.62));
		assertThrows(PlanCompiler.PlanException.class, () -> TimelineCompiler.compile(new Plan(), 1.62));

		// Shot shorter than 1 video tick (20 ms rounds to 0 ticks).
		Plan shortVideo = new Plan();
		shortVideo.shots.add(customKeys("sh1", 0, 1000, 20, "cut", List.of(
				new CameraKey(0, 0, 70, 0, 0, 0, 0),
				new CameraKey(20, 1, 70, 0, 0, 0, 0)
		)));
		PlanCompiler.PlanException eShort = assertThrows(PlanCompiler.PlanException.class,
				() -> TimelineCompiler.compile(shortVideo, 1.62));
		assertTrue(eShort.getMessage().contains("1 video tick"), eShort.getMessage());

		// Replay ticks beyond 32-bit int range.
		Plan overflow = new Plan();
		long beyondIntMs = (long) Integer.MAX_VALUE * 50L + 100L;
		overflow.shots.add(staticShot("sh1", beyondIntMs, beyondIntMs + 1000, 1000, "cut", 0, 70, 0));
		PlanCompiler.PlanException eOverflow = assertThrows(PlanCompiler.PlanException.class,
				() -> TimelineCompiler.compile(overflow, 1.62));
		assertTrue(eOverflow.getMessage().contains("32-bit tick range"), eOverflow.getMessage());

		// NaN coordinate.
		Plan nanPos = new Plan();
		nanPos.shots.add(customKeys("sh1", 0, 1000, 1000, "cut", List.of(
				new CameraKey(0, Double.NaN, 70, 0, 0, 0, 0),
				new CameraKey(1000, 1, 70, 0, 0, 0, 0)
		)));
		PlanCompiler.PlanException eNan = assertThrows(PlanCompiler.PlanException.class,
				() -> TimelineCompiler.compile(nanPos, 1.62));
		assertTrue(eNan.getMessage().contains("NaN") || eNan.getMessage().contains("non-finite"), eNan.getMessage());

		// Infinite yaw must fail cleanly before yaw unwrapping.
		Plan infYaw = new Plan();
		infYaw.shots.add(customKeys("sh1", 0, 1000, 1000, "cut", List.of(
				new CameraKey(0, 0, 70, 0, 0, 0, 0),
				new CameraKey(1000, 1, 70, 0, Float.POSITIVE_INFINITY, 0, 0)
		)));
		assertThrows(PlanCompiler.PlanException.class, () -> TimelineCompiler.compile(infYaw, 1.62));

		// NaN eyeHeight.
		Plan valid = new Plan();
		valid.shots.add(staticShot("sh1", 0, 1000, 1000, "cut", 0, 70, 0));
		assertThrows(PlanCompiler.PlanException.class, () -> TimelineCompiler.compile(valid, Double.NaN));
		assertThrows(PlanCompiler.PlanException.class, () -> TimelineCompiler.compile(valid, -1.0));

		// Invalid FOV.
		Plan badFov = new Plan();
		Shot fovShot = staticShot("sh1", 0, 1000, 1000, "cut", 0, 70, 0);
		fovShot.fov = 180;
		badFov.shots.add(fovShot);
		assertThrows(PlanCompiler.PlanException.class, () -> TimelineCompiler.compile(badFov, 1.62));
	}

	@Test
	void compilationIsDeterministic() throws Exception {
		Plan plan = new Plan();
		plan.shots.add(dolly("sh1", 0, 2000, 2000, "cut", 0, 10, 70));
		plan.shots.add(dolly("sh2", 2000, 3000, 4000, "cut", 20, 30, 75));
		plan.shots.add(dolly("sh3", 8000, 12_000, 2000, "cut", 0, 5, 68));

		List<TimelinePart> first = TimelineCompiler.compile(plan, 1.62);
		List<TimelinePart> second = TimelineCompiler.compile(plan, 1.62);
		assertEquals(first, second);
	}
}
