package io.github.duzzl.flashbackmcp.project;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Trims a Flashback replay to whole segments. Flashback has no trim feature, and every segment starts with a full
 * state dump (snapshot), so a copy that keeps a contiguous run of segments plays from its first kept segment. Flashback
 * cuts segments every 5 minutes and at dimension changes and pauses, so the kept range is the requested range widened
 * to segment boundaries. Exports use start and end ticks anyway; trimming only makes the working copy smaller.
 *
 * <p>The new archive keeps the kept segment files byte for byte, all chunk caches (their indices are global, unused
 * entries are harmless) and the icon; its metadata gets the kept segments in their original order, a recomputed
 * {@code total_ticks}, the markers inside the kept range shifted to the new start, a new {@code uuid}, and host-path metadata removed.
 */
public final class SegmentTrim {
	/**
	 * @param keptSegments  names of the kept segment files, in playback order
	 * @param startTick     first original tick that is kept (a segment boundary)
	 * @param endTick       original tick where the kept part ends (a segment boundary, exclusive)
	 */
	public record Plan(List<String> keptSegments, int startTick, int endTick) {
		public int lengthTicks() {
			return endTick - startTick;
		}
	}

	private SegmentTrim() {
	}

	/** @return null if valid, otherwise an English explanation */
	public static String validate(long startTick, long endTick, long totalTicks) {
		if (startTick < 0) {
			return "start_seconds must be >= 0";
		}
		if (endTick > totalTicks) {
			return "end_seconds (" + endTick / (double) ReplayFiles.TICKS_PER_SECOND + ") is after the end of the replay ("
					+ totalTicks / (double) ReplayFiles.TICKS_PER_SECOND + " s)";
		}
		if (endTick <= startTick) {
			return "end_seconds must be after start_seconds";
		}
		return null;
	}

	/**
	 * The segments that cover {@code [startTick, endTick)}.
	 *
	 * @throws IllegalArgumentException with an English message if the range is invalid or the trim would keep the
	 *                                  whole replay
	 */
	public static Plan plan(List<ReplayFiles.Segment> segments, long startTick, long endTick) {
		long total = 0;
		for (ReplayFiles.Segment segment : segments) {
			total += segment.durationTicks();
		}
		String problem = validate(startTick, endTick, total);
		if (problem != null) {
			throw new IllegalArgumentException(problem);
		}
		List<String> kept = new ArrayList<>();
		long keptStart = -1;
		long keptEnd = -1;
		long segmentStart = 0;
		for (ReplayFiles.Segment segment : segments) {
			long segmentEnd = segmentStart + segment.durationTicks();
			if (segmentEnd > startTick && segmentStart < endTick) {
				if (kept.isEmpty()) {
					keptStart = segmentStart;
				}
				kept.add(segment.name());
				keptEnd = segmentEnd;
			}
			segmentStart = segmentEnd;
		}
		if (kept.size() == segments.size()) {
			throw new IllegalArgumentException("Flashback replays can only be trimmed at segment boundaries (every 5 minutes, "
					+ "and at dimension changes and pauses), and this range touches every segment; nothing to trim. Exports "
					+ "use start and end times anyway, so the untrimmed working copy works just as well.");
		}
		return new Plan(List.copyOf(kept), (int) keptStart, (int) keptEnd);
	}

	/**
	 * Writes the trimmed copy: copies the source, then deletes the segments that are not kept and replaces the metadata
	 * through the zip file system, so no entry is inflated. Run {@link ReplayFiles#checkArchive} on the source first.
	 *
	 * @param source an archive that passed the check (a working copy)
	 * @param target the new file; an existing file is never replaced
	 */
	public static void write(Path source, Path target, Plan plan, UUID newUuid) throws IOException {
		JsonObject meta;
		List<String> drop = new ArrayList<>();
		try (ZipFile zip = new ZipFile(source.toFile(), StandardCharsets.UTF_8)) {
			meta = ReplayFiles.readMetadata(zip);
			for (ReplayFiles.Segment segment : ReplayFiles.segments(meta)) {
				if (!plan.keptSegments().contains(segment.name())) {
					drop.add(segment.name());
				}
			}
		} catch (ZipException e) {
			throw new IOException("Not a valid replay archive", e);
		}
		// Throws FileAlreadyExistsException before anything is written: an existing file is left alone.
		Files.copy(source, target);
		try {
			ReplayFiles.replaceMetadata(target, trimmedMetadata(meta, plan, newUuid), drop);
		} catch (IOException | RuntimeException e) {
			Files.deleteIfExists(target);
			throw e;
		}
	}

	/** The metadata of the trimmed copy; the source tree is not changed. */
	static JsonObject trimmedMetadata(JsonObject source, Plan plan, UUID newUuid) {
		JsonObject meta = source.deepCopy();
		meta.addProperty("uuid", newUuid.toString());
		ReplayFiles.stripHostMetadata(meta);
		JsonObject chunks = meta.getAsJsonObject("chunks");
		JsonObject keptChunks = new JsonObject();
		for (Map.Entry<String, JsonElement> entry : chunks.entrySet()) {
			if (plan.keptSegments().contains(entry.getKey())) {
				keptChunks.add(entry.getKey(), entry.getValue());
			}
		}
		meta.add("chunks", keptChunks);
		meta.addProperty("total_ticks", plan.lengthTicks());
		JsonElement markers = meta.get("markers");
		if (markers != null && markers.isJsonObject()) {
			JsonObject shifted = new JsonObject();
			for (Map.Entry<String, JsonElement> entry : markers.getAsJsonObject().entrySet()) {
				int tick;
				try {
					tick = Integer.parseInt(entry.getKey());
				} catch (NumberFormatException e) {
					continue;
				}
				if (tick >= plan.startTick() && tick < plan.endTick()) {
					shifted.add(Integer.toString(tick - plan.startTick()), entry.getValue());
				}
			}
			meta.add("markers", shifted);
		}
		return meta;
	}
}
