package io.github.duzzl.flashbackmcp.mcp;

import com.google.gson.JsonArray;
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
import io.github.duzzl.mcpcore.tools.SchemaValidator;
import io.github.duzzl.mcpcore.tools.Tool;
import io.github.duzzl.mcpcore.tools.ToolException;
import io.github.duzzl.mcpcore.tools.ToolResult;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;
import io.github.duzzl.replaycore.project.BusyFiles;
import io.github.duzzl.replaycore.project.ProjectStore;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.UUID;

import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.localPlayer;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.login;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.systemChat;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.CREATE_LOCAL_PLAYER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnalysisToolsTest {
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
	void analyzeThenQueryAFlashbackReplay() throws Exception {
		ProjectStore projects = FlashbackReplays.store(dir.toRealPath().resolve("projects"), Clock.systemUTC());
		projects.create("p");
		UUID recorderUuid = UUID.randomUUID();
		FlashbackTestWriter writer = new FlashbackTestWriter().marker(20, "start of the fight");
		writer.segment()
				.snapshotGame(login(1, "minecraft:overworld"))
				.snapshot(CREATE_LOCAL_PLAYER, localPlayer(recorderUuid, "Steve", 0, 64, 0))
				.ticks(40).game(systemChat(Component.translatable("chat.type.text", Component.literal("Steve"), Component.literal("hi")), false))
				.ticks(20);
		Path replay = writer.write(dir.resolve("fight.zip"));
		projects.addReplay("p", replay, "fight.zip", null);

		McpRegistry registry = new McpRegistry();
		AnalysisTools.register(registry, jobs, new FlashbackBridge(), projects, new FlashbackMcpConfig(), new BusyFiles(),
				SharedConstants.getProtocolVersion());
		assertEquals(List.of("analyze_replay", "find_events", "find_hotspots", "get_entities_at", "get_entity_path",
						"get_overview", "get_scene"),
				registry.tools().stream().map(Tool::name).sorted().toList());

		JsonObject job = call(registry, "analyze_replay", "{\"project\":\"p\",\"replay_id\":\"r1\",\"wait_seconds\":30}");
		assertEquals("succeeded", job.get("state").getAsString(), job.toString());

		JsonObject overview = call(registry, "get_overview", "{\"project\":\"p\",\"replay_id\":\"r1\"}");
		assertEquals(60, overview.get("duration_ticks").getAsInt(), overview.toString());
		assertEquals(recorderUuid.toString(), overview.get("recording_player_uuid").getAsString());
		assertTrue(overview.getAsJsonArray("players").get(0).getAsJsonObject().get("is_recorder").getAsBoolean());
		assertTrue(overview.toString().contains("start of the fight"), overview.toString());

		JsonObject events = call(registry, "find_events", "{\"project\":\"p\",\"replay_id\":\"r1\",\"types\":[\"chat\"]}");
		assertTrue(events.toString().contains("hi"), events.toString());
		assertTrue(events.toString().contains("\"tick\":40"), events.toString());

		JsonObject entities = call(registry, "get_entities_at", "{\"project\":\"p\",\"replay_id\":\"r1\",\"tick\":50}");
		assertTrue(entities.toString().contains("Steve"), entities.toString());
		JsonObject steve = entities.getAsJsonArray("players").get(0).getAsJsonObject();
		assertTrue(steve.get("present").getAsBoolean());
		assertTrue(steve.get("is_recorder").getAsBoolean());
	}

	@Test
	void findEventsSoundContainsAndGroupBy() throws Exception {
		McpRegistry registry = registerWithSyntheticAnalysis(syntheticHockeyAnalysis());

		// Single substring, omitting types defaults to sound
		JsonObject slimeOnly = call(registry, "find_events",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"sound_contains\":\"slime\"}");
		assertEquals(3, slimeOnly.get("total").getAsInt(), slimeOnly.toString());

		// Array of substrings (OR, case-insensitive)
		JsonObject multi = call(registry, "find_events",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"sound_contains\":[\"SLIME\",\"bell\"]}");
		assertEquals(4, multi.get("total").getAsInt(), multi.toString());

		// group_by sound_id computes counts, first/last time, centroid
		JsonObject grouped = call(registry, "find_events",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"group_by\":\"sound_id\"}");
		assertEquals(5, grouped.get("total").getAsInt(), grouped.toString());
		assertEquals(3, grouped.get("total_groups").getAsInt(), grouped.toString());
		JsonArray groups = grouped.getAsJsonArray("groups");
		JsonObject top = groups.get(0).getAsJsonObject();
		assertEquals("minecraft:entity.slime.squish", top.get("sound_id_untrusted").getAsString());
		assertEquals(3, top.get("count").getAsInt());
		assertEquals(1.0, top.get("first_time_seconds").getAsDouble(), 1e-6);
		assertEquals(5.0, top.get("last_time_seconds").getAsDouble(), 1e-6);
		JsonObject centroid = top.getAsJsonObject("centroid");
		assertEquals(25.0, centroid.get("x").getAsDouble(), 1e-6);
		assertEquals(64.0, centroid.get("y").getAsDouble(), 1e-6);
		assertEquals(10.0, centroid.get("z").getAsDouble(), 1e-6);

		// Incompatible types throws ToolException
		assertThrows(ToolException.class, () -> call(registry, "find_events",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"types\":[\"chat\"],\"sound_contains\":\"slime\"}"));
	}

	@Test
	void entitiesAtAndEntityPathWithPresenceGapsAndRecorderDistance() throws Exception {
		McpRegistry registry = registerWithSyntheticAnalysis(syntheticHockeyAnalysis());

		// At t = 12s, puck (slime #42) is in a despawn gap [8s..15s]
		JsonObject atGap = call(registry, "get_entities_at",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"time_seconds\":12.0}");
		JsonArray entitiesAtGap = atGap.getAsJsonArray("entities");
		assertEquals(1, entitiesAtGap.size(), atGap.toString());
		JsonObject puckAtGap = entitiesAtGap.get(0).getAsJsonObject();
		assertEquals("minecraft:slime#42", puckAtGap.get("actor_id").getAsString());
		assertFalse(puckAtGap.get("present").getAsBoolean());
		assertTrue(puckAtGap.get("stale").getAsBoolean());

		// only_present filters out the despawned puck at t = 12s
		JsonObject onlyPresentAtGap = call(registry, "get_entities_at",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"time_seconds\":12.0,\"only_present\":true}");
		assertEquals(0, onlyPresentAtGap.getAsJsonArray("entities").size(), onlyPresentAtGap.toString());

		// At t = 4s, puck is present and distance_from_recorder is reported
		JsonObject at4 = call(registry, "get_entities_at",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"time_seconds\":4.0,\"only_present\":true}");
		assertEquals(1, at4.getAsJsonArray("entities").size(), at4.toString());
		JsonObject puckAt4 = at4.getAsJsonArray("entities").get(0).getAsJsonObject();
		assertTrue(puckAt4.get("present").getAsBoolean());
		assertFalse(puckAt4.get("stale").getAsBoolean());
		assertTrue(puckAt4.get("distance_from_recorder").getAsDouble() > 15.0);

		// get_entity_path by entity_type + near array [x,y,z] + radius
		JsonObject pathByType = call(registry, "get_entity_path",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"entity_type\":\"slime\",\"near\":[25,64,10],\"radius\":20,\"from_seconds\":0,\"to_seconds\":20,\"step_seconds\":2.0}");
		assertEquals("minecraft:slime#42", pathByType.get("actor_id").getAsString());
		assertEquals("Sulfur Cube", pathByType.get("name_untrusted").getAsString());
		JsonArray gaps = pathByType.getAsJsonArray("gaps");
		assertEquals(1, gaps.size(), pathByType.toString());
		assertEquals("despawned", gaps.get(0).getAsJsonObject().get("reason").getAsString());
		assertEquals(8.0, gaps.get(0).getAsJsonObject().get("from_seconds").getAsDouble(), 1e-6);
		assertEquals(15.0, gaps.get(0).getAsJsonObject().get("to_seconds").getAsDouble(), 1e-6);

		// Samples inside the gap have present=false, stale=true, and NO x/y/z coordinates
		JsonArray samples = pathByType.getAsJsonArray("samples");
		JsonObject s12 = null;
		for (int i = 0; i < samples.size(); i++) {
			JsonObject s = samples.get(i).getAsJsonObject();
			if (Math.abs(s.get("t").getAsDouble() - 12.0) < 0.01) {
				s12 = s;
			}
		}
		assertTrue(s12 != null, samples.toString());
		assertFalse(s12.get("present").getAsBoolean());
		assertTrue(s12.get("stale").getAsBoolean());
		assertFalse(s12.has("x"), "must not interpolate across despawn gap: " + s12);

		// get_entity_path by entity_id and by player name
		JsonObject byId = call(registry, "get_entity_path",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"entity_id\":42,\"from_seconds\":0,\"to_seconds\":6,\"step_seconds\":1.0}");
		assertEquals("minecraft:slime#42", byId.get("actor_id").getAsString());
		assertTrue(byId.getAsJsonArray("samples").get(2).getAsJsonObject().has("x"));

		JsonObject byPlayer = call(registry, "get_entity_path",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"player\":\"Skater\"}");
		assertEquals("minecraft:player", byPlayer.get("entity_type").getAsString());
		assertFalse(byPlayer.get("is_recorder").getAsBoolean());
	}

	@Test
	void findHotspotsExcludesRecorderByDefaultAndRanksOffRecorderAction() throws Exception {
		McpRegistry registry = registerWithSyntheticAnalysis(syntheticHockeyAnalysis());

		JsonObject hotspots = call(registry, "find_hotspots",
				"{\"project\":\"p\",\"replay_id\":\"r1\"}");
		assertTrue(hotspots.get("exclude_recorder").getAsBoolean());
		JsonArray list = hotspots.getAsJsonArray("hotspots");
		assertTrue(list.size() >= 1, hotspots.toString());
		JsonObject top = list.get(0).getAsJsonObject();
		// Top hotspot should be on the rink around x=25, z=10 (away from recorder at x=0, z=0)
		assertTrue(top.getAsJsonObject("center").get("x").getAsDouble() > 15.0, top.toString());
		assertTrue(top.get("distance_from_recorder").getAsDouble() > 15.0, top.toString());
		assertTrue(top.getAsJsonArray("dominant_entities").size() >= 1);
		assertTrue(top.getAsJsonArray("dominant_sounds").size() >= 1);
	}

	@Test
	void replaysFromOtherVersionsAreNotAnalyzed() throws Exception {
		ProjectStore projects = FlashbackReplays.store(dir.toRealPath().resolve("projects"), Clock.systemUTC());
		projects.create("p");
		FlashbackTestWriter writer = new FlashbackTestWriter().protocol(SharedConstants.getProtocolVersion() - 1);
		writer.segment().snapshotGame(login(1, "minecraft:overworld")).ticks(5);
		projects.addReplay("p", writer.write(dir.resolve("old.zip")), "old.zip", null);
		McpRegistry registry = new McpRegistry();
		AnalysisTools.register(registry, jobs, new FlashbackBridge(), projects, new FlashbackMcpConfig(), new BusyFiles(),
				SharedConstants.getProtocolVersion());
		ToolException e = assertThrows(ToolException.class, () -> registry.tool("analyze_replay").orElseThrow().handler()
				.call(JsonParser.parseString("{\"project\":\"p\",\"replay_id\":\"r1\"}").getAsJsonObject()));
		assertTrue(e.getMessage().contains("protocol " + (SharedConstants.getProtocolVersion() - 1)), e.getMessage());
	}

	private McpRegistry registerWithSyntheticAnalysis(ReplayAnalysis analysis) throws Exception {
		ProjectStore projects = FlashbackReplays.store(dir.toRealPath().resolve("projects"), Clock.systemUTC());
		projects.create("p");
		FlashbackTestWriter writer = new FlashbackTestWriter();
		writer.segment().snapshotGame(login(1, "minecraft:overworld")).ticks(10);
		Path replay = writer.write(dir.resolve("hockey.zip"));
		projects.addReplay("p", replay, "hockey.zip", null);

		FlashbackMcpConfig cfg = new FlashbackMcpConfig();
		Path copy = projects.workingCopyPath("p", "r1");
		analysis.recordingKey = ReplayAnalyzer.cacheKey(copy, cfg.analysis);
		ReplayAnalyzer.save(projects.projectPath("p", "analysis"), analysis);

		McpRegistry registry = new McpRegistry();
		AnalysisTools.register(registry, jobs, new FlashbackBridge(), projects, cfg, new BusyFiles(),
				SharedConstants.getProtocolVersion());
		return registry;
	}

	private static ReplayAnalysis syntheticHockeyAnalysis() {
		ReplayAnalysis a = new ReplayAnalysis();
		a.durationMs = 20_000;
		a.mcVersion = "26.4";
		a.recordingPlayerUuid = "rec-uuid";

		ReplayAnalysis.Player rec = new ReplayAnalysis.Player();
		rec.uuid = "rec-uuid";
		rec.name = "Recorder";
		rec.firstSeenMs = 0;
		rec.lastSeenMs = 20_000;
		rec.presence.add(new int[]{0, 20_000});
		a.players.add(rec);
		a.playerPaths.put("rec-uuid", List.of(
				new double[]{0, 0, 70, 0},
				new double[]{10_000, 0, 70, 0},
				new double[]{20_000, 0, 70, 0}));

		ReplayAnalysis.Player skater = new ReplayAnalysis.Player();
		skater.uuid = "skater-uuid";
		skater.name = "Skater";
		skater.firstSeenMs = 0;
		skater.lastSeenMs = 20_000;
		skater.presence.add(new int[]{0, 20_000});
		a.players.add(skater);
		a.playerPaths.put("skater-uuid", List.of(
				new double[]{0, 20, 64, 10},
				new double[]{3_000, 26, 64, 10},
				new double[]{6_000, 32, 64, 10}));

		ReplayAnalysis.EntityTrack puck = new ReplayAnalysis.EntityTrack();
		puck.actorId = "minecraft:slime#42";
		puck.entityId = 42;
		puck.uuid = "puck-uuid";
		puck.type = "minecraft:slime";
		puck.living = true;
		puck.firstSeenMs = 0;
		puck.name = "Sulfur Cube";
		puck.lastSeenMs = 20_000;
		puck.movedBlocks = 30.0;
		puck.presence.add(new int[]{0, 8_000});
		puck.presence.add(new int[]{15_000, 20_000});
		puck.samples.add(new double[]{0, 20, 64, 10});
		puck.samples.add(new double[]{2_000, 24, 64, 10});
		puck.samples.add(new double[]{4_000, 28, 64, 10});
		puck.samples.add(new double[]{8_000, 34, 64, 10});
		puck.samples.add(new double[]{15_000, 22, 64, 10});
		puck.samples.add(new double[]{20_000, 26, 64, 10});
		a.entityPaths.add(puck);

		a.sounds.add(sound(1_000, "minecraft:entity.slime.squish", 21.0, 64.0, 10.0));
		a.sounds.add(sound(3_000, "minecraft:entity.slime.squish", 25.0, 64.0, 10.0));
		a.sounds.add(sound(5_000, "minecraft:entity.slime.squish", 29.0, 64.0, 10.0));
		a.sounds.add(sound(5_500, "minecraft:block.bell.use", 35.0, 65.0, 10.0));
		a.sounds.add(sound(10_000, "minecraft:entity.player.step", 0.0, 70.0, 0.0));
		return a;
	}

	private static ReplayAnalysis.Event sound(int timeMs, String id, double x, double y, double z) {
		ReplayAnalysis.Event e = new ReplayAnalysis.Event();
		e.timeMs = timeMs;
		e.type = "sound";
		e.x = x;
		e.y = y;
		e.z = z;
		e.detail = id;
		e.volume = 1.0f;
		e.pitch = 1.0f;
		return e;
	}

	private static JsonObject call(McpRegistry registry, String toolName, String arguments) throws Exception {
		Tool tool = registry.tool(toolName).orElseThrow();
		JsonObject args = JsonParser.parseString(arguments).getAsJsonObject();
		List<String> schemaErrors = SchemaValidator.validate(tool.inputSchema(), args);
		assertTrue(schemaErrors.isEmpty(), "Schema validation failed for " + toolName + ": " + schemaErrors);
		ToolResult result = tool.handler().call(args);
		JsonObject json = result.toJson();
		assertFalse(result.isError(), json.toString());
		String text = json.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
		return JsonParser.parseString(text).getAsJsonObject();
	}

	@Test
	void findEventsRejectsBlankOnlySoundContains() throws Exception {
		McpRegistry registry = registerWithSyntheticAnalysis(syntheticHockeyAnalysis());
		ToolException blankStr = assertThrows(ToolException.class, () -> call(registry, "find_events",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"sound_contains\":\"   \"}"));
		assertTrue(blankStr.getMessage().contains("non-blank"), blankStr.getMessage());

		ToolException blankArr = assertThrows(ToolException.class, () -> call(registry, "find_events",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"sound_contains\":[\" \",\"\\t\"]}"));
		assertTrue(blankArr.getMessage().contains("non-blank"), blankArr.getMessage());
	}

	@Test
	void actorSchemaAllowsLongModEntityIdsAndDisambiguatesReusedEntityIds() throws Exception {
		ReplayAnalysis a = syntheticHockeyAnalysis();
		// Add a second entity reusing numeric id 42 after the first despawned, plus a long modded actor_id (> 96 chars).
		ReplayAnalysis.EntityTrack second = new ReplayAnalysis.EntityTrack();
		second.actorId = "minecraft:slime#42@2";
		second.entityId = 42;
		second.uuid = "puck-2-uuid";
		second.type = "minecraft:slime";
		second.living = true;
		second.firstSeenMs = 10_000;
		second.lastSeenMs = 14_000;
		second.movedBlocks = 12.0;
		second.presence.add(new int[]{10_000, 14_000});
		second.samples.add(new double[]{10_000, 30, 64, 10});
		second.samples.add(new double[]{14_000, 42, 64, 10});
		a.entityPaths.add(second);

		String longActorId = "very_long_mod_namespace:super_custom_entity_type_name_for_testing_schema_max_length_limit_beyond_96_chars#999";
		assertTrue(longActorId.length() > 96 && longActorId.length() <= 160);
		ReplayAnalysis.EntityTrack modded = new ReplayAnalysis.EntityTrack();
		modded.actorId = longActorId;
		modded.entityId = 999;
		modded.uuid = "mod-uuid";
		modded.type = "very_long_mod_namespace:super_custom_entity_type_name_for_testing_schema_max_length_limit_beyond_96_chars";
		modded.living = true;
		modded.firstSeenMs = 0;
		modded.lastSeenMs = 5_000;
		modded.movedBlocks = 5.0;
		modded.presence.add(new int[]{0, 5_000});
		modded.samples.add(new double[]{0, 0, 64, 0});
		modded.samples.add(new double[]{5_000, 5, 64, 0});
		a.entityPaths.add(modded);

		McpRegistry registry = registerWithSyntheticAnalysis(a);

		// Schema accepts >96-char actor_id on both get_entity_path and find_events.
		JsonObject longPath = call(registry, "get_entity_path",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"actor\":\"" + longActorId + "\"}");
		assertEquals(longActorId, longPath.get("actor_id").getAsString());
		JsonObject longEvents = call(registry, "find_events",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"actor\":\"" + longActorId + "\"}");
		assertEquals(0, longEvents.get("total").getAsInt());

		// Ambiguous entity_id 42 without time filter fails listing candidates.
		ToolException ambig = assertThrows(ToolException.class, () -> call(registry, "get_entity_path",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"entity_id\":42}"));
		assertTrue(ambig.getMessage().contains("minecraft:slime#42") && ambig.getMessage().contains("minecraft:slime#42@2"),
				ambig.getMessage());

		// Time range overlapping only the second incarnation disambiguates cleanly.
		JsonObject disambiguated = call(registry, "get_entity_path",
				"{\"project\":\"p\",\"replay_id\":\"r1\",\"entity_id\":42,\"from_seconds\":10,\"to_seconds\":14}");
		assertEquals("minecraft:slime#42@2", disambiguated.get("actor_id").getAsString());
	}
}
