package io.github.duzzl.flashbackmcp.analysis;

import io.github.duzzl.replaycore.analysis.AnalysisPaths;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Finds spatio-temporal action hotspots in a {@link ReplayAnalysis} by clustering moving non-player entities,
 * sound bursts, and (optionally non-recorder) players. Pure Java, deterministic, bounded.
 */
public final class HotspotFinder {
	private static final double MIN_STEP_BLOCKS = 0.25;
	private static final double MAX_ENTITY_STEP_WEIGHT = 10.0;
	private static final double SOUND_WEIGHT = 0.6;
	private static final double MATCHED_SOUND_WEIGHT = 0.9;
	private static final double PLAYER_STEP_FACTOR = 0.8;
	private static final double MAX_PLAYER_STEP_WEIGHT = 6.0;
	private static final int MAX_DOMINANT_ENTITIES = 5;
	private static final int MAX_DOMINANT_SOUNDS = 5;

	public record Query(int fromMs, int toMs, boolean excludeRecorder, List<String> entityTypes,
						List<String> soundContains, double bucketSeconds, double clusterRadius, int limit) {
		public static Query defaults(ReplayAnalysis analysis) {
			return new Query(0, analysis.durationMs, true, List.of(), List.of(), 2.0, 12.0, 15);
		}
	}

	public record DominantEntity(String actorId, Integer entityId, String entityType, String name,
								 double movedBlocks, boolean isPlayer) {
	}

	public record DominantSound(String soundId, int count) {
	}

	public record Hotspot(int startMs, int endMs, double[] center, double radius, double score,
						  List<DominantEntity> dominantEntities, List<DominantSound> dominantSounds,
						  Double distanceFromRecorder) {
	}

	private record Signal(int timeMs, double x, double y, double z, double weight,
						  String entityKey, Integer entityId, String entityType, String entityName,
						  boolean isPlayer, double moved, String soundId) {
	}

	private record CellKey(int x, int y, int z) {
	}

	/** 3D spatial hash with cell size equal to the clustering radius so neighbor queries inspect at most 27 cells. */
	private static final class SpatialGrid {
		private final double cellSize;
		private final Map<CellKey, List<Cluster>> cells = new HashMap<>();

		SpatialGrid(double cellSize) {
			this.cellSize = cellSize;
		}

		private CellKey keyOf(double x, double y, double z) {
			return new CellKey(
					(int) Math.floor(x / cellSize),
					(int) Math.floor(y / cellSize),
					(int) Math.floor(z / cellSize));
		}

		void add(Cluster cluster) {
			CellKey key = keyOf(cluster.cx(), cluster.cy(), cluster.cz());
			cluster.cell = key;
			cells.computeIfAbsent(key, k -> new ArrayList<>()).add(cluster);
		}

		void updatePosition(Cluster cluster) {
			CellKey next = keyOf(cluster.cx(), cluster.cy(), cluster.cz());
			if (next.equals(cluster.cell)) {
				return;
			}
			remove(cluster);
			cluster.cell = next;
			cells.computeIfAbsent(next, k -> new ArrayList<>()).add(cluster);
		}

		void remove(Cluster cluster) {
			if (cluster.cell == null) {
				return;
			}
			List<Cluster> list = cells.get(cluster.cell);
			if (list != null) {
				list.remove(cluster);
				if (list.isEmpty()) {
					cells.remove(cluster.cell);
				}
			}
			cluster.cell = null;
		}

		Cluster findNearest(double x, double y, double z, double maxDistSq) {
			int cx = (int) Math.floor(x / cellSize);
			int cy = (int) Math.floor(y / cellSize);
			int cz = (int) Math.floor(z / cellSize);
			Cluster best = null;
			double bestDistSq = maxDistSq;
			for (int dx = -1; dx <= 1; dx++) {
				for (int dy = -1; dy <= 1; dy++) {
					for (int dz = -1; dz <= 1; dz++) {
						List<Cluster> candidates = cells.get(new CellKey(cx + dx, cy + dy, cz + dz));
						if (candidates == null) {
							continue;
						}
						for (Cluster c : candidates) {
							double ddx = c.cx() - x;
							double ddy = c.cy() - y;
							double ddz = c.cz() - z;
							double d2 = ddx * ddx + ddy * ddy + ddz * ddz;
							if (d2 < bestDistSq || (d2 == bestDistSq && (best == null || c.seqId < best.seqId))) {
								bestDistSq = d2;
								best = c;
							}
						}
					}
				}
			}
			return best;
		}
	}

	private static final class Bucket {
		final List<Cluster> clusters = new ArrayList<>();
		final SpatialGrid grid;

		Bucket(double radius) {
			this.grid = new SpatialGrid(radius);
		}
	}

	private static final class Cluster {
		final int seqId;
		CellKey cell;
		int startMs;

		Cluster(int seqId) {
			this.seqId = seqId;
		}
		int endMs;
		double wx;
		double wy;
		double wz;
		double weightSum;
		double score;
		boolean hasEntityMotion;
		boolean hasSound;
		boolean hasPlayer;
		final List<double[]> points = new ArrayList<>();
		final Map<String, EntityAccum> entities = new HashMap<>();
		final Map<String, Integer> sounds = new HashMap<>();

		void add(Signal s) {
			if (points.isEmpty()) {
				startMs = s.timeMs;
				endMs = s.timeMs;
			} else {
				startMs = Math.min(startMs, s.timeMs);
				endMs = Math.max(endMs, s.timeMs);
			}
			wx += s.x * s.weight;
			wy += s.y * s.weight;
			wz += s.z * s.weight;
			weightSum += s.weight;
			score += s.weight;
			if (points.size() < 2048) {
				points.add(new double[]{s.x, s.y, s.z});
			}
			if (s.entityKey != null) {
				if (s.isPlayer) {
					hasPlayer = true;
				} else {
					hasEntityMotion = true;
				}
				EntityAccum acc = entities.computeIfAbsent(s.entityKey,
						k -> new EntityAccum(s.entityKey, s.entityId, s.entityType, s.entityName, s.isPlayer));
				acc.moved += s.moved;
				acc.weight += s.weight;
			}
			if (s.soundId != null) {
				hasSound = true;
				sounds.merge(s.soundId, 1, Integer::sum);
			}
		}

		double cx() {
			return weightSum <= 0 ? 0 : wx / weightSum;
		}

		double cy() {
			return weightSum <= 0 ? 0 : wy / weightSum;
		}

		double cz() {
			return weightSum <= 0 ? 0 : wz / weightSum;
		}

		void merge(Cluster other) {
			startMs = Math.min(startMs, other.startMs);
			endMs = Math.max(endMs, other.endMs);
			wx += other.wx;
			wy += other.wy;
			wz += other.wz;
			weightSum += other.weightSum;
			score += other.score;
			hasEntityMotion |= other.hasEntityMotion;
			hasSound |= other.hasSound;
			hasPlayer |= other.hasPlayer;
			for (double[] p : other.points) {
				if (points.size() >= 2048) {
					break;
				}
				points.add(p);
			}
			for (EntityAccum acc : other.entities.values()) {
				EntityAccum target = entities.computeIfAbsent(acc.actorId,
						k -> new EntityAccum(acc.actorId, acc.entityId, acc.entityType, acc.name, acc.isPlayer));
				target.moved += acc.moved;
				target.weight += acc.weight;
			}
			other.sounds.forEach((id, count) -> sounds.merge(id, count, Integer::sum));
		}
	}

	private static final class EntityAccum {
		final String actorId;
		final Integer entityId;
		final String entityType;
		final String name;
		final boolean isPlayer;
		double moved;
		double weight;

		EntityAccum(String actorId, Integer entityId, String entityType, String name, boolean isPlayer) {
			this.actorId = actorId;
			this.entityId = entityId;
			this.entityType = entityType;
			this.name = name;
			this.isPlayer = isPlayer;
		}
	}

	private HotspotFinder() {
	}

	public static List<Hotspot> find(ReplayAnalysis analysis, Query query) {
		if (analysis == null || query.limit <= 0) {
			return List.of();
		}
		int bucketMs = Math.max(500, (int) Math.round(query.bucketSeconds * 1000.0));
		double radius = Math.max(2.0, query.clusterRadius);
		List<String> entityFilters = lowercase(query.entityTypes);
		List<String> soundFilters = lowercase(query.soundContains);
		String recorderUuid = analysis.recordingPlayerUuid;

		// Bucket index -> spatial clusters + 3D spatial hash within that bucket.
		Map<Integer, Bucket> byBucket = new HashMap<>();
		int[] nextSeqId = {0};

		// 1. Moving non-player entities
		for (ReplayAnalysis.EntityTrack track : analysis.entityPaths) {
			if (!entityFilters.isEmpty() && !matchesAny(track.type, entityFilters)) {
				continue;
			}
			List<double[]> samples = track.samples;
			if (samples == null || samples.size() < 2) {
				continue;
			}
			for (int i = 1; i < samples.size(); i++) {
				double[] a = samples.get(i - 1);
				double[] b = samples.get(i);
				int tMid = (int) Math.round((a[0] + b[0]) / 2.0);
				if (tMid < query.fromMs || tMid > query.toMs) {
					continue;
				}
				if (!AnalysisPaths.samePresenceInterval(track.presence, a[0], b[0])) {
					continue;
				}
				double dist = Math.sqrt(Math.pow(b[1] - a[1], 2) + Math.pow(b[2] - a[2], 2) + Math.pow(b[3] - a[3], 2));
				if (dist < MIN_STEP_BLOCKS) {
					continue;
				}
				double weight = Math.min(MAX_ENTITY_STEP_WEIGHT, dist);
				addSignal(byBucket, bucketMs, radius, nextSeqId, new Signal(
						tMid, (a[1] + b[1]) / 2.0, (a[2] + b[2]) / 2.0, (a[3] + b[3]) / 2.0, weight,
						track.actorId, track.entityId, track.type, track.name, false, dist, null));
			}
		}

		// 2. Sound bursts (positioned sounds, excluding recorder's own entity sounds when excludeRecorder)
		for (ReplayAnalysis.Event sound : analysis.sounds) {
			if (sound.timeMs < query.fromMs || sound.timeMs > query.toMs || sound.x == null) {
				continue;
			}
			if (query.excludeRecorder && recorderUuid != null && recorderUuid.equals(sound.actor)) {
				continue;
			}
			String soundId = sound.detail == null ? "unknown" : sound.detail;
			if (!soundFilters.isEmpty() && !matchesAny(soundId, soundFilters)) {
				continue;
			}
			double weight = soundFilters.isEmpty() ? SOUND_WEIGHT : MATCHED_SOUND_WEIGHT;
			addSignal(byBucket, bucketMs, radius, nextSeqId, new Signal(
					sound.timeMs, sound.x, sound.y, sound.z, weight,
					null, null, null, null, false, 0, soundId));
		}

		// 3. Non-recorder players (or all players when excludeRecorder is false)
		boolean playersAllowed = entityFilters.isEmpty() || matchesAny("minecraft:player", entityFilters);
		if (playersAllowed) {
			for (ReplayAnalysis.Player player : analysis.players) {
				if (query.excludeRecorder && recorderUuid != null && recorderUuid.equals(player.uuid)) {
					continue;
				}
				List<double[]> path = analysis.playerPaths.get(player.uuid);
				if (path == null || path.size() < 2) {
					continue;
				}
				for (int i = 1; i < path.size(); i++) {
					double[] a = path.get(i - 1);
					double[] b = path.get(i);
					int tMid = (int) Math.round((a[0] + b[0]) / 2.0);
					if (tMid < query.fromMs || tMid > query.toMs) {
						continue;
					}
					if (!AnalysisPaths.samePresenceInterval(player.presence, a[0], b[0])) {
						continue;
					}
					double dist = Math.sqrt(Math.pow(b[1] - a[1], 2) + Math.pow(b[2] - a[2], 2) + Math.pow(b[3] - a[3], 2));
					if (dist < MIN_STEP_BLOCKS) {
						continue;
					}
					double weight = Math.min(MAX_PLAYER_STEP_WEIGHT, dist * PLAYER_STEP_FACTOR);
					addSignal(byBucket, bucketMs, radius, nextSeqId, new Signal(
							tMid, (a[1] + b[1]) / 2.0, (a[2] + b[2]) / 2.0, (a[3] + b[3]) / 2.0, weight,
							player.uuid, null, "minecraft:player", player.name, true, dist, null));
				}
			}
		}

		if (byBucket.isEmpty()) {
			return List.of();
		}

		// Merge adjacent time buckets when centroids are within 1.5 * radius
		List<Integer> bucketKeys = new ArrayList<>(byBucket.keySet());
		bucketKeys.sort(Integer::compareTo);
		double mergeRadius = radius * 1.5;
		double mergeDistSq = mergeRadius * mergeRadius;
		SpatialGrid activeGrid = new SpatialGrid(mergeRadius);
		List<Cluster> active = new ArrayList<>();
		List<Cluster> finished = new ArrayList<>();

		for (int bucket : bucketKeys) {
			int bucketStartMs = bucket * bucketMs;
			// Retire clusters whose end is older than one bucket before this bucket
			List<Cluster> stillActive = new ArrayList<>();
			for (Cluster c : active) {
				if (bucketStartMs - c.endMs > bucketMs) {
					activeGrid.remove(c);
					finished.add(c);
				} else {
					stillActive.add(c);
				}
			}
			active = stillActive;

			for (Cluster incoming : byBucket.get(bucket).clusters) {
				Cluster best = activeGrid.findNearest(incoming.cx(), incoming.cy(), incoming.cz(), mergeDistSq);
				if (best != null) {
					best.merge(incoming);
					activeGrid.updatePosition(best);
				} else {
					incoming.cell = null;
					active.add(incoming);
					activeGrid.add(incoming);
				}
			}
		}
		finished.addAll(active);

		record ScoredCluster(Cluster cluster, double score) {
		}
		List<ScoredCluster> scored = new ArrayList<>(finished.size());
		for (Cluster c : finished) {
			int signalKinds = (c.hasEntityMotion ? 1 : 0) + (c.hasSound ? 1 : 0) + (c.hasPlayer ? 1 : 0);
			double diversityBoost = 1.0 + 0.2 * Math.max(0, signalKinds - 1);
			double score = round2(c.score * diversityBoost);
			scored.add(new ScoredCluster(c, score));
		}

		scored.sort(Comparator.comparingDouble(ScoredCluster::score).reversed()
				.thenComparingInt(sc -> sc.cluster().startMs));

		int keep = Math.min(query.limit, scored.size());
		List<Hotspot> result = new ArrayList<>(keep);
		for (int i = 0; i < keep; i++) {
			ScoredCluster sc = scored.get(i);
			Cluster c = sc.cluster();
			double cx = round2(c.cx());
			double cy = round2(c.cy());
			double cz = round2(c.cz());
			double maxR = 1.0;
			for (double[] p : c.points) {
				double d = Math.sqrt(Math.pow(p[0] - cx, 2) + Math.pow(p[1] - cy, 2) + Math.pow(p[2] - cz, 2));
				if (d > maxR) {
					maxR = d;
				}
			}

			List<DominantEntity> domEntities = c.entities.values().stream()
					.sorted(Comparator.comparingDouble((EntityAccum e) -> e.weight).reversed()
							.thenComparing(e -> e.actorId))
					.limit(MAX_DOMINANT_ENTITIES)
					.map(e -> new DominantEntity(e.actorId, e.entityId, e.entityType, e.name, round2(e.moved), e.isPlayer))
					.toList();
			List<DominantSound> domSounds = c.sounds.entrySet().stream()
					.sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
							.thenComparing(Map.Entry::getKey))
					.limit(MAX_DOMINANT_SOUNDS)
					.map(e -> new DominantSound(e.getKey(), e.getValue()))
					.toList();

			int midMs = (int) (((long) c.startMs + c.endMs) / 2);
			double[] rec = AnalysisPaths.recorderPosition(analysis, midMs);
			Double distRec = rec == null ? null : AnalysisPaths.distance(cx, cy, cz, rec[0], rec[1], rec[2]);

			result.add(new Hotspot(c.startMs, c.endMs, new double[]{cx, cy, cz}, round1(maxR), sc.score(),
					domEntities, domSounds, distRec));
		}
		return result;
	}

	private static void addSignal(Map<Integer, Bucket> byBucket, int bucketMs, double radius, int[] nextSeqId, Signal signal) {
		int bucketKey = Math.floorDiv(signal.timeMs, bucketMs);
		Bucket bucket = byBucket.computeIfAbsent(bucketKey, k -> new Bucket(radius));
		double r2 = radius * radius;
		Cluster best = bucket.grid.findNearest(signal.x, signal.y, signal.z, r2);
		if (best == null) {
			best = new Cluster(nextSeqId[0]++);
			best.add(signal);
			bucket.clusters.add(best);
			bucket.grid.add(best);
		} else {
			best.add(signal);
			bucket.grid.updatePosition(best);
		}
	}

	private static List<String> lowercase(List<String> input) {
		if (input == null || input.isEmpty()) {
			return List.of();
		}
		List<String> out = new ArrayList<>(input.size());
		for (String s : input) {
			if (s != null && !s.isBlank()) {
				out.add(s.toLowerCase(Locale.ROOT));
			}
		}
		return out;
	}

	private static boolean matchesAny(String value, List<String> substrings) {
		if (value == null) {
			return false;
		}
		String lower = value.toLowerCase(Locale.ROOT);
		for (String sub : substrings) {
			if (lower.contains(sub)) {
				return true;
			}
		}
		return false;
	}

	private static double round1(double v) {
		return Math.round(v * 10.0) / 10.0;
	}

	private static double round2(double v) {
		return Math.round(v * 100.0) / 100.0;
	}
}
