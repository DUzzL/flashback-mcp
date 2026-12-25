package io.github.duzzl.flashbackmcp.analysis.reader;

import com.google.gson.JsonObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Builds synthetic Flashback replay archives for tests (standalone writer; no Flashback code). Everything can be bent
 * for malicious inputs: action tables, snapshot sizes, durations, raw bytes.
 */
public final class FlashbackTestWriter {
	public static final String NEXT_TICK = "flashback:action/next_tick";
	public static final String GAME_PACKET = "flashback:action/game_packet";
	public static final String CONFIGURATION_PACKET = "flashback:action/configuration_packet";
	public static final String CREATE_LOCAL_PLAYER = "flashback:action/create_local_player";
	public static final String MOVE_ENTITIES = "flashback:action/move_entities";
	public static final String LEVEL_CHUNK_CACHED = "flashback:action/level_chunk_cached";
	public static final String ACCURATE_PLAYER_POSITION = "flashback:action/accurate_player_position_optional";
	public static final String REAL_TIME_CLOCK = "flashback:action/real_time_clock_optional";
	public static final String POV_CHANGES = "flashback:action/pov_changes_optional";
	/** Flashback's registration order. */
	public static final List<String> ACTIONS = List.of(NEXT_TICK, GAME_PACKET, CONFIGURATION_PACKET, CREATE_LOCAL_PLAYER,
			MOVE_ENTITIES, LEVEL_CHUNK_CACHED, ACCURATE_PLAYER_POSITION, REAL_TIME_CLOCK, POV_CHANGES);

	private final List<Segment> segments = new ArrayList<>();
	private final Map<String, byte[]> extraEntries = new LinkedHashMap<>();
	private final Map<Integer, ByteArrayOutputStream> chunkCaches = new LinkedHashMap<>();
	private int protocol = 778;
	private String name = "Test replay";
	private UUID uuid = UUID.fromString("00000000-0000-0000-0000-00000000abcd");
	private final Map<Integer, String> markers = new LinkedHashMap<>();

	public FlashbackTestWriter protocol(int protocol) {
		this.protocol = protocol;
		return this;
	}

	public FlashbackTestWriter name(String name) {
		this.name = name;
		return this;
	}

	public FlashbackTestWriter uuid(UUID uuid) {
		this.uuid = uuid;
		return this;
	}

	public FlashbackTestWriter marker(int tick, String description) {
		markers.put(tick, description);
		return this;
	}

	/** A new segment named c&lt;index&gt;.flashback with Flashback's action table. */
	public Segment segment() {
		Segment segment = new Segment("c" + segments.size() + ".flashback", new ArrayList<>(ACTIONS));
		segments.add(segment);
		return segment;
	}

	/** Appends one entry (int32 length + packet bytes) to {@code level_chunk_caches/<file>}. */
	public FlashbackTestWriter chunkCacheEntry(int file, byte[] packet) {
		ByteArrayOutputStream out = chunkCaches.computeIfAbsent(file, f -> new ByteArrayOutputStream());
		writeInt(out, packet.length);
		out.writeBytes(packet);
		return this;
	}

	/** Raw bytes of {@code level_chunk_caches/<file>} (replaces what was appended). */
	public FlashbackTestWriter chunkCacheRaw(int file, byte[] bytes) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.writeBytes(bytes);
		chunkCaches.put(file, out);
		return this;
	}

	public FlashbackTestWriter entry(String name, byte[] data) {
		extraEntries.put(name, data);
		return this;
	}

	public JsonObject metadata() {
		JsonObject meta = new JsonObject();
		meta.addProperty("uuid", uuid.toString());
		meta.addProperty("name", name);
		meta.addProperty("version_string", "26.4");
		meta.addProperty("data_version", 5136);
		meta.addProperty("protocol_version", protocol);
		long total = 0;
		JsonObject chunks = new JsonObject();
		for (Segment segment : segments) {
			JsonObject chunk = new JsonObject();
			int duration = segment.duration != null ? segment.duration : segment.ticks;
			chunk.addProperty("duration", duration);
			chunk.addProperty("forcePlaySnapshot", segment.forcePlaySnapshot);
			chunks.add(segment.name, chunk);
			total += duration;
		}
		meta.addProperty("total_ticks", total);
		if (!markers.isEmpty()) {
			JsonObject all = new JsonObject();
			markers.forEach((tick, description) -> {
				JsonObject marker = new JsonObject();
				marker.addProperty("colour", 0xAA00AA);
				marker.addProperty("description", description);
				all.add(Integer.toString(tick), marker);
			});
			meta.add("markers", all);
		}
		meta.add("customNamespacesForRegistries", new JsonObject());
		meta.add("chunks", chunks);
		return meta;
	}

	public Path write(Path file) throws IOException {
		return write(file, metadata());
	}

	/** Writes the archive with the given metadata (e.g. altered by the test). */
	public Path write(Path file, JsonObject metadata) throws IOException {
		try (OutputStream out = Files.newOutputStream(file); ZipOutputStream zip = new ZipOutputStream(out)) {
			put(zip, "metadata.json", metadata.toString().getBytes(StandardCharsets.UTF_8));
			for (Map.Entry<Integer, ByteArrayOutputStream> cache : chunkCaches.entrySet()) {
				put(zip, "level_chunk_caches/" + cache.getKey(), cache.getValue().toByteArray());
			}
			for (Segment segment : segments) {
				put(zip, segment.name, segment.bytes());
			}
			for (Map.Entry<String, byte[]> extra : extraEntries.entrySet()) {
				put(zip, extra.getKey(), extra.getValue());
			}
		}
		return file;
	}

	private static void put(ZipOutputStream zip, String name, byte[] data) throws IOException {
		zip.putNextEntry(new ZipEntry(name));
		zip.write(data);
		zip.closeEntry();
	}

	/** One segment file: magic, action table, snapshot, stream. */
	public static final class Segment {
		final String name;
		private final List<String> table;
		private final ByteArrayOutputStream snapshot = new ByteArrayOutputStream();
		private final ByteArrayOutputStream stream = new ByteArrayOutputStream();
		private int ticks;
		private Integer duration;
		private boolean forcePlaySnapshot;
		private Integer snapshotSize;
		private int magic = FlashbackReader.MAGIC;
		private byte[] trailing = new byte[0];

		Segment(String name, List<String> table) {
			this.name = name;
			this.table = table;
		}

		public String name() {
			return name;
		}

		/** Replaces the action table (e.g. another order, unknown names). */
		public Segment table(List<String> names) {
			table.clear();
			table.addAll(names);
			return this;
		}

		/** Duration written into metadata.json (default: the next_tick actions written). */
		public Segment duration(int ticks) {
			this.duration = ticks;
			return this;
		}

		public Segment forcePlaySnapshot(boolean force) {
			this.forcePlaySnapshot = force;
			return this;
		}

		/** Snapshot size written into the header instead of the real one. */
		public Segment snapshotSize(int size) {
			this.snapshotSize = size;
			return this;
		}

		public Segment magic(int magic) {
			this.magic = magic;
			return this;
		}

		/** Bytes appended after the stream (e.g. a cut-off record). */
		public Segment trailing(byte[] bytes) {
			this.trailing = bytes;
			return this;
		}

		public Segment snapshot(String action, byte[] payload) {
			record(snapshot, id(action), payload);
			return this;
		}

		public Segment action(String action, byte[] payload) {
			record(stream, id(action), payload);
			if (NEXT_TICK.equals(action)) {
				ticks++;
			}
			return this;
		}

		/** An action record with any id and declared length (the payload may be shorter or longer). */
		public Segment rawAction(int id, int declaredLength, byte[] payload) {
			writeVarInt(stream, id);
			writeInt(stream, declaredLength);
			stream.writeBytes(payload);
			return this;
		}

		public Segment ticks(int count) {
			for (int i = 0; i < count; i++) {
				action(NEXT_TICK, new byte[0]);
			}
			return this;
		}

		public Segment game(byte[] packet) {
			return action(GAME_PACKET, packet);
		}

		public Segment snapshotGame(byte[] packet) {
			return snapshot(GAME_PACKET, packet);
		}

		/** An absolute real-time clock record. */
		public Segment clock(long epochMs) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			out.write(0);
			for (int i = 7; i >= 0; i--) {
				out.write((int) (epochMs >>> (i * 8)) & 0xFF);
			}
			return action(REAL_TIME_CLOCK, out.toByteArray());
		}

		/** A relative real-time clock record: the client tick took 50 + deviation ms. */
		public Segment clockDeviation(int deviation) {
			return action(REAL_TIME_CLOCK, new byte[]{(byte) deviation});
		}

		private int id(String action) {
			int id = table.indexOf(action);
			if (id < 0) {
				throw new IllegalArgumentException("Action not in this segment's table: " + action);
			}
			return id;
		}

		public byte[] bytes() {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			writeInt(out, magic);
			writeVarInt(out, table.size());
			for (String action : table) {
				byte[] bytes = action.getBytes(StandardCharsets.UTF_8);
				writeVarInt(out, bytes.length);
				out.writeBytes(bytes);
			}
			writeInt(out, snapshotSize != null ? snapshotSize : snapshot.size());
			out.writeBytes(snapshot.toByteArray());
			out.writeBytes(stream.toByteArray());
			out.writeBytes(trailing);
			return out.toByteArray();
		}
	}

	static void record(ByteArrayOutputStream out, int id, byte[] payload) {
		writeVarInt(out, id);
		writeInt(out, payload.length);
		out.writeBytes(payload);
	}

	public static void writeInt(ByteArrayOutputStream out, int value) {
		out.write(value >>> 24);
		out.write(value >>> 16 & 0xFF);
		out.write(value >>> 8 & 0xFF);
		out.write(value & 0xFF);
	}

	public static void writeVarInt(ByteArrayOutputStream out, int value) {
		while ((value & ~0x7F) != 0) {
			out.write(value & 0x7F | 0x80);
			value >>>= 7;
		}
		out.write(value);
	}

	/** A VarInt as bytes. */
	public static byte[] varInt(int value) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		writeVarInt(out, value);
		return out.toByteArray();
	}
}
