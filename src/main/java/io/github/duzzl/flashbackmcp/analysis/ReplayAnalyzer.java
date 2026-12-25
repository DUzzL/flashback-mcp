package io.github.duzzl.flashbackmcp.analysis;

import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import io.github.duzzl.flashbackmcp.analysis.decode.RecordingDecoder;
import io.github.duzzl.flashbackmcp.analysis.reader.ChunkCache;
import io.github.duzzl.flashbackmcp.analysis.reader.FlashbackReader;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import io.github.duzzl.flashbackmcp.project.ReplayFiles;
import io.github.duzzl.flashbackmcp.project.ReplayInfo;
import io.github.duzzl.replaycore.analysis.EventCollector;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleConsumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Runs our Flashback reader and the decoder over a working copy and caches the result as JSON in the project's analysis
 * folder, keyed by the replay's segments (not the whole file: Flashback keeps keyframes outside the zip, and a working
 * copy's metadata gets a new uuid, neither of which changes what is analyzed).
 */
public final class ReplayAnalyzer {
	/**
	 * Bump when our reader or decoder changes what it finds; older caches are ignored, and opening a replay needs an
	 * analysis of this version. Changes of the shared extraction and format have their own version
	 * ({@link ReplayAnalysis#MODEL_VERSION}). 8: Flashback replays (our own reader; identity from the segments,
	 * wall-clock time). 10: component decode-work bound, resource-pack push refusal, custom-payload refusal,
	 * configuration-packet validation, Flashback action/play-packet preconditions, and chunk-cache validation.
	 * 11: chunk-cache entries included in cacheKey/contentSha256 and packet-ID checked, voice_chat_sound validation,
	 * show_dialog/item-stack/number-format text guards, configuration custom_payload allowlist, Identifier check on
	 * optional action names, strict Flashback action framing, and trailing-byte/POV-index checks. 12: unsafeTextReasons
	 * breakdown. 13: recording player UUID (from create_local_player), presence intervals, moving non-player entities.
	 */
	private static final int DECODER_VERSION = 13;
	/** Stored in every cache file and part of its key. */
	public static final int VERSION = ReplayAnalysis.version(DECODER_VERSION);
	private static final Gson GSON = new GsonBuilder()
			.setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
			.disableHtmlEscaping()
			.create();
	/** Maximum JSON analysis cache file size parsed into memory (full-cap analyses stay below ~280 MiB). */
	public static final long MAX_CACHE_FILE_BYTES = 320L * 1024 * 1024;
	/** Small bounded in-memory LRU cache so concurrent callers share one parsed ReplayAnalysis. */
	private static final int MAX_MEMORY_CACHE_ENTRIES = 2;
	private static final Set<String> UNPLAYABLE_READER_PROBLEMS = Set.of(
			"unknown_action", "next_tick_in_snapshot", "next_tick_payload", "level_chunk_cached_trailing",
			"real_time_clock", "voice_chat_sound");

	private record CachedAnalysis(Object fileKey, long size, long modifiedMs, ReplayAnalysis analysis) {
	}

	private static final Object LOAD_LOCK = new Object();
	private static final Map<Path, CachedAnalysis> MEMORY_CACHE = new LinkedHashMap<>(4, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<Path, CachedAnalysis> eldest) {
			return size() > MAX_MEMORY_CACHE_ENTRIES;
		}
	};

	private ReplayAnalyzer() {
	}

	/**
	 * Cache key: the segment list (name, duration, forcePlaySnapshot, and CRC-32 and size from the zip directory, cheap),
	 * the analyzer version and the analysis settings baked into the result (sampling interval, cluster radius and gap).
	 * The key is a file name: hex digits, '-', 'v' and 'c' only.
	 */
	public static String cacheKey(Path replay, FlashbackMcpConfig.Analysis config) throws IOException {
		String settings = config.positionSampleSeconds + "/" + config.blockClusterRadius + "/" + config.blockClusterGapSeconds;
		return recordingKey(replay) + String.format(Locale.ROOT, "-c%08x", settings.hashCode());
	}

	/** The segments' identity (from metadata.json and the zip directory) plus the analyzer version. */
	public static String recordingKey(Path replay) throws IOException {
		List<ReplayFiles.Segment> segments = ReplayFiles.readSegments(replay);
		MessageDigest digest = sha256();
		try (ZipFile zip = new ZipFile(replay.toFile(), StandardCharsets.UTF_8)) {
			for (ReplayFiles.Segment segment : segments) {
				ZipEntry entry = zip.getEntry(segment.name());
				if (entry == null || entry.isDirectory()) {
					throw new IOException("The replay archive is missing a segment file its metadata lists");
				}
				digest.update((segment.name() + " " + segment.durationTicks() + " " + segment.forcePlaySnapshot() + " "
						+ Long.toHexString(entry.getCrc()) + " " + entry.getSize() + "\n").getBytes(StandardCharsets.UTF_8));
			}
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
			digest.update("chunk_caches\n".getBytes(StandardCharsets.UTF_8));
			for (ZipEntry cache : caches) {
				digest.update((cache.getName() + " " + Long.toHexString(cache.getCrc()) + " " + cache.getSize() + "\n")
						.getBytes(StandardCharsets.UTF_8));
			}
		} catch (ZipException e) {
			throw new IOException("Not a valid replay archive", e);
		}
		return HexFormat.of().formatHex(digest.digest(), 0, 12) + String.format(Locale.ROOT, "-v%d", VERSION);
	}

	/**
	 * Analyzes a replay: reads every segment with {@link FlashbackReader} and decodes the actions. The content hash
	 * ({@link ReplayAnalysis#recordingSha256}) is computed in the same pass.
	 *
	 * @param expectedProtocol the running game's protocol; replays from other versions (or without a protocol) are
	 *                         refused because packet IDs and formats differ
	 * @param progress         fraction of the replay read
	 * @param cancelled        checked before every action; when true, the analysis stops with an InterruptedException
	 */
	public static ReplayAnalysis analyze(Path replay, ReplayInfo info, int expectedProtocol, FlashbackMcpConfig.Analysis config,
										 DoubleConsumer progress, BooleanSupplier cancelled) throws IOException, InterruptedException {
		requireProtocol(info, expectedProtocol);
		String key = cacheKey(replay, config);
		EventCollector collector = new EventCollector(config.positionSampleSeconds, config.blockClusterRadius,
				config.blockClusterGapSeconds, EventCollector.Limits.DEFAULT);
		RecordingDecoder decoder = new RecordingDecoder(collector);
		decoder.setCancelled(cancelled);
		ReplayAnalysis analysis;
		try (FlashbackReader reader = FlashbackReader.open(replay)) {
			try {
				reader.read(decoder, progress, cancelled, RecordingDecoder.levelChunkPacketId());
			} catch (RecordingDecoder.DecodeCancelledException e) {
				throw new InterruptedException("Analysis cancelled");
			}
			int unplayableFromReader = 0;
			String firstReaderReason = null;
			for (Map.Entry<String, Integer> problem : reader.problems().entrySet()) {
				for (int i = 0; i < problem.getValue(); i++) {
					collector.decodeError("reader:" + problem.getKey());
				}
				if (UNPLAYABLE_READER_PROBLEMS.contains(problem.getKey())) {
					unplayableFromReader += problem.getValue();
					if (firstReaderReason == null) {
						firstReaderReason = problem.getKey();
					}
				}
			}
			int durationMs = reader.totalTicks() * FlashbackReader.MS_PER_TICK;
			collector.tick(durationMs);
			analysis = collector.finish(durationMs, info.mcVersion(), info.protocol(), decoder.packetCount(), key);
			analysis.truncated |= reader.truncated();
			analysis.recordingSha256 = reader.contentSha256();
			analysis.recordedStartEpochMs = reader.firstWallClockMs();
			analysis.recordedEndEpochMs = reader.lastWallClockMs();
			analysis.resourcePackPushes = decoder.resourcePackPushes();
			analysis.firstResourcePackPushMs = decoder.firstResourcePackPushMs();
			analysis.unsafeCustomPayloads = decoder.unsafeCustomPayloads();
			analysis.firstUnsafeCustomPayloadMs = decoder.firstUnsafeCustomPayloadMs();
			analysis.unplayableActions = unplayableFromReader + decoder.unplayableActions();
			if (decoder.unplayableActions() > 0 && (firstReaderReason == null || decoder.firstUnplayableActionMs() != null)) {
				analysis.firstUnplayableActionMs = decoder.firstUnplayableActionMs();
				analysis.firstUnplayableReason = firstReaderReason != null ? firstReaderReason : decoder.firstUnplayableReason();
			} else if (firstReaderReason != null) {
				analysis.firstUnplayableReason = firstReaderReason;
			}
			analysis.invalidChunkCaches = reader.chunkCacheErrors();
			analysis.firstChunkCacheError = reader.firstChunkCacheError();
		}
		return analysis;
	}

	/** The protocol check of {@link #analyze}: only replays from this game's version (and with a protocol) are read. */
	public static void requireProtocol(ReplayInfo info, int expectedProtocol) throws IOException {
		if (info.protocol() != expectedProtocol) {
			throw new IOException("This replay was recorded with Minecraft " + info.mcVersion() + " (protocol "
					+ (info.protocol() == 0 ? "unknown" : info.protocol()) + "); only replays recorded on this game's version (protocol "
					+ expectedProtocol + ") can be analyzed.");
		}
	}

	/**
	 * SHA-256 of the replay content (see {@link FlashbackReader#contentSha256(Path, BooleanSupplier)}). Unlike the cache
	 * key, which uses the CRC and size that whoever made the file wrote into the zip directory, it identifies what
	 * Flashback will play. The CRC-32 of every segment must match the zip directory.
	 *
	 * @param cancelled polled every MiB; when true, hashing stops with an InterruptedException
	 */
	public static String contentSha256(Path replay, BooleanSupplier cancelled) throws IOException, InterruptedException {
		return FlashbackReader.contentSha256(replay, cancelled);
	}

	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * The cached analysis for a key, if one of this analyzer version exists, fits within {@link #MAX_CACHE_FILE_BYTES},
	 * and is readable. Reuses a small bounded in-memory LRU cache keyed by normalized path, file key, size, and mtime so
	 * concurrent callers share one parsed object graph. Callers must treat the returned object as read-only.
	 */
	public static Optional<ReplayAnalysis> load(Path analysisDir, String key) {
		Path file = analysisDir.resolve(key + ".json").toAbsolutePath().normalize();
		BasicFileAttributes attrs;
		try {
			attrs = Files.readAttributes(file, BasicFileAttributes.class);
		} catch (IOException e) {
			return Optional.empty();
		}
		if (!attrs.isRegularFile() || attrs.size() > MAX_CACHE_FILE_BYTES) {
			return Optional.empty();
		}
		CachedAnalysis hit = lookupCache(file, attrs);
		if (hit != null) {
			return Optional.of(hit.analysis());
		}
		synchronized (LOAD_LOCK) {
			try {
				attrs = Files.readAttributes(file, BasicFileAttributes.class);
			} catch (IOException e) {
				return Optional.empty();
			}
			if (!attrs.isRegularFile() || attrs.size() > MAX_CACHE_FILE_BYTES) {
				return Optional.empty();
			}
			hit = lookupCache(file, attrs);
			if (hit != null) {
				return Optional.of(hit.analysis());
			}
			try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
				ReplayAnalysis analysis = GSON.fromJson(reader, ReplayAnalysis.class);
				if (analysis == null || analysis.analyzerVersion != VERSION || !key.equals(analysis.recordingKey)) {
					return Optional.empty();
				}
				synchronized (MEMORY_CACHE) {
					MEMORY_CACHE.put(file, new CachedAnalysis(attrs.fileKey(), attrs.size(), attrs.lastModifiedTime().toMillis(), analysis));
				}
				return Optional.of(analysis);
			} catch (IOException | JsonParseException e) {
				return Optional.empty();
			}
		}
	}

	private static CachedAnalysis lookupCache(Path file, BasicFileAttributes attrs) {
		synchronized (MEMORY_CACHE) {
			CachedAnalysis cached = MEMORY_CACHE.get(file);
			if (cached != null
					&& cached.size() == attrs.size()
					&& cached.modifiedMs() == attrs.lastModifiedTime().toMillis()
					&& Objects.equals(cached.fileKey(), attrs.fileKey())) {
				return cached;
			}
			return null;
		}
	}

	public static void save(Path analysisDir, ReplayAnalysis analysis) throws IOException {
		analysis.analyzerVersion = VERSION;
		Files.createDirectories(analysisDir);
		Path target = analysisDir.resolve(analysis.recordingKey + ".json").toAbsolutePath().normalize();
		Path temp = analysisDir.resolve(analysis.recordingKey + ".json.tmp");
		try (Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
			GSON.toJson(analysis, writer);
		}
		synchronized (LOAD_LOCK) {
			Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			synchronized (MEMORY_CACHE) {
				MEMORY_CACHE.remove(target);
			}
		}
	}
}
