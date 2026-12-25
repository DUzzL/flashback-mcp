package io.github.duzzl.flashbackmcp.project;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Metadata of one Flashback replay file, read without opening it in Flashback. All text comes from the file and is
 * untrusted; it is cleaned and shortened when read.
 *
 * @param replay           the replay's ID for the tools: its path below the replay folder (see {@link ReplayFiles#id})
 * @param uuid             Flashback's replay identifier; it keys the editor state (keyframes) outside the zip
 * @param name             the replay name shown in Flashback
 * @param worldName        server list name or singleplayer world name, empty if unknown
 * @param mcVersion        Minecraft version it was recorded on, e.g. "26.4", or "unknown"
 * @param protocol         network protocol version of the recording, 0 if unknown. Flashback refuses to open a replay
 *                         whose protocol differs from the game's
 * @param dataVersion      world data version, 0 if unknown
 * @param totalTicks       length in replay ticks (20 per second): the sum of the segment durations, as Flashback
 *                         plays it
 * @param moddedRegistries registries that had entries from mods when the replay was recorded
 */
public record ReplayInfo(String replay, long sizeBytes, Instant lastModified, UUID uuid, String name, String worldName,
						 String mcVersion, int protocol, int dataVersion, int totalTicks, int segmentCount, boolean hasIcon,
						 int modCount, List<String> moddedRegistries, List<Marker> markers) {
	/**
	 * A marker set while recording. Description and dimension come from the replay file and are untrusted text.
	 *
	 * @param position x, y, z of the camera when the marker was set, or null
	 */
	public record Marker(int tick, String description, int colour, double[] position, String dimension) {
		public double timeSeconds() {
			return tick / (double) ReplayFiles.TICKS_PER_SECOND;
		}
	}

	public long durationMs() {
		return totalTicks * 1000L / ReplayFiles.TICKS_PER_SECOND;
	}

	/** True if the replay was recorded on the given Minecraft version. Replays from other versions may not open. */
	public boolean recordedOn(String gameMcVersion) {
		return mcVersion != null && mcVersion.equals(gameMcVersion);
	}

	public JsonObject toJson(boolean includeMarkers) {
		JsonObject json = new JsonObject();
		// The ID is the file's path below the replay folder, so it is passed on as it is (untrusted, see the tool descriptions).
		json.addProperty("replay", replay);
		json.addProperty("name_untrusted", name);
		json.addProperty("world_name_untrusted", worldName);
		json.addProperty("size_bytes", sizeBytes);
		json.addProperty("modified_at", lastModified.toString());
		json.addProperty("duration_seconds", totalTicks / (double) ReplayFiles.TICKS_PER_SECOND);
		json.addProperty("duration_ticks", totalTicks);
		json.addProperty("minecraft_version", mcVersion);
		json.addProperty("protocol", protocol);
		json.addProperty("data_version", dataVersion);
		json.addProperty("segments", segmentCount);
		json.addProperty("mod_count", modCount);
		if (!moddedRegistries.isEmpty()) {
			JsonArray registries = new JsonArray();
			moddedRegistries.forEach(registries::add);
			json.add("modded_registries_untrusted", registries);
		}
		json.addProperty("marker_count", markers.size());
		if (includeMarkers) {
			JsonArray list = new JsonArray();
			for (Marker marker : markers) {
				JsonObject m = new JsonObject();
				m.addProperty("time_seconds", marker.timeSeconds());
				m.addProperty("tick", marker.tick());
				if (marker.description() != null) {
					m.addProperty("description_untrusted", marker.description());
				}
				m.addProperty("colour", String.format(java.util.Locale.ROOT, "#%06x", marker.colour()));
				if (marker.position() != null) {
					m.addProperty("x", marker.position()[0]);
					m.addProperty("y", marker.position()[1]);
					m.addProperty("z", marker.position()[2]);
				}
				if (marker.dimension() != null) {
					m.addProperty("dimension_untrusted", marker.dimension());
				}
				list.add(m);
			}
			json.add("markers", list);
		}
		return json;
	}
}
