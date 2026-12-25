package io.github.duzzl.flashbackmcp.timeline;

import io.github.duzzl.replaycore.shots.Shot;

import java.util.List;

/**
 * One contiguous Flashback export job produced by {@link TimelineCompiler}.
 * All shots inside a part belong to the same replay, share the same look ({@code hidePlayers}, {@code fov}),
 * and advance replay time continuously without backward jumps or forward gaps.
 *
 * @param index            0-based index of this part in the compiled plan
 * @param replayId         working copy replay ID (may be null if the plan's shots do not specify one)
 * @param replayStartTick  inclusive Flashback export start tick
 * @param replayEndTick    Flashback export end tick (strictly greater than {@code replayStartTick})
 * @param videoStartMs     start time of this part in the final concatenated video, in milliseconds
 * @param videoLengthTicks duration of this part in video ticks (50 ms per tick), equal to the sum of rounded shot lengths
 * @param timelapsePoints  strictly increasing (replayTick -> videoTick) pairs from {@code (replayStartTick, 0)} to {@code (replayEndTick, videoLengthTicks)}
 * @param cameraPoints     strictly increasing camera keyframes in feet coordinates; pre-cut keys and the last key use {@link Interp#HOLD}
 * @param fovPoints        optional FOV keyframes (empty if shots leave FOV unspecified); the last key uses {@link Interp#HOLD}
 * @param cutTimesMs       part-relative video timestamps (ms) of hard cuts within this part
 * @param shots            the shots compiled into this part, in plan order
 * @param warnings         human-readable warnings (for example, thinned camera keyframes)
 */
public record TimelinePart(
		int index,
		String replayId,
		int replayStartTick,
		int replayEndTick,
		long videoStartMs,
		int videoLengthTicks,
		List<TimelapsePoint> timelapsePoints,
		List<CameraPoint> cameraPoints,
		List<FovPoint> fovPoints,
		List<Long> cutTimesMs,
		List<Shot> shots,
		List<String> warnings
) {
	public TimelinePart {
		timelapsePoints = List.copyOf(timelapsePoints);
		cameraPoints = List.copyOf(cameraPoints);
		fovPoints = List.copyOf(fovPoints);
		cutTimesMs = List.copyOf(cutTimesMs);
		shots = List.copyOf(shots);
		warnings = List.copyOf(warnings);
	}

	/** Duration of this part in video milliseconds. */
	public long videoLengthMs() {
		return (long) videoLengthTicks * TimelineCompiler.MS_PER_TICK;
	}

	/** End time of this part in the final concatenated video, in milliseconds. */
	public long videoEndMs() {
		return videoStartMs + videoLengthMs();
	}

	/** Per-part player-hiding override shared by all shots in this part, or null if unspecified. */
	public Boolean hidePlayers() {
		return shots.isEmpty() ? null : shots.getFirst().hidePlayers;
	}

	/** Evaluates the piecewise-linear Timelapse map {@code f(replayTick)} in part-relative video ticks. */
	public double videoTickAt(double replayTick) {
		return TimelineCompiler.videoTickAt(timelapsePoints, replayTick);
	}

	/** Evaluates the inverse Timelapse map {@code f^-1(videoTick)} in replay ticks. */
	public double replayTickAt(double videoTick) {
		return TimelineCompiler.replayTickAt(timelapsePoints, videoTick);
	}
}
