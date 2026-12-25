package io.github.duzzl.flashbackmcp.project;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SegmentTrimSecurityTest {
	@TempDir
	Path dir;

	private static final String UUID_A = "0f8e3c3a-5d2b-4c1e-9a77-2b6c1d0e9f10";
	private static final String HOST_PATH_META = "{\"uuid\":\"" + UUID_A + "\",\"name\":\"TrimHostPaths\","
			+ "\"version_string\":\"26.4\",\"world_name\":\"Test\",\"data_version\":4700,\"protocol_version\":780,"
			+ "\"total_ticks\":13200,"
			+ "\"distantHorizonPaths\":{\"minecraft:overworld\":\"\\\\\\\\127.0.0.1\\\\audit-dh\","
			+ "\"minecraft:the_nether\":\"//127.0.0.1/share\",\"minecraft:the_end\":\"/nonexistent/dh\"},"
			+ "\"bobby_world_name\":\"../../audit-bobby-name\","
			+ "\"markers\":{\"100\":{\"colour\":11141290},\"7000\":{\"colour\":16733525,\"description\":\"Mid\"}},"
			+ "\"future_field\":[1,2],"
			+ "\"chunks\":{\"c0.flashback\":{\"duration\":6000},\"c1.flashback\":{\"duration\":6000},"
			+ "\"c2.flashback\":{\"duration\":1200}}}";

	private static final List<ReplayFiles.Segment> SEGMENTS = List.of(
			new ReplayFiles.Segment("c0.flashback", 6000, false),
			new ReplayFiles.Segment("c1.flashback", 6000, false),
			new ReplayFiles.Segment("c2.flashback", 1200, false)
	);

	private static JsonObject metadataOf(Path replay) throws IOException {
		try (ZipFile zip = new ZipFile(replay.toFile(), StandardCharsets.UTF_8)) {
			return JsonParser.parseString(new String(zip.getInputStream(zip.getEntry(ReplayFiles.METADATA_ENTRY))
					.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
		}
	}

	@Test
	void trimmedMetadataStripsHostPathFieldsWithoutMutatingSource() {
		JsonObject source = JsonParser.parseString(HOST_PATH_META).getAsJsonObject();
		UUID newUuid = UUID.randomUUID();
		SegmentTrim.Plan plan = SegmentTrim.plan(SEGMENTS, 6500, 13200);

		JsonObject trimmed = SegmentTrim.trimmedMetadata(source, plan, newUuid);

		assertFalse(trimmed.has("distantHorizonPaths"));
		assertFalse(trimmed.has("bobby_world_name"));
		assertEquals(newUuid.toString(), trimmed.get("uuid").getAsString());
		assertEquals(7200, trimmed.get("total_ticks").getAsInt());
		assertEquals("TrimHostPaths", trimmed.get("name").getAsString());
		assertEquals(780, trimmed.get("protocol_version").getAsInt());
		assertTrue(trimmed.has("future_field"));
		assertTrue(trimmed.getAsJsonObject("markers").has("1000"));
		assertFalse(trimmed.getAsJsonObject("markers").has("100"));
		assertEquals(List.of("c1.flashback", "c2.flashback"),
				trimmed.getAsJsonObject("chunks").keySet().stream().toList());

		// Source tree stays untouched.
		assertTrue(source.has("distantHorizonPaths"));
		assertTrue(source.has("bobby_world_name"));
		assertEquals(UUID_A, source.get("uuid").getAsString());
	}

	@Test
	void writeStripsHostPathFieldsAndLeavesNoTempFiles() throws Exception {
		Path workDir = Files.createDirectories(dir.resolve("trim"));
		Path source = ProjectTest.writeReplay(workDir.resolve("source.zip"), HOST_PATH_META,
				"c0.flashback", "c1.flashback", "c2.flashback");
		ReplayFiles.checkArchive(source);

		Path target = workDir.resolve("trimmed.zip");
		UUID newUuid = UUID.randomUUID();
		SegmentTrim.write(source, target, SegmentTrim.plan(SEGMENTS, 6500, 13200), newUuid);
		ReplayFiles.checkArchive(target);

		JsonObject meta = metadataOf(target);
		assertFalse(meta.has("distantHorizonPaths"));
		assertFalse(meta.has("bobby_world_name"));
		assertEquals(newUuid.toString(), meta.get("uuid").getAsString());
		assertEquals(List.of("c1.flashback", "c2.flashback"),
				meta.getAsJsonObject("chunks").keySet().stream().toList());

		try (var stream = Files.list(workDir)) {
			assertEquals(2, stream.count());
		}
	}
}
