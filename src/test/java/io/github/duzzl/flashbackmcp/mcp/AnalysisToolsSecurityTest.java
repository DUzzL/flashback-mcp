package io.github.duzzl.flashbackmcp.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.duzzl.flashbackmcp.analysis.ReplayAnalyzer;
import io.github.duzzl.flashbackmcp.analysis.decode.McTestBootstrap;
import io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import io.github.duzzl.flashbackmcp.integration.FlashbackBridge;
import io.github.duzzl.flashbackmcp.project.FlashbackReplays;
import io.github.duzzl.mcpcore.McpRegistry;
import io.github.duzzl.mcpcore.jobs.JobManager;
import io.github.duzzl.mcpcore.tools.Tool;
import io.github.duzzl.mcpcore.tools.ToolResult;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;
import io.github.duzzl.replaycore.analysis.SceneBuilder;
import io.github.duzzl.replaycore.project.BusyFiles;
import io.github.duzzl.replaycore.project.ProjectStore;
import net.minecraft.SharedConstants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnalysisToolsSecurityTest {
	@TempDir
	Path dir;

	private final JobManager jobs = new JobManager("test", 4, 50);

	@BeforeAll
	static void bootstrap() {
		McTestBootstrap.init();
	}

	@AfterEach
	void stop() {
		jobs.close();
	}

	@Test
	void getSceneSchemaBoundsMaxActors() {
		McpRegistry registry = new McpRegistry();
		ProjectStore projects = FlashbackReplays.store(dir.resolve("projects"), Clock.systemUTC());
		AnalysisTools.register(registry, jobs, new FlashbackBridge(), projects, new FlashbackMcpConfig(), new BusyFiles(),
				SharedConstants.getProtocolVersion());
		Tool tool = registry.tool("get_scene").orElseThrow();
		JsonObject maxActors = tool.inputSchema().getAsJsonObject("properties").getAsJsonObject("max_actors");
		assertEquals("integer", maxActors.get("type").getAsString());
		assertEquals(0, maxActors.get("minimum").getAsInt());
		assertEquals(200, maxActors.get("maximum").getAsInt());
		assertEquals(50, maxActors.get("default").getAsInt());
	}

	@Test
	void getSceneCapsActorsAndFiltersPlayerPaths() throws Exception {
		ProjectStore projects = FlashbackReplays.store(dir.toRealPath().resolve("projects"), Clock.systemUTC());
		projects.create("p");
		FlashbackTestWriter writer = new FlashbackTestWriter();
		writer.segment().snapshotGame(login(1, "minecraft:overworld")).ticks(20);
		Path replay = writer.write(dir.resolve("actors.zip"));
		projects.addReplay("p", replay, "actors.zip", null);

		FlashbackMcpConfig config = new FlashbackMcpConfig();
		Path workingCopy = projects.workingCopyPath("p", "r1");
		String key = ReplayAnalyzer.cacheKey(workingCopy, config.analysis);

		String inScenePlayer = "00000000-0000-0000-0000-000000000001";
		String otherPlayer = "00000000-0000-0000-0000-000000000002";
		int totalActors = 10_500;

		ReplayAnalysis analysis = new ReplayAnalysis();
		analysis.recordingKey = key;
		analysis.durationMs = 5_000;
		analysis.mcVersion = "26.3";
		analysis.protocol = SharedConstants.getProtocolVersion();
		ReplayAnalysis.Player p1 = new ReplayAnalysis.Player();
		p1.uuid = inScenePlayer;
		p1.name = "Steve";
		ReplayAnalysis.Player p2 = new ReplayAnalysis.Player();
		p2.uuid = otherPlayer;
		p2.name = "Alex";
		analysis.players.add(p1);
		analysis.players.add(p2);
		analysis.playerPaths.put(inScenePlayer, List.of(new double[]{1_000, 0, 64, 0}));
		analysis.playerPaths.put(otherPlayer, List.of(new double[]{1_000, 100, 64, 100}));

		ReplayAnalysis.Event first = new ReplayAnalysis.Event();
		first.type = "damage";
		first.timeMs = 1_000;
		first.actor = inScenePlayer;
		analysis.events.add(first);
		for (int i = 1; i < totalActors; i++) {
			ReplayAnalysis.Event e = new ReplayAnalysis.Event();
			e.type = "damage";
			e.timeMs = 1_000;
			e.target = "entity#" + i;
			analysis.events.add(e);
		}
		ReplayAnalyzer.save(projects.projectPath("p", "analysis"), analysis);

		McpRegistry registry = new McpRegistry();
		AnalysisTools.register(registry, jobs, new FlashbackBridge(), projects, config, new BusyFiles(),
				SharedConstants.getProtocolVersion());

		JsonObject defaultReply = call(registry, "get_scene",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"scene_id\":\"s1\",\"max_events\":0}");
		assertEquals(50, defaultReply.getAsJsonArray("actors").size());
		assertEquals(totalActors, defaultReply.get("actors_total").getAsInt());
		assertTrue(defaultReply.get("actors_truncated").getAsBoolean());
		JsonObject paths = defaultReply.getAsJsonObject("player_paths");
		assertTrue(paths.has(inScenePlayer));
		assertFalse(paths.has(otherPlayer));

		JsonObject zeroReply = call(registry, "get_scene",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"scene_id\":\"s1\",\"max_events\":0,\"max_actors\":0}");
		assertEquals(0, zeroReply.getAsJsonArray("actors").size());
		assertEquals(totalActors, zeroReply.get("actors_total").getAsInt());
		assertTrue(zeroReply.get("actors_truncated").getAsBoolean());

		JsonObject maxReply = call(registry, "get_scene",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"scene_id\":\"s1\",\"max_events\":0,\"max_actors\":200}");
		assertEquals(200, maxReply.getAsJsonArray("actors").size());
		assertEquals(totalActors, maxReply.get("actors_total").getAsInt());
		assertTrue(maxReply.get("actors_truncated").getAsBoolean());

		JsonObject overReply = call(registry, "get_scene",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"scene_id\":\"s1\",\"max_events\":0,\"max_actors\":500}");
		assertEquals(200, overReply.getAsJsonArray("actors").size());
		assertEquals(totalActors, overReply.get("actors_total").getAsInt());
		assertTrue(overReply.get("actors_truncated").getAsBoolean());

		JsonObject negReply = call(registry, "get_scene",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"scene_id\":\"s1\",\"max_events\":0,\"max_actors\":-10}");
		assertEquals(0, negReply.getAsJsonArray("actors").size());
		assertEquals(totalActors, negReply.get("actors_total").getAsInt());
		assertTrue(negReply.get("actors_truncated").getAsBoolean());
	}

	@Test
	void sceneJsonOverloadsPreserveCompatibilityAndTruncationFields() {
		ReplayAnalysis analysis = new ReplayAnalysis();
		List<String> smallActors = List.of("entity#1", "entity#2", "entity#3");
		SceneBuilder.Scene small = new SceneBuilder.Scene("s1", "combat", 0, 1_000, smallActors,
				null, null, 1.0, "summary", Map.of("damage", 3), null);

		JsonObject smallDetails = AnalysisTools.sceneJson(small, analysis, true);
		assertEquals(3, smallDetails.getAsJsonArray("actors").size());
		assertEquals(3, smallDetails.get("actors_total").getAsInt());
		assertFalse(smallDetails.get("actors_truncated").getAsBoolean());

		List<String> manyActors = new ArrayList<>();
		for (int i = 0; i < 300; i++) {
			manyActors.add("entity#" + i);
		}
		SceneBuilder.Scene large = new SceneBuilder.Scene("s2", "combat", 0, 1_000, manyActors,
				null, null, 1.0, "summary", Map.of("damage", 300), null);

		JsonObject overviewJson = AnalysisTools.sceneJson(large, analysis, false);
		assertEquals(5, overviewJson.getAsJsonArray("actors").size());
		assertFalse(overviewJson.has("actors_total"));
		assertFalse(overviewJson.has("actors_truncated"));

		JsonObject defaultDetails = AnalysisTools.sceneJson(large, analysis, true);
		assertEquals(50, defaultDetails.getAsJsonArray("actors").size());
		assertEquals(300, defaultDetails.get("actors_total").getAsInt());
		assertTrue(defaultDetails.get("actors_truncated").getAsBoolean());

		JsonObject customDetails = AnalysisTools.sceneJson(large, analysis, true, 7);
		assertEquals(7, customDetails.getAsJsonArray("actors").size());
		assertEquals(300, customDetails.get("actors_total").getAsInt());
		assertTrue(customDetails.get("actors_truncated").getAsBoolean());

		JsonObject clampedDetails = AnalysisTools.sceneJson(large, analysis, true, 999);
		assertEquals(200, clampedDetails.getAsJsonArray("actors").size());
		assertEquals(300, clampedDetails.get("actors_total").getAsInt());
		assertTrue(clampedDetails.get("actors_truncated").getAsBoolean());

		SceneBuilder.Scene capped = new SceneBuilder.Scene("s3", "combat", 0, 1_000, manyActors,
				null, null, 1.0, "summary", Map.of("damage", 1200), null, 1_200);
		JsonObject cappedDetails = AnalysisTools.sceneJson(capped, analysis, true, 50);
		assertEquals(50, cappedDetails.getAsJsonArray("actors").size());
		assertEquals(1_200, cappedDetails.get("actors_total").getAsInt());
		assertTrue(cappedDetails.get("actors_truncated").getAsBoolean());
	}

	private static JsonObject call(McpRegistry registry, String tool, String arguments) throws Exception {
		ToolResult result = registry.tool(tool).orElseThrow().handler().call(JsonParser.parseString(arguments).getAsJsonObject());
		JsonObject json = result.toJson();
		assertFalse(result.isError(), json.toString());
		String text = json.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
		return JsonParser.parseString(text).getAsJsonObject();
	}
}
