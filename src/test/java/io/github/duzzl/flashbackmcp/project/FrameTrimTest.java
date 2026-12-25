package io.github.duzzl.flashbackmcp.project;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrameTrimTest {
	@TempDir
	Path dir;

	@Test
	void expectedFramesAreTheTickLengthAtTheFrameRate() {
		// 3 s at 30 fps: Flashback wrote 91 frames, 90 are right.
		assertEquals(90, FrameTrim.expectedFrames(60, 30));
		// 6 s at 20 fps gave exactly 120.
		assertEquals(120, FrameTrim.expectedFrames(120, 20));
		assertEquals(3, FrameTrim.expectedFrames(1, 60), "one 50 ms tick at 60 fps");
		// 50 ms at 25 fps is 1.25 frames, 150 ms at 25 fps 3.75: rounded half up.
		assertEquals(1, FrameTrim.expectedFrames(1, 25));
		assertEquals(4, FrameTrim.expectedFrames(3, 25));
		assertEquals(1, FrameTrim.expectedFrames(2, 10), "100 ms at 10 fps");
		assertEquals(1, FrameTrim.expectedFrames(1, 10), "half a frame rounds up");
		assertEquals(0, FrameTrim.expectedFrames(0, 60));
		assertThrows(IllegalArgumentException.class, () -> FrameTrim.expectedFrames(10, 0));
	}

	@Test
	void framecrcLinesBecomePackets() {
		String text = """
				#tb 0: 1/15360
				#media_type 0: video
				#stream#, dts,        pts, duration,     size, hash
				0,      43008,      44032,      512,       43, 0x654b123f, F=0x0
				0,      43520,      43520,      512,       30, 0xa5f00d65
				0,      44032,      NOPTS,      512,       27, 0x601508c3
				""";
		List<FrameTrim.Packet> packets = FrameTrim.parseFrameCrc(text);
		assertEquals(List.of(new FrameTrim.Packet(43008, 44032), new FrameTrim.Packet(43520, 43520),
				new FrameTrim.Packet(44032, Long.MIN_VALUE)), packets);
		assertEquals(3.0, FrameTrim.parseDuration("Input #0, mov\n  Duration: 00:00:03.00, start: 0.000000, bitrate: 138 kb/s"));
		assertEquals(3723.5, FrameTrim.parseDuration("  Duration: 01:02:03.50, start"));
		assertNull(FrameTrim.parseDuration("  Duration: N/A, bitrate: N/A"));
	}

	@Test
	@org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
	void everyFrameOfALongVideoIsCounted() throws Exception {
		// Stands in for ffmpeg: 40000 frames (11 min at 60 fps) are about 2.6 MiB of framecrc lines.
		Path ffmpeg = Files.writeString(dir.resolve("fake-ffmpeg"), """
				#!/bin/sh
				echo "  Duration: 00:11:06.66, start: 0.000000" >&2
				echo "#tb 0: 1/15360"
				awk 'BEGIN { for (i = 0; i < 40000; i++) printf "0, %10d, %10d, %8d, %8d, 0x654b123f, F=0x0\\n", i * 256, i * 256, 256, 4321 }'
				""");
		assertTrue(ffmpeg.toFile().setExecutable(true));
		FrameTrim.Probe probe = FrameTrim.probe(ffmpeg.toString(), dir.resolve("long.mp4"), Duration.ofMinutes(1), () -> false);
		assertEquals(40_000, probe.frames());
		assertEquals(new FrameTrim.Packet(0, 0), probe.packets().getFirst());
		assertEquals(666.66, probe.durationSeconds(), 0.001);
		FrameTrim.Result result = FrameTrim.trimVideo(ffmpeg.toString(), dir.resolve("long.mp4"), 40_000, Duration.ofMinutes(1), () -> false);
		assertNull(result.warning(), result.warning());

		Ffmpeg.Output kept = Ffmpeg.run(List.of(ffmpeg.toString()), null, Duration.ofMinutes(1), () -> false);
		assertTrue(kept.stdout().length() <= 1 << 20, "messages stay capped");
	}

	@Test
	void onlyTheLastFramesShownAreDropped() {
		// Without B-frames the file order is the order on screen.
		List<FrameTrim.Packet> plain = packets(new long[]{0, 1, 2, 3, 4});
		assertTrue(FrameTrim.droppableTail(plain, 4));
		assertTrue(FrameTrim.droppableTail(plain, 3));
		assertTrue(FrameTrim.droppableTail(plain, 5), "nothing dropped");
		// With B-frames (I P B B ...) the last packet in the file is shown before the one ahead of it.
		List<FrameTrim.Packet> reordered = packets(new long[]{0, 3, 1, 2, 6, 4, 5});
		assertFalse(FrameTrim.droppableTail(reordered, 6), "dropping the last packet would remove frame 5, not frame 6");
		assertTrue(FrameTrim.droppableTail(packets(new long[]{0, 3, 1, 2, 4}), 4), "a trailing frame shown last is fine");
		assertFalse(FrameTrim.droppableTail(packets(new long[]{0, 1, Long.MIN_VALUE}), 2), "unknown timestamps are never cut");
		assertFalse(FrameTrim.droppableTail(plain, 6));
		assertFalse(FrameTrim.droppableTail(plain, -1));
	}

	private static List<FrameTrim.Packet> packets(long[] pts) {
		List<FrameTrim.Packet> list = new java.util.ArrayList<>();
		for (int i = 0; i < pts.length; i++) {
			list.add(new FrameTrim.Packet(i, pts[i]));
		}
		return list;
	}

	@Test
	void commandsUseFilePathsAndNeverOverwrite() {
		Path in = dir.resolve("part 1.mp4");
		List<String> probe = FrameTrim.probeCommand("ffmpeg", in);
		assertTrue(probe.contains("file:" + in.toAbsolutePath()) && probe.contains("framecrc") && probe.contains("copy"), probe.toString());
		List<String> trim = FrameTrim.trimCommand("ffmpeg", in, 90, dir.resolve("out.mp4"));
		assertTrue(trim.contains("-n") && trim.contains("-frames:v") && trim.contains("90") && trim.contains("copy"), trim.toString());
		assertEquals("file:" + dir.resolve("out.mp4").toAbsolutePath(), trim.getLast());
	}

	@Test
	void imageSequencesLoseTheirLastFrames() throws IOException {
		Path frames = Files.createDirectories(dir.resolve("part-01"));
		for (int i = 1; i <= 12; i++) {
			Files.writeString(frames.resolve(String.format("%04d.png", i)), "f" + i);
		}
		Files.writeString(frames.resolve("notes.txt"), "not a frame");
		FrameTrim.Result result = FrameTrim.trimImageSequence(frames, 10);
		assertEquals(12, result.before());
		assertEquals(10, result.after());
		assertNull(result.warning());
		assertEquals(10, FrameTrim.sequenceFrames(frames).size());
		assertFalse(Files.exists(frames.resolve("0011.png")) || Files.exists(frames.resolve("0012.png")));
		assertTrue(Files.exists(frames.resolve("0010.png")) && Files.exists(frames.resolve("notes.txt")));

		FrameTrim.Result short_ = FrameTrim.trimImageSequence(frames, 11);
		assertEquals(10, short_.after());
		assertNotNull(short_.warning());
		assertTrue(short_.warning().contains("1 frame(s) early"), short_.warning());
	}

	@Test
	void ffmpegIsFoundInTheConfigHomebrewOrPath() {
		Path homebrew = Path.of("/opt/homebrew/bin/ffmpeg");
		Path local = Path.of("/usr/local/bin/ffmpeg");
		String sep = java.io.File.pathSeparator;
		assertEquals("/my/ffmpeg", Ffmpeg.locate(" /my/ffmpeg ", "/usr/bin", Ffmpeg.WELL_KNOWN, "Mac OS X", p -> true));
		assertEquals(homebrew.toString(), Ffmpeg.locate("", "/usr/bin", Ffmpeg.WELL_KNOWN, "Mac OS X", Set.of(homebrew, Path.of("/usr/bin/ffmpeg"))::contains),
				"a launcher's PATH often lacks Homebrew");
		assertEquals(local.toString(), Ffmpeg.locate(null, null, Ffmpeg.WELL_KNOWN, "Mac OS X", Set.of(local)::contains));
		assertEquals(Path.of("/usr/bin/ffmpeg").toString(), Ffmpeg.locate(null, "/nowhere" + sep + "/usr/bin", Ffmpeg.WELL_KNOWN, "Linux",
				Set.of(Path.of("/usr/bin/ffmpeg"))::contains));
		assertEquals("ffmpeg", Ffmpeg.locate(null, "/nowhere", Ffmpeg.WELL_KNOWN, "Linux", p -> false), "left to the operating system");
		assertEquals(Path.of("tools").resolve("ffmpeg.exe").toString(), Ffmpeg.locate(null, "tools", Ffmpeg.WELL_KNOWN, "Windows 11",
				p -> p.getFileName().toString().equals("ffmpeg.exe") || p.startsWith("/opt")), "Windows looks for ffmpeg.exe on PATH only");
		assertEquals(Path.of("my tools").resolve("ffmpeg.exe").toString(), Ffmpeg.locate(null, "\"my tools\"", Ffmpeg.WELL_KNOWN, "Windows 11",
				Set.of(Path.of("my tools").resolve("ffmpeg.exe"))::contains), "Windows accepts quoted folders on PATH");
		assertFalse(Ffmpeg.works(dir.resolve("no-ffmpeg").toString()));
	}

	/**
	 * Opt-in: {@code ./gradlew test --tests '*FrameTrimTest' -Dflashbackmcp.ffmpeg=<path to ffmpeg>}. Builds a clip
	 * with one frame too many, once without and once with B-frames, as Flashback's encoders may write them.
	 */
	@Test
	void cutsRealVideosBackWithoutReencoding() throws Exception {
		String ffmpeg = System.getProperty("flashbackmcp.ffmpeg");
		org.junit.jupiter.api.Assumptions.assumeTrue(ffmpeg != null && !ffmpeg.isBlank(), "set -Dflashbackmcp.ffmpeg to run");
		assertTrue(Ffmpeg.works(ffmpeg));
		// 91 frames at 30 fps, as Flashback wrote for 3 s.
		Path plain = make(ffmpeg, "plain it's.mp4", "-bf", "0");
		Path reordered = make(ffmpeg, "reordered.mp4", "-bf", "2");
		int expected = FrameTrim.expectedFrames(60, 30);

		FrameTrim.Probe before = FrameTrim.probe(ffmpeg, plain, Duration.ofMinutes(1), () -> false);
		assertEquals(91, before.frames());
		long lastShown = before.packets().stream().mapToLong(FrameTrim.Packet::pts).max().orElseThrow();
		FrameTrim.Result result = FrameTrim.trimVideo(ffmpeg, plain, expected, Duration.ofMinutes(1), () -> false);
		assertNull(result.warning(), result.warning());
		assertEquals(90, result.after());
		FrameTrim.Probe after = FrameTrim.probe(ffmpeg, plain, Duration.ofMinutes(1), () -> false);
		assertEquals(90, after.frames());
		assertTrue(after.packets().stream().allMatch(p -> p.pts() < lastShown), "the last frame shown was dropped");
		assertEquals(3.0, after.durationSeconds(), 0.02);
		assertFalse(Files.exists(dir.resolve("plain it's-trimmed.mp4")), "no leftover file");
		assertNull(FrameTrim.trimVideo(ffmpeg, plain, expected, Duration.ofMinutes(1), () -> false).warning(), "already right");

		FrameTrim.Probe bframes = FrameTrim.probe(ffmpeg, reordered, Duration.ofMinutes(1), () -> false);
		assertEquals(91, bframes.frames());
		FrameTrim.Result kept = FrameTrim.trimVideo(ffmpeg, reordered, expected, Duration.ofMinutes(1), () -> false);
		if (FrameTrim.droppableTail(bframes.packets(), expected)) {
			assertEquals(90, kept.after(), "the encoder happened to end on the last frame shown");
		} else {
			assertEquals(91, kept.after(), "a B-frame stream is left as it is");
			assertTrue(kept.warning() != null && kept.warning().contains("B-frames"), kept.warning());
		}
	}

	private Path make(String ffmpeg, String name, String... encoderArgs) throws Exception {
		Path file = dir.resolve(name);
		List<String> command = new java.util.ArrayList<>(List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
				"testsrc=size=320x180:rate=30", "-frames:v", "91", "-c:v", "libx264", "-pix_fmt", "yuv420p"));
		command.addAll(List.of(encoderArgs));
		command.add(file.toString());
		Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
		String output = new String(process.getInputStream().readAllBytes());
		assertEquals(0, process.waitFor(), output);
		return file;
	}
}
