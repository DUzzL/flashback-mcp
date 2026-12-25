package io.github.duzzl.flashbackmcp.project;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReplayFilesSecurityTest {
	@TempDir
	Path dir;

	private static final String UUID_A = "0f8e3c3a-5d2b-4c1e-9a77-2b6c1d0e9f10";
	private static final String BASE_META = "{\"uuid\":\"" + UUID_A + "\",\"name\":\"Audit\",\"version_string\":\"26.4\","
			+ "\"world_name\":\"Test\",\"data_version\":4700,\"protocol_version\":780,\"total_ticks\":200,"
			+ "\"future_field\":[1,2],"
			+ "\"chunks\":{\"c0.flashback\":{\"duration\":100},\"c1.flashback\":{\"duration\":100}}}";

	private record RawEntry(String name, byte[] data, byte[] localExtra, int flag, boolean signaturedDescriptor,
							int overrideOffset, int overrideCsize, int overrideUsize, int overrideCrc) {
		static RawEntry stored(String name, byte[] data) {
			return new RawEntry(name, data, new byte[0], 0, false, -1, -1, -1, -1);
		}

		static RawEntry storedWithExtra(String name, byte[] data, byte[] extra) {
			return new RawEntry(name, data, extra, 0, false, -1, -1, -1, -1);
		}

		static RawEntry descriptor(String name, byte[] data, boolean withSignature) {
			return new RawEntry(name, data, new byte[0], 8, withSignature, -1, -1, -1, -1);
		}

		static RawEntry aliasOf(String name, int targetOffset, byte[] targetData) {
			CRC32 crc = new CRC32();
			crc.update(targetData);
			return new RawEntry(name, new byte[0], new byte[0], 0, false, targetOffset, targetData.length,
					targetData.length, (int) crc.getValue());
		}

		static RawEntry aliasZeroSize(String name, int targetOffset) {
			return new RawEntry(name, new byte[0], new byte[0], 0, false, targetOffset, 0, 0, 0);
		}
	}

	private static byte[] buildZip(List<RawEntry> entries, Integer eocdCountOverride, boolean addZip64Locator) throws IOException {
		ByteArrayOutputStream file = new ByteArrayOutputStream();
		List<Integer> offsets = new ArrayList<>();
		List<Integer> crcs = new ArrayList<>();
		List<Integer> csizes = new ArrayList<>();
		List<Integer> usizes = new ArrayList<>();

		for (RawEntry entry : entries) {
			if (entry.overrideOffset >= 0) {
				offsets.add(entry.overrideOffset);
				crcs.add(entry.overrideCrc);
				csizes.add(entry.overrideCsize);
				usizes.add(entry.overrideUsize);
				continue;
			}
			byte[] name = entry.name.getBytes(StandardCharsets.UTF_8);
			CRC32 crc = new CRC32();
			crc.update(entry.data);
			int crcVal = (int) crc.getValue();
			int offset = file.size();
			offsets.add(offset);
			crcs.add(crcVal);
			csizes.add(entry.data.length);
			usizes.add(entry.data.length);

			boolean hasDesc = (entry.flag & 8) != 0;
			ByteBuffer lh = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
			lh.putInt(0x04034b50);
			lh.putShort((short) 20);
			lh.putShort((short) entry.flag);
			lh.putShort((short) 0); // STORED
			lh.putShort((short) 0);
			lh.putShort((short) 0);
			lh.putInt(hasDesc ? 0 : crcVal);
			lh.putInt(hasDesc ? 0 : entry.data.length);
			lh.putInt(hasDesc ? 0 : entry.data.length);
			lh.putShort((short) name.length);
			lh.putShort((short) entry.localExtra.length);
			file.write(lh.array());
			file.write(name);
			file.write(entry.localExtra);
			file.write(entry.data);
			if (hasDesc) {
				ByteBuffer desc = ByteBuffer.allocate(entry.signaturedDescriptor ? 16 : 12).order(ByteOrder.LITTLE_ENDIAN);
				if (entry.signaturedDescriptor) {
					desc.putInt(0x08074b50);
				}
				desc.putInt(crcVal);
				desc.putInt(entry.data.length);
				desc.putInt(entry.data.length);
				file.write(desc.array());
			}
		}

		int cenOffset = file.size();
		ByteArrayOutputStream cen = new ByteArrayOutputStream();
		for (int i = 0; i < entries.size(); i++) {
			RawEntry entry = entries.get(i);
			byte[] name = entry.name.getBytes(StandardCharsets.UTF_8);
			ByteBuffer ch = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN);
			ch.putInt(0x02014b50);
			ch.putShort((short) 20);
			ch.putShort((short) 20);
			ch.putShort((short) entry.flag);
			ch.putShort((short) 0); // STORED
			ch.putShort((short) 0);
			ch.putShort((short) 0);
			ch.putInt(crcs.get(i));
			ch.putInt(csizes.get(i));
			ch.putInt(usizes.get(i));
			ch.putShort((short) name.length);
			ch.putShort((short) 0);
			ch.putShort((short) 0);
			ch.putShort((short) 0);
			ch.putShort((short) 0);
			ch.putInt(0);
			ch.putInt(offsets.get(i));
			cen.write(ch.array());
			cen.write(name);
		}
		byte[] cenBytes = cen.toByteArray();
		file.write(cenBytes);

		if (addZip64Locator) {
			ByteBuffer loc64 = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
			loc64.putInt(0x07064b50);
			loc64.putInt(0);
			loc64.putLong(cenOffset);
			loc64.putInt(1);
			file.write(loc64.array());
		}

		int count = eocdCountOverride != null ? eocdCountOverride : entries.size();
		ByteBuffer eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
		eocd.putInt(0x06054b50);
		eocd.putShort((short) 0);
		eocd.putShort((short) 0);
		eocd.putShort((short) count);
		eocd.putShort((short) count);
		eocd.putInt(cenBytes.length);
		eocd.putInt(cenOffset);
		eocd.putShort((short) 0);
		file.write(eocd.array());
		return file.toByteArray();
	}

	private static int offsetOf(List<RawEntry> entries, String targetName) {
		int offset = 0;
		for (RawEntry entry : entries) {
			if (entry.overrideOffset >= 0) {
				continue;
			}
			if (entry.name.equals(targetName)) {
				return offset;
			}
			int descLen = (entry.flag & 8) != 0 ? (entry.signaturedDescriptor ? 16 : 12) : 0;
			offset += 30 + entry.name.getBytes(StandardCharsets.UTF_8).length + entry.localExtra.length
					+ entry.data.length + descLen;
		}
		throw new IllegalArgumentException("Missing entry: " + targetName);
	}

	private static JsonObject metadataOf(Path archive) throws IOException {
		try (ZipFile zip = new ZipFile(archive.toFile(), StandardCharsets.UTF_8)) {
			byte[] bytes = zip.getInputStream(zip.getEntry(ReplayFiles.METADATA_ENTRY)).readAllBytes();
			return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
		}
	}

	@Test
	void rejectsAliasedBulkEntries() throws Exception {
		byte[] payload = new byte[4096];
		Arrays.fill(payload, (byte) 'B');
		List<RawEntry> entries = new ArrayList<>(List.of(
				RawEntry.stored("metadata.json", BASE_META.getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c1.flashback", "seg1".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("level_chunk_caches/0", payload)
		));
		int targetOffset = offsetOf(entries, "level_chunk_caches/0");
		entries.add(RawEntry.aliasOf("level_chunk_caches/1", targetOffset, payload));
		entries.add(RawEntry.aliasOf("level_chunk_caches/2", targetOffset, payload));

		Path zip = dir.resolve("aliased-bulk.zip");
		Files.write(zip, buildZip(entries, null, false));

		IOException checkError = assertThrows(IOException.class, () -> ReplayFiles.checkArchive(zip));
		assertTrue(checkError.getMessage().contains("overlapping"), checkError.getMessage());
		assertThrows(IOException.class, () -> ReplayFiles.rewriteIdentity(zip, UUID.randomUUID()));
	}

	@Test
	void rejectsZeroSizeAliasWithLargeLocalExtraField() throws Exception {
		byte[] extra = new byte[1024];
		Arrays.fill(extra, (byte) 0x41);
		List<RawEntry> entries = new ArrayList<>(List.of(
				RawEntry.stored("metadata.json", BASE_META.getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c1.flashback", "seg1".getBytes(StandardCharsets.UTF_8)),
				RawEntry.storedWithExtra("x0", new byte[0], extra)
		));
		int targetOffset = offsetOf(entries, "x0");
		entries.add(RawEntry.aliasZeroSize("x1", targetOffset));

		Path zip = dir.resolve("aliased-extra.zip");
		Files.write(zip, buildZip(entries, null, false));

		IOException error = assertThrows(IOException.class, () -> ReplayFiles.checkArchive(zip));
		assertTrue(error.getMessage().contains("overlapping"), error.getMessage());
	}

	@Test
	void rejectsPartiallyOverlappingRegions() throws Exception {
		byte[] data = new byte[128];
		Arrays.fill(data, (byte) 'P');
		List<RawEntry> entries = List.of(
				RawEntry.stored("metadata.json", BASE_META.getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c1.flashback", "seg1".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("level_chunk_caches/0", data),
				RawEntry.stored("level_chunk_caches/1", data)
		);
		byte[] bytes = buildZip(entries, null, false);
		// Shift the central-directory compressed size of level_chunk_caches/0 past its end so it overlaps level_chunk_caches/1.
		int targetOffset = offsetOf(entries, "level_chunk_caches/0");
		ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
		int eocd = bytes.length - 22;
		int cenOffset = buf.getInt(eocd + 16);
		int cenSize = buf.getInt(eocd + 12);
		int pos = cenOffset;
		while (pos < cenOffset + cenSize) {
			int entryOffset = buf.getInt(pos + 42);
			if (entryOffset == targetOffset) {
				buf.putInt(pos + 20, data.length + 10);
				break;
			}
			pos += 46 + Short.toUnsignedInt(buf.getShort(pos + 28))
					+ Short.toUnsignedInt(buf.getShort(pos + 30))
					+ Short.toUnsignedInt(buf.getShort(pos + 32));
		}

		Path zip = dir.resolve("overlapping.zip");
		Files.write(zip, bytes);

		IOException error = assertThrows(IOException.class, () -> ReplayFiles.checkArchive(zip));
		assertTrue(error.getMessage().contains("overlapping"), error.getMessage());
	}

	@Test
	void rejectsDataDescriptorOverlap() throws Exception {
		List<RawEntry> entries = List.of(
				RawEntry.stored("metadata.json", BASE_META.getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c1.flashback", "seg1".getBytes(StandardCharsets.UTF_8)),
				RawEntry.descriptor("level_chunk_caches/0", "chunkdata".getBytes(StandardCharsets.UTF_8), false),
				RawEntry.stored("level_chunk_caches/1", "next".getBytes(StandardCharsets.UTF_8))
		);
		byte[] bytes = buildZip(entries, null, false);
		int secondOffset = offsetOf(entries, "level_chunk_caches/1");
		// Rewrite the archive with the first entry's claimed csize covering the next entry's start.
		int firstOffset = offsetOf(entries, "level_chunk_caches/0");
		ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
		int eocd = bytes.length - 22;
		int cenOffset = buf.getInt(eocd + 16);
		int cenSize = buf.getInt(eocd + 12);
		int pos = cenOffset;
		while (pos < cenOffset + cenSize) {
			if (buf.getInt(pos + 42) == firstOffset) {
				buf.putInt(pos + 20, secondOffset - firstOffset - 30 - "level_chunk_caches/0".length());
				break;
			}
			pos += 46 + Short.toUnsignedInt(buf.getShort(pos + 28))
					+ Short.toUnsignedInt(buf.getShort(pos + 30))
					+ Short.toUnsignedInt(buf.getShort(pos + 32));
		}

		Path zip = dir.resolve("desc-overlap.zip");
		Files.write(zip, bytes);

		IOException error = assertThrows(IOException.class, () -> ReplayFiles.checkArchive(zip));
		assertTrue(error.getMessage().contains("overlapping"), error.getMessage());
	}

	@Test
	void rejectsForgedEocdCountAndZip64Locator() throws Exception {
		List<RawEntry> entries = List.of(
				RawEntry.stored("metadata.json", BASE_META.getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c1.flashback", "seg1".getBytes(StandardCharsets.UTF_8))
		);
		Path badCount = dir.resolve("bad-count.zip");
		Files.write(badCount, buildZip(entries, 1, false));
		assertThrows(IOException.class, () -> ReplayFiles.checkArchive(badCount));

		Path zip64 = dir.resolve("zip64-locator.zip");
		Files.write(zip64, buildZip(entries, null, true));
		IOException error = assertThrows(IOException.class, () -> ReplayFiles.checkArchive(zip64));
		assertTrue(error.getMessage().contains("ZIP64"), error.getMessage());
	}

	@Test
	void rejectsUnlistedSegmentAndEnforcesArchiveCap() throws Exception {
		List<RawEntry> unlisted = List.of(
				RawEntry.stored("metadata.json", BASE_META.getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c1.flashback", "seg1".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c2.flashback", "extra".getBytes(StandardCharsets.UTF_8))
		);
		Path unlistedZip = dir.resolve("unlisted-segment.zip");
		Files.write(unlistedZip, buildZip(unlisted, null, false));
		IOException error = assertThrows(IOException.class, () -> ReplayFiles.checkArchive(unlistedZip));
		assertTrue(error.getMessage().contains("unlisted segment"), error.getMessage());

		byte[] bulk = new byte[2048];
		List<RawEntry> big = List.of(
				RawEntry.stored("metadata.json", BASE_META.getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c1.flashback", "seg1".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("level_chunk_caches/0", bulk)
		);
		Path bigZip = dir.resolve("over-cap.zip");
		Files.write(bigZip, buildZip(big, null, false));
		assertThrows(IOException.class, () -> ReplayFiles.checkLocalRegions(bigZip, 1024));
	}

	@Test
	void acceptsValidArchivesWithDataDescriptorsAndBulkEntries() throws Exception {
		// 16-byte (signatured) data descriptors plus bulk entry are valid.
		List<RawEntry> entries = List.of(
				RawEntry.descriptor("metadata.json", BASE_META.getBytes(StandardCharsets.UTF_8), true),
				RawEntry.descriptor("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8), true),
				RawEntry.descriptor("c1.flashback", "seg1".getBytes(StandardCharsets.UTF_8), true),
				RawEntry.descriptor("level_chunk_caches/0", new byte[]{1, 2, 3, 4}, true),
				RawEntry.stored("level_chunk_caches/1", new byte[]{5, 6, 7, 8})
		);
		Path rawZip = dir.resolve("valid-descriptors.zip");
		Files.write(rawZip, buildZip(entries, null, false));
		ReplayFiles.checkArchive(rawZip);

		// 12-byte signatureless descriptor immediately before the next entry is rejected because JDK 25 zipfs copies 16 bytes.
		List<RawEntry> sigless = List.of(
				RawEntry.descriptor("metadata.json", BASE_META.getBytes(StandardCharsets.UTF_8), false),
				RawEntry.stored("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c1.flashback", "seg1".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("level_chunk_caches/0", new byte[]{1, 2, 3, 4})
		);
		Path siglessZip = dir.resolve("sigless-descriptor.zip");
		Files.write(siglessZip, buildZip(sigless, null, false));
		assertThrows(IOException.class, () -> ReplayFiles.checkLocalRegions(siglessZip, ReplayFiles.MAX_ARCHIVE_BYTES));

		// 12-byte signatureless descriptor on the final entry extends into the central directory and is rejected.
		List<RawEntry> siglessLast = List.of(
				RawEntry.stored("metadata.json", BASE_META.getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c1.flashback", "seg1".getBytes(StandardCharsets.UTF_8)),
				RawEntry.descriptor("level_chunk_caches/0", new byte[]{1, 2, 3, 4}, false)
		);
		Path siglessLastZip = dir.resolve("sigless-last-descriptor.zip");
		Files.write(siglessLastZip, buildZip(siglessLast, null, false));
		assertThrows(IOException.class, () -> ReplayFiles.checkLocalRegions(siglessLastZip, ReplayFiles.MAX_ARCHIVE_BYTES));

		// Mismatched flag bit 3 between central directory and local header is rejected.
		byte[] mismatch = buildZip(List.of(
				RawEntry.descriptor("metadata.json", BASE_META.getBytes(StandardCharsets.UTF_8), true),
				RawEntry.stored("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c1.flashback", "seg1".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("level_chunk_caches/0", new byte[]{1, 2, 3, 4})
		), null, false);
		// Clear bit 3 in the first local header (offset 6).
		mismatch[6] = (byte) (mismatch[6] & ~8);
		Path mismatchZip = dir.resolve("flag-mismatch.zip");
		Files.write(mismatchZip, mismatch);
		assertThrows(IOException.class, () -> ReplayFiles.checkLocalRegions(mismatchZip, ReplayFiles.MAX_ARCHIVE_BYTES));

		// Standard ZipOutputStream output (DEFLATED + 16-byte descriptors).
		Path zosZip = dir.resolve("valid-zos.zip");
		try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zosZip))) {
			for (String[] pair : List.of(
					new String[]{"metadata.json", BASE_META},
					new String[]{"c0.flashback", "segment zero"},
					new String[]{"c1.flashback", "segment one"},
					new String[]{"level_chunk_caches/0", "chunk cache payload"})) {
				out.putNextEntry(new ZipEntry(pair[0]));
				out.write(pair[1].getBytes(StandardCharsets.UTF_8));
				out.closeEntry();
			}
		}
		ReplayFiles.checkArchive(zosZip);
	}

	@Test
	void rewriteIdentityStripsHostPathMetadataAndCleansTempFolder() throws Exception {
		String meta = "{\"uuid\":\"" + UUID_A + "\",\"name\":\"HostPaths\",\"version_string\":\"26.4\","
				+ "\"world_name\":\"Test\",\"data_version\":4700,\"protocol_version\":780,\"total_ticks\":200,"
				+ "\"distantHorizonPaths\":{\"minecraft:overworld\":\"\\\\\\\\127.0.0.1\\\\audit-dh\","
				+ "\"minecraft:the_nether\":\"//127.0.0.1/share\",\"minecraft:the_end\":\"/abs/path\"},"
				+ "\"bobby_world_name\":\"../../audit-bobby-name\","
				+ "\"markers\":{\"10\":{\"colour\":1234}},"
				+ "\"future_field\":{\"keep\":true},"
				+ "\"chunks\":{\"c0.flashback\":{\"duration\":100},\"c1.flashback\":{\"duration\":100}}}";
		Path workDir = Files.createDirectories(dir.resolve("work"));
		Path copy = workDir.resolve("r1.copying");
		Files.write(copy, buildZip(List.of(
				RawEntry.stored("metadata.json", meta.getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c1.flashback", "seg1".getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("level_chunk_caches/0", new byte[]{9, 8, 7})
		), null, false));

		ReplayFiles.checkArchive(copy);
		UUID newUuid = UUID.randomUUID();
		UUID oldUuid = ReplayFiles.rewriteIdentity(copy, newUuid);
		assertEquals(UUID.fromString(UUID_A), oldUuid);

		JsonObject rewritten = metadataOf(copy);
		assertEquals(newUuid.toString(), rewritten.get("uuid").getAsString());
		assertFalse(rewritten.has("distantHorizonPaths"));
		assertFalse(rewritten.has("bobby_world_name"));
		assertEquals("HostPaths", rewritten.get("name").getAsString());
		assertEquals(780, rewritten.get("protocol_version").getAsInt());
		assertTrue(rewritten.has("markers"));
		assertTrue(rewritten.has("future_field"));
		assertEquals(List.of("c0.flashback", "c1.flashback"),
				new ArrayList<>(rewritten.getAsJsonObject("chunks").keySet()));

		// Only the rewritten archive itself should remain in workDir (no .zipfs-* or zipfstmp leftovers).
		try (var stream = Files.list(workDir)) {
			assertEquals(List.of(copy), stream.toList());
		}
	}

	@Test
	void findHostPathMetadataKeysDetectsPresentKeysAndHandlesMissingMetadata() throws Exception {
		String withKeys = "{\"uuid\":\"" + UUID_A + "\",\"name\":\"Test\","
				+ "\"distantHorizonPaths\":{\"minecraft:overworld\":\"/tmp/dh\"},"
				+ "\"bobby_world_name\":\"../bobby\","
				+ "\"chunks\":{\"c0.flashback\":{\"duration\":100}}}";
		Path flagged = dir.resolve("flagged.zip");
		Files.write(flagged, buildZip(List.of(
				RawEntry.stored("metadata.json", withKeys.getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8))
		), null, false));
		assertEquals(ReplayFiles.HOST_PATH_META_KEYS, ReplayFiles.findHostPathMetadataKeys(flagged));

		Path clean = dir.resolve("clean.zip");
		Files.write(clean, buildZip(List.of(
				RawEntry.stored("metadata.json", BASE_META.getBytes(StandardCharsets.UTF_8)),
				RawEntry.stored("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8))
		), null, false));
		assertEquals(List.of(), ReplayFiles.findHostPathMetadataKeys(clean));

		Path noMeta = dir.resolve("no-meta.zip");
		Files.write(noMeta, buildZip(List.of(
				RawEntry.stored("c0.flashback", "seg0".getBytes(StandardCharsets.UTF_8))
		), null, false));
		assertEquals(List.of(), ReplayFiles.findHostPathMetadataKeys(noMeta));

		Path nonObject = dir.resolve("array-meta.zip");
		Files.write(nonObject, buildZip(List.of(
				RawEntry.stored("metadata.json", "[]".getBytes(StandardCharsets.UTF_8))
		), null, false));
		assertThrows(IOException.class, () -> ReplayFiles.findHostPathMetadataKeys(nonObject));
	}
}
