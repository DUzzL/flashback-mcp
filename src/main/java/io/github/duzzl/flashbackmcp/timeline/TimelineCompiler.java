package io.github.duzzl.flashbackmcp.timeline;

import io.github.duzzl.replaycore.shots.CameraKey;
import io.github.duzzl.replaycore.shots.PathTools;
import io.github.duzzl.replaycore.shots.Plan;
import io.github.duzzl.replaycore.shots.PlanCompiler;
import io.github.duzzl.replaycore.shots.Shot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Compiles a video-time {@link Plan} into one or more Flashback {@link TimelinePart}s.
 * <p>
 * Flashback keys every keyframe by integer replay tick (20 ticks/s, 50 ms per tick) and maps replay time to
 * video time with a Timelapse track whose points must strictly increase on both axes. Therefore:
 * <ul>
 *     <li>Each shot's video length and replay boundaries are rounded to the nearest 50 ms tick; part and total
 *     video lengths are the exact sum of rounded shot lengths (no rounding or cut-gap drift).</li>
 *     <li>A shot whose replay span rounds to less than 1 tick or runs backwards is rejected with
 *     {@link PlanCompiler.PlanException}.</li>
 *     <li>Between shots, a replay change, look change ({@code hidePlayers}/{@code fov}), backward jump, or
 *     non-continuous forward gap starts a new {@link TimelinePart} (Flashback exports a contiguous replay range
 *     and cannot skip ticks in zero video time).</li>
 *     <li>Continuous hard cuts ({@code next.replayStartTick == prev.replayEndTick}) stay inside the same part:
 *     the outgoing shot's last camera key is clamped to {@code cutTick - 1} with {@link Interp#HOLD}, and the
 *     incoming shot starts cleanly on {@code cutTick}.</li>
 *     <li>Camera positions are converted from eye coordinates to feet coordinates by subtracting {@code eyeHeight}.
 *     When multiple camera keys round to the same replay tick, interior keys are thinned (keeping the one nearest
 *     to that tick's exact video time, while always keeping shot-first and shot-last keys) and a warning is recorded.</li>
 *     <li>The last camera key and last FOV key of each part receive {@link Interp#HOLD} so Flashback keeps
 *     applying them at and after the final keyframe tick.</li>
 * </ul>
 */
public final class TimelineCompiler {
	public static final int TICKS_PER_SECOND = 20;
	public static final int MS_PER_TICK = 1000 / TICKS_PER_SECOND;
	/** Standard standing Minecraft player eye height in blocks. */
	public static final double DEFAULT_EYE_HEIGHT = 1.62;

	private TimelineCompiler() {
	}

	/** Compiles the plan using {@link #DEFAULT_EYE_HEIGHT} and combining continuous cuts into one part. */
	public static List<TimelinePart> compile(Plan plan) throws PlanCompiler.PlanException {
		return compile(plan, DEFAULT_EYE_HEIGHT, false);
	}

	/** Compiles the plan with the given eye height, combining continuous cuts into one part. */
	public static List<TimelinePart> compile(Plan plan, double eyeHeight) throws PlanCompiler.PlanException {
		return compile(plan, eyeHeight, false);
	}

	/**
	 * Compiles the plan into Flashback export parts.
	 *
	 * @param plan      planned shots in video time
	 * @param eyeHeight eye height in blocks subtracted from camera Y to obtain Flashback feet coordinates
	 * @param everyCut  if true, starts a new part at every cut (for separate per-shot output files)
	 */
	public static List<TimelinePart> compile(Plan plan, double eyeHeight, boolean everyCut) throws PlanCompiler.PlanException {
		if (plan == null) {
			throw new PlanCompiler.PlanException("The plan must not be null.");
		}
		if (plan.shots == null) {
			throw new PlanCompiler.PlanException("The plan has no shots. Add shots with add_shot.");
		}
		if (!Double.isFinite(eyeHeight) || eyeHeight < 0) {
			throw new PlanCompiler.PlanException("Eye height must be finite and non-negative (got " + eyeHeight + ").");
		}
		for (Shot shot : plan.shots) {
			if (shot == null) {
				throw new PlanCompiler.PlanException("The plan contains a null shot.");
			}
			if (shot.keys != null) {
				validateKeyValues(shot, shotLabel(shot), eyeHeight);
			}
		}
		List<PlanCompiler.Segment> segments = PlanCompiler.segments(plan, everyCut);
		List<TimelinePart> parts = new ArrayList<>();
		long runningVideoTicks = 0;
		for (PlanCompiler.Segment segment : segments) {
			List<List<ShotTicks>> grouped = splitSegmentIntoParts(segment, eyeHeight);
			for (List<ShotTicks> partShots : grouped) {
				TimelinePart part = buildPart(parts.size(), partShots, runningVideoTicks * MS_PER_TICK, eyeHeight);
				parts.add(part);
				runningVideoTicks += part.videoLengthTicks();
			}
		}
		return List.copyOf(parts);
	}

	/**
	 * Evaluates the piecewise-linear Timelapse map {@code f(replayTick)} in part-relative video ticks.
	 * Values outside the range are clamped to the endpoints.
	 */
	public static double videoTickAt(List<TimelapsePoint> points, double replayTick) {
		if (points == null || points.size() < 2) {
			throw new IllegalArgumentException("Timelapse requires at least 2 points.");
		}
		if (!Double.isFinite(replayTick)) {
			throw new IllegalArgumentException("Replay tick must be finite.");
		}
		if (replayTick <= points.getFirst().replayTick()) {
			return points.getFirst().videoTick();
		}
		if (replayTick >= points.getLast().replayTick()) {
			return points.getLast().videoTick();
		}
		int low = 0;
		int high = points.size() - 1;
		while (low + 1 < high) {
			int mid = (low + high) >>> 1;
			if (points.get(mid).replayTick() <= replayTick) {
				low = mid;
			} else {
				high = mid;
			}
		}
		TimelapsePoint a = points.get(low);
		TimelapsePoint b = points.get(high);
		double frac = (replayTick - a.replayTick()) / (double) (b.replayTick() - a.replayTick());
		return a.videoTick() + frac * (b.videoTick() - a.videoTick());
	}

	/**
	 * Evaluates the inverse piecewise-linear Timelapse map {@code f^-1(videoTick)} in replay ticks.
	 * Values outside the range are clamped to the endpoints.
	 */
	public static double replayTickAt(List<TimelapsePoint> points, double videoTick) {
		if (points == null || points.size() < 2) {
			throw new IllegalArgumentException("Timelapse requires at least 2 points.");
		}
		if (!Double.isFinite(videoTick)) {
			throw new IllegalArgumentException("Video tick must be finite.");
		}
		if (videoTick <= points.getFirst().videoTick()) {
			return points.getFirst().replayTick();
		}
		if (videoTick >= points.getLast().videoTick()) {
			return points.getLast().replayTick();
		}
		int low = 0;
		int high = points.size() - 1;
		while (low + 1 < high) {
			int mid = (low + high) >>> 1;
			if (points.get(mid).videoTick() <= videoTick) {
				low = mid;
			} else {
				high = mid;
			}
		}
		TimelapsePoint a = points.get(low);
		TimelapsePoint b = points.get(high);
		double frac = (videoTick - a.videoTick()) / (double) (b.videoTick() - a.videoTick());
		return a.replayTick() + frac * (b.replayTick() - a.replayTick());
	}

	private static List<List<ShotTicks>> splitSegmentIntoParts(PlanCompiler.Segment segment, double eyeHeight)
			throws PlanCompiler.PlanException {
		List<List<ShotTicks>> groups = new ArrayList<>();
		List<ShotTicks> current = new ArrayList<>();
		ShotTicks prev = null;
		for (Shot shot : segment.shots()) {
			String id = shotLabel(shot);
			validateShot(shot, id, eyeHeight);
			int videoTicks = toTickChecked(shot.durationMs, "Shot " + id + " video duration");
			if (videoTicks < 1) {
				throw new PlanCompiler.PlanException("Shot " + id + " is shorter than 1 video tick (50 ms) after rounding ("
						+ shot.durationMs + " ms).");
			}
			boolean smooth = prev != null && "smooth".equals(shot.transition);
			int rawReplayStartTick = toTickChecked(shot.replayStartMs, "Shot " + id + " replay start");
			int replayEndTick = toTickChecked(shot.replayEndMs, "Shot " + id + " replay end");
			int replayStartTick;
			if (smooth) {
				// Match PlanCompiler's smooth-transition semantics: continue smoothly from the previous shot's end.
				replayStartTick = prev.replayEndTick();
				if (replayEndTick <= replayStartTick) {
					throw new PlanCompiler.PlanException("Shot " + id + " does not advance replay time by at least 1 tick past "
							+ shotLabel(prev.shot()) + " (replay tick " + replayStartTick + " to " + replayEndTick + ").");
				}
			} else {
				replayStartTick = rawReplayStartTick;
				if (shot.replayEndMs < shot.replayStartMs || replayEndTick < replayStartTick) {
					throw new PlanCompiler.PlanException("Shot " + id + " runs backwards in replay time ("
							+ formatSeconds(shot.replayStartMs) + " to " + formatSeconds(shot.replayEndMs)
							+ "); Flashback requires strictly increasing replay time within a shot.");
				}
				if (replayEndTick == replayStartTick) {
					throw new PlanCompiler.PlanException("Shot " + id + " spans less than 1 replay tick (50 ms) after rounding ("
							+ formatSeconds(shot.replayStartMs) + " to " + formatSeconds(shot.replayEndMs)
							+ "); replay time cannot stand still within a shot.");
				}
			}
			if (prev != null && !smooth
					&& (replayStartTick != prev.replayEndTick() || prev.replayEndTick() - prev.replayStartTick() < 2)) {
				// Backward jump (after tick rounding), non-continuous forward gap, or a 1-tick shot that
				// would have no separate tick for its pre-cut HOLD key: start a new export part.
				groups.add(current);
				current = new ArrayList<>();
			}
			ShotTicks entry = new ShotTicks(shot, replayStartTick, replayEndTick, videoTicks, smooth && !current.isEmpty());
			current.add(entry);
			prev = entry;
		}
		if (!current.isEmpty()) {
			groups.add(current);
		}
		return groups;
	}

	private static TimelinePart buildPart(int partIndex, List<ShotTicks> partShots, long videoStartMs, double eyeHeight)
			throws PlanCompiler.PlanException {
		int replayStartTick = partShots.getFirst().replayStartTick();
		int replayEndTick = partShots.getLast().replayEndTick();
		if (replayEndTick - replayStartTick < 1) {
			throw new PlanCompiler.PlanException("Part " + partIndex + " spans less than 1 replay tick.");
		}

		int count = partShots.size();
		int[] shotVideoStart = new int[count];
		long cumulativeVideoTicks = 0;
		List<TimelapsePoint> rawTimelapse = new ArrayList<>(count + 1);
		rawTimelapse.add(new TimelapsePoint(replayStartTick, 0));
		List<Long> cutTimesMs = new ArrayList<>();
		List<Shot> shots = new ArrayList<>(count);

		for (int i = 0; i < count; i++) {
			ShotTicks st = partShots.get(i);
			shots.add(st.shot());
			if (i > 0 && !st.smoothFromPrev()) {
				cutTimesMs.add(cumulativeVideoTicks * MS_PER_TICK);
			}
			shotVideoStart[i] = (int) cumulativeVideoTicks;
			cumulativeVideoTicks += st.videoTicks();
			if (cumulativeVideoTicks > Integer.MAX_VALUE) {
				throw new PlanCompiler.PlanException("Part " + partIndex + " video length exceeds Flashback's 32-bit tick range ("
						+ cumulativeVideoTicks + " ticks).");
			}
			rawTimelapse.add(new TimelapsePoint(st.replayEndTick(), (int) cumulativeVideoTicks));
		}

		int videoLengthTicks = (int) cumulativeVideoTicks;
		if (videoLengthTicks < 1) {
			throw new PlanCompiler.PlanException("Part " + partIndex + " is shorter than 1 video tick.");
		}
		List<TimelapsePoint> timelapsePoints = collapseCollinear(rawTimelapse);
		List<List<CameraKey>> unwrappedPerShot = unwrapYawBySmoothChains(partShots);

		TreeMap<Integer, PlacedKey> placedByTick = new TreeMap<>();
		Map<String, Integer> thinnedCounts = new LinkedHashMap<>();
		List<String> extraWarnings = new ArrayList<>();

		for (int i = 0; i < count; i++) {
			ShotTicks st = partShots.get(i);
			String id = shotLabel(st.shot());
			boolean isCutToNext = i + 1 < count && !partShots.get(i + 1).smoothFromPrev();
			boolean isSmoothToNext = i + 1 < count && partShots.get(i + 1).smoothFromPrev();
			boolean isLastInPart = i == count - 1;
			int maxTick = isCutToNext ? st.replayEndTick() - 1 : st.replayEndTick();

			List<CameraKey> activeKeys = unwrappedPerShot.get(i);
			for (int k = 0; k < activeKeys.size(); k++) {
				CameraKey key = activeKeys.get(k);
				boolean isShotFirst = k == 0;
				boolean isShotLast = !isSmoothToNext && k == activeKeys.size() - 1;
				boolean isAnchor = isShotFirst || isShotLast;
				boolean mustHold = isShotLast && (isCutToNext || isLastInPart);

				double frac = (double) key.timeMs() / st.shot().durationMs;
				double exactVideoTick = shotVideoStart[i] + frac * st.videoTicks();
				double exactReplayTick = replayTickAt(timelapsePoints, exactVideoTick);
				int targetTick = (int) Math.round(exactReplayTick);
				targetTick = Math.max(st.replayStartTick(), Math.min(maxTick, targetTick));
				double dist = Math.abs(exactVideoTick - videoTickAt(timelapsePoints, targetTick));

				PlacedKey candidate = new PlacedKey(id, targetTick, key.x(), key.y() - eyeHeight, key.z(),
						key.yaw(), key.pitch(), key.roll(), mustHold, isAnchor, dist);
				PlacedKey existing = placedByTick.get(targetTick);
				if (existing == null) {
					placedByTick.put(targetTick, candidate);
				} else if (existing.isAnchor() && candidate.isAnchor()) {
					// Two anchor keys of the same shot rounded to the same tick (e.g. hand-crafted keys close together).
					placedByTick.put(targetTick, existing.withHold(existing.mustHold() || candidate.mustHold()));
					extraWarnings.add("Shot " + id + ": start and end camera keys mapped to the same replay tick "
							+ targetTick + "; kept a single key.");
				} else if (existing.isAnchor()) {
					thinnedCounts.merge(candidate.shotId(), 1, Integer::sum);
				} else if (candidate.isAnchor()) {
					placedByTick.put(targetTick, candidate);
					thinnedCounts.merge(existing.shotId(), 1, Integer::sum);
				} else if (candidate.tickVideoDist() < existing.tickVideoDist()) {
					placedByTick.put(targetTick, candidate);
					thinnedCounts.merge(existing.shotId(), 1, Integer::sum);
				} else {
					thinnedCounts.merge(candidate.shotId(), 1, Integer::sum);
				}
			}
		}

		List<CameraPoint> cameraPoints = new ArrayList<>(placedByTick.size());
		int lastIdx = placedByTick.size() - 1;
		int idx = 0;
		for (PlacedKey pk : placedByTick.values()) {
			Interp interp = (pk.mustHold() || idx == lastIdx) ? Interp.HOLD : Interp.SMOOTH;
			cameraPoints.add(new CameraPoint(pk.replayTick(), pk.x(), pk.y(), pk.z(), pk.yaw(), pk.pitch(), pk.roll(), interp));
			idx++;
		}

		Integer fov = partShots.getFirst().shot().fov;
		List<FovPoint> fovPoints = fov == null
				? List.of()
				: List.of(new FovPoint(replayStartTick, fov.floatValue(), Interp.HOLD));

		List<String> warnings = new ArrayList<>(thinnedCounts.size() + extraWarnings.size());
		for (Map.Entry<String, Integer> entry : thinnedCounts.entrySet()) {
			int dropped = entry.getValue();
			warnings.add("Shot " + entry.getKey() + ": thinned " + dropped + " camera keyframe"
					+ (dropped == 1 ? "" : "s")
					+ " that mapped to the same replay tick (Flashback allows at most one camera keyframe per replay tick).");
		}
		warnings.addAll(extraWarnings);

		return new TimelinePart(
				partIndex,
				partShots.getFirst().shot().replayId,
				replayStartTick,
				replayEndTick,
				videoStartMs,
				videoLengthTicks,
				timelapsePoints,
				cameraPoints,
				fovPoints,
				cutTimesMs,
				shots,
				warnings
		);
	}

	/**
	 * Collects each shot's active keys (dropping the last key of a shot that transitions smoothly into the next,
	 * since the next shot's first key replaces it) and unwraps yaw continuously within each smooth chain.
	 */
	private static List<List<CameraKey>> unwrapYawBySmoothChains(List<ShotTicks> partShots) {
		int count = partShots.size();
		List<List<CameraKey>> result = new ArrayList<>(count);
		int i = 0;
		while (i < count) {
			int chainEnd = i;
			while (chainEnd + 1 < count && partShots.get(chainEnd + 1).smoothFromPrev()) {
				chainEnd++;
			}
			List<CameraKey> combined = new ArrayList<>();
			int[] sizes = new int[chainEnd - i + 1];
			for (int j = i; j <= chainEnd; j++) {
				List<CameraKey> keys = partShots.get(j).shot().keys;
				int take = (j < chainEnd) ? keys.size() - 1 : keys.size();
				sizes[j - i] = take;
				for (int k = 0; k < take; k++) {
					combined.add(keys.get(k));
				}
			}
			List<CameraKey> unwrapped = PathTools.unwrapYaw(combined);
			int offset = 0;
			for (int j = i; j <= chainEnd; j++) {
				int size = sizes[j - i];
				result.add(unwrapped.subList(offset, offset + size));
				offset += size;
			}
			i = chainEnd + 1;
		}
		return result;
	}

	/** Removes redundant interior Timelapse points whose slope matches the adjacent segment exactly. */
	private static List<TimelapsePoint> collapseCollinear(List<TimelapsePoint> raw) {
		if (raw.size() <= 2) {
			return raw;
		}
		List<TimelapsePoint> collapsed = new ArrayList<>(raw.size());
		collapsed.add(raw.getFirst());
		for (int i = 1; i < raw.size() - 1; i++) {
			TimelapsePoint prev = collapsed.getLast();
			TimelapsePoint curr = raw.get(i);
			TimelapsePoint next = raw.get(i + 1);
			long dr1 = (long) curr.replayTick() - prev.replayTick();
			long dv1 = (long) curr.videoTick() - prev.videoTick();
			long dr2 = (long) next.replayTick() - curr.replayTick();
			long dv2 = (long) next.videoTick() - curr.videoTick();
			if (dr1 * dv2 != dr2 * dv1) {
				collapsed.add(curr);
			}
		}
		collapsed.add(raw.getLast());
		return collapsed;
	}

	private static void validateKeyValues(Shot shot, String id, double eyeHeight) throws PlanCompiler.PlanException {
		for (CameraKey key : shot.keys) {
			if (key == null) {
				throw new PlanCompiler.PlanException("Shot " + id + " contains a null camera key.");
			}
			if (!Double.isFinite(key.x()) || !Double.isFinite(key.y()) || !Double.isFinite(key.z())
					|| !Double.isFinite(key.y() - eyeHeight)
					|| !Float.isFinite(key.yaw()) || !Float.isFinite(key.pitch()) || !Float.isFinite(key.roll())) {
				throw new PlanCompiler.PlanException("Shot " + id + " contains a non-finite (NaN or infinite) camera coordinate or angle.");
			}
		}
	}

	private static void validateShot(Shot shot, String id, double eyeHeight) throws PlanCompiler.PlanException {
		if (shot.durationMs <= 0) {
			throw new PlanCompiler.PlanException("Shot " + id + " must have a positive video duration (" + shot.durationMs + " ms).");
		}
		if (shot.fov != null && (shot.fov <= 0 || shot.fov >= 180)) {
			throw new PlanCompiler.PlanException("Shot " + id + " has an invalid FOV (" + shot.fov
					+ "); FOV must be between 1 and 179 degrees.");
		}
		validateKeyValues(shot, id, eyeHeight);
		for (CameraKey key : shot.keys) {
			if (key.timeMs() < 0 || key.timeMs() > shot.durationMs) {
				throw new PlanCompiler.PlanException("Shot " + id + " has a camera key at " + key.timeMs()
						+ " ms outside its duration (0.." + shot.durationMs + " ms).");
			}
		}
	}

	static int toTickChecked(long ms, String label) throws PlanCompiler.PlanException {
		if (ms < 0) {
			throw new PlanCompiler.PlanException(label + " must not be negative (" + ms + " ms).");
		}
		long ticks = ms / MS_PER_TICK + ((ms % MS_PER_TICK) * 2 >= MS_PER_TICK ? 1 : 0);
		if (ticks > Integer.MAX_VALUE) {
			throw new PlanCompiler.PlanException(label + " exceeds Flashback's 32-bit tick range (" + ticks + " ticks).");
		}
		return (int) ticks;
	}

	private static String shotLabel(Shot shot) {
		return shot.id != null ? shot.id : "<unnamed>";
	}

	private static String formatSeconds(long ms) {
		return String.format(Locale.ROOT, "%.3f s", ms / 1000.0);
	}

	private record ShotTicks(Shot shot, int replayStartTick, int replayEndTick, int videoTicks, boolean smoothFromPrev) {
	}

	private record PlacedKey(
			String shotId,
			int replayTick,
			double x,
			double y,
			double z,
			float yaw,
			float pitch,
			float roll,
			boolean mustHold,
			boolean isAnchor,
			double tickVideoDist
	) {
		PlacedKey withHold(boolean hold) {
			return new PlacedKey(shotId, replayTick, x, y, z, yaw, pitch, roll, hold, isAnchor, tickVideoDist);
		}
	}
}
