package io.github.duzzl.flashbackmcp.project;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.duzzl.replaycore.analysis.TextSanitizer;
import io.github.duzzl.replaycore.project.FileRetention;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Read-only access to Flashback replay files (zip archives): listing, metadata and hashing, plus the archive check and
 * the identity rewrite for working copies. Originals are only ever opened for reading here.
 *
 * <p>Layout of a Flashback replay: {@code metadata.json}, an optional
 * {@code icon.png}, segment files {@code c0.flashback}, {@code c1.flashback}, ... in the key order of
 * {@code metadata.chunks}, and deduplicated level chunks in {@code level_chunk_caches/<n>} (older replays:
 * {@code level_chunk_cache}).
 */
public final class ReplayFiles {
	public static final String EXTENSION = ".zip";
	public static final String METADATA_ENTRY = "metadata.json";
	public static final String ICON_ENTRY = "icon.png";
	/** Replay ticks per second. Flashback records one {@code next_tick} per game tick. */
	public static final int TICKS_PER_SECOND = 20;
	/** Folder levels below the replay folder that are listed (Flashback's own list shows subfolders). */
	static final int MAX_DEPTH = 4;
	/** Most replay files listed; a folder with more is cut off, newest first. */
	static final int MAX_LISTED = 5000;
	/** metadata.json, inflated. Mod versions and markers make it grow, so this is generous. */
	static final int MAX_METADATA_BYTES = 4 * 1024 * 1024;
	static final int MAX_MARKERS = 1000;
	static final int MAX_SEGMENTS = 10_000;
	/** Longest replay accepted, in ticks (about 2 weeks); also keeps tick sums far from int overflow. */
	static final long MAX_TOTAL_TICKS = 24_192_000L;

	/** Segment file names as Flashback writes them ({@code "c" + index + ".flashback"}). */
	private static final Pattern SEGMENT_NAME = Pattern.compile("c[0-9]{1,6}\\.flashback");
	/** Chunk cache files ({@code level_chunk_caches/<n>}). */
	private static final Pattern CHUNK_CACHE_NAME = Pattern.compile("level_chunk_caches/[0-9]{1,9}");
	static final String LEGACY_CHUNK_CACHE = "level_chunk_cache";
	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

	private ReplayFiles() {
	}

	// ---- listing ----

	/**
	 * Regular {@code *.zip} files in {@code folder} and its subfolders (up to {@link #MAX_DEPTH} levels, links are not
	 * followed), newest first.
	 */
	public static List<Path> list(Path folder) throws IOException {
		List<Path> files = new ArrayList<>();
		if (Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
			collect(folder, 0, files);
		}
		files.sort(Comparator.comparing(ReplayFiles::lastModifiedOrEpoch).reversed());
		return files.size() > MAX_LISTED ? new ArrayList<>(files.subList(0, MAX_LISTED)) : files;
	}

	private static void collect(Path folder, int depth, List<Path> files) throws IOException {
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder)) {
			for (Path path : stream) {
				if (files.size() >= MAX_LISTED * 2) {
					return;
				}
				if (isReplayFile(path)) {
					files.add(path);
				} else if (depth < MAX_DEPTH && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
					collect(path, depth + 1, files);
				}
			}
		}
	}

	/**
	 * The ID of a replay for the tools: its path relative to the replay folder, with '/' between folders. It is only
	 * ever compared with the IDs of a fresh listing, never joined into a path.
	 */
	public static String id(Path folder, Path file) {
		Path relative = folder.relativize(file);
		List<String> parts = new ArrayList<>();
		relative.forEach(part -> parts.add(part.toString()));
		return String.join("/", parts);
	}

	/** Finds a replay by its exact ID (see {@link #id}) in the listing; the ID is never joined into a path. */
	public static Optional<Path> find(Path folder, String replayId) throws IOException {
		if (replayId == null) {
			return Optional.empty();
		}
		for (Path path : list(folder)) {
			if (id(folder, path).equals(replayId)) {
				return Optional.of(path);
			}
		}
		return Optional.empty();
	}

	private static boolean isReplayFile(Path path) {
		return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(EXTENSION)
				&& Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
	}

	private static long lastModifiedOrEpoch(Path path) {
		try {
			return Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis();
		} catch (IOException e) {
			return 0;
		}
	}

	// ---- metadata ----

	/** One segment of {@code metadata.chunks}, in playback order. */
	public record Segment(String name, int durationTicks, boolean forcePlaySnapshot) {
	}

	/** Reads and checks {@code metadata.json}. Everything in it is untrusted: text is cleaned and shortened. */
	public static ReplayInfo readInfo(Path file) throws IOException {
		return readInfo(file, file.getFileName().toString());
	}

	/** @param id the replay's ID for the tools (see {@link #id}) */
	public static ReplayInfo readInfo(Path file, String id) throws IOException {
		BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		JsonObject meta;
		boolean icon;
		try (ZipFile zip = new ZipFile(file.toFile(), StandardCharsets.UTF_8)) {
			meta = readMetadata(zip);
			icon = zip.getEntry(ICON_ENTRY) != null;
		} catch (ZipException e) {
			throw new IOException("Not a valid replay archive", e);
		}
		return info(meta, id, attributes, icon);
	}

	/** The segments of a replay file in playback order, from its {@code metadata.json}. */
	public static List<Segment> readSegments(Path file) throws IOException {
		try (ZipFile zip = new ZipFile(file.toFile(), StandardCharsets.UTF_8)) {
			return segments(readMetadata(zip));
		} catch (ZipException e) {
			throw new IOException("Not a valid replay archive", e);
		}
	}

	private static ReplayInfo info(JsonObject meta, String id, BasicFileAttributes attributes, boolean icon) throws IOException {
		try {
			UUID uuid = uuid(meta);
			if (!meta.has("name") || !meta.get("name").isJsonPrimitive()) {
				throw new IOException("Not a Flashback replay: metadata.json has no name");
			}
			List<Segment> segments = segments(meta);
			long totalTicks = 0;
			for (Segment segment : segments) {
				totalTicks += segment.durationTicks();
			}
			if (totalTicks > MAX_TOTAL_TICKS) {
				throw new IOException("The replay is longer than " + MAX_TOTAL_TICKS / TICKS_PER_SECOND / 3600 + " hours");
			}
			List<ReplayInfo.Marker> markers = markers(meta, totalTicks);
			List<String> moddedRegistries = new ArrayList<>();
			JsonElement namespaces = meta.get("customNamespacesForRegistries");
			if (namespaces != null && namespaces.isJsonObject()) {
				for (String registry : namespaces.getAsJsonObject().keySet()) {
					if (moddedRegistries.size() >= 50) {
						break;
					}
					moddedRegistries.add(TextSanitizer.clean(registry, TEXT_LIMIT));
				}
			}
			JsonElement mods = meta.get("modVersions");
			int modCount = mods != null && mods.isJsonObject() ? mods.getAsJsonObject().size() : 0;
			return new ReplayInfo(id, attributes.size(), attributes.lastModifiedTime().toInstant(), uuid,
					TextSanitizer.clean(meta.get("name").getAsString(), TEXT_LIMIT), TextSanitizer.clean(string(meta, "world_name", ""), TEXT_LIMIT),
					versionToken(string(meta, "version_string", "unknown")), integer(meta, "protocol_version", 0),
					integer(meta, "data_version", 0), (int) totalTicks, segments.size(), icon, modCount, moddedRegistries, markers);
		} catch (RuntimeException e) {
			// Parser messages quote parts of the file (key names, values), which is untrusted text: not passed on.
			throw new IOException("Unreadable replay metadata (" + e.getClass().getSimpleName() + ")", e);
		}
	}

	static JsonObject readMetadata(ZipFile zip) throws IOException {
		String text = readEntry(zip, METADATA_ENTRY, MAX_METADATA_BYTES)
				.orElseThrow(() -> new IOException("Not a Flashback replay: metadata.json is missing"));
		try {
			JsonElement parsed = JsonParser.parseString(text);
			if (!parsed.isJsonObject()) {
				throw new IOException("Not a Flashback replay: metadata.json is not an object");
			}
			return parsed.getAsJsonObject();
		} catch (RuntimeException e) {
			throw new IOException("Unreadable replay metadata (" + e.getClass().getSimpleName() + ")", e);
		}
	}

	private static UUID uuid(JsonObject meta) throws IOException {
		JsonElement value = meta.get("uuid");
		if (value == null || !value.isJsonPrimitive()) {
			throw new IOException("Not a Flashback replay: metadata.json has no uuid");
		}
		try {
			return UUID.fromString(value.getAsString());
		} catch (IllegalArgumentException e) {
			throw new IOException("Not a Flashback replay: the uuid in metadata.json is invalid");
		}
	}

	/** The segments in playback order (the key order of {@code chunks}; never sorted by name). */
	static List<Segment> segments(JsonObject meta) throws IOException {
		JsonElement chunks = meta.get("chunks");
		if (chunks == null || !chunks.isJsonObject()) {
			throw new IOException("Not a Flashback replay: metadata.json has no segment list");
		}
		List<Segment> segments = new ArrayList<>();
		for (Map.Entry<String, JsonElement> entry : chunks.getAsJsonObject().entrySet()) {
			if (segments.size() >= MAX_SEGMENTS) {
				throw new IOException("The replay has more than " + MAX_SEGMENTS + " segments");
			}
			if (!SEGMENT_NAME.matcher(entry.getKey()).matches()) {
				throw new IOException("The replay's segment list contains an invalid file name");
			}
			if (!entry.getValue().isJsonObject()) {
				throw new IOException("The replay's segment list contains an invalid entry");
			}
			JsonObject chunk = entry.getValue().getAsJsonObject();
			JsonElement duration = chunk.get("duration");
			int ticks;
			try {
				ticks = duration != null && duration.isJsonPrimitive() ? duration.getAsInt() : -1;
			} catch (NumberFormatException e) {
				ticks = -1;
			}
			if (ticks < 0) {
				throw new IOException("The replay's segment list contains an invalid duration");
			}
			JsonElement force = chunk.get("forcePlaySnapshot");
			boolean forced = force != null && force.isJsonPrimitive() && force.getAsJsonPrimitive().isBoolean() && force.getAsBoolean();
			segments.add(new Segment(entry.getKey(), ticks, forced));
		}
		if (segments.isEmpty()) {
			throw new IOException("The replay has no segments");
		}
		return segments;
	}

	private static List<ReplayInfo.Marker> markers(JsonObject meta, long totalTicks) {
		List<ReplayInfo.Marker> markers = new ArrayList<>();
		JsonElement all = meta.get("markers");
		if (all == null || !all.isJsonObject()) {
			return markers;
		}
		for (Map.Entry<String, JsonElement> entry : all.getAsJsonObject().entrySet()) {
			if (markers.size() >= MAX_MARKERS) {
				break;
			}
			int tick;
			try {
				tick = Integer.parseInt(entry.getKey());
			} catch (NumberFormatException e) {
				continue;
			}
			if (tick < 0 || tick > totalTicks || !entry.getValue().isJsonObject()) {
				continue;
			}
			JsonObject marker = entry.getValue().getAsJsonObject();
			double[] position = null;
			String dimension = null;
			JsonElement where = marker.get("position");
			if (where != null && where.isJsonObject()) {
				JsonElement xyz = where.getAsJsonObject().get("position");
				if (xyz != null && xyz.isJsonArray() && xyz.getAsJsonArray().size() == 3) {
					JsonArray array = xyz.getAsJsonArray();
					position = new double[]{number(array.get(0)), number(array.get(1)), number(array.get(2))};
				}
				dimension = dimensionName(string(where.getAsJsonObject(), "dimension", null));
			}
			markers.add(new ReplayInfo.Marker(tick, TextSanitizer.clean(string(marker, "description", null), TEXT_LIMIT),
					integer(marker, "colour", 0) & 0xFFFFFF, position, dimension));
		}
		markers.sort(Comparator.comparingInt(ReplayInfo.Marker::tick));
		return markers;
	}

	private static final Pattern RESOURCE_KEY = Pattern.compile("ResourceKey\\[minecraft:dimension / ([a-z0-9_.-]{1,64}:[a-z0-9_./-]{1,128})]");

	/** "minecraft:overworld" from Flashback's {@code ResourceKey[minecraft:dimension / minecraft:overworld]}, else null. */
	static String dimensionName(String raw) {
		if (raw == null) {
			return null;
		}
		var matcher = RESOURCE_KEY.matcher(raw);
		return matcher.matches() ? matcher.group(1) : null;
	}

	// ---- archive check ----

	/** Longest server, world, replay and marker text passed on. */
	static final int TEXT_LIMIT = 64;
	/** icon.png, inflated. Flashback writes a 64x64 PNG. */
	static final long MAX_ICON_BYTES = 1024 * 1024;
	/** Any entry Flashback does not know, inflated. Flashback ignores them, but they are copied with the replay. */
	static final long MAX_OTHER_ENTRY_BYTES = 64L * 1024 * 1024;
	/** All entries except segments and chunk caches together, inflated. */
	static final long MAX_TOTAL_OTHER_BYTES = 256L * 1024 * 1024;
	/** Most entries a replay archive may have: the END record's 16-bit count (ZIP64 is refused). */
	static final int MAX_ENTRIES = 0xFFFE;
	/** Largest replay archive and total copied local-region bytes accepted (4 GiB, matching non-ZIP64 limits). */
	static final long MAX_ARCHIVE_BYTES = 4L * 1024 * 1024 * 1024;
	/** Largest central directory read into memory while checking local entry regions. */
	static final long MAX_CEN_BYTES = 64L * 1024 * 1024;
	/** Metadata keys holding host paths or external directory names that must be stripped from copies. */
	public static final List<String> HOST_PATH_META_KEYS = List.of("distantHorizonPaths", "bobby_world_name");

	private record Checked(long size, long modified) {
	}

	/** Archives that passed {@link #checkArchive}, reused while size and modification time are unchanged. */
	private static final Map<Path, Checked> CHECKED = new ConcurrentHashMap<>();

	/**
	 * Checks the archive before it becomes a working copy. Everything in it is chosen by whoever made the file:
	 * <ul>
	 *   <li>directory layout: standard (non-ZIP64, single-disk) archive within {@link #MAX_ARCHIVE_BYTES} and
	 *   {@link #MAX_ENTRIES}, with every entry's local header and compressed data region strictly before the central
	 *   directory and non-overlapping, so a zip file system rewrite cannot amplify aliased entries;</li>
	 *   <li>entry names: relative, and no two that the zip file system (which Flashback, {@link #rewriteIdentity} and
	 *   {@link SegmentTrim} use) folds into one ({@code x}, {@code x/});</li>
	 *   <li>metadata.json: readable, with a uuid, a name and a valid segment list whose files all exist (and no unlisted
	 *   {@code c<n>.flashback} entries);</li>
	 *   <li>the size and CRC-32 of every entry except segments and chunk caches, counted while inflating (the sizes in
	 *   the zip directory can lie). Segments and chunk caches are large and are read with their own limits by the
	 *   analysis.</li>
	 * </ul>
	 */
	public static void checkArchive(Path file) throws IOException {
		Path key = file.toAbsolutePath().normalize();
		BasicFileAttributes attributes = Files.readAttributes(key, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		Checked stamp = new Checked(attributes.size(), attributes.lastModifiedTime().toMillis());
		if (stamp.equals(CHECKED.get(key))) {
			return;
		}
		int records = checkLocalRegions(key);
		try (ZipFile zip = new ZipFile(key.toFile(), StandardCharsets.UTF_8)) {
			Set<String> names = new HashSet<>();
			List<ZipEntry> others = new ArrayList<>();
			Enumeration<? extends ZipEntry> entries = zip.entries();
			while (entries.hasMoreElements()) {
				ZipEntry entry = entries.nextElement();
				String name = entry.getName();
				if (!safeEntryName(name)) {
					throw new IOException("The replay archive contains an entry with an unsafe path");
				}
				if (!names.add(normalizedEntryName(name))) {
					throw new IOException("The replay archive contains two entries with the same name");
				}
				if (!isBulkEntry(name)) {
					// Directory entries too: they can carry data, and are copied with the archive.
					others.add(entry);
				}
			}
			if (names.size() != records) {
				throw new IOException("The replay archive's directory is invalid");
			}
			JsonObject meta = readMetadata(zip);
			info(meta, key.getFileName().toString(), attributes, false);
			Set<String> listedSegments = new HashSet<>();
			for (Segment segment : segments(meta)) {
				ZipEntry entry = zip.getEntry(segment.name());
				if (entry == null || entry.isDirectory()) {
					throw new IOException("The replay archive is missing a segment file its metadata lists");
				}
				listedSegments.add(segment.name());
			}
			for (String name : names) {
				if (SEGMENT_NAME.matcher(name).matches() && !listedSegments.contains(name)) {
					throw new IOException("The replay archive contains an unlisted segment file");
				}
			}
			long total = 0;
			for (ZipEntry entry : others) {
				long limit = ICON_ENTRY.equals(entry.getName()) ? MAX_ICON_BYTES
						: METADATA_ENTRY.equals(entry.getName()) ? MAX_METADATA_BYTES : MAX_OTHER_ENTRY_BYTES;
				total += readBounded(zip, entry, Math.min(limit, MAX_TOTAL_OTHER_BYTES - total), limit);
			}
		} catch (ZipException e) {
			throw new IOException("Not a valid replay archive", e);
		}
		CHECKED.put(key, stamp);
	}

	/**
	 * Validates the END record, central directory and local entry regions of a zip archive without inflating any entry.
	 * Every central-directory record's local header (including local name and extra lengths), compressed data and
	 * optional data descriptor (12 bytes, or 16 bytes with signature) must lie strictly before the central directory,
	 * must not overlap any other entry's region, and must stay within {@link #MAX_ARCHIVE_BYTES} total.
	 *
	 * @return the number of central-directory records
	 */
	static int checkLocalRegions(Path file) throws IOException {
		return checkLocalRegions(file, MAX_ARCHIVE_BYTES);
	}

	static int checkLocalRegions(Path file, long maxArchiveBytes) throws IOException {
		try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
			long size = ch.size();
			if (size < 22) {
				throw new IOException("Not a valid replay archive");
			}
			if (size > maxArchiveBytes) {
				throw new IOException("The replay archive is larger than allowed");
			}
			int tail = (int) Math.min(size, 22 + 0xFFFF);
			ByteBuffer end = ByteBuffer.allocate(tail).order(ByteOrder.LITTLE_ENDIAN);
			readFully(ch, end, size - tail);
			int eocd = -1;
			for (int i = tail - 22; i >= 0 && eocd < 0; i--) {
				if (end.getInt(i) == 0x06054b50 && i + 22 + Short.toUnsignedInt(end.getShort(i + 20)) == tail) {
					eocd = i;
				}
			}
			if (eocd < 0) {
				throw new IOException("Not a valid replay archive");
			}
			long endPos = size - tail + eocd;
			int diskNo = Short.toUnsignedInt(end.getShort(eocd + 4));
			int cdDisk = Short.toUnsignedInt(end.getShort(eocd + 6));
			int diskEntries = Short.toUnsignedInt(end.getShort(eocd + 8));
			int total = Short.toUnsignedInt(end.getShort(eocd + 10));
			long cenSize = Integer.toUnsignedLong(end.getInt(eocd + 12));
			long cenOffset = Integer.toUnsignedLong(end.getInt(eocd + 16));
			if (total == 0xFFFF || cenSize == 0xFFFFFFFFL || cenOffset == 0xFFFFFFFFL || zip64LocatorBefore(ch, endPos)) {
				throw new IOException("ZIP64 replay archives are not supported");
			}
			if (diskNo != 0 || cdDisk != 0 || diskEntries != total) {
				throw new IOException("Multi-disk replay archives are not supported");
			}
			// Central directory directly before the END record, with no trailing gap.
			if (total > MAX_ENTRIES || cenSize > MAX_CEN_BYTES || cenOffset > endPos || cenOffset + cenSize != endPos) {
				throw new IOException("The replay archive's directory is invalid");
			}
			ByteBuffer cen = ByteBuffer.allocate((int) cenSize).order(ByteOrder.LITTLE_ENDIAN);
			readFully(ch, cen, cenOffset);
			ByteBuffer loc = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
			List<long[]> regions = new ArrayList<>(Math.min(total, 1024));
			long totalCopiedBytes = 0;
			int pos = 0;
			// Inspect every record up to cenSize, not just the first 'total' entries.
			while (pos < cenSize) {
				if (regions.size() >= total || pos + 46 > cenSize || cen.getInt(pos) != 0x02014b50) {
					throw new IOException("The replay archive's directory is invalid");
				}
				int flag = Short.toUnsignedInt(cen.getShort(pos + 8));
				long csize = Integer.toUnsignedLong(cen.getInt(pos + 20));
				long usize = Integer.toUnsignedLong(cen.getInt(pos + 24));
				int cenNameLen = Short.toUnsignedInt(cen.getShort(pos + 28));
				int cenExtraLen = Short.toUnsignedInt(cen.getShort(pos + 30));
				int cenCommentLen = Short.toUnsignedInt(cen.getShort(pos + 32));
				long offset = Integer.toUnsignedLong(cen.getInt(pos + 42));
				if (csize == 0xFFFFFFFFL || usize == 0xFFFFFFFFL || offset == 0xFFFFFFFFL) {
					throw new IOException("ZIP64 replay archives are not supported");
				}
				if (offset > cenOffset - 30) {
					throw new IOException("An entry of the replay archive extends into its directory");
				}
				loc.clear();
				readFully(ch, loc, offset);
				if (loc.getInt(0) != 0x04034b50) {
					throw new IOException("An entry of the replay archive has no local header");
				}
				int localFlag = Short.toUnsignedInt(loc.getShort(6));
				int localNameLen = Short.toUnsignedInt(loc.getShort(26));
				int localExtraLen = Short.toUnsignedInt(loc.getShort(28));
				// Use the local header's name and extra lengths because the zip file system copies them verbatim.
				long dataEnd = offset + 30L + localNameLen + localExtraLen + csize;
				if (dataEnd > cenOffset) {
					throw new IOException("An entry of the replay archive extends into its directory");
				}
				long regionEnd = dataEnd;
				if ((flag & 8) != 0) {
					if ((localFlag & 8) == 0) {
						throw new IOException("An entry of the replay archive has mismatched data descriptor flags");
					}
					// JDK 25 ZipFileSystem#copyLOCEntry unconditionally copies 16 bytes for flag-8 non-ZIP64 entries.
					regionEnd = dataEnd + 16L;
					if (regionEnd > cenOffset) {
						throw new IOException("An entry of the replay archive extends into its directory");
					}
				} else if ((localFlag & 8) != 0) {
					throw new IOException("An entry of the replay archive has mismatched data descriptor flags");
				}
				totalCopiedBytes += regionEnd - offset;
				if (totalCopiedBytes > maxArchiveBytes) {
					throw new IOException("The replay archive is larger than allowed");
				}
				regions.add(new long[]{offset, regionEnd});
				pos += 46 + cenNameLen + cenExtraLen + cenCommentLen;
			}
			if (pos != cenSize || regions.size() != total) {
				throw new IOException("The replay archive's directory is invalid");
			}
			regions.sort(Comparator.comparingLong(r -> r[0]));
			for (int i = 1; i < regions.size(); i++) {
				if (regions.get(i)[0] < regions.get(i - 1)[1]) {
					throw new IOException("The replay archive has overlapping entries");
				}
			}
			return regions.size();
		}
	}

	/** The zip file system switches to ZIP64 values when a ZIP64 locator precedes the END record. */
	private static boolean zip64LocatorBefore(FileChannel ch, long endPos) throws IOException {
		if (endPos < 20) {
			return false;
		}
		ByteBuffer sig = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
		readFully(ch, sig, endPos - 20);
		return sig.getInt(0) == 0x07064b50;
	}

	private static void readFully(FileChannel ch, ByteBuffer buffer, long position) throws IOException {
		while (buffer.hasRemaining()) {
			if (ch.read(buffer, position + buffer.position()) < 0) {
				throw new IOException("Not a valid replay archive");
			}
		}
	}

	/** Segments and chunk caches: large, and read by the analysis with its own limits. */
	static boolean isBulkEntry(String name) {
		return SEGMENT_NAME.matcher(name).matches() || CHUNK_CACHE_NAME.matcher(name).matches() || LEGACY_CHUNK_CACHE.equals(name);
	}

	/**
	 * Inflates an entry, counting the bytes, and compares its CRC-32 with the zip directory.
	 *
	 * @param allowed bytes this entry may have (its own limit, or what is left of the total)
	 * @return the inflated size
	 */
	private static long readBounded(ZipFile zip, ZipEntry entry, long allowed, long ownLimit) throws IOException {
		CRC32 crc = new CRC32();
		byte[] buffer = new byte[1 << 16];
		long size = 0;
		try (InputStream in = zip.getInputStream(entry)) {
			int read;
			while ((read = in.read(buffer)) != -1) {
				size += read;
				if (size > allowed) {
					throw new IOException(size > ownLimit
							? "An entry of the replay archive is larger than " + (ownLimit >> 20) + " MiB uncompressed"
							: "The replay archive's small entries are larger than " + (MAX_TOTAL_OTHER_BYTES >> 20) + " MiB uncompressed");
				}
				crc.update(buffer, 0, read);
			}
		}
		if (entry.getCrc() != -1 && crc.getValue() != entry.getCrc()) {
			throw new IOException("An entry of the replay archive is damaged (its checksum does not match)");
		}
		return size;
	}

	/** Relative, forward-slash names without {@code .}, {@code ..} or empty segments, or drive letters. */
	static boolean safeEntryName(String name) {
		if (name.isEmpty() || name.startsWith("/") || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0) {
			return false;
		}
		String[] segments = name.split("/", -1);
		for (int i = 0; i < segments.length; i++) {
			String segment = segments[i];
			// A directory entry ends with one '/', which leaves one empty last segment.
			boolean trailing = i == segments.length - 1 && i > 0;
			if (segment.equals("..") || segment.equals(".") || (segment.isEmpty() && !trailing)) {
				return false;
			}
		}
		return true;
	}

	/** The name the zip file system uses for an entry: without its trailing '/'. */
	static String normalizedEntryName(String name) {
		return name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
	}

	// ---- working copies ----

	/**
	 * Inspects {@code metadata.json} inside the zip archive (bounded read) and returns any keys from
	 * {@link #HOST_PATH_META_KEYS} present in the top-level JSON object (empty list if none or no metadata.json).
	 */
	public static List<String> findHostPathMetadataKeys(Path archive) throws IOException {
		try (ZipFile zip = new ZipFile(archive.toFile(), StandardCharsets.UTF_8)) {
			Optional<String> text = readEntry(zip, METADATA_ENTRY, MAX_METADATA_BYTES);
			if (text.isEmpty()) {
				return List.of();
			}
			JsonElement parsed = JsonParser.parseString(text.get());
			if (!parsed.isJsonObject()) {
				throw new IOException("Not a Flashback replay: metadata.json is not an object");
			}
			JsonObject meta = parsed.getAsJsonObject();
			List<String> found = new ArrayList<>();
			for (String key : HOST_PATH_META_KEYS) {
				if (meta.has(key)) {
					found.add(key);
				}
			}
			return found.isEmpty() ? List.of() : List.copyOf(found);
		} catch (ZipException e) {
			throw new IOException("Not a valid replay archive", e);
		} catch (RuntimeException e) {
			throw new IOException("Unreadable replay metadata (" + e.getClass().getSimpleName() + ")", e);
		}
	}

	/** Removes host-path metadata fields that Flashback passes to Distant Horizons or Bobby when opening a replay. */
	static void stripHostMetadata(JsonObject meta) {
		for (String key : HOST_PATH_META_KEYS) {
			meta.remove(key);
		}
	}

	/**
	 * Gives a working copy its own identity: replaces the {@code uuid} in its metadata.json and removes host-path
	 * fields ({@code distantHorizonPaths}, {@code bobby_world_name}). Flashback keeps keyframes and visuals in
	 * {@code flashback/editor_states/<uuid>.json}, so a copy with the original's uuid would share (and change) the
	 * original's editor state. The metadata is edited as a JSON tree, so key order (the segment order) and unknown
	 * fields stay as they are. Only metadata.json is rewritten: the zip file system copies every other entry as it is,
	 * without inflating it. Run {@link #checkArchive} first (it refuses names the zip file system folds).
	 *
	 * @return the uuid the copy had before
	 */
	public static UUID rewriteIdentity(Path workingCopy, UUID newUuid) throws IOException {
		JsonObject meta;
		try (ZipFile zip = new ZipFile(workingCopy.toFile(), StandardCharsets.UTF_8)) {
			meta = readMetadata(zip);
		} catch (ZipException e) {
			throw new IOException("Not a valid replay archive", e);
		}
		UUID previous = uuid(meta);
		meta.addProperty("uuid", newUuid.toString());
		stripHostMetadata(meta);
		replaceMetadata(workingCopy, meta, List.of());
		return previous;
	}

	/**
	 * Replaces metadata.json in an archive and deletes the given entries, through the zip file system, which copies all
	 * other entries without inflating them. Runs inside a private temporary directory so any {@code zipfstmp} file left
	 * by a failed rewrite is removed immediately.
	 */
	static void replaceMetadata(Path archive, JsonObject meta, List<String> delete) throws IOException {
		Path abs = archive.toAbsolutePath().normalize();
		Path parent = abs.getParent();
		if (parent == null || !Files.isRegularFile(abs, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Could not rewrite the replay archive");
		}
		checkLocalRegions(abs);
		Path work = Files.createTempDirectory(parent, ".zipfs-");
		Path staged = work.resolve(abs.getFileName());
		boolean committed = false;
		try {
			Files.move(abs, staged);
			try (FileSystem zip = FileSystems.newFileSystem(staged)) {
				for (String name : delete) {
					Files.deleteIfExists(zip.getPath(name));
				}
				Files.write(zip.getPath(METADATA_ENTRY), GSON.toJson(meta).getBytes(StandardCharsets.UTF_8));
			}
			try {
				Files.move(staged, abs, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(staged, abs, StandardCopyOption.REPLACE_EXISTING);
			}
			committed = true;
			CHECKED.remove(abs);
		} catch (IOException | RuntimeException e) {
			// The zip file system quotes entry names in some of its errors: not passed on.
			throw new IOException("Could not rewrite the replay archive (" + e.getClass().getSimpleName() + ")", e);
		} finally {
			if (!committed && Files.exists(staged) && !Files.exists(abs)) {
				try {
					Files.move(staged, abs, StandardCopyOption.REPLACE_EXISTING);
				} catch (IOException ignored) {
					// Best effort; callers delete the target archive on failure.
				}
			}
			try {
				FileRetention.deleteTree(work);
			} catch (IOException ignored) {
				// Best effort cleanup of zipfstmp leftovers.
			}
		}
	}

	// ---- helpers ----

	private static final Pattern VERSION = Pattern.compile("[0-9A-Za-z.+_-]{1,32}");

	/** A Minecraft version such as "26.4"; anything else (it is spliced into messages) becomes "unknown". */
	static String versionToken(String version) {
		return version != null && VERSION.matcher(version).matches() ? version : "unknown";
	}

	private static Optional<String> readEntry(ZipFile zip, String name, int maxBytes) throws IOException {
		ZipEntry entry = zip.getEntry(name);
		if (entry == null || entry.isDirectory()) {
			return Optional.empty();
		}
		try (InputStream in = zip.getInputStream(entry)) {
			byte[] data = in.readNBytes(maxBytes + 1);
			if (data.length > maxBytes) {
				throw new IOException(name + " is larger than " + (maxBytes >> 20) + " MiB");
			}
			return Optional.of(new String(data, StandardCharsets.UTF_8));
		}
	}

	private static String string(JsonObject object, String key, String fallback) {
		JsonElement value = object.get(key);
		return value != null && value.isJsonPrimitive() ? value.getAsString() : fallback;
	}

	private static int integer(JsonObject object, String key, int fallback) {
		JsonElement value = object.get(key);
		try {
			return value != null && value.isJsonPrimitive() ? value.getAsInt() : fallback;
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	private static double number(JsonElement value) {
		try {
			double d = value != null && value.isJsonPrimitive() ? value.getAsDouble() : 0;
			return Double.isFinite(d) ? d : 0;
		} catch (NumberFormatException e) {
			return 0;
		}
	}
}
