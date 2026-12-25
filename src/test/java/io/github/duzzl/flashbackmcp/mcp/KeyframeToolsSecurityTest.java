package io.github.duzzl.flashbackmcp.mcp;

import com.google.gson.JsonObject;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import io.github.duzzl.flashbackmcp.integration.EditorBridge;
import io.github.duzzl.flashbackmcp.integration.ExportBridge;
import io.github.duzzl.flashbackmcp.integration.FlashbackBridge;
import io.github.duzzl.flashbackmcp.project.FlashbackReplays;
import io.github.duzzl.mcpcore.McpRegistry;
import io.github.duzzl.mcpcore.jobs.JobManager;
import io.github.duzzl.mcpcore.tools.ToolException;
import io.github.duzzl.replaycore.control.ControlMode;
import io.github.duzzl.replaycore.project.ProjectStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Security regression tests for KeyframeTools.exportRange control-mode gate. */
class KeyframeToolsSecurityTest {
	@TempDir
	Path dir;

	private final JobManager jobs = new JobManager("test", 4, 50);

	@AfterEach
	void stop() {
		jobs.close();
	}

	private McpRegistry register(ControlMode mode) throws Exception {
		FlashbackMcpConfig config = new FlashbackMcpConfig();
		config.server.toolProfile = "full";
		config.controlMode = mode;
		McpRegistry registry = new McpRegistry();
		FlashbackBridge bridge = new FlashbackBridge();
		ProjectStore projects = FlashbackReplays.store(dir.resolve("projects-" + mode.id()), Clock.systemUTC());
		KeyframeTools.register(registry, jobs, bridge, new EditorBridge(bridge), new ExportBridge(bridge), projects, config);
		return registry;
	}

	private static JsonObject exportArgs() {
		JsonObject args = new JsonObject();
		args.addProperty("start_seconds", 0);
		args.addProperty("end_seconds", 5);
		args.addProperty("name", "raw_export");
		return args;
	}

	@Test
	void exportRangeRefusedInConfirmBrief() throws Exception {
		McpRegistry registry = register(ControlMode.CONFIRM_BRIEF);
		ToolException ex = assertThrows(ToolException.class,
				() -> registry.tool("export_range").orElseThrow().handler().call(exportArgs()));
		assertTrue(ex.getMessage().contains("confirm_brief"), ex.getMessage());
		assertTrue(ex.getMessage().contains("autonomous"), ex.getMessage());
	}

	@Test
	void exportRangeRefusedInConfirmShots() throws Exception {
		McpRegistry registry = register(ControlMode.CONFIRM_SHOTS);
		ToolException ex = assertThrows(ToolException.class,
				() -> registry.tool("export_range").orElseThrow().handler().call(exportArgs()));
		assertTrue(ex.getMessage().contains("confirm_shots"), ex.getMessage());
		assertTrue(ex.getMessage().contains("autonomous"), ex.getMessage());
	}

	@Test
	void exportRangePassesControlModeGateInAutonomous() throws Exception {
		McpRegistry registry = register(ControlMode.AUTONOMOUS);
		// No Minecraft client is running, so it fails later at the client thread rather than the control-mode gate.
		Exception ex = assertThrows(Exception.class,
				() -> registry.tool("export_range").orElseThrow().handler().call(exportArgs()));
		String msg = ex.getMessage() == null ? "" : ex.getMessage();
		assertFalse(msg.contains("refused in control mode"), msg);
	}
}
