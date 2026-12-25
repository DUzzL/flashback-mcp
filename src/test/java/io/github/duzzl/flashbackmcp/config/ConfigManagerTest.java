package io.github.duzzl.flashbackmcp.config;

import io.github.duzzl.mcpcore.config.JsonConfig;
import io.github.duzzl.replaycore.control.ControlMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigManagerTest {
	@TempDir
	Path dir;

	private JsonConfig.Result<FlashbackMcpConfig> load(String json) throws IOException {
		Path file = dir.resolve(ConfigManager.FILE_NAME);
		Files.writeString(file, json, StandardCharsets.UTF_8);
		return new ConfigManager(file).load();
	}

	private static boolean anyContains(List<String> warnings, String text) {
		return warnings.stream().anyMatch(w -> w.contains(text));
	}

	@Test
	void createsDefaultFileWhenMissing() throws IOException {
		Path file = dir.resolve("sub").resolve(ConfigManager.FILE_NAME);
		JsonConfig.Result<FlashbackMcpConfig> result = new ConfigManager(file).load();

		assertTrue(result.created());
		assertTrue(result.warnings().isEmpty());
		assertTrue(Files.exists(file));
		assertEquals(ControlMode.CONFIRM_BRIEF, result.config().controlMode);
		assertEquals(25596, result.config().server.port);
		assertTrue(result.config().server.allowedOrigins.isEmpty());

		JsonConfig.Result<FlashbackMcpConfig> reloaded = new ConfigManager(file).load();
		assertFalse(reloaded.created());
		assertTrue(reloaded.warnings().isEmpty(), () -> "default file should load cleanly: " + reloaded.warnings());
	}

	@Test
	void missingFieldsKeepDefaults() throws IOException {
		JsonConfig.Result<FlashbackMcpConfig> result = load("{\"controlMode\": \"autonomous\", \"server\": {\"port\": 30000}}");

		assertTrue(result.warnings().isEmpty(), () -> result.warnings().toString());
		assertEquals(ControlMode.AUTONOMOUS, result.config().controlMode);
		assertEquals(30000, result.config().server.port);
		assertEquals(1_048_576, result.config().server.maxRequestBytes);
		assertEquals(480, result.config().vision.previewWidth);
		assertEquals(1.0, result.config().analysis.eventWeights.get("kill"));
	}

	@Test
	void anImpossibleProjectFolderFallsBackToTheDefault() throws IOException {
		// NUL is not allowed in paths on any system; Windows also refuses characters such as ? and *.
		JsonConfig.Result<FlashbackMcpConfig> result = load("{\"paths\": {\"projectsDir\": \"a\\u0000b\"}}");

		assertEquals("flashbackmcp/projects", result.config().paths.projectsDir);
		assertTrue(anyContains(result.warnings(), "paths.projectsDir is not a valid path"), () -> result.warnings().toString());
	}

	@Test
	void invalidValuesFallBackWithWarnings() throws IOException {
		JsonConfig.Result<FlashbackMcpConfig> result = load("""
				{
				  "controlMode": "yolo",
				  "server": {"port": 80, "maxRequestBytes": 10},
				  "vision": {"previewWidth": 10, "jpegQuality": 5},
				  "jobs": {"maxActiveJobs": 0}
				}
				""");
		FlashbackMcpConfig config = result.config();

		assertEquals(ControlMode.CONFIRM_BRIEF, config.controlMode);
		assertEquals(25596, config.server.port);
		assertEquals(1_048_576, config.server.maxRequestBytes);
		assertEquals(480, config.vision.previewWidth);
		assertEquals(0.8, config.vision.jpegQuality);
		assertEquals(8, config.jobs.maxActiveJobs);
		assertTrue(anyContains(result.warnings(), "controlMode"));
		assertTrue(anyContains(result.warnings(), "server.port"));
		assertTrue(anyContains(result.warnings(), "jobs.maxActiveJobs"));
	}

	@Test
	void unknownFieldsAreReportedWithValidNames() throws IOException {
		JsonConfig.Result<FlashbackMcpConfig> result = load("{\"bindAddress\": \"0.0.0.0\", \"server\": {\"host\": \"0.0.0.0\"}}");

		assertTrue(anyContains(result.warnings(), "unknown field 'bindAddress'"));
		assertTrue(anyContains(result.warnings(), "unknown field 'server.host'"));
		assertTrue(anyContains(result.warnings(), "port"), "warning should list valid fields");
	}

	@Test
	void originsAreNormalizedAndWildcardsRejected() throws IOException {
		JsonConfig.Result<FlashbackMcpConfig> result = load("""
				{"server": {"allowedOrigins": ["HTTP://LOCALHOST:6274/", "*", "null", "file://x", "https://inspector.local"]}}
				""");

		assertEquals(List.of("http://localhost:6274", "https://inspector.local"), result.config().server.allowedOrigins);
		assertEquals(3, result.warnings().stream().filter(w -> w.contains("allowedOrigins")).count());
	}

	@Test
	void weightsMergeWithDefaultsAndRejectBadEntries() throws IOException {
		JsonConfig.Result<FlashbackMcpConfig> result = load("""
				{"analysis": {"eventWeights": {"kill": 2.5, "chat": -1, "dance": 1}}}
				""");
		FlashbackMcpConfig.Analysis analysis = result.config().analysis;

		assertEquals(2.5, analysis.eventWeights.get("kill"));
		assertEquals(0.1, analysis.eventWeights.get("chat"));
		assertEquals(0.8, analysis.eventWeights.get("death"));
		assertFalse(analysis.eventWeights.containsKey("dance"));
		assertTrue(anyContains(result.warnings(), "eventWeights.chat"));
		assertTrue(anyContains(result.warnings(), "eventWeights.dance is unknown"));
	}

	@Test
	void malformedJsonUsesDefaultsAndKeepsFile() throws IOException {
		String broken = "{ \"controlMode\": ";
		JsonConfig.Result<FlashbackMcpConfig> result = load(broken);

		assertEquals(ControlMode.CONFIRM_BRIEF, result.config().controlMode);
		assertTrue(anyContains(result.warnings(), "could not be read"));
		assertEquals(broken, Files.readString(dir.resolve(ConfigManager.FILE_NAME), StandardCharsets.UTF_8));
	}
}
