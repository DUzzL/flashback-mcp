package io.github.duzzl.flashbackmcp.project;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Frame counts of exported parts. Flashback sometimes writes one frame more than the part's length (3 s at 30 fps gave
 * 91 frames), which would shift every following cut of a joined video. Each part is counted and cut back to
 * {@link #expectedFrames} before the join: video files by stream copy (no re-encoding), image sequences by deleting the
 * last frames.
 *
 * <p>A video is only cut by stream copy when the dropped packets are the last frames shown: with B-frames the last
 * packet in the file is not the last frame on screen, and dropping it would remove a frame from the middle. Such parts
 * are left as they are, with a warning.
 */
public final class FrameTrim {
	/** Replay and video ticks per second (Flashback's 50 ms ticks). */
	public static final int TICKS_PER_SECOND = 20;
	private static final Pattern DURATION = Pattern.compile("Duration: (\\d+):(\\d{2}):(\\d{2}(?:\\.\\d+)?)");
	private static final Pattern FRAME = Pattern.compile("^(\\d{1,9})\\.([A-Za-z0-9]{1,8})$");

	/** One video packet as ffmpeg's framecrc muxer lists it, in file (decoding) order. */
	public record Packet(long dts, long pts) {
	}

	/** @param durationSeconds the container's duration, or null if ffmpeg reported none */
	public record Probe(List<Packet> packets, Double durationSeconds) {
		public int frames() {
			return packets.size();
		}
	}

	/**
	 * What a trim did.
	 *
	 * @param warning null, or why the part keeps a frame count other than the expected one
	 */
	public record Result(int expected, int before, int after, String warning) {
	}

	private FrameTrim() {
	}

	/** Frames a part of {@code videoTicks} video ticks has at {@code fps}: round(ticks x 50 ms x fps / 1000). */
	public static int expectedFrames(long videoTicks, int fps) {
		if (videoTicks < 0 || fps <= 0) {
			throw new IllegalArgumentException("videoTicks must be >= 0 and fps > 0");
		}
		// Integer rounding, half up: (ticks * fps + 10) / 20.
		long frames = (videoTicks * fps + TICKS_PER_SECOND / 2) / TICKS_PER_SECOND;
		if (frames > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("too many frames");
		}
		return (int) frames;
	}

	/** Lists the first video stream's packets (one line each on stdout) without decoding; the header goes to stderr. */
	public static List<String> probeCommand(String ffmpeg, Path video) {
		return List.of(ffmpeg, "-hide_banner", "-nostdin", "-i", "file:" + video.toAbsolutePath(), "-map", "0:v:0", "-c", "copy",
				"-f", "framecrc", "-");
	}

	/** Copies the first {@code frames} packets of the first video stream into a new file, without re-encoding. */
	public static List<String> trimCommand(String ffmpeg, Path input, int frames, Path output) {
		return List.of(ffmpeg, "-hide_banner", "-nostdin", "-n", "-loglevel", "error", "-i", "file:" + input.toAbsolutePath(),
				"-map", "0:v:0", "-c", "copy", "-frames:v", Integer.toString(frames), "file:" + output.toAbsolutePath());
	}

	/** Packets from framecrc output ("stream, dts, pts, duration, size, crc"); comment lines are skipped. */
	public static List<Packet> parseFrameCrc(String text) {
		List<Packet> packets = new ArrayList<>();
		text.lines().forEach(line -> addPacket(line, packets));
		return packets;
	}

	/** Adds the packet of one framecrc line; comments and anything else are skipped. */
	private static void addPacket(String line, List<Packet> packets) {
		String trimmed = line.strip();
		if (trimmed.isEmpty() || trimmed.startsWith("#")) {
			return;
		}
		String[] fields = trimmed.split(",");
		if (fields.length < 5) {
			return;
		}
		packets.add(new Packet(number(fields[1]), number(fields[2])));
	}

	/** Unknown timestamps (e.g. "NOPTS") are {@link Long#MIN_VALUE}. */
	private static long number(String field) {
		try {
			return Long.parseLong(field.strip());
		} catch (NumberFormatException e) {
			return Long.MIN_VALUE;
		}
	}

	/** The container duration from ffmpeg's input header, in seconds, or null. */
	public static Double parseDuration(String stderr) {
		Matcher matcher = DURATION.matcher(stderr);
		if (!matcher.find()) {
			return null;
		}
		return Integer.parseInt(matcher.group(1)) * 3600.0 + Integer.parseInt(matcher.group(2)) * 60.0
				+ Double.parseDouble(matcher.group(3));
	}

	/**
	 * True if dropping every packet after the first {@code keep} (in file order) removes exactly the last frames
	 * shown: each dropped packet must show later than every kept one. Then nothing that is kept refers to a dropped
	 * packet either (references point to frames decoded earlier).
	 */
	public static boolean droppableTail(List<Packet> packets, int keep) {
		if (keep < 0 || keep > packets.size()) {
			return false;
		}
		long lastKept = Long.MIN_VALUE;
		for (int i = 0; i < keep; i++) {
			long pts = packets.get(i).pts();
			if (pts == Long.MIN_VALUE) {
				return false;
			}
			lastKept = Math.max(lastKept, pts);
		}
		for (int i = keep; i < packets.size(); i++) {
			long pts = packets.get(i).pts();
			if (pts == Long.MIN_VALUE || pts <= lastKept) {
				return false;
			}
		}
		return true;
	}

	/** Counts a video's frames (packets of its first video stream) and reads its duration. */
	public static Probe probe(String ffmpeg, Path video, Duration timeout, BooleanSupplier cancelled)
			throws IOException, InterruptedException {
		// One line per frame: 1 MiB, the most Ffmpeg keeps of a message, is only about 16000 frames.
		List<Packet> packets = new ArrayList<>();
		Ffmpeg.Output output = Ffmpeg.run(probeCommand(ffmpeg, video), null, timeout, cancelled, line -> addPacket(line, packets));
		if (output.exitCode() != 0) {
			throw new IOException("ffmpeg could not read " + video.getFileName() + " (exit " + output.exitCode() + "): "
					+ lastLines(output.stderr()));
		}
		return new Probe(packets, parseDuration(output.stderr()));
	}

	/**
	 * Cuts a video file back to {@code expected} frames in place (by stream copy into a sibling file that then
	 * replaces it). Does nothing if it has the expected count or fewer frames.
	 */
	public static Result trimVideo(String ffmpeg, Path video, int expected, Duration timeout, BooleanSupplier cancelled)
			throws IOException, InterruptedException {
		Probe probe = probe(ffmpeg, video, timeout, cancelled);
		int before = probe.frames();
		if (before == expected) {
			return new Result(expected, before, before, null);
		}
		if (before < expected) {
			return new Result(expected, before, before, String.format(Locale.ROOT, "%s has %d frames, %d expected; following "
					+ "cuts come %d frame(s) early.", video.getFileName(), before, expected, expected - before));
		}
		if (!droppableTail(probe.packets(), expected)) {
			return new Result(expected, before, before, String.format(Locale.ROOT, "%s has %d frames, %d expected. It was not "
					+ "cut back because its encoder reorders frames (B-frames), so following cuts come %d frame(s) late. An "
					+ "encoder without B-frames avoids this.", video.getFileName(), before, expected, before - expected));
		}
		String name = video.getFileName().toString();
		int dot = name.lastIndexOf('.');
		Path trimmed = video.resolveSibling((dot > 0 ? name.substring(0, dot) : name) + "-trimmed" + (dot > 0 ? name.substring(dot) : ""));
		Files.deleteIfExists(trimmed);
		Ffmpeg.Output output = Ffmpeg.run(trimCommand(ffmpeg, video, expected, trimmed), null, timeout, cancelled);
		if (output.exitCode() != 0 || !Files.isRegularFile(trimmed, LinkOption.NOFOLLOW_LINKS) || Files.size(trimmed) == 0) {
			Files.deleteIfExists(trimmed);
			throw new IOException("ffmpeg could not cut " + name + " to " + expected + " frames (exit " + output.exitCode() + "): "
					+ lastLines(output.stderr()));
		}
		int after = probe(ffmpeg, trimmed, timeout, cancelled).frames();
		if (after != expected) {
			Files.deleteIfExists(trimmed);
			return new Result(expected, before, before, String.format(Locale.ROOT, "%s has %d frames, %d expected; cutting it "
					+ "back gave %d, so it was left as it was.", name, before, expected, after));
		}
		Files.move(trimmed, video, StandardCopyOption.REPLACE_EXISTING);
		return new Result(expected, before, after, null);
	}

	/** Numbered frame files of an image-sequence folder ({@code 0001.png}, ...), in frame order. */
	public static List<Path> sequenceFrames(Path dir) throws IOException {
		List<Path> frames = new ArrayList<>();
		try (var files = Files.list(dir)) {
			files.filter(p -> FRAME.matcher(p.getFileName().toString()).matches()).forEach(frames::add);
		}
		frames.sort(Comparator.comparingLong(p -> Long.parseLong(FRAME.matcher(p.getFileName().toString()).replaceFirst("$1"))));
		return frames;
	}

	/** Deletes the last frames of an image-sequence folder so that {@code expected} remain. */
	public static Result trimImageSequence(Path dir, int expected) throws IOException {
		List<Path> frames = sequenceFrames(dir);
		int before = frames.size();
		if (before < expected) {
			return new Result(expected, before, before, String.format(Locale.ROOT, "%s has %d frames, %d expected; following "
					+ "cuts come %d frame(s) early.", dir.getFileName(), before, expected, expected - before));
		}
		for (Path frame : frames.subList(expected, before)) {
			Files.delete(frame);
		}
		return new Result(expected, before, expected, null);
	}

	private static String lastLines(String text) {
		String stripped = text.strip();
		return stripped.substring(Math.max(0, stripped.length() - 600));
	}
}
