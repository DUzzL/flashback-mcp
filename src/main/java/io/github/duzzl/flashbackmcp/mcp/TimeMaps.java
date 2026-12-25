package io.github.duzzl.flashbackmcp.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/** Maps replay times to video times with the time map a render keeps (see {@code BriefTools.timeMap}). */
final class TimeMaps {
	private TimeMaps() {
	}

	/**
	 * Where a moment of a replay is in the rendered video: one entry per shot that shows it (a plan may show the same
	 * moment twice), with the shot, its file (separate files) and the video time.
	 */
	static JsonArray videoTimes(JsonArray timeMap, String replayId, long replayMs) {
		JsonArray times = new JsonArray();
		double t = replayMs / 1000.0;
		for (JsonElement element : timeMap) {
			JsonObject entry = element.getAsJsonObject();
			if (entry.has("replay_id") && !entry.get("replay_id").getAsString().equals(replayId)) {
				continue;
			}
			double replayStart = entry.get("replay_start_seconds").getAsDouble();
			double replayEnd = entry.get("replay_end_seconds").getAsDouble();
			double speed = entry.get("speed").getAsDouble();
			if (t < replayStart || t > replayEnd || speed <= 0) {
				continue;
			}
			double video = entry.get("video_start_seconds").getAsDouble() + (t - replayStart) / speed;
			JsonObject time = new JsonObject();
			if (entry.has("file")) {
				time.add("file", entry.get("file"));
			}
			time.add("shot_id", entry.get("shot_id"));
			time.addProperty("video_seconds", Math.round(Math.min(video, entry.get("video_end_seconds").getAsDouble()) * 1000) / 1000.0);
			times.add(time);
		}
		return times;
	}
}
