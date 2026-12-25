package io.github.duzzl.flashbackmcp.analysis.reader;

import io.github.duzzl.flashbackmcp.project.ReplayFiles;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleConsumer;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Standalone streaming reader for Flashback replay archives. It does not use any Flashback code.
 *
 * <p>Segments are read in the key order of {@code metadata.chunks}. Each segment file is: magic, its own action table
 * (actions are resolved by name), a snapshot of {@code S} bytes and the action stream up to the end of the file. Every
 * action record is a VarInt action id, an int32 payload length and the payload. The tick of an action is the segment's
 * start tick (the sum of the durations before it) plus the {@code next_tick} actions before it in that segment.
 *
 * <p>Snapshots: the first segment's snapshot is part of the sequential state; later snapshots only if the segment has
 * {@code forcePlaySnapshot} (combined replays). Other snapshots are still delivered, marked as not played (see
 * {@link ActionRecord#played()}), because Flashback applies them when the viewer seeks into their segment.
 *
 * <p>The file is untrusted: every count, length and size is bounded, the inflated bytes are counted (the sizes in the zip
 * directory can lie), nothing recurses on input, and the cancel flag is checked before every action. The SHA-256 of
 * the content (segment list and inflated segment bytes) is computed while reading.
 */
public final class FlashbackReader implements Closeable {
	public static final int MAGIC = 0xD780E884;
	public static final int MS_PER_TICK = 1000 / ReplayFiles.TICKS_PER_SECOND;
	/** Entries of one action table (Flashback has 9 or 10). */
	public static final int MAX_ACTIONS = 256;
	/** Bytes of one action identifier. */
	public static final int MAX_IDENTIFIER_BYTES = 256;
	/** Larger action payloads mean a corrupt or hostile file (a chunk packet is well below 1 MiB). */
	public static final int MAX_RECORD_BYTES = 16 * 1024 * 1024;
	/** Inflated bytes of all segments together; hours of a busy server stay far below. */
	public static final long MAX_TOTAL_BYTES = 16L * 1024 * 1024 * 1024;
	/** Longest replay read, in ticks (about 2 weeks, the same limit as the metadata check). */
	public static final long MAX_TOTAL_TICKS = 24_192_000L;
	/** Progress is reported at least this often, whatever the record sizes. */
	private static final long PROGRESS_BYTES = 64L * 1024 * 1024;
	/** Bytes hashed between two checks of the cancel flag when only hashing. */
	private static final int HASH_CHECK_BYTES = 1 << 20;
	/** Latest plausible absolute wall-clock time (year 9999). */
	private static final long MAX_EPOCH_MS = 253_402_300_799_999L;
	/** Maximum PCM sample count accepted in {@code simple_voice_chat_sound_optional} (matching Flashback's unchecked short[] allocation). */
	private static final int MAX_VOICE_CHAT_SAMPLES = 65_536;
	/** Maximum serialized byte length of a valid {@code simple_voice_chat_sound_optional} payload (UUID + VarInt + samples + kind + max extra). */
	private static final int MAX_VOICE_CHAT_BYTES = 16 + 5 + MAX_VOICE_CHAT_SAMPLES * 2 + 1 + 28;

	private final ZipFile zip;
	private final List<ReplayFiles.Segment> segments;
	private final int[] startTicks;
	private final int totalTicks;
	private final ChunkCache chunkCache;
	private final Map<String, Integer> problems = new LinkedHashMap<>();
	private int chunkCacheErrors;
	private String firstChunkCacheError;
	private boolean truncated;
	private long bytesRead;
	private long recordCount;
	private Long firstWallClockMs;
	private Long lastWallClockMs;
	private String contentSha256;
	private boolean used;

	private FlashbackReader(ZipFile zip, List<ReplayFiles.Segment> segments) throws IOException {
		this.zip = zip;
		this.segments = List.copyOf(segments);
		this.startTicks = new int[segments.size()];
		long total = 0;
		for (int i = 0; i < segments.size(); i++) {
			startTicks[i] = (int) total;
			total += segments.get(i).durationTicks();
			if (total > MAX_TOTAL_TICKS) {
				throw new IOException("The replay is longer than " + MAX_TOTAL_TICKS / ReplayFiles.TICKS_PER_SECOND / 3600 + " hours");
			}
		}
		this.totalTicks = (int) total;
		for (ReplayFiles.Segment segment : segments) {
			entry(zip, segment);
		}
		this.chunkCache = new ChunkCache(zip);
	}

	/** Opens a replay archive and reads its segment list. Close the reader when done. */
	public static FlashbackReader open(Path file) throws IOException {
		List<ReplayFiles.Segment> segments = ReplayFiles.readSegments(file);
		ZipFile zip;
		try {
			zip = new ZipFile(file.toFile(), StandardCharsets.UTF_8);
		} catch (ZipException e) {
			throw new IOException("Not a valid replay archive", e);
		}
		try {
			return new FlashbackReader(zip, segments);
		} catch (IOException | RuntimeException e) {
			zip.close();
			throw e;
		}
	}

	public List<ReplayFiles.Segment> segments() {
		return segments;
	}

	/** Length in ticks: the sum of the segment durations, as Flashback plays it. */
	public int totalTicks() {
		return totalTicks;
	}

	/** Level chunk packets of {@code level_chunk_cached} actions, loaded on demand. */
	public ChunkCache chunkCache() {
		return chunkCache;
	}

	/**
	 * Problems that did not stop reading, by kind (fixed keys, no text from the file): {@code unknown_action} (an
	 * action Flashback would refuse, skipped), {@code truncated_segment}, {@code tick_count_mismatch} (a segment has
	 * another number of ticks than its metadata says), {@code next_tick_in_snapshot}, {@code real_time_clock}.
	 */
	public Map<String, Integer> problems() {
		return problems;
	}

	/** Number of chunk-cache file or index validation failures seen by {@link #read}. */
	public int chunkCacheErrors() {
		return chunkCacheErrors;
	}

	/** Short fixed token describing the first chunk-cache validation failure, or null. */
	public String firstChunkCacheError() {
		return firstChunkCacheError;
	}

	/** True if a segment ended inside a record or had more ticks than its metadata; some actions were not read. */
	public boolean truncated() {
		return truncated;
	}

	public long bytesRead() {
		return bytesRead;
	}

	/** All action records read, including ticks, clocks and skipped ones. */
	public long recordCount() {
		return recordCount;
	}

	/** Recorded wall-clock time (epoch ms) at the first action that had one, or null. */
	public Long firstWallClockMs() {
		return firstWallClockMs;
	}

	/** Recorded wall-clock time (epoch ms) at the end of the replay, or null. */
	public Long lastWallClockMs() {
		return lastWallClockMs;
	}

	/** SHA-256 of the content, available after {@link #read}; equal to {@link #contentSha256(Path, BooleanSupplier)}. */
	public String contentSha256() {
		return contentSha256;
	}

	/**
	 * Reads all segments in playback order and hands the actions to the visitor. Can be called once.
	 *
	 * @param progress  fraction of the inflated bytes read (estimated from the zip directory)
	 * @param cancelled checked before every action; when true, reading stops with an InterruptedException
	 * @throws IOException for a corrupt archive or segment, or when a limit is exceeded
	 */
	public void read(ReplayVisitor visitor, DoubleConsumer progress, BooleanSupplier cancelled) throws IOException, InterruptedException {
		read(visitor, progress, cancelled, -1);
	}

	/**
	 * Reads all segments in playback order and validates all {@code level_chunk_caches/<n>} entries. When
	 * {@code expectedChunkPacketId >= 0}, every chunk-cache entry must start with a valid VarInt matching that ID
	 * ({@code level_chunk_with_light}).
	 */
	public void read(ReplayVisitor visitor, DoubleConsumer progress, BooleanSupplier cancelled, int expectedChunkPacketId)
			throws IOException, InterruptedException {
		if (used) {
			throw new IllegalStateException("A reader reads once");
		}
		used = true;
		ChunkCache.ValidationResult cacheResult = chunkCache.validateAll(cancelled, expectedChunkPacketId);
		if (cacheResult.errorCount() > 0) {
			chunkCacheErrors += cacheResult.errorCount();
			if (firstChunkCacheError == null) {
				firstChunkCacheError = cacheResult.firstError();
			}
		}
		long expected = 0;
		for (ReplayFiles.Segment segment : segments) {
			expected += Math.max(0, entry(zip, segment).getSize());
		}
		Progress tracker = new Progress(progress, expected);
		MessageDigest content = sha256();
		for (int i = 0; i < segments.size(); i++) {
			ReplayFiles.Segment segment = segments.get(i);
			ZipEntry entry = entry(zip, segment);
			try (InputStream raw = zip.getInputStream(entry)) {
				SegmentInput in = new SegmentInput(raw, this::consume);
				new SegmentParser(i, segment, in, visitor, tracker, cancelled).run();
				while (in.drainSome() >= 0) {
					if (cancelled.getAsBoolean()) {
						throw new InterruptedException("Analysis cancelled");
					}
				}
				finishSegment(content, segment, entry, in);
			} catch (ZipException e) {
				throw new IOException("A segment of the replay archive cannot be inflated", e);
			}
		}
		hashChunkCaches(zip, content, cancelled);
		contentSha256 = HexFormat.of().formatHex(content.digest());
	}

	/**
	 * SHA-256 of the replay content without parsing it: the segment list (names, durations, forcePlaySnapshot), the
	 * inflated bytes of each segment in playback order, and all {@code level_chunk_caches/<n>} entries sorted by name
	 * with their inflated digests. The CRC-32 of every hashed entry must match the zip directory, and the same size
	 * limits as for reading apply.
	 *
	 * @param cancelled polled every MiB; when true, hashing stops with an InterruptedException
	 */
	public static String contentSha256(Path file, BooleanSupplier cancelled) throws IOException, InterruptedException {
		try (FlashbackReader reader = open(file)) {
			MessageDigest content = sha256();
			for (ReplayFiles.Segment segment : reader.segments) {
				ZipEntry entry = entry(reader.zip, segment);
				try (InputStream raw = reader.zip.getInputStream(entry)) {
					SegmentInput in = new SegmentInput(raw, reader::consume);
					long sinceCheck = 0;
					int read;
					while ((read = in.drainSome()) >= 0) {
						sinceCheck += read;
						if (sinceCheck >= HASH_CHECK_BYTES) {
							sinceCheck = 0;
							if (cancelled.getAsBoolean()) {
								throw new InterruptedException("Cancelled");
							}
						}
					}
					finishSegment(content, segment, entry, in);
				} catch (ZipException e) {
					throw new IOException("A segment of the replay archive cannot be inflated", e);
				}
			}
			hashChunkCaches(reader.zip, content, cancelled);
			return HexFormat.of().formatHex(content.digest());
		}
	}

	/**
	 * Streams and hashes every non-directory entry under {@code level_chunk_caches/} in lexicographical order with a
	 * domain separator so segment names and chunk-cache names cannot collide.
	 */
	private static void hashChunkCaches(ZipFile zip, MessageDigest content, BooleanSupplier cancelled)
			throws IOException, InterruptedException {
		List<ZipEntry> caches = new ArrayList<>();
		Enumeration<? extends ZipEntry> entries = zip.entries();
		while (entries.hasMoreElements()) {
			ZipEntry entry = entries.nextElement();
			String name = entry.getName();
			if (name.startsWith(ChunkCache.FOLDER) && !name.equals(ChunkCache.FOLDER) && !entry.isDirectory()) {
				caches.add(entry);
			}
		}
		caches.sort(Comparator.comparing(ZipEntry::getName));
		content.update("chunk_caches\n".getBytes(StandardCharsets.UTF_8));
		byte[] buffer = new byte[1 << 16];
		long allBytes = 0;
		for (ZipEntry entry : caches) {
			if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
				throw new InterruptedException("Cancelled");
			}
			MessageDigest entryDigest = sha256();
			CRC32 crc = new CRC32();
			long totalBytes = 0;
			long sinceCheck = 0;
			try (InputStream in = zip.getInputStream(entry)) {
				int read;
				while ((read = in.read(buffer)) >= 0) {
					if (read == 0) {
						continue;
					}
					totalBytes += read;
					if (totalBytes > ChunkCache.MAX_FILE_BYTES) {
						throw new IOException("Invalid chunk-cache file: larger than "
								+ (ChunkCache.MAX_FILE_BYTES >> 20) + " MiB uncompressed");
					}
					allBytes += read;
					if (allBytes > ChunkCache.MAX_TOTAL_BYTES) {
						throw new IOException("Invalid chunk-cache files: together larger than "
								+ (ChunkCache.MAX_TOTAL_BYTES >> 30) + " GiB uncompressed");
					}
					entryDigest.update(buffer, 0, read);
					crc.update(buffer, 0, read);
					sinceCheck += read;
					if (sinceCheck >= HASH_CHECK_BYTES) {
						sinceCheck = 0;
						if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
							throw new InterruptedException("Cancelled");
						}
					}
				}
			} catch (EOFException | ZipException e) {
				throw new IOException("Invalid chunk-cache file: cannot be inflated", e);
			}
			if (entry.getCrc() != -1 && crc.getValue() != entry.getCrc()) {
				throw new IOException("Invalid chunk-cache file: checksum does not match");
			}
			String line = entry.getName() + " " + HexFormat.of().formatHex(entryDigest.digest()) + "\n";
			content.update(line.getBytes(StandardCharsets.UTF_8));
		}
	}

	private static void finishSegment(MessageDigest content, ReplayFiles.Segment segment, ZipEntry entry, SegmentInput in) throws IOException {
		if (entry.getCrc() != -1 && in.crc32() != entry.getCrc()) {
			throw new IOException("A segment of the replay archive is damaged (its checksum does not match)");
		}
		// Segment names match c[0-9]+.flashback, so this line cannot be confused with another segment's.
		String line = segment.name() + " " + segment.durationTicks() + " " + segment.forcePlaySnapshot() + " "
				+ HexFormat.of().formatHex(in.sha256()) + "\n";
		content.update(line.getBytes(StandardCharsets.UTF_8));
	}

	private void consume(long bytes) throws IOException {
		bytesRead += bytes;
		if (bytesRead > MAX_TOTAL_BYTES) {
			throw new IOException("The replay is larger than " + (MAX_TOTAL_BYTES >> 30) + " GiB uncompressed; Flashback MCP does not "
					+ "analyze it. Trim it first (trim_copy).");
		}
	}

	private static ZipEntry entry(ZipFile zip, ReplayFiles.Segment segment) throws IOException {
		ZipEntry entry = zip.getEntry(segment.name());
		if (entry == null || entry.isDirectory()) {
			throw new IOException("The replay archive is missing a segment file its metadata lists");
		}
		return entry;
	}

	private void problem(String kind) {
		problems.merge(kind, 1, Integer::sum);
	}

	private void chunkCacheError(String kind) {
		chunkCacheErrors++;
		if (firstChunkCacheError == null) {
			firstChunkCacheError = kind;
		}
	}

	@Override
	public void close() throws IOException {
		zip.close();
	}

	static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private final class Progress {
		private final DoubleConsumer sink;
		private final long expected;
		private long next = PROGRESS_BYTES;

		Progress(DoubleConsumer sink, long expected) {
			this.sink = sink;
			this.expected = expected;
		}

		void update() {
			if ((recordCount & 1023) == 0 || bytesRead >= next) {
				next = bytesRead + PROGRESS_BYTES;
				if (expected > 0) {
					sink.accept(Math.min(1.0, (double) bytesRead / expected));
				}
			}
		}
	}

	/** Reads one segment file. */
	private final class SegmentParser {
		private final int index;
		private final ReplayFiles.Segment segment;
		private final SegmentInput in;
		private final ReplayVisitor visitor;
		private final Progress progress;
		private final BooleanSupplier cancelled;
		private final int startTick;
		private ActionType[] table;
		private int ticks;
		private boolean tickOverflow;
		private boolean clockThisTick;
		private ActionType lastDelivered;

		SegmentParser(int index, ReplayFiles.Segment segment, SegmentInput in, ReplayVisitor visitor, Progress progress,
					  BooleanSupplier cancelled) {
			this.index = index;
			this.segment = segment;
			this.in = in;
			this.visitor = visitor;
			this.progress = progress;
			this.cancelled = cancelled;
			this.startTick = startTicks[index];
		}

		void run() throws IOException, InterruptedException {
			long snapshotEnd;
			try {
				if (in.readInt() != MAGIC) {
					throw corrupt("it does not start with Flashback's magic number");
				}
				readTable();
				int snapshotSize = in.readInt();
				if (snapshotSize < 0) {
					throw corrupt("its snapshot size is negative");
				}
				snapshotEnd = in.position() + snapshotSize;
			} catch (SegmentInput.Truncated e) {
				throw corrupt("its header is incomplete");
			}
			boolean played = index == 0 || segment.forcePlaySnapshot();
			visitor.segmentStart(index, segment, startTick, played);
			if (played) {
				visitor.stateReset(startTick, index == 0 ? ReplayVisitor.ResetReason.INITIAL : ReplayVisitor.ResetReason.FORCED_SNAPSHOT);
			}
			try {
				while (in.position() < snapshotEnd) {
					int first = in.read();
					if (first < 0) {
						throw new SegmentInput.Truncated();
					}
					record(first, true, played, snapshotEnd);
				}
				lastDelivered = null;
				int first;
				while ((first = in.read()) >= 0) {
					record(first, false, true, Long.MAX_VALUE);
				}
			} catch (SegmentInput.Truncated e) {
				// A recording cut off while writing: keep what was read, skip the rest of this segment.
				problem("truncated_segment");
				truncated = true;
				return;
			}
			if (ticks != segment.durationTicks()) {
				problem("tick_count_mismatch");
			}
		}

		private void readTable() throws IOException {
			int count = in.readVarInt();
			if (count < 0 || count > MAX_ACTIONS) {
				throw corrupt("its action table has " + count + " entries");
			}
			table = new ActionType[count];
			for (int i = 0; i < count; i++) {
				int length = in.readVarInt();
				if (length < 0 || length > MAX_IDENTIFIER_BYTES) {
					throw corrupt("an action name in its table is " + length + " bytes long");
				}
				String name = new String(in.readBytes(length), StandardCharsets.UTF_8);
				table[i] = ActionType.byName(name);
				if (table[i] == ActionType.UNKNOWN && !ActionType.isOptionalName(name)) {
					// Flashback refuses such a segment; we skip the action by its length.
					problem("unknown_action");
				}
			}
		}

		private void record(int first, boolean snapshot, boolean played, long limit) throws IOException, InterruptedException {
			int id = in.readVarInt(first);
			int length = in.readInt();
			recordCount++;
			if (id < 0 || id >= table.length) {
				throw corrupt("an action id is not in its action table");
			}
			if (length < 0 || length > MAX_RECORD_BYTES) {
				throw corrupt("an action of " + length + " bytes");
			}
			if (in.position() + length > limit) {
				throw corrupt("an action crosses the end of its snapshot");
			}
			if (cancelled.getAsBoolean()) {
				throw new InterruptedException("Analysis cancelled");
			}
			progress.update();
			ActionType type = table[id];
			switch (type) {
				case NEXT_TICK -> {
					if (length != 0) {
						problem("next_tick_payload");
					}
					in.skip(length);
					nextTick(snapshot);
				}
				case REAL_TIME_CLOCK -> clock(in.readBytes(length));
				case UNKNOWN -> in.skip(length);
				case VOICE_CHAT_SOUND -> {
					if (length > MAX_VOICE_CHAT_BYTES) {
						in.skip(length);
						problem("voice_chat_sound");
					} else {
						voiceChatSound(in.readBytes(length));
					}
				}
				case LEVEL_CHUNK_CACHED -> {
					byte[] payload = in.readBytes(length);
					checkChunkCacheAction(payload);
					int tick = startTick + Math.min(ticks, segment.durationTicks());
					lastDelivered = type;
					visitor.action(new ActionRecord(type, index, tick, snapshot, played, payload, wallClock));
				}
				default -> {
					byte[] payload = in.readBytes(length);
					int tick = startTick + Math.min(ticks, segment.durationTicks());
					if (!snapshot && type == ActionType.CONFIGURATION_PACKET && lastDelivered != ActionType.CONFIGURATION_PACKET) {
						visitor.stateReset(tick, ReplayVisitor.ResetReason.CONFIGURATION);
					}
					lastDelivered = type;
					visitor.action(new ActionRecord(type, index, tick, snapshot, played, payload, wallClock));
				}
			}
		}

		private void nextTick(boolean snapshot) {
			if (snapshot) {
				problem("next_tick_in_snapshot");
				return;
			}
			if (!clockThisTick && wallClock != null) {
				// A client tick without deviation writes no clock record.
				wallClock += MS_PER_TICK;
				lastWallClockMs = wallClock;
			}
			clockThisTick = false;
			ticks++;
			if (ticks > segment.durationTicks() && !tickOverflow) {
				// Later actions keep the segment's last tick, so they cannot overlap the next segment.
				tickOverflow = true;
				truncated = true;
			}
		}

		/** int8 deviation from 50 ms per client tick; 0 means an int64 absolute time follows. */
		private void clock(byte[] payload) {
			clockThisTick = true;
			if (payload.length == 0) {
				problem("real_time_clock");
				return;
			}
			if (payload[0] == 0) {
				if (payload.length != 9) {
					problem("real_time_clock");
					return;
				}
				long absolute = 0;
				for (int i = 1; i < 9; i++) {
					absolute = absolute << 8 | (payload[i] & 0xFF);
				}
				if (absolute < 0 || absolute > MAX_EPOCH_MS) {
					problem("real_time_clock");
					return;
				}
				wallClock = absolute;
				if (firstWallClockMs == null) {
					firstWallClockMs = absolute;
				}
			} else {
				if (payload.length != 1) {
					problem("real_time_clock");
					return;
				}
				if (wallClock != null) {
					wallClock += MS_PER_TICK + payload[0];
				}
			}
			if (wallClock != null) {
				lastWallClockMs = wallClock;
			}
		}

		/**
		 * Validates FlashbackVoiceChatSound wire layout: UUID (16), VarInt sample count, short[samples], byte kind
		 * (0 static: 0 bytes; 1 locational: 3 doubles + float = 28 bytes; 2 entity: boolean + float = 5 bytes).
		 */
		private void voiceChatSound(byte[] payload) {
			int pos = 16;
			if (payload.length < pos + 1) {
				problem("voice_chat_sound");
				return;
			}
			int samples = 0;
			int shift = 0;
			int varIntBytes = 0;
			while (true) {
				if (pos >= payload.length || varIntBytes >= 5) {
					problem("voice_chat_sound");
					return;
				}
				int b = payload[pos++] & 0xFF;
				varIntBytes++;
				if (varIntBytes == 5 && ((b & 0xF0) != 0 || (b & 0x80) != 0)) {
					problem("voice_chat_sound");
					return;
				}
				samples |= (b & 0x7F) << shift;
				if ((b & 0x80) == 0) {
					break;
				}
				shift += 7;
			}
			int remaining = payload.length - pos;
			if (samples < 0 || samples > MAX_VOICE_CHAT_SAMPLES || samples * 2L > remaining) {
				problem("voice_chat_sound");
				return;
			}
			pos += samples * 2;
			if (pos >= payload.length) {
				problem("voice_chat_sound");
				return;
			}
			int kind = payload[pos++] & 0xFF;
			int extra = switch (kind) {
				case 0 -> 0;
				case 1 -> 28;
				case 2 -> 5;
				default -> -1;
			};
			if (extra < 0 || payload.length - pos != extra) {
				problem("voice_chat_sound");
			}
		}

		private void checkChunkCacheAction(byte[] payload) {
			int value = 0;
			int shift = 0;
			int pos = 0;
			while (true) {
				if (pos >= payload.length || shift >= 35) {
					chunkCacheError("chunk_cache_action_invalid");
					return;
				}
				int b = payload[pos++] & 0xFF;
				value |= (b & 0x7F) << shift;
				if ((b & 0x80) == 0) {
					break;
				}
				shift += 7;
			}
			if (pos != payload.length) {
				problem("level_chunk_cached_trailing");
			}
			String error = chunkCache.validateIndex(value);
			if (error != null) {
				chunkCacheError(error);
			}
		}

		private IOException corrupt(String what) {
			return new IOException("Corrupt replay: segment " + segment.name() + " is not readable (" + what + ")");
		}
	}

	/** Wall clock at the current client tick, carried across segments. */
	private Long wallClock;
}
