package io.github.duzzl.flashbackmcp.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import io.github.duzzl.flashbackmcp.integration.EditorBridge;
import io.github.duzzl.flashbackmcp.integration.ExportBridge;
import io.github.duzzl.flashbackmcp.integration.FlashbackBridge;
import io.github.duzzl.flashbackmcp.integration.WorldProbe;
import io.github.duzzl.flashbackmcp.project.FlashbackReplays;
import io.github.duzzl.mcpcore.McpRegistry;
import io.github.duzzl.mcpcore.jobs.JobManager;
import io.github.duzzl.mcpcore.tools.Tool;
import io.github.duzzl.replaycore.brief.Brief;
import io.github.duzzl.replaycore.project.BusyFiles;
import io.github.duzzl.replaycore.project.ProjectStore;
import io.github.duzzl.replaycore.spatial.CameraFraming;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PreviewParityTest {
	private static final UUID ALL_PLAYERS_MARKER = new UUID(0, 0);
	private static final UUID PLAYER_A = UUID.fromString("11111111-1111-1111-1111-111111111111");

	@Test
	void defaultLookMatchesRenderDefaults() {
		ExportBridge.Look look = SpatialTools.resolveLook(new JsonObject(), null, null, null, Set.of(PLAYER_A));
		assertNull(look.nameTags(), "nametags default must be null (Flashback default), matching render");
		assertNull(look.particles());
		assertNull(look.fixedTimeOfDay());
		assertNull(look.brightness());
		assertNull(look.fov());
		assertTrue(look.hideEntities().isEmpty());
	}

	@Test
	void hideArrayAndAliasesMatchBriefToolsIncludingZeroUuidMarker() {
		JsonObject args = JsonParser.parseString("{\"hide\":[\"players\",\"nametags\",\"particles\"]}").getAsJsonObject();
		ExportBridge.Look look = SpatialTools.resolveLook(args, null, null, null, Set.of(PLAYER_A));
		assertEquals(Boolean.FALSE, look.nameTags());
		assertEquals(Boolean.FALSE, look.particles());
		assertEquals(Set.of(PLAYER_A, ALL_PLAYERS_MARKER), look.hideEntities(),
				"must include both analyzed players and UUID(0,0) marker, matching BriefTools");

		// Backward-compatible aliases still work.
		JsonObject aliases = JsonParser.parseString("{\"hide_players\":true,\"render_nametags\":false}").getAsJsonObject();
		ExportBridge.Look aliasLook = SpatialTools.resolveLook(aliases, null, null, null, Set.of(PLAYER_A));
		assertEquals(Boolean.FALSE, aliasLook.nameTags());
		assertNull(aliasLook.particles());
		assertEquals(Set.of(PLAYER_A, ALL_PLAYERS_MARKER), aliasLook.hideEntities());

		// Explicit render_nametags: true overrides hide: ["nametags"].
		JsonObject explicitShow = JsonParser.parseString("{\"hide\":[\"nametags\"],\"render_nametags\":true}").getAsJsonObject();
		assertEquals(Boolean.TRUE, SpatialTools.resolveLook(explicitShow, null, null, null, Set.of()).nameTags());
	}

	@Test
	void previewInheritsBriefLookAndAllowsShotAndArgOverrides() {
		Brief brief = new Brief(JsonParser.parseString("""
				{
				  "preset": "cinematic",
				  "hide": ["players", "nametags", "particles"],
				  "fixed_daytime": 6000,
				  "brightness": true,
				  "fov": 65
				}
				""").getAsJsonObject());

		// No overrides -> inherits brief look completely.
		ExportBridge.Look inherited = SpatialTools.resolveLook(new JsonObject(), brief, null, null, Set.of(PLAYER_A));
		assertEquals(6000L, inherited.fixedTimeOfDay());
		assertEquals(Boolean.TRUE, inherited.brightness());
		assertEquals(65.0f, inherited.fov());
		assertEquals(Boolean.FALSE, inherited.nameTags());
		assertEquals(Boolean.FALSE, inherited.particles());
		assertEquals(Set.of(PLAYER_A, ALL_PLAYERS_MARKER), inherited.hideEntities());

		// Shot-level overrides beat the brief.
		ExportBridge.Look shotOverride = SpatialTools.resolveLook(new JsonObject(), brief, Boolean.FALSE, 50, Set.of(PLAYER_A));
		assertTrue(shotOverride.hideEntities().isEmpty());
		assertEquals(50.0f, shotOverride.fov());
		assertEquals(Boolean.FALSE, shotOverride.nameTags());
		assertEquals(Boolean.FALSE, shotOverride.particles());

		// Explicit tool arguments override both shot and brief.
		JsonObject argOverride = JsonParser.parseString(
				"{\"hide\":[],\"fixed_daytime\":18000,\"brightness\":false,\"fov\":80}").getAsJsonObject();
		ExportBridge.Look overridden = SpatialTools.resolveLook(argOverride, brief, Boolean.TRUE, 50, Set.of(PLAYER_A));
		assertEquals(18000L, overridden.fixedTimeOfDay());
		assertEquals(Boolean.FALSE, overridden.brightness());
		assertEquals(80.0f, overridden.fov());
		assertNull(overridden.nameTags());
		assertNull(overridden.particles());
		assertTrue(overridden.hideEntities().isEmpty());
	}

	@Test
	void contactSheetExecutionOrderSortsByTimeWithNullsFirstAndStableTies() {
		List<Integer> times = Arrays.asList(30_000, null, 10_000, 10_000, null, 20_000);
		assertArrayEquals(new int[]{1, 4, 2, 3, 5, 0}, SpatialTools.executionOrder(times));
	}

	@Test
	void previewToolsExposeUnifiedHideAliasesAndPerCameraFov(@TempDir Path dir) throws Exception {
		try (JobManager jobs = new JobManager("test", 2, 10)) {
			FlashbackMcpConfig config = new FlashbackMcpConfig();
			ProjectStore projects = FlashbackReplays.store(dir.toRealPath().resolve("projects"), Clock.systemUTC());
			McpRegistry registry = new McpRegistry();
			FlashbackBridge bridge = new FlashbackBridge();
			EditorBridge editor = new EditorBridge(bridge);
			ExportBridge export = new ExportBridge(bridge);
			BusyFiles busy = new BusyFiles();
			ReplayTools.OpenCheck openCheck = (file, ctx) -> {
			};
			SpatialTools spatial = SpatialTools.register(registry, jobs, bridge, export, (project, copy) -> Optional.empty(), projects, config);
			ShotTools.register(registry, jobs, bridge, editor, export, projects, config, spatial, busy, openCheck);

			for (String name : List.of("screenshot", "contact_sheet", "preview_shot", "preview_plan")) {
				Tool tool = registry.tool(name).orElseThrow();
				JsonObject props = tool.inputSchema().getAsJsonObject("properties");
				for (String field : List.of("hide", "hide_players", "render_nametags", "fixed_daytime", "brightness", "fov")) {
					assertTrue(props.has(field), name + " missing " + field);
				}
				assertTrue(tool.description().toLowerCase().contains("nametag"), name + " description should document nametag default");
			}

			Tool sheet = registry.tool("contact_sheet").orElseThrow();
			JsonObject camItemProps = sheet.inputSchema().getAsJsonObject("properties")
					.getAsJsonObject("cameras").getAsJsonObject("items").getAsJsonObject("properties");
			assertTrue(camItemProps.has("fov"), "contact_sheet cameras[] must support per-camera fov");
		}
	}

	@Test
	void checkCameraToolIsReadOnlyAndFormatsAllFields(@TempDir Path dir) throws Exception {
		try (JobManager jobs = new JobManager("test", 2, 10)) {
			FlashbackMcpConfig config = new FlashbackMcpConfig();
			ProjectStore projects = FlashbackReplays.store(dir.toRealPath().resolve("projects_cc"), Clock.systemUTC());
			McpRegistry registry = new McpRegistry();
			FlashbackBridge bridge = new FlashbackBridge();
			ExportBridge export = new ExportBridge(bridge);
			SpatialTools.register(registry, jobs, bridge, export, (project, copy) -> Optional.empty(), projects, config);

			Tool tool = registry.tool("check_camera").orElseThrow();
			assertTrue(tool.readOnly(), "check_camera must be read-only");
			JsonObject props = tool.inputSchema().getAsJsonObject("properties");
			assertTrue(props.has("replay_id"));
			assertTrue(props.has("cameras"));
			JsonObject itemProps = props.getAsJsonObject("cameras").getAsJsonObject("items").getAsJsonObject("properties");
			for (String f : List.of("id", "time_seconds", "x", "y", "z", "yaw", "pitch", "look_at", "fov")) {
				assertTrue(itemProps.has(f), "check_camera cameras[] missing " + f);
			}

			WorldProbe.CameraCheckResult res = new WorldProbe.CameraCheckResult(
					"blocked", List.of("foreground_blocked", "dark"), 0.35, 0.4444,
					new WorldProbe.Blocker("minecraft:stone", 0.82), false, 3, 0.125);
			JsonObject json = SpatialTools.cameraCheckJson("cam1", 12.5, res);
			assertEquals("cam1", json.get("id").getAsString());
			assertEquals(12.5, json.get("time_seconds").getAsDouble());
			assertEquals("blocked", json.get("status").getAsString());
			assertEquals(2, json.getAsJsonArray("issues").size());
			assertEquals(0.35, json.get("clearance_blocks").getAsDouble());
			assertEquals(0.444, json.get("foreground_blocked_share").getAsDouble());
			assertEquals("minecraft:stone", json.getAsJsonObject("blocker").get("block").getAsString());
			assertEquals(0.82, json.getAsJsonObject("blocker").get("distance").getAsDouble());
			assertEquals(false, json.get("target_visible").getAsBoolean());
			assertEquals(3, json.get("effective_light").getAsInt());
			assertEquals(0.125, json.get("unloaded_share").getAsDouble());

			for (String f : List.of("target_bounds", "target", "target_radius", "target_height", "aspects")) {
				assertTrue(props.has(f), "check_camera top-level missing " + f);
				assertTrue(itemProps.has(f), "check_camera cameras[] missing " + f);
			}
			WorldProbe.CameraCheckResult clearRes = new WorldProbe.CameraCheckResult(
					"ok", List.of(), 2.0, 0.0, null, true, 15, 0.0);
			CameraFraming.Box house = CameraFraming.Box.fromBlockBounds(new int[]{5032, 64, 100, 5035, 71, 103});
			CameraFraming.Evaluation eval169 = CameraFraming.evaluate(5037.5, 68, 80, 0, 0, 0, 70, CameraFraming.SIXTEEN_BY_NINE, house);
			CameraFraming.Evaluation eval916 = CameraFraming.evaluate(5037.5, 68, 80, 0, 0, 0, 70, CameraFraming.NINE_BY_SIXTEEN, house);
			JsonObject framed = SpatialTools.cameraCheckJson("house", 10.0, clearRes, List.of(eval169, eval916));
			assertEquals("warn", framed.get("status").getAsString());
			assertTrue(framed.getAsJsonObject("framing").has("16:9"));
			assertTrue(framed.getAsJsonObject("framing").has("9:16"));
			assertTrue(framed.getAsJsonObject("framing").getAsJsonObject("9:16").get("center_offset_x").getAsDouble() > 0.3);
			assertTrue(framed.getAsJsonObject("framing").getAsJsonObject("9:16").getAsJsonArray("hints").size() >= 1);
		}
	}

	@Test
	void cameraCandidatesAndShotSchemasExposeFramingParameters() {
		McpRegistry registry = new McpRegistry();
		FlashbackMcpConfig config = new FlashbackMcpConfig();
		SpatialTools spatial = SpatialTools.register(registry, null, null, null, null, null, config);
		ShotTools.register(registry, null, null, null, null, null, config, spatial, null, null);

		JsonObject ccProps = registry.tool("camera_candidates").orElseThrow()
				.inputSchema().getAsJsonObject("properties");
		assertTrue(ccProps.has("fov"));
		assertTrue(ccProps.has("aspect"));
		assertTrue(ccProps.has("target_height"));
		assertTrue(ccProps.has("target_bounds"));
		assertTrue(ccProps.has("fill"));

		for (String toolName : List.of("add_shot", "update_shot")) {
			JsonObject props = registry.tool(toolName).orElseThrow()
					.inputSchema().getAsJsonObject("properties");
			assertTrue(props.has("target_bounds"), toolName + " must expose target_bounds");
		}
		JsonObject setPlanItemProps = registry.tool("set_plan").orElseThrow()
				.inputSchema().getAsJsonObject("properties")
				.getAsJsonObject("shots").getAsJsonObject("items").getAsJsonObject("properties");
		assertTrue(setPlanItemProps.has("target_bounds"));
	}

	@Test
	void previewToolsExposeGuidesAndAspectAndMapExposesGridAndCompass() throws Exception {
		McpRegistry registry = new McpRegistry();
		FlashbackMcpConfig config = new FlashbackMcpConfig();
		Path projectsRoot = java.nio.file.Files.createTempDirectory("fbmcp-preview-guides");
		ProjectStore projects = FlashbackReplays.store(projectsRoot, java.time.Clock.systemUTC());
		SpatialTools spatial = SpatialTools.register(registry, null, null, null, null, projects, config);
		ShotTools.register(registry, null, null, null, null, projects, config, spatial, null, null);

		for (String name : List.of("screenshot", "contact_sheet", "preview_shot", "preview_plan")) {
			JsonObject props = registry.tool(name).orElseThrow().inputSchema().getAsJsonObject("properties");
			assertTrue(props.has("guides"), name + " must expose guides");
			assertTrue(props.has("aspect"), name + " must expose aspect");
		}

		JsonObject mapProps = registry.tool("get_top_down_map").orElseThrow().inputSchema().getAsJsonObject("properties");
		assertTrue(mapProps.has("grid"));
		assertTrue(mapProps.has("compass"));

		// Without a brief, aspect="9:16" produces a portrait frame size.
		SpatialTools.Context ctx = new SpatialTools.Context("demo", "r1", projectsRoot.resolve("demo/r1.zip"));
		JsonObject portraitArgs = new JsonObject();
		portraitArgs.addProperty("aspect", "9:16");
		int[] portraitSize = spatial.frameSize(portraitArgs, ctx);
		assertTrue(portraitSize[1] > portraitSize[0], "9:16 aspect must yield portrait dimensions");
		assertEquals(9.0 / 16.0, (double) portraitSize[0] / portraitSize[1], 0.02);
	}

	@Test
	void findBlockChangesIsReadOnlyEnforcesVolumeCapAndSerializesClusters() throws Exception {
		McpRegistry registry = new McpRegistry();
		FlashbackMcpConfig config = new FlashbackMcpConfig();
		SpatialTools.register(registry, null, null, null, null, null, config);

		Tool tool = registry.tool("find_block_changes").orElseThrow();
		assertTrue(tool.readOnly(), "find_block_changes must be read-only");
		JsonObject props = tool.inputSchema().getAsJsonObject("properties");
		for (String key : List.of("min_x", "min_y", "min_z", "max_x", "max_y", "max_z",
				"from_seconds", "to_seconds", "cluster_gap", "limit", "wait_seconds", "replay_id")) {
			assertTrue(props.has(key), "find_block_changes must expose " + key);
		}

		// Volume cap rejects boxes larger than MAX_DIFF_VOLUME.
		JsonObject huge = new JsonObject();
		huge.addProperty("min_x", 0);
		huge.addProperty("min_y", 0);
		huge.addProperty("min_z", 0);
		huge.addProperty("max_x", 200);
		huge.addProperty("max_y", 100);
		huge.addProperty("max_z", 200);
		assertThrows(io.github.duzzl.mcpcore.tools.ToolException.class,
				() -> SpatialTools.parseBlockDiffArea(huge));

		// Valid box sorts inverted min/max and serializes diff JSON including dimension mismatch warning.
		JsonObject ok = new JsonObject();
		ok.addProperty("min_x", 10);
		ok.addProperty("min_y", 64);
		ok.addProperty("min_z", 10);
		ok.addProperty("max_x", 0);
		ok.addProperty("max_y", 70);
		ok.addProperty("max_z", 0);
		int[] box = SpatialTools.parseBlockDiffArea(ok);
		assertEquals(0, box[0]);
		assertEquals(10, box[3]);

		var before = new io.github.duzzl.flashbackmcp.spatial.BlockChangeDiff.Snapshot(box);
		var after = new io.github.duzzl.flashbackmcp.spatial.BlockChangeDiff.Snapshot(box);
		before.dimension = "minecraft:overworld";
		after.dimension = "minecraft:overworld";
		before.fillAir();
		after.fillAir();
		after.setBlock(5, 66, 5, "minecraft:stone");
		var diff = io.github.duzzl.flashbackmcp.spatial.BlockChangeDiff.diff(before, after, 2, 10);
		JsonObject json = SpatialTools.blockChangeDiffJson(diff, box, 10.0, 20.0, before, after);
		assertEquals(1, json.get("changed_blocks").getAsInt());
		assertEquals(1, json.getAsJsonArray("clusters").size());

		// Dimension change skips diffing completely while preserving the mismatch warning.
		after.dimension = "minecraft:the_nether";
		var crossDim = io.github.duzzl.flashbackmcp.spatial.BlockChangeDiff.diff(before, after, 2, 10);
		JsonObject crossJson = SpatialTools.blockChangeDiffJson(crossDim, box, 10.0, 20.0, before, after);
		assertEquals(0, crossJson.get("compared_blocks").getAsInt());
		assertEquals(0, crossJson.get("changed_blocks").getAsInt());
		assertEquals(0, crossJson.getAsJsonArray("clusters").size());
		assertTrue(crossJson.get("warning").getAsString().contains("Dimension changed"));

		// Truncated DiffResult exposes truncated=true, clustered_changes, and a note.
		var truncated = new io.github.duzzl.flashbackmcp.spatial.BlockChangeDiff.DiffResult(
				1000, 0, 500, 500, 0, 0, 1, List.of(), 200, true);
		JsonObject truncJson = SpatialTools.blockChangeDiffJson(truncated, box, 10.0, 20.0, before, before);
		assertTrue(truncJson.get("truncated").getAsBoolean());
		assertEquals(200, truncJson.get("clustered_changes").getAsInt());
		assertTrue(truncJson.get("note").getAsString().contains("200"));
	}
}
