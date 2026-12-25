package io.github.duzzl.flashbackmcp.config;

import io.github.duzzl.mcpcore.config.JsonConfig;
import io.github.duzzl.mcpcore.config.ServerConfig;
import io.github.duzzl.replaycore.control.ControlMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Loads, validates and creates the config file. Invalid values are replaced by defaults and reported as
 * warnings; an existing file is never overwritten so user edits are preserved.
 */
public final class ConfigManager {
	public static final String FILE_NAME = "flashbackmcp.json";
	/** Environment variable that overrides the configured port (for game tests or running multiple clients). */
	public static final String PORT_ENV = "FLASHBACKMCP_PORT";

	private static final Logger LOGGER = LoggerFactory.getLogger("Flashback MCP");
	// Keys whose values are free-form maps; their entries are not checked against the defaults.
	private static final Set<String> MAP_KEYS = Set.of("eventWeights", "sceneTypeWeights");

	private final JsonConfig<FlashbackMcpConfig> file;

	public ConfigManager(Path file) {
		this.file = new JsonConfig<>(file, FlashbackMcpConfig.class, FlashbackMcpConfig::new, MAP_KEYS, new Rules(), LOGGER);
	}

	/** The port from the environment variable if it is a valid port, else the configured one. */
	public static int portOverride(String value, int configured) {
		return ServerConfig.portOverride(PORT_ENV, value, configured, LOGGER);
	}

	/** Loads the config, creating the file with defaults if it does not exist. Logs all warnings. */
	public FlashbackMcpConfig loadOrCreate() {
		return file.loadOrCreate();
	}

	public JsonConfig.Result<FlashbackMcpConfig> load() {
		return file.load();
	}

	public void write(FlashbackMcpConfig config) throws IOException {
		file.write(config);
	}

	private static final class Rules implements JsonConfig.Rules<FlashbackMcpConfig> {
		@Override
		public void validate(FlashbackMcpConfig config, FlashbackMcpConfig defaults, List<String> warnings) {
			if (config.configVersion != FlashbackMcpConfig.CURRENT_VERSION) {
				warnings.add("configVersion " + config.configVersion + " is not supported, expected " + FlashbackMcpConfig.CURRENT_VERSION);
				config.configVersion = FlashbackMcpConfig.CURRENT_VERSION;
			}
			if (config.server == null) {
				config.server = defaults.server;
			}
			if (config.paths == null) {
				config.paths = defaults.paths;
			}
			if (config.vision == null) {
				config.vision = defaults.vision;
			}
			if (config.analysis == null) {
				config.analysis = defaults.analysis;
			}
			if (config.jobs == null) {
				config.jobs = defaults.jobs;
			}
			if (config.render == null) {
				config.render = defaults.render;
			}
			if (config.render.stallTimeoutSeconds < 0 || config.render.stallTimeoutSeconds > 86_400) {
				warnings.add("render.stallTimeoutSeconds must be between 0 (off) and 86400, using " + defaults.render.stallTimeoutSeconds);
				config.render.stallTimeoutSeconds = defaults.render.stallTimeoutSeconds;
			}
			if (config.controlMode == null) {
				warnings.add("controlMode must be one of " + controlModeIds() + ", using " + defaults.controlMode.id());
				config.controlMode = defaults.controlMode;
			}
			config.server.validate(defaults.server, warnings);
			config.jobs.validate(defaults.jobs, warnings);

			FlashbackMcpConfig.Paths paths = config.paths;
			if (paths.projectsDir == null || paths.projectsDir.isBlank()) {
				warnings.add("paths.projectsDir must not be empty, using " + defaults.paths.projectsDir);
				paths.projectsDir = defaults.paths.projectsDir;
			}
			try {
				Path.of(paths.projectsDir);
			} catch (InvalidPathException e) {
				warnings.add("paths.projectsDir is not a valid path (" + e.getReason() + "), using " + defaults.paths.projectsDir);
				paths.projectsDir = defaults.paths.projectsDir;
			}
			if (paths.ffmpegPath == null) {
				paths.ffmpegPath = "";
			}

			config.vision.validate(defaults.vision, warnings);
			config.analysis.validate(defaults.analysis, warnings);
		}

		private static List<String> controlModeIds() {
			List<String> ids = new ArrayList<>();
			for (ControlMode mode : ControlMode.values()) {
				ids.add(mode.id());
			}
			return ids;
		}
	}
}
