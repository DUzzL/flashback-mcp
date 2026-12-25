package io.github.duzzl.flashbackmcp.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter;
import io.github.duzzl.flashbackmcp.brief.BriefFields;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import io.github.duzzl.flashbackmcp.integration.EditorBridge;
import io.github.duzzl.flashbackmcp.integration.ExportBridge;
import io.github.duzzl.flashbackmcp.integration.FlashbackBridge;
import io.github.duzzl.flashbackmcp.project.FlashbackReplays;
import io.github.duzzl.mcpcore.McpRegistry;
import io.github.duzzl.mcpcore.Prompt;
import io.github.duzzl.mcpcore.Resource;
import io.github.duzzl.mcpcore.jobs.JobManager;
import io.github.duzzl.mcpcore.tools.SchemaValidator;
import io.github.duzzl.mcpcore.tools.Tool;
import io.github.duzzl.mcpcore.tools.ToolException;
import io.github.duzzl.mcpcore.tools.ToolResult;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;
import io.github.duzzl.replaycore.brief.BriefValidator;
import io.github.duzzl.replaycore.project.BusyFiles;
import io.github.duzzl.replaycore.project.ProjectStore;
import java.nio.file.Files;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The brief, control and render tools, prompts and resources as the entrypoint registers them (no client needed). */
class BriefToolsTest {
	@TempDir
	Path dir;

	private final JobManager jobs = new JobManager("test", 4, 50);

	@AfterEach
	void stop() {
		jobs.close();
	}

	private McpRegistry register(String toolProfile) throws Exception {
		FlashbackMcpConfig config = new FlashbackMcpConfig();
		config.server.toolProfile = toolProfile;
		ProjectStore projects = FlashbackReplays.store(dir.toRealPath().resolve("projects"), Clock.systemUTC());
		McpRegistry registry = new McpRegistry();
		FlashbackBridge bridge = new FlashbackBridge();
		EditorBridge editor = new EditorBridge(bridge);
		ExportBridge export = new ExportBridge(bridge);
		BusyFiles busy = new BusyFiles();
		ReplayTools.OpenCheck openCheck = (file, context) -> {
		};
		SpatialTools spatial = SpatialTools.register(registry, jobs, bridge, export, (project, copy) -> Optional.empty(), projects, config);
		ShotTools shots = ShotTools.register(registry, jobs, bridge, editor, export, projects, config, spatial, busy, openCheck);
		BriefTools.register(registry, jobs, bridge, editor, export, projects, config, spatial, shots, busy, openCheck);
		return registry;
	}

	@Test
	void registersTheSameSurfaceAsReplayMcp() throws Exception {
		McpRegistry registry = register("standard");
		List<String> tools = registry.tools().stream().map(Tool::name).toList();
		for (String name : List.of("list_presets", "set_brief", "get_brief", "clear_brief", "plan_from_brief", "get_control_mode",
				"approve_brief", "approve_shots", "render")) {
			assertTrue(tools.contains(name), name + " in " + tools);
		}
		assertFalse(tools.contains("apply_plan"), "full profile only");
		assertEquals(List.of("timelapse", "highlight_reel", "cinematic", "pvp_montage"),
				registry.prompts().stream().map(Prompt::name).toList());
		assertEquals(List.of("flashbackmcp://project", "flashbackmcp://brief", "flashbackmcp://plan", "flashbackmcp://scenes"),
				registry.resources().stream().map(Resource::uri).toList());
		assertTrue(register("full").tools().stream().anyMatch(t -> t.name().equals("apply_plan")));
	}

	@Test
	void approvalToolsTellTheModelNeverToApproveOnItsOwn() throws Exception {
		McpRegistry registry = register("standard");
		for (String name : List.of("approve_brief", "approve_shots")) {
			String description = registry.tool(name).orElseThrow().description();
			assertTrue(description.contains("Never approve on your own"), description);
		}
		Tool render = registry.tool("render").orElseThrow();
		String schema = render.inputSchema().toString();
		for (String field : List.of("container", "codec", "encoder", "brightness", "separate_files", "particles")) {
			assertTrue(schema.contains(field), field + " in " + schema);
		}
		assertFalse(render.description().contains("ReplayMod"), render.description());
	}

	@Test
	void presetsAndPromptsWorkWithoutAGame() throws Exception {
		McpRegistry registry = register("standard");
		ToolResult result = registry.tool("list_presets").orElseThrow().handler().call(new JsonObject());
		assertFalse(result.isError());
		JsonObject json = JsonParser.parseString(result.toJson().getAsJsonArray("content").get(0).getAsJsonObject()
				.get("text").getAsString()).getAsJsonObject();
		assertEquals(4, json.getAsJsonArray("presets").size());
		String prompt = registry.prompt("cinematic").orElseThrow().render().apply(java.util.Map.of("request", "the castle"));
		assertTrue(prompt.contains("preset \"cinematic\"") && prompt.contains("the castle"), prompt);
	}

	@Test
	void replayIdGuardStatusOpenReplayAfterAndDimensionChangeWarnings() throws Exception {
		FlashbackMcpConfig config = new FlashbackMcpConfig();
		config.server.toolProfile = "full";
		ProjectStore projects = FlashbackReplays.store(dir.toRealPath().resolve("projects2"), Clock.systemUTC());
		projects.create("demo");
		FlashbackTestWriter w1 = new FlashbackTestWriter().name("One").uuid(UUID.randomUUID());
		w1.segment().ticks(200);
		Path src1 = w1.write(dir.resolve("src1.zip"));
		FlashbackTestWriter w2 = new FlashbackTestWriter().name("Two").uuid(UUID.randomUUID());
		w2.segment().ticks(200);
		Path src2 = w2.write(dir.resolve("src2.zip"));
		ProjectStore.WorkingCopy c1 = projects.addReplay("demo", src1, "src1.zip", 10_000);
		ProjectStore.WorkingCopy c2 = projects.addReplay("demo", src2, "src2.zip", 10_000);
		Path wc1 = projects.workingCopyPath("demo", c1.id);
		Path wc2 = projects.workingCopyPath("demo", c2.id);

		McpRegistry registry = new McpRegistry();
		FlashbackBridge bridge = new FlashbackBridge();
		EditorBridge editor = new EditorBridge(bridge);
		ExportBridge export = new ExportBridge(bridge);
		BusyFiles busy = new BusyFiles();
		ReplayTools.OpenCheck openCheck = (file, ctx) -> {
		};
		ReplayTools.register(registry, jobs, bridge, projects, config, "26.4", 770, busy, openCheck);
		KeyframeTools.register(registry, jobs, bridge, editor, export, projects, config);
		SpatialTools spatial = SpatialTools.register(registry, jobs, bridge, export, (project, copy) -> Optional.empty(), projects, config);
		ShotTools shots = ShotTools.register(registry, jobs, bridge, editor, export, projects, config, spatial, busy, openCheck);
		BriefTools.register(registry, jobs, bridge, editor, export, projects, config, spatial, shots, busy, openCheck);

		for (String name : List.of("set_keyframes", "clear_keyframes", "list_keyframes", "export_range", "render",
				"screenshot", "contact_sheet", "seek_replay", "find_landmarks", "get_top_down_map", "get_loaded_area", "find_blocks")) {
			Tool tool = registry.tool(name).orElseThrow(() -> new AssertionError("missing " + name));
			assertTrue(tool.inputSchema().getAsJsonObject("properties").has("replay_id"), name + " missing replay_id guard");
		}

		FlashbackBridge.State openR2 = new FlashbackBridge.State(true, true, true, false, wc2, UUID.randomUUID(),
				200, 20, 0, true, true, false, false, false, false, null);
		FlashbackBridge.State closed = new FlashbackBridge.State(true, false, false, false, null, null,
				0, 0, 0, true, false, false, false, false, false, null);

		JsonObject status = ReplayTools.stateJson(openR2, projects);
		assertEquals("demo", status.get("project").getAsString());
		assertEquals(c2.id, status.get("replay_id").getAsString());

		// Guard passes on match or absent, fails with clear message on mismatch or closed.
		ReplayTools.requireExpectedReplay(new JsonObject(), openR2, projects);
		ReplayTools.requireExpectedReplay(JsonParser.parseString("{\"replay_id\":\"" + c2.id + "\"}").getAsJsonObject(), openR2, projects);
		ToolException mismatch = assertThrows(ToolException.class, () -> ReplayTools.requireExpectedReplay(
				JsonParser.parseString("{\"replay_id\":\"" + c1.id + "\"}").getAsJsonObject(), openR2, projects));
		assertEquals("Expected replay " + c1.id + ", but " + c2.id + " is open. Call open_replay first.", mismatch.getMessage());
		ToolException none = assertThrows(ToolException.class, () -> ReplayTools.requireExpectedReplay(
				JsonParser.parseString("{\"replay_id\":\"" + c1.id + "\"}").getAsJsonObject(), closed, projects));
		assertEquals("Expected replay " + c1.id + ", but no replay is open. Call open_replay first.", none.getMessage());

		// open_replay_after reports only when a different replay remains open.
		assertNull(BriefTools.openReplayAfter(c2.id, openR2, projects, c1.id));
		assertEquals(c2.id, BriefTools.openReplayAfter(c1.id, openR2, projects, c2.id));
		assertEquals("none", BriefTools.openReplayAfter(c1.id, closed, projects, c2.id));

		// dimension_change warnings for open_replay (full) and render (range-filtered).
		ReplayAnalysis analysis = new ReplayAnalysis();
		ReplayAnalysis.Event ev = new ReplayAnalysis.Event();
		ev.type = "dimension_change";
		ev.timeMs = 15_000;
		ev.detail = "minecraft:the_nether";
		analysis.events.add(ev);

		String fullWarn = ReplayTools.dimensionChangeWarning(analysis, c1.id, null, null);
		assertTrue(fullWarn != null && fullWarn.contains(c1.id) && fullWarn.contains("15.0s")
				&& fullWarn.contains("minecraft:the_nether") && fullWarn.contains("trim_copy"), fullWarn);
		assertNull(ReplayTools.dimensionChangeWarning(analysis, c1.id, 0, 10_000));
		String rangeWarn = ReplayTools.dimensionChangeWarning(analysis, c1.id, 10_000, 20_000);
		assertTrue(rangeWarn != null && rangeWarn.contains("rendered range") && rangeWarn.contains("trim_copy"), rangeWarn);
	}

	@Test
	void setBriefPreservesExplicitNullOverridesAndRejectsUnknownNullFields() throws Exception {
		McpRegistry registry = register("standard");
		JsonObject setBriefSchema = registry.tool("set_brief").orElseThrow().inputSchema();

		// timelapse defaults fixed_daytime to 6000; explicit null must clear it after stripNulls.
		JsonObject timelapseArgs = SchemaValidator.stripNulls(setBriefSchema,
				JsonParser.parseString("{\"brief\":{\"preset\":\"timelapse\",\"fixed_daytime\":null}}").getAsJsonObject());
		assertTrue(SchemaValidator.validate(setBriefSchema, timelapseArgs).isEmpty());
		BriefValidator.Result timelapseResult = BriefFields.validate(timelapseArgs.getAsJsonObject("brief"));
		assertTrue(timelapseResult.ok(), timelapseResult.errors().toString());
		assertNull(timelapseResult.brief().fixedDaytime());

		// cinematic defaults open_with to "establishing"; explicit null must clear it after stripNulls.
		JsonObject cinematicArgs = SchemaValidator.stripNulls(setBriefSchema,
				JsonParser.parseString("{\"brief\":{\"preset\":\"cinematic\",\"open_with\":null}}").getAsJsonObject());
		assertTrue(SchemaValidator.validate(setBriefSchema, cinematicArgs).isEmpty());
		BriefValidator.Result cinematicResult = BriefFields.validate(cinematicArgs.getAsJsonObject("brief"));
		assertTrue(cinematicResult.ok(), cinematicResult.errors().toString());
		assertNull(cinematicResult.brief().openWith());

		// Unknown null field inside brief must survive stripNulls and be rejected by BriefValidator.
		JsonObject bogusArgs = SchemaValidator.stripNulls(setBriefSchema,
				JsonParser.parseString("{\"brief\":{\"preset\":\"cinematic\",\"bogus\":null}}").getAsJsonObject());
		assertTrue(SchemaValidator.validate(setBriefSchema, bogusArgs).isEmpty());
		BriefValidator.Result bogusResult = BriefFields.validate(bogusArgs.getAsJsonObject("brief"));
		assertFalse(bogusResult.ok());
		assertTrue(bogusResult.errors().stream().anyMatch(e -> e.contains("Unknown field 'bogus'")),
				bogusResult.errors().toString());
	}

	@Test
	void briefRevisionsKeepGrowingAfterClearBrief() throws Exception {
		Path brief = dir.resolve("brief.json");
		Path approvals = dir.resolve("approvals.json");
		JsonObject first = JsonParser.parseString("{\"preset\":\"timelapse\"}").getAsJsonObject();
		JsonObject second = JsonParser.parseString("{\"preset\":\"timelapse\",\"duration\":10}").getAsJsonObject();
		assertEquals(1, BriefTools.storeBrief(brief, approvals, first).revision());
		assertEquals(2, BriefTools.storeBrief(brief, approvals, second).revision());

		// Never approved: only the revision recorded by set_brief and clear_brief can keep the counter up.
		assertTrue(BriefTools.clearBrief(brief, approvals));
		assertFalse(Files.exists(brief));
		assertEquals(3, BriefTools.storeBrief(brief, approvals, first).revision());
		assertTrue(BriefTools.clearBrief(brief, approvals));
		assertFalse(BriefTools.clearBrief(brief, approvals), "nothing left to clear");
		assertEquals(4, BriefTools.storeBrief(brief, approvals, first).revision());

		// brief.json deleted or damaged by hand.
		Files.delete(brief);
		assertEquals(5, BriefTools.storeBrief(brief, approvals, first).revision());
		Files.writeString(brief, "{broken");
		assertTrue(BriefTools.clearBrief(brief, approvals), "clear_brief also gets rid of a corrupt brief");
		assertEquals(6, BriefTools.storeBrief(brief, approvals, first).revision());
	}

	@Test
	void clearingTheBriefWithdrawsTheShotApprovals(@org.junit.jupiter.api.io.TempDir Path folder) throws Exception {
		Path brief = folder.resolve("brief.json");
		Path file = folder.resolve("approvals.json");
		BriefTools.storeBrief(brief, file, new JsonObject());
		io.github.duzzl.replaycore.control.Approvals approvals = io.github.duzzl.replaycore.control.Approvals.load(file);
		approvals.shots.put("r1/sh1", 1);
		approvals.shotHashes.put("r1/sh1", "hash");
		approvals.save(file);
		assertTrue(BriefTools.clearBrief(brief, file));
		io.github.duzzl.replaycore.control.Approvals after = io.github.duzzl.replaycore.control.Approvals.load(file);
		assertTrue(after.shots.isEmpty(), "they were approved with the brief's settings");
		assertTrue(after.shotHashes.isEmpty());
	}
}
