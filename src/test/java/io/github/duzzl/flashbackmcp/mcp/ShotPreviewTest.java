package io.github.duzzl.flashbackmcp.mcp;

import io.github.duzzl.flashbackmcp.timeline.TimelineCompiler;
import io.github.duzzl.flashbackmcp.timeline.TimelinePart;
import io.github.duzzl.replaycore.check.Actors;
import io.github.duzzl.replaycore.check.ShotChecks;
import io.github.duzzl.replaycore.shots.CameraKey;
import io.github.duzzl.replaycore.shots.Plan;
import io.github.duzzl.replaycore.shots.Shot;
import io.github.duzzl.replaycore.shots.ShotMath;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure helpers behind collision checks, previews and plan video times. */
class ShotPreviewTest {
	private static final ShotMath.ActorPaths NO_ACTORS = Actors.paths(null);

	private static Shot dolly(String id, long replayStartMs, long replayEndMs, long durationMs, String transition) {
		Shot s = new Shot();
		s.id = id;
		s.replayId = "r1";
		s.type = "dolly";
		s.transition = transition;
		s.replayStartMs = replayStartMs;
		s.replayEndMs = replayEndMs;
		s.durationMs = durationMs;
		s.from = new double[]{0, 70, 0};
		s.to = new double[]{30, 70, 0};
		s.lookAt = new double[]{15, 64, 20};
		s.keys = ShotMath.keys(s, NO_ACTORS);
		return s;
	}

	private static List<Integer> ticks(List<PartFrames.PreviewFrame> frames) {
		return frames.stream().map(PartFrames.PreviewFrame::replayTick).toList();
	}

	@Test
	void poseIsInterpolatedBetweenKeysAndClampedOutside() {
		List<CameraKey> keys = List.of(new CameraKey(1000, 0, 60, 0, 170, 0, 0), new CameraKey(2000, 10, 70, -20, 190, -30, 4));
		CameraKey middle = ShotChecks.poseAt(keys, 1500);
		assertEquals(5, middle.x(), 1e-9);
		assertEquals(65, middle.y(), 1e-9);
		assertEquals(-10, middle.z(), 1e-9);
		// Yaw is already unwrapped in compiled keys, so 170 -> 190 passes through 180, not through 0.
		assertEquals(180, middle.yaw(), 1e-4);
		assertEquals(-15, middle.pitch(), 1e-4);
		assertEquals(2, middle.roll(), 1e-4);
		assertEquals(0, ShotChecks.poseAt(keys, 0).x(), 1e-9);
		assertEquals(10, ShotChecks.poseAt(keys, 5000).x(), 1e-9);
		assertEquals(5000, ShotChecks.poseAt(keys, 5000).timeMs());
		assertNull(ShotChecks.poseAt(List.of(), 0));
	}

	@Test
	void videoTicksRoundHalfUpLikeTheTimelineCompiler() {
		assertEquals(0, PartFrames.videoTicks(24));
		assertEquals(1, PartFrames.videoTicks(25));
		assertEquals(2, PartFrames.videoTicks(75));
		assertEquals(40, PartFrames.videoTicks(2010));
		assertEquals(41, PartFrames.videoTicks(2030));
	}

	@Test
	void lastFrameBeforeAContinuousCutStaysOnTheOutgoingShot() throws Exception {
		Plan plan = new Plan();
		Shot first = dolly("sh1", 1000, 3000, 2000, "cut");
		// Slow motion: 2 s of replay in 4 s of video, continuing at the cut tick (same export part).
		Shot second = dolly("sh2", 3000, 5000, 4000, "cut");
		plan.shots.add(first);
		plan.shots.add(second);
		List<TimelinePart> parts = TimelineCompiler.compile(plan);
		assertEquals(1, parts.size());
		TimelinePart part = parts.getFirst();

		// The cut is at replay tick 60, where the second shot's camera starts; the first shot ends one tick before.
		assertEquals(List.of(20, 40, 59), ticks(PartFrames.previewFrames(part, first, 3)));
		List<PartFrames.PreviewFrame> frames = PartFrames.previewFrames(part, second, 3);
		assertEquals(List.of(60, 80, 100), ticks(frames));
		assertEquals(List.of(0L, 2000L, 4000L), frames.stream().map(PartFrames.PreviewFrame::shotMs).toList());
		assertEquals(40, frames.getFirst().videoTick(), 1e-9);
		assertEquals(120, frames.getLast().videoTick(), 1e-9);
	}

	@Test
	void smoothTransitionsAreNotClamped() throws Exception {
		Plan plan = new Plan();
		Shot first = dolly("sh1", 1000, 3000, 2000, "cut");
		Shot second = dolly("sh2", 3000, 5000, 2000, "smooth");
		second.from = new double[]{30, 70, 0};
		second.to = new double[]{60, 70, 0};
		second.keys = ShotMath.keys(second, NO_ACTORS);
		plan.shots.add(first);
		plan.shots.add(second);
		TimelinePart part = TimelineCompiler.compile(plan).getFirst();
		assertEquals(List.of(20, 40, 60), ticks(PartFrames.previewFrames(part, first, 3)));
	}

	@Test
	void shotOutsideThePartHasNoFrames() throws Exception {
		Plan plan = new Plan();
		plan.shots.add(dolly("sh1", 1000, 3000, 2000, "cut"));
		TimelinePart part = TimelineCompiler.compile(plan).getFirst();
		assertNull(PartFrames.previewFrames(part, dolly("sh9", 1000, 3000, 2000, "cut"), 3));
	}

	@Test
	void videoStartsFollowFlashbackTicksAcrossParts() throws Exception {
		Plan plan = new Plan();
		// 2030 ms rounds to 41 ticks (2050 ms); the jump back in replay time starts a second part.
		plan.shots.add(dolly("sh1", 1000, 3000, 2030, "cut"));
		plan.shots.add(dolly("sh2", 500, 1500, 1000, "cut"));
		plan.shots.add(dolly("sh3", 1500, 2500, 1000, "cut"));
		List<TimelinePart> parts = TimelineCompiler.compile(plan);
		assertEquals(2, parts.size());
		Map<String, Long> starts = PartFrames.videoStarts(parts);
		assertEquals(0L, starts.get("sh1"));
		assertEquals(2050L, starts.get("sh2"));
		assertEquals(3050L, starts.get("sh3"));
		// The second part's frames sit in its own replay range.
		assertEquals(List.of(10, 20, 29), ticks(PartFrames.previewFrames(parts.get(1), plan.shots.get(1), 3)));
		assertEquals(List.of(30, 40, 50), ticks(PartFrames.previewFrames(parts.get(1), plan.shots.get(2), 3)));
	}

	@Test
	void viewWarningNamesTheWorstMoment() {
		assertNull(ShotChecks.viewWarning(List.of(0L, 250L), new double[]{0, 0.05}));
		String warning = ShotChecks.viewWarning(List.of(0L, 250L, 500L, 750L), new double[]{0, 0.2, 0.6, 0.1});
		assertTrue(warning.startsWith(ShotChecks.VIEW_WARNING), warning);
		assertTrue(warning.contains("up to 60%") && warning.contains("from 0.25 s to 0.50 s") && warning.contains("worst at 0.50 s"), warning);
	}
}
