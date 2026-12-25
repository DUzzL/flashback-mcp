package io.github.duzzl.flashbackmcp;

import io.github.duzzl.flashbackmcp.analysis.ReplayAnalyzer;
import io.github.duzzl.flashbackmcp.config.ConfigManager;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import io.github.duzzl.flashbackmcp.integration.EditorBridge;
import io.github.duzzl.flashbackmcp.integration.ExportBridge;
import io.github.duzzl.flashbackmcp.integration.FlashbackBridge;
import io.github.duzzl.flashbackmcp.integration.RenderInstance;
import io.github.duzzl.flashbackmcp.mcp.AnalysisTools;
import io.github.duzzl.flashbackmcp.mcp.BriefTools;
import io.github.duzzl.flashbackmcp.mcp.CompatWarnings;
import io.github.duzzl.flashbackmcp.mcp.KeyframeTools;
import io.github.duzzl.flashbackmcp.mcp.McpService;
import io.github.duzzl.flashbackmcp.mcp.PlaybackGate;
import io.github.duzzl.flashbackmcp.mcp.ReplayTools;
import io.github.duzzl.flashbackmcp.mcp.ShotTools;
import io.github.duzzl.flashbackmcp.mcp.SpatialTools;
import io.github.duzzl.flashbackmcp.project.FlashbackReplays;
import io.github.duzzl.mcpcore.text.PathScrubber;
import io.github.duzzl.replaycore.project.BusyFiles;
import io.github.duzzl.replaycore.project.ProjectException;
import io.github.duzzl.replaycore.project.ProjectStore;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.SharedConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Client entrypoint. Flashback MCP is client-only because Flashback is client-only.
 *
 * <p>Flashback itself must never be touched from here: Fabric does not order client entrypoints
 * between mods, so Flashback's own initialization may not have run yet. Flashback is only reached
 * lazily from tool calls, through {@code integration/}.
 */
public final class FlashbackMcpClient implements ClientModInitializer {
	public static final String MOD_ID = "flashbackmcp";
	public static final Logger LOGGER = LoggerFactory.getLogger("Flashback MCP");

	private static FlashbackMcpConfig config;
	private static McpService service;

	@Override
	public void onInitializeClient() {
		// Internal error texts for the model do not show the game directory.
		PathScrubber.hide(FabricLoader.getInstance().getGameDir(), "<game dir>");
		ConfigManager manager = new ConfigManager(FabricLoader.getInstance().getConfigDir().resolve(ConfigManager.FILE_NAME));
		config = manager.loadOrCreate();
		int port = ConfigManager.portOverride(System.getenv(ConfigManager.PORT_ENV), config.server.port);
		LOGGER.info("Flashback MCP loaded (control mode: {}, port: {}, render instance mode: {})",
				config.controlMode.id(), port, config.renderInstanceMode);

		// Never crash the game because of the MCP server: log and continue without it.
		try {
			java.util.List<String> compat = CompatWarnings.forFlashback(versions().get("flashback"));
			compat.forEach(LOGGER::warn);
			service = new McpService(config, port, versions(), () -> compat);
			Path gameDir = FabricLoader.getInstance().getGameDir();
			Path projectsDir = Path.of(config.paths.projectsDir);
			ProjectStore projects = FlashbackReplays.store(projectsDir.isAbsolute() ? projectsDir : gameDir.resolve(projectsDir), Clock.systemUTC());
			try {
				int cleaned = projects.clearTemp();
				if (cleaned > 0) {
					LOGGER.info("Removed {} leftover temporary files from project tmp folders", cleaned);
				}
			} catch (ProjectException e) {
				LOGGER.warn("Could not clean project tmp folders: {}", e.getMessage());
			}
			FlashbackBridge bridge = new FlashbackBridge();
			BusyFiles busy = new BusyFiles();
			int protocol = SharedConstants.getProtocolVersion();
			PlaybackGate gate = new PlaybackGate(projects, config, protocol, busy);
			ReplayTools.register(service.registry(), service.jobs(), bridge, projects, config, versions().get("minecraft"),
					protocol, busy, gate);
			EditorBridge editor = new EditorBridge(bridge);
			ExportBridge export = new ExportBridge(bridge);
			KeyframeTools.register(service.registry(), service.jobs(), bridge, editor, export, projects, config);
			AnalysisTools.register(service.registry(), service.jobs(), bridge, projects, config, busy, protocol);
			SpatialTools.AnalysisLoader analyses = (project, workingCopy) -> ReplayAnalyzer.load(
					projects.projectPath(project, "analysis"), ReplayAnalyzer.cacheKey(workingCopy, config.analysis));
			SpatialTools spatial = SpatialTools.register(service.registry(), service.jobs(), bridge, export, analyses, projects, config);
			ShotTools shots = ShotTools.register(service.registry(), service.jobs(), bridge, editor, export, projects, config, spatial, busy, gate);
			BriefTools.register(service.registry(), service.jobs(), bridge, editor, export, projects, config, spatial, shots, busy, gate);
			service.start();
			LOGGER.info("MCP server listening on {}", service.endpointUrl());
			if (config.renderInstanceMode) {
				RenderInstance.register();
			}
		} catch (IOException e) {
			LOGGER.error("MCP server disabled: could not listen on 127.0.0.1:{} ({}). If another program or a second "
					+ "game uses the port, change server.port in config/{} and restart.", port, e.getMessage(), ConfigManager.FILE_NAME);
			shutdown();
		} catch (RuntimeException | LinkageError e) {
			LOGGER.error("MCP server disabled: failed to start", e);
			shutdown();
		}
		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
			if (service != null) {
				shutdown();
				LOGGER.info("MCP server stopped");
			}
		});
	}

	private static void shutdown() {
		if (service != null) {
			try {
				service.close();
			} catch (RuntimeException | LinkageError e) {
				LOGGER.warn("Error while stopping the MCP server", e);
			}
			service = null;
		}
	}

	private static Map<String, String> versions() {
		Map<String, String> versions = new LinkedHashMap<>();
		for (String id : new String[]{MOD_ID, "minecraft", "flashback", "fabricloader"}) {
			versions.put(id, FabricLoader.getInstance().getModContainer(id)
					.map(mod -> mod.getMetadata().getVersion().getFriendlyString())
					.orElse("unknown"));
		}
		return versions;
	}

	public static FlashbackMcpConfig config() {
		return config;
	}
}
