package io.github.duzzl.flashbackmcp.analysis.reader;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Level chunk packets referenced by {@code level_chunk_cached} actions. The
 * index is global for the whole replay; file {@code level_chunk_caches/<f>} holds indices {@code f * 10000} to
 * {@code f * 10000 + 9999} in order, each entry an int32 length and a game packet (VarInt id + body of
 * {@code level_chunk_with_light}). A file is inflated when one of its indices is first asked for; one file is kept at a
 * time. The legacy single file {@code level_chunk_cache} is not read (Flashback's playback ignores it too).
 */
public final class ChunkCache {
	public static final int ENTRIES_PER_FILE = 10_000;
	public static final String FOLDER = "level_chunk_caches/";
	/** Highest cache file number accepted; with 10,000 entries each this keeps indices within an int. */
	public static final int MAX_FILES = 100_000;
	/** Inflated size of one cache file at most (it is held in memory while used). */
	public static final int MAX_FILE_BYTES = 1024 * 1024 * 1024;
	/** Inflated size of all cache files together at most; a small archive could otherwise inflate to terabytes. */
	public static final long MAX_TOTAL_BYTES = 32L * 1024 * 1024 * 1024;
	private static final int STREAM_BUFFER_BYTES = 64 * 1024;

	private final ZipFile zip;
	private int loadedFile = -1;
	private byte[] data;
	/** Start and end of each entry's packet in {@link #data}. */
	private int[] starts;
	private int[] ends;
	private int count;
	/** Entry counts validated by {@link #validateAll(BooleanSupplier)}. */
	private Map<Integer, Integer> validatedCounts;
	/** Inflated size of the files validated so far. */
	private long inflatedBytes;

	private final long maxTotalBytes;

	ChunkCache(ZipFile zip) {
		this(zip, MAX_TOTAL_BYTES);
	}

	/** @param maxTotalBytes instead of {@link #MAX_TOTAL_BYTES} */
	ChunkCache(ZipFile zip, long maxTotalBytes) {
		this.zip = zip;
		this.maxTotalBytes = maxTotalBytes;
	}

	/** Whether the index can exist at all (not whether the file holds it). */
	public static boolean validIndex(int index) {
		return index >= 0 && index / ENTRIES_PER_FILE < MAX_FILES;
	}

	/** Result of validating every {@code level_chunk_caches/<n>} file in the archive. */
	public record ValidationResult(int errorCount, String firstError) {
	}

	/**
	 * Streams and validates every {@code level_chunk_caches/<n>} entry in the archive without retaining the inflated
	 * packet bytes: checks entry naming, bounded inflation, CRC-32, entry count, entry lengths, and truncation.
	 */
	public ValidationResult validateAll(BooleanSupplier cancelled) throws InterruptedException {
		return validateAll(cancelled, -1);
	}

	/**
	 * Streams and validates every {@code level_chunk_caches/<n>} entry in the archive without retaining the inflated
	 * packet bytes. When {@code expectedPacketId >= 0}, every entry must be non-empty and start with a valid VarInt
	 * matching {@code expectedPacketId} (i.e. {@code level_chunk_with_light}).
	 */
	public synchronized ValidationResult validateAll(BooleanSupplier cancelled, int expectedPacketId) throws InterruptedException {
		Map<Integer, Integer> counts = new HashMap<>();
		inflatedBytes = 0;
		int errors = 0;
		String firstError = null;
		Enumeration<? extends ZipEntry> entries = zip.entries();
		int skipped = 0;
		while (entries.hasMoreElements()) {
			if (Thread.currentThread().isInterrupted()) {
				throw new InterruptedException("Analysis cancelled");
			}
			ZipEntry entry = entries.nextElement();
			String name = entry.getName();
			if (!name.startsWith(FOLDER) || name.equals(FOLDER) || entry.isDirectory()) {
				if ((++skipped & 1023) == 0 && cancelled.getAsBoolean()) {
					throw new InterruptedException("Analysis cancelled");
				}
				continue;
			}
			if (cancelled.getAsBoolean()) {
				throw new InterruptedException("Analysis cancelled");
			}
			int file = parseFileNumber(name.substring(FOLDER.length()));
			if (file < 0) {
				errors++;
				if (firstError == null) {
					firstError = "chunk_cache_name";
				}
				continue;
			}
			try {
				int entryCount = validateEntry(entry, expectedPacketId, cancelled);
				counts.put(file, entryCount);
			} catch (IOException e) {
				errors++;
				if (firstError == null) {
					firstError = errorToken(e);
				}
			}
		}
		this.validatedCounts = counts;
		return new ValidationResult(errors, firstError);
	}

	/**
	 * Checks whether a {@code level_chunk_cached} global index references a valid entry in a validated cache file.
	 * Returns null when valid, or a short fixed error token when invalid.
	 */
	public synchronized String validateIndex(int index) {
		if (!validIndex(index)) {
			return "chunk_cache_index";
		}
		if (validatedCounts == null) {
			return null;
		}
		int file = index / ENTRIES_PER_FILE;
		Integer entryCount = validatedCounts.get(file);
		if (entryCount == null) {
			return "chunk_cache_missing_file";
		}
		int position = index % ENTRIES_PER_FILE;
		if (position >= entryCount) {
			return "chunk_cache_oob";
		}
		return null;
	}

	private static int parseFileNumber(String suffix) {
		if (suffix.isEmpty() || suffix.length() > 6) {
			return -1;
		}
		if (suffix.length() > 1 && suffix.charAt(0) == '0') {
			return -1;
		}
		int value = 0;
		for (int i = 0; i < suffix.length(); i++) {
			char c = suffix.charAt(i);
			if (c < '0' || c > '9') {
				return -1;
			}
			value = value * 10 + (c - '0');
		}
		return value < MAX_FILES ? value : -1;
	}

	private static String errorToken(IOException e) {
		String msg = e.getMessage();
		if (msg == null) {
			return "chunk_cache_corrupt";
		}
		if (msg.contains("checksum")) {
			return "chunk_cache_crc";
		}
		if (msg.contains("larger than")) {
			return "chunk_cache_size";
		}
		if (msg.contains("invalid length")) {
			return "chunk_cache_length";
		}
		if (msg.contains("ends inside")) {
			return "chunk_cache_truncated";
		}
		if (msg.contains("more than")) {
			return "chunk_cache_entries";
		}
		if (msg.contains("invalid packet id")) {
			return "chunk_cache_packet_id";
		}
		return "chunk_cache_corrupt";
	}

	private int validateEntry(ZipEntry entry, int expectedPacketId, BooleanSupplier cancelled) throws IOException, InterruptedException {
		CRC32 crc = new CRC32();
		byte[] buffer = new byte[STREAM_BUFFER_BYTES];
		long totalBytes = 0;
		int entries = 0;
		int headerBytes = 0;
		int header = 0;
		long remainingEntryBytes = 0;
		boolean checkingPacketId = false;
		int packetIdBytes = 0;
		int packetId = 0;
		int packetIdShift = 0;
		try (InputStream in = zip.getInputStream(entry)) {
			int read;
			while ((read = in.read(buffer)) >= 0) {
				if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
					throw new InterruptedException("Analysis cancelled");
				}
				if (read == 0) {
					continue;
				}
				totalBytes += read;
				if (totalBytes > MAX_FILE_BYTES) {
					throw new IOException("A chunk cache file of the replay is larger than " + (MAX_FILE_BYTES >> 20) + " MiB uncompressed");
				}
				inflatedBytes += read;
				if (inflatedBytes > maxTotalBytes) {
					throw new IOException("The chunk cache files of the replay are larger than " + (maxTotalBytes >> 20) + " MiB uncompressed");
				}
				crc.update(buffer, 0, read);
				int offset = 0;
				while (offset < read) {
					if (remainingEntryBytes > 0) {
						if (checkingPacketId) {
							int b = buffer[offset++] & 0xFF;
							remainingEntryBytes--;
							packetIdBytes++;
							if (packetIdBytes == 5 && ((b & 0xF0) != 0 || (b & 0x80) != 0)) {
								throw new IOException("A chunk cache file of the replay has an entry with an invalid packet id");
							}
							packetId |= (b & 0x7F) << packetIdShift;
							if ((b & 0x80) == 0) {
								checkingPacketId = false;
								if (packetId != expectedPacketId) {
									throw new IOException("A chunk cache file of the replay has an entry with an invalid packet id");
								}
							} else {
								packetIdShift += 7;
								if (packetIdBytes >= 5 || remainingEntryBytes == 0) {
									throw new IOException("A chunk cache file of the replay has an entry with an invalid packet id");
								}
							}
							continue;
						}
						int skip = (int) Math.min(remainingEntryBytes, read - offset);
						remainingEntryBytes -= skip;
						offset += skip;
						continue;
					}
					if (headerBytes == 0 && entries >= ENTRIES_PER_FILE) {
						throw new IOException("A chunk cache file of the replay has more than " + ENTRIES_PER_FILE + " entries");
					}
					header = (header << 8) | (buffer[offset++] & 0xFF);
					headerBytes++;
					if (headerBytes == 4) {
						int length = header;
						headerBytes = 0;
						header = 0;
						if (length < 0 || length > FlashbackReader.MAX_RECORD_BYTES) {
							throw new IOException("A chunk cache file of the replay has an entry of invalid length");
						}
						if (expectedPacketId >= 0) {
							if (length == 0) {
								throw new IOException("A chunk cache file of the replay has an entry with an invalid packet id");
							}
							checkingPacketId = true;
							packetIdBytes = 0;
							packetId = 0;
							packetIdShift = 0;
						}
						entries++;
						remainingEntryBytes = length;
					}
				}
			}
		} catch (ZipException e) {
			throw new IOException("A chunk cache file of the replay cannot be inflated", e);
		}
		if (headerBytes != 0 || remainingEntryBytes != 0 || checkingPacketId) {
			throw new IOException("A chunk cache file of the replay ends inside an entry");
		}
		if (entry.getCrc() != -1 && crc.getValue() != entry.getCrc()) {
			throw new IOException("A chunk cache file of the replay is damaged (its checksum does not match)");
		}
		return entries;
	}

	/**
	 * The game packet stored at a global cache index (VarInt packet id + body).
	 *
	 * @throws IOException if the index is invalid, its file is missing or too large, or the file is corrupt
	 */
	public synchronized byte[] packet(int index) throws IOException {
		if (!validIndex(index)) {
			throw new IOException("Invalid chunk cache index " + index);
		}
		int file = index / ENTRIES_PER_FILE;
		if (file != loadedFile) {
			load(file);
		}
		int position = index % ENTRIES_PER_FILE;
		if (position >= count) {
			throw new IOException("Chunk cache index " + index + " is not in the replay's chunk cache");
		}
		return Arrays.copyOfRange(data, starts[position], ends[position]);
	}

	/** Entries in the cache file that holds the index (loads it). */
	public synchronized int entriesInFileOf(int index) throws IOException {
		if (!validIndex(index)) {
			throw new IOException("Invalid chunk cache index " + index);
		}
		int file = index / ENTRIES_PER_FILE;
		if (file != loadedFile) {
			load(file);
		}
		return count;
	}

	private void load(int file) throws IOException {
		loadedFile = -1;
		data = null;
		starts = null;
		ends = null;
		count = 0;
		ZipEntry entry = zip.getEntry(FOLDER + file);
		if (entry == null || entry.isDirectory()) {
			throw new IOException("The replay has no chunk cache file " + file);
		}
		byte[] bytes;
		CRC32 crc = new CRC32();
		try (InputStream in = zip.getInputStream(entry)) {
			bytes = in.readNBytes(MAX_FILE_BYTES + 1);
		} catch (ZipException e) {
			throw new IOException("A chunk cache file of the replay cannot be inflated", e);
		}
		if (bytes.length > MAX_FILE_BYTES) {
			throw new IOException("A chunk cache file of the replay is larger than " + (MAX_FILE_BYTES >> 20) + " MiB uncompressed");
		}
		crc.update(bytes);
		if (entry.getCrc() != -1 && crc.getValue() != entry.getCrc()) {
			throw new IOException("A chunk cache file of the replay is damaged (its checksum does not match)");
		}
		int[] starts = new int[ENTRIES_PER_FILE];
		int[] ends = new int[ENTRIES_PER_FILE];
		int entries = 0;
		int position = 0;
		while (position < bytes.length) {
			if (entries >= ENTRIES_PER_FILE) {
				throw new IOException("A chunk cache file of the replay has more than " + ENTRIES_PER_FILE + " entries");
			}
			if (bytes.length - position < 4) {
				throw new IOException("A chunk cache file of the replay ends inside an entry");
			}
			int length = (bytes[position] & 0xFF) << 24 | (bytes[position + 1] & 0xFF) << 16 | (bytes[position + 2] & 0xFF) << 8
					| bytes[position + 3] & 0xFF;
			position += 4;
			if (length < 0 || length > FlashbackReader.MAX_RECORD_BYTES || length > bytes.length - position) {
				throw new IOException("A chunk cache file of the replay has an entry of invalid length");
			}
			starts[entries] = position;
			ends[entries] = position + length;
			entries++;
			position += length;
		}
		data = bytes;
		this.starts = Arrays.copyOf(starts, entries);
		this.ends = Arrays.copyOf(ends, entries);
		count = entries;
		loadedFile = file;
	}
}
