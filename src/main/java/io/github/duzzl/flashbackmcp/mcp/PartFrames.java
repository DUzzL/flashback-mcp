package io.github.duzzl.flashbackmcp.mcp;

import io.github.duzzl.flashbackmcp.timeline.TimelineCompiler;
import io.github.duzzl.flashbackmcp.timeline.TimelinePart;
import io.github.duzzl.replaycore.shots.Shot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Where shots and their preview frames lie inside compiled Flashback parts, which count in 50 ms ticks. */
final class PartFrames {
	private PartFrames() {
	}

	/** Video ticks of a duration, rounded like {@link TimelineCompiler} rounds shot lengths (half up). */
	static long videoTicks(long ms) {
		long tick = TimelineCompiler.MS_PER_TICK;
		return ms / tick + ((ms % tick) * 2 >= tick ? 1 : 0);
	}

	/**
	 * One preview frame of a shot inside its compiled part.
	 *
	 * @param shotMs     time in the shot (video ms from its start)
	 * @param videoTick  part-relative video tick
	 * @param replayTick replay tick to render with the part's keyframes
	 */
	record PreviewFrame(long shotMs, double videoTick, int replayTick) {
	}

	/**
	 * Frames evenly spread over a shot from its first to its last moment, as replay ticks of the part it was compiled
	 * into. At a cut to the next shot of the same part, the outgoing shot's last camera key sits one tick before the
	 * cut and the next shot starts on the cut tick, so the last frame is kept one tick before the cut.
	 *
	 * @return null if the shot is not in the part
	 */
	static List<PreviewFrame> previewFrames(TimelinePart part, Shot shot, int frames) {
		List<Shot> shots = part.shots();
		int index = -1;
		long offset = 0;
		for (int i = 0; i < shots.size(); i++) {
			if (shots.get(i).id != null && shots.get(i).id.equals(shot.id)) {
				index = i;
				break;
			}
			offset += videoTicks(shots.get(i).durationMs);
		}
		if (index < 0) {
			return null;
		}
		long length = videoTicks(shot.durationMs);
		int first = (int) Math.round(part.replayTickAt(offset));
		int last = (int) Math.round(part.replayTickAt(offset + length));
		boolean cutAfter = index + 1 < shots.size() && !"smooth".equals(shots.get(index + 1).transition);
		int max = Math.max(first, cutAfter ? last - 1 : last);
		List<PreviewFrame> result = new ArrayList<>(frames);
		for (int i = 0; i < frames; i++) {
			double share = frames == 1 ? 0 : (double) i / (frames - 1);
			double videoTick = offset + length * share;
			int replayTick = (int) Math.round(part.replayTickAt(videoTick));
			replayTick = Math.max(first, Math.min(max, replayTick));
			result.add(new PreviewFrame(Math.round(shot.durationMs * share), videoTick, replayTick));
		}
		return result;
	}

	/** Video start time (ms) of every shot in the joined video of these parts, as Flashback exports them. */
	static Map<String, Long> videoStarts(List<TimelinePart> parts) {
		Map<String, Long> starts = new LinkedHashMap<>();
		for (TimelinePart part : parts) {
			long ticks = 0;
			for (Shot shot : part.shots()) {
				starts.put(shot.id, part.videoStartMs() + ticks * TimelineCompiler.MS_PER_TICK);
				ticks += videoTicks(shot.durationMs);
			}
		}
		return starts;
	}
}
