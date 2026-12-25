package io.github.duzzl.flashbackmcp.analysis.reader;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.CONFIGURATION_PACKET;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.GAME_PACKET;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.LEVEL_CHUNK_CACHED;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.NEXT_TICK;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The reader against synthetic archives from {@link FlashbackTestWriter}, including malformed and hostile ones. */
class FlashbackReaderTest {
	@TempDir
	Path dir;

	/** What a visitor saw, as text lines: "reset INITIAL@0", "GAME_PACKET@3 played [1, 2]". */
	private static final class Log implements ReplayVisitor {
		final List<String> lines = new ArrayList<>();
		final List<ActionRecord> records = new ArrayList<>();

		@Override
		public void segmentStart(int index, io.github.duzzl.flashbackmcp.project.ReplayFiles.Segment segment, int startTick,
								 boolean snapshotPlayed) {
			lines.add("segment " + segment.name() + "@" + startTick + (snapshotPlayed ? " played" : ""));
		}

		@Override
		public void stateReset(int tick, ResetReason reason) {
			lines.add("reset " + reason + "@" + tick);
		}

		@Override
		public void action(ActionRecord record) {
			records.add(record);
			lines.add(record.type() + "@" + record.tick() + (record.snapshot() ? " snapshot" : "") + (record.played() ? " played" : "")
					+ " " + Arrays.toString(record.payload()));
		}
	}

	private static Log read(Path file) throws Exception {
		Log log = new Log();
		try (FlashbackReader reader = FlashbackReader.open(file)) {
			reader.read(log, p -> { }, () -> false);
		}
		return log;
	}

	private static byte[] b(int... values) {
		byte[] bytes = new byte[values.length];
		for (int i = 0; i < values.length; i++) {
			bytes[i] = (byte) values[i];
		}
		return bytes;
	}

	@Test
	void segmentsAreReadInMetadataOrderWithTicksFromTheDurations() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		writer.segment().snapshotGame(b(1)).game(b(2)).ticks(2).game(b(3)).ticks(1);
		writer.segment().snapshotGame(b(4)).game(b(5)).ticks(1).game(b(6));
		// Key order c1 before c0: playback follows the metadata, never the file names.
		JsonObject meta = writer.metadata();
		JsonObject chunks = meta.getAsJsonObject("chunks");
		JsonObject reordered = new JsonObject();
		reordered.add("c1.flashback", chunks.get("c1.flashback"));
		reordered.add("c0.flashback", chunks.get("c0.flashback"));
		meta.add("chunks", reordered);
		Path file = writer.write(dir.resolve("order.zip"), meta);

		Log log = read(file);
		assertEquals(List.of(
				"segment c1.flashback@0 played", "reset INITIAL@0", "GAME_PACKET@0 snapshot played [4]", "GAME_PACKET@0 played [5]",
				"GAME_PACKET@1 played [6]",
				"segment c0.flashback@1", "GAME_PACKET@1 snapshot [1]", "GAME_PACKET@1 played [2]", "GAME_PACKET@3 played [3]"),
				log.lines);
		assertEquals(50, log.records.get(2).timeMs());
	}

	@Test
	void actionsAreResolvedByNamePerSegmentAndUnknownOnesSkipped() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		List<String> table = new ArrayList<>(FlashbackTestWriter.ACTIONS);
		java.util.Collections.reverse(table);
		table.add("mod:action/something_optional");
		table.add("mod:action/required_thing");
		writer.segment().table(table)
				.action(GAME_PACKET, b(7))
				.action("mod:action/something_optional", b(1, 2, 3))
				.action("mod:action/required_thing", b(4, 5))
				.action(LEVEL_CHUNK_CACHED, b(0))
				.ticks(1);
		try (FlashbackReader reader = FlashbackReader.open(writer.write(dir.resolve("names.zip")))) {
			Log log = new Log();
			reader.read(log, p -> { }, () -> false);
			assertEquals(List.of(ActionType.GAME_PACKET, ActionType.LEVEL_CHUNK_CACHED), log.records.stream().map(ActionRecord::type).toList());
			assertEquals(Map.of("unknown_action", 1), reader.problems(), "only the non-optional unknown action is a problem");
			assertEquals(5, reader.recordCount());
		}
	}

	@Test
	void laterSnapshotsArePlayedOnlyWhenForcedAndConfigurationBurstsReset() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		writer.segment().snapshot(CONFIGURATION_PACKET, b(1)).snapshotGame(b(2)).ticks(1);
		writer.segment().snapshotGame(b(3)).ticks(1);
		List<String> table = new ArrayList<>(FlashbackTestWriter.ACTIONS);
		table.add("mod:action/other_optional");
		writer.segment().table(table).forcePlaySnapshot(true).snapshotGame(b(4)).ticks(1)
				// After a pause: the state dump comes inline, starting with configuration packets. Clock records and
				// skipped actions inside the burst do not end it.
				.action(CONFIGURATION_PACKET, b(5)).clockDeviation(3).action("mod:action/other_optional", b(1))
				.action(CONFIGURATION_PACKET, b(6)).game(b(7)).ticks(1);
		Log log = read(writer.write(dir.resolve("snapshots.zip")));
		assertEquals(List.of(
				"segment c0.flashback@0 played", "reset INITIAL@0", "CONFIGURATION_PACKET@0 snapshot played [1]",
				"GAME_PACKET@0 snapshot played [2]",
				"segment c1.flashback@1", "GAME_PACKET@1 snapshot [3]",
				"segment c2.flashback@2 played", "reset FORCED_SNAPSHOT@2", "GAME_PACKET@2 snapshot played [4]",
				"reset CONFIGURATION@3", "CONFIGURATION_PACKET@3 played [5]", "CONFIGURATION_PACKET@3 played [6]",
				"GAME_PACKET@3 played [7]"), log.lines);
	}

	@Test
	void wallClockAccumulatesFromAbsoluteAndRelativeRecords() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		long start = 1_766_000_000_000L;
		FlashbackTestWriter.Segment segment = writer.segment();
		segment.snapshot(FlashbackTestWriter.REAL_TIME_CLOCK, absolute(start)).snapshotGame(b(1));
		segment.game(b(2)).ticks(1)
				.clockDeviation(10).game(b(3)).ticks(1)
				// A tick without a clock record took 50 ms; that is known at its end, so its actions still have the
				// previous tick's time.
				.game(b(4)).ticks(1)
				// Paused client ticks write clock records without a next_tick: all of them count.
				.clockDeviation(-5).clockDeviation(5).game(b(5)).ticks(1);
		try (FlashbackReader reader = FlashbackReader.open(writer.write(dir.resolve("clock.zip")))) {
			Log log = new Log();
			reader.read(log, p -> { }, () -> false);
			List<Long> clocks = log.records.stream().map(ActionRecord::wallClockMs).toList();
			assertEquals(List.of(start, start, start + 60, start + 60, start + 210), clocks);
			assertEquals(start, reader.firstWallClockMs());
			assertEquals(start + 210, reader.lastWallClockMs());
			assertEquals(Map.of(), reader.problems());
		}
		FlashbackTestWriter none = new FlashbackTestWriter();
		none.segment().game(b(1)).ticks(1);
		assertNull(read(none.write(dir.resolve("noclock.zip"))).records.getFirst().wallClockMs());
	}

	private static byte[] absolute(long epochMs) {
		byte[] bytes = new byte[9];
		for (int i = 0; i < 8; i++) {
			bytes[1 + i] = (byte) (epochMs >>> (56 - i * 8));
		}
		return bytes;
	}

	// ---- hostile and broken files ----

	private IOException corrupt(FlashbackTestWriter writer, String name) {
		return assertThrows(IOException.class, () -> read(writer.write(dir.resolve(name))));
	}

	@Test
	void structuralCorruptionIsRefused() {
		FlashbackTestWriter magic = new FlashbackTestWriter();
		magic.segment().magic(0x12345678).ticks(1);
		assertTrue(corrupt(magic, "magic.zip").getMessage().contains("magic"));

		FlashbackTestWriter negative = new FlashbackTestWriter();
		negative.segment().snapshotSize(-5).ticks(1);
		assertTrue(corrupt(negative, "negative.zip").getMessage().contains("negative"));

		FlashbackTestWriter huge = new FlashbackTestWriter();
		huge.segment().ticks(1).rawAction(1, Integer.MAX_VALUE, b(1, 2, 3));
		assertTrue(corrupt(huge, "huge.zip").getMessage().contains("Corrupt replay"));

		FlashbackTestWriter negativeLength = new FlashbackTestWriter();
		negativeLength.segment().rawAction(1, -1, new byte[0]);
		assertTrue(corrupt(negativeLength, "negativelength.zip").getMessage().contains("Corrupt replay"));

		FlashbackTestWriter badId = new FlashbackTestWriter();
		badId.segment().rawAction(200, 0, new byte[0]);
		assertTrue(corrupt(badId, "badid.zip").getMessage().contains("action table"));

		// The snapshot claims 3 bytes, but its record is longer.
		FlashbackTestWriter crossing = new FlashbackTestWriter();
		crossing.segment().snapshotGame(b(1, 2, 3, 4, 5)).snapshotSize(3);
		assertTrue(corrupt(crossing, "crossing.zip").getMessage().contains("snapshot"));

		// The snapshot claims more bytes than the file has.
		FlashbackTestWriter shortSnapshot = new FlashbackTestWriter();
		shortSnapshot.segment().snapshotSize(1_000_000);
		assertDoesNotThrowAndTruncated(shortSnapshot, "shortsnapshot.zip");
	}

	private void assertDoesNotThrowAndTruncated(FlashbackTestWriter writer, String name) {
		try (FlashbackReader reader = FlashbackReader.open(writer.write(dir.resolve(name)))) {
			reader.read(new Log(), p -> { }, () -> false);
			assertTrue(reader.truncated());
			assertEquals(1, reader.problems().get("truncated_segment"));
		} catch (Exception e) {
			throw new AssertionError(e);
		}
	}

	@Test
	void hugeTablesAndNamesAreRefusedBeforeAllocating() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		writer.segment();
		Path file = writer.write(dir.resolve("table.zip"));
		// Rewrite the segment by hand: magic, then a table count of 2^31-1.
		java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
		FlashbackTestWriter.writeInt(out, FlashbackReader.MAGIC);
		FlashbackTestWriter.writeVarInt(out, Integer.MAX_VALUE);
		replaceEntry(file, "c0.flashback", out.toByteArray());
		IOException e = assertThrows(IOException.class, () -> read(file));
		assertTrue(e.getMessage().contains("action table"), e.getMessage());

		java.io.ByteArrayOutputStream name = new java.io.ByteArrayOutputStream();
		FlashbackTestWriter.writeInt(name, FlashbackReader.MAGIC);
		FlashbackTestWriter.writeVarInt(name, 1);
		FlashbackTestWriter.writeVarInt(name, 1 << 30);
		replaceEntry(file, "c0.flashback", name.toByteArray());
		e = assertThrows(IOException.class, () -> read(file));
		assertTrue(e.getMessage().contains("action name"), e.getMessage());

		// Over-long VarInt.
		replaceEntry(file, "c0.flashback", new byte[]{(byte) 0xD7, (byte) 0x80, (byte) 0xE8, (byte) 0x84, -1, -1, -1, -1, -1, -1, 1});
		assertThrows(IOException.class, () -> read(file));
	}

	private static void replaceEntry(Path archive, String name, byte[] data) throws IOException {
		try (java.nio.file.FileSystem zip = java.nio.file.FileSystems.newFileSystem(archive)) {
			Files.write(zip.getPath(name), data);
		}
	}

	@Test
	void truncatedRecordsKeepWhatWasRead() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		// A record header that promises 100 bytes but only 2 follow (the game crashed while writing).
		writer.segment().game(b(1)).ticks(1).trailing(new byte[]{1, 0, 0, 0, 100, 9, 9});
		writer.segment().game(b(2)).ticks(1);
		try (FlashbackReader reader = FlashbackReader.open(writer.write(dir.resolve("cut.zip")))) {
			Log log = new Log();
			reader.read(log, p -> { }, () -> false);
			assertEquals(2, log.records.size(), "the next segment is still read");
			assertTrue(reader.truncated());
			assertEquals(1, reader.problems().get("truncated_segment"));
		}
	}

	@Test
	void ticksBeyondTheDurationDoNotOverlapTheNextSegment() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		writer.segment().duration(1).ticks(5).game(b(1));
		writer.segment().game(b(2)).ticks(1);
		try (FlashbackReader reader = FlashbackReader.open(writer.write(dir.resolve("ticks.zip")))) {
			Log log = new Log();
			reader.read(log, p -> { }, () -> false);
			assertEquals(List.of(1, 1), log.records.stream().map(ActionRecord::tick).toList());
			assertTrue(reader.truncated());
			assertEquals(1, reader.problems().get("tick_count_mismatch"));
			assertEquals(2, reader.totalTicks());
		}
	}

	@Test
	void missingSegmentFilesAndTooLongReplaysAreRefused() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		writer.segment().ticks(1);
		JsonObject meta = writer.metadata();
		JsonObject missing = new JsonObject();
		missing.addProperty("duration", 1);
		meta.getAsJsonObject("chunks").add("c7.flashback", missing);
		Path file = writer.write(dir.resolve("missing.zip"), meta);
		IOException e = assertThrows(IOException.class, () -> FlashbackReader.open(file).close());
		assertTrue(e.getMessage().contains("missing a segment"), e.getMessage());

		JsonObject longMeta = writer.metadata();
		longMeta.getAsJsonObject("chunks").getAsJsonObject("c0.flashback").addProperty("duration", Integer.MAX_VALUE);
		Path tooLong = writer.write(dir.resolve("long.zip"), longMeta);
		e = assertThrows(IOException.class, () -> FlashbackReader.open(tooLong).close());
		assertTrue(e.getMessage().contains("longer than"), e.getMessage());
	}

	@Test
	void cancellationIsCheckedBeforeEveryAction() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		FlashbackTestWriter.Segment segment = writer.segment();
		for (int i = 0; i < 3000; i++) {
			segment.game(b(i & 0x7F));
		}
		Path file = writer.write(dir.resolve("cancel.zip"));
		int[] polls = {0};
		Log log = new Log();
		try (FlashbackReader reader = FlashbackReader.open(file)) {
			assertThrows(InterruptedException.class, () -> reader.read(log, p -> { }, () -> ++polls[0] > 2));
		}
		assertEquals(2, log.records.size(), "no action after the cancel");
	}

	// ---- content hash ----

	@Test
	void contentHashCoversSegmentsAndTheirOrderFlags() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		writer.segment().snapshotGame(b(1)).game(b(2)).ticks(3);
		writer.segment().game(b(3)).ticks(2);
		Path file = writer.write(dir.resolve("hash.zip"));
		String read;
		try (FlashbackReader reader = FlashbackReader.open(file)) {
			reader.read(new Log(), p -> { }, () -> false);
			read = reader.contentSha256();
		}
		assertEquals(64, read.length());
		assertEquals(read, FlashbackReader.contentSha256(file, () -> false));

		// Other metadata (name, uuid) does not change it; the forcePlaySnapshot flag does.
		assertEquals(read, FlashbackReader.contentSha256(writer.name("Renamed").write(dir.resolve("renamed.zip")), () -> false));
		writer.segment();
		JsonObject meta = writer.metadata();
		meta.getAsJsonObject("chunks").remove("c2.flashback");
		meta.getAsJsonObject("chunks").getAsJsonObject("c1.flashback").addProperty("forcePlaySnapshot", true);
		assertNotEquals(read, FlashbackReader.contentSha256(writer.write(dir.resolve("forced.zip"), meta), () -> false));
	}

	@Test
	void damagedSegmentsAreDetectedAndHashingIsCancellable() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		FlashbackTestWriter.Segment segment = writer.segment();
		byte[] big = new byte[1 << 16];
		for (int i = 0; i < 40; i++) {
			segment.game(big);
		}
		Path file = writer.write(dir.resolve("big.zip"));
		assertThrows(InterruptedException.class, () -> FlashbackReader.contentSha256(file, () -> true));

		FlashbackTestWriter small = new FlashbackTestWriter();
		small.segment().game("segment-bytes-0123456789".getBytes(StandardCharsets.UTF_8)).ticks(1);
		Path damaged = small.write(dir.resolve("damaged.zip"));
		patchCrc(damaged, "c0.flashback");
		IOException e = assertThrows(IOException.class, () -> FlashbackReader.contentSha256(damaged, () -> false));
		assertTrue(e.getMessage().contains("damaged"), e.getMessage());
		assertThrows(IOException.class, () -> read(damaged));
	}

	/** Flips the CRC-32 of an entry in the local header and the central directory. */
	static void patchCrc(Path archive, String entry) throws IOException {
		long value;
		try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(archive.toFile())) {
			value = zip.getEntry(entry).getCrc();
		}
		long other = value ^ 0x5a5a5a5aL;
		byte[] data = Files.readAllBytes(archive);
		byte[] from = {(byte) value, (byte) (value >> 8), (byte) (value >> 16), (byte) (value >> 24)};
		byte[] to = {(byte) other, (byte) (other >> 8), (byte) (other >> 16), (byte) (other >> 24)};
		int patched = 0;
		for (int i = 0; i + 4 <= data.length; i++) {
			if (Arrays.equals(data, i, i + 4, from, 0, 4)) {
				System.arraycopy(to, 0, data, i, 4);
				patched++;
			}
		}
		assertTrue(patched > 0);
		Files.write(archive, data);
	}

	// ---- chunk caches ----

	@Test
	void chunkCachesResolveLazilyWithBoundsChecks() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		writer.segment().action(LEVEL_CHUNK_CACHED, FlashbackTestWriter.varInt(10_001)).ticks(1);
		writer.chunkCacheEntry(0, b(1, 2, 3));
		writer.chunkCacheEntry(0, b(4));
		writer.chunkCacheEntry(1, b(5, 6));
		writer.chunkCacheEntry(1, b(7, 8, 9));
		writer.chunkCacheRaw(2, b(0, 0, 0, 50, 1, 2));
		try (FlashbackReader reader = FlashbackReader.open(writer.write(dir.resolve("chunks.zip")))) {
			ChunkCache cache = reader.chunkCache();
			assertArrayEquals(b(7, 8, 9), cache.packet(10_001));
			assertArrayEquals(b(1, 2, 3), cache.packet(0));
			assertArrayEquals(b(4), cache.packet(1));
			assertEquals(2, cache.entriesInFileOf(10_000));
			assertTrue(assertThrows(IOException.class, () -> cache.packet(2)).getMessage().contains("not in the replay's chunk cache"));
			assertTrue(assertThrows(IOException.class, () -> cache.packet(-1)).getMessage().contains("Invalid"));
			assertTrue(assertThrows(IOException.class, () -> cache.packet(Integer.MAX_VALUE)).getMessage().contains("Invalid"));
			assertTrue(assertThrows(IOException.class, () -> cache.packet(30_000)).getMessage().contains("no chunk cache file"));
			assertTrue(assertThrows(IOException.class, () -> cache.packet(20_000)).getMessage().contains("invalid length"));
			// After a failed file the cache still works.
			assertArrayEquals(b(4), cache.packet(1));
		}
	}

	@Test
	void chunkCachesAreLimitedTogether() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		writer.segment().ticks(1);
		for (int file = 0; file < 3; file++) {
			writer.chunkCacheEntry(file, new byte[1000]);
		}
		try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(writer.write(dir.resolve("total.zip")).toFile())) {
			assertEquals(0, new ChunkCache(zip, 10_000).validateAll(() -> false).errorCount());
			ChunkCache.ValidationResult limited = new ChunkCache(zip, 2500).validateAll(() -> false);
			assertEquals(1, limited.errorCount());
			assertEquals("chunk_cache_size", limited.firstError());
		}
	}

	@Test
	void nextTickInsideASnapshotIsIgnored() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		writer.segment().snapshot(NEXT_TICK, new byte[0]).snapshotGame(b(1)).game(b(2)).ticks(1);
		try (FlashbackReader reader = FlashbackReader.open(writer.write(dir.resolve("snaptick.zip")))) {
			Log log = new Log();
			reader.read(log, p -> { }, () -> false);
			assertEquals(List.of(0, 0), log.records.stream().map(ActionRecord::tick).toList());
			assertEquals(1, reader.problems().get("next_tick_in_snapshot"));
		}
	}

	@Test
	void contentHashIncludesChunkCacheFiles() throws Exception {
		FlashbackTestWriter a = new FlashbackTestWriter();
		a.segment().ticks(1);
		a.chunkCacheEntry(0, b(47, 1, 2, 3));
		Path fileA = a.write(dir.resolve("cc_a.zip"));

		FlashbackTestWriter bWriter = new FlashbackTestWriter();
		bWriter.segment().ticks(1);
		bWriter.chunkCacheEntry(0, b(47, 1, 2, 4));
		Path fileB = bWriter.write(dir.resolve("cc_b.zip"));

		String hashA = FlashbackReader.contentSha256(fileA, () -> false);
		String hashB = FlashbackReader.contentSha256(fileB, () -> false);
		assertNotEquals(hashA, hashB);
		try (FlashbackReader reader = FlashbackReader.open(fileA)) {
			reader.read(new Log(), p -> { }, () -> false);
			assertEquals(hashA, reader.contentSha256());
		}
	}

	@Test
	void voiceChatSoundOptionalIsValidated() throws Exception {
		String voice = "flashback:action/simple_voice_chat_sound_optional";
		List<String> table = new ArrayList<>(FlashbackTestWriter.ACTIONS);
		table.add(voice);

		// Valid static sound: UUID(16) + samples(2) + 2 shorts(4) + kind=0(1)
		ByteArrayOutputStream validStatic = new ByteArrayOutputStream();
		validStatic.writeBytes(new byte[16]);
		FlashbackTestWriter.writeVarInt(validStatic, 2);
		validStatic.writeBytes(new byte[]{0, 1, 0, 2});
		validStatic.write(0);

		FlashbackTestWriter ok = new FlashbackTestWriter();
		ok.segment().table(table).action(voice, validStatic.toByteArray()).ticks(1);
		try (FlashbackReader reader = FlashbackReader.open(ok.write(dir.resolve("vc_ok.zip")))) {
			reader.read(new Log(), p -> { }, () -> false);
			assertEquals(Map.of(), reader.problems());
		}

		// Huge sample count
		ByteArrayOutputStream huge = new ByteArrayOutputStream();
		huge.writeBytes(new byte[16]);
		FlashbackTestWriter.writeVarInt(huge, 0x40000000);
		FlashbackTestWriter badHuge = new FlashbackTestWriter();
		badHuge.segment().table(table).action(voice, huge.toByteArray()).ticks(1);
		try (FlashbackReader reader = FlashbackReader.open(badHuge.write(dir.resolve("vc_huge.zip")))) {
			reader.read(new Log(), p -> { }, () -> false);
			assertEquals(1, reader.problems().get("voice_chat_sound"));
		}

		// Trailing byte
		ByteArrayOutputStream trailing = new ByteArrayOutputStream();
		trailing.writeBytes(validStatic.toByteArray());
		trailing.write(0x7F);
		FlashbackTestWriter badTrail = new FlashbackTestWriter();
		badTrail.segment().table(table).action(voice, trailing.toByteArray()).ticks(1);
		try (FlashbackReader reader = FlashbackReader.open(badTrail.write(dir.resolve("vc_trail.zip")))) {
			reader.read(new Log(), p -> { }, () -> false);
			assertEquals(1, reader.problems().get("voice_chat_sound"));
		}

		// Overflowing 5-byte negative VarInt
		ByteArrayOutputStream neg = new ByteArrayOutputStream();
		neg.writeBytes(new byte[16]);
		neg.writeBytes(new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x0F});
		FlashbackTestWriter badNeg = new FlashbackTestWriter();
		badNeg.segment().table(table).action(voice, neg.toByteArray()).ticks(1);
		try (FlashbackReader reader = FlashbackReader.open(badNeg.write(dir.resolve("vc_neg.zip")))) {
			reader.read(new Log(), p -> { }, () -> false);
			assertEquals(1, reader.problems().get("voice_chat_sound"));
		}
	}

	@Test
	void optionalActionNameRequiresValidIdentifier() {
		assertTrue(ActionType.isOptionalName("flashback:action/foo_optional"));
		assertTrue(ActionType.isOptionalName("minecraft:optional"));
		assertFalse(ActionType.isOptionalName("BAD NAME optional"));
		assertFalse(ActionType.isOptionalName("Foo:optional"));
		assertFalse(ActionType.isOptionalName("foo:bar:optional"));
		assertFalse(ActionType.isOptionalName("foo:not_opt"));
		assertFalse(ActionType.isOptionalName(null));
	}
}
