package io.github.duzzl.flashbackmcp.config;

import io.github.duzzl.mcpcore.config.JobsConfig;
import io.github.duzzl.mcpcore.config.ServerConfig;
import io.github.duzzl.replaycore.config.AnalysisConfig;
import io.github.duzzl.replaycore.config.VisionConfig;
import io.github.duzzl.replaycore.control.ControlMode;

/**
 * Contents of {@code config/flashbackmcp.json}. Field initializers are the defaults; Gson keeps them for
 * fields missing from the file. The bind address is not configurable: the server always binds to 127.0.0.1.
 */
public final class FlashbackMcpConfig {
	public static final int CURRENT_VERSION = 1;

	public int configVersion = CURRENT_VERSION;
	public Server server = new Server();
	/** Approval level required before rendering. See {@link ControlMode}. */
	public ControlMode controlMode = ControlMode.CONFIRM_BRIEF;
	/** Boot straight into the replay viewer and keep the MCP server running (dedicated render client). */
	public boolean renderInstanceMode = false;
	public Paths paths = new Paths();
	public VisionConfig vision = new VisionConfig();
	public Analysis analysis = new Analysis();
	public JobsConfig jobs = new JobsConfig();
	public Render render = new Render();

	/** Port 25596 and 1 MiB requests; the other fields and their checks are the shared ones. */
	public static final class Server extends ServerConfig {
		public Server() {
			super(25596, 1 << 20);
		}
	}

	public static final class Paths {
		/** Project working folder, relative to the game directory unless absolute. */
		public String projectsDir = "flashbackmcp/projects";
		/** Path to ffmpeg, used to trim and join exported parts. Empty means: /opt/homebrew/bin, /usr/local/bin, then the PATH. */
		public String ffmpegPath = "";
	}

	/** The shared settings and Flashback MCP's check of a replay before it is opened. */
	public static final class Analysis extends AnalysisConfig {
		/**
		 * true (default): open only replays whose every packet could be checked. false: for your own recordings from
		 * modded servers; only text proven too large to render, resource-pack pushes and broken chunk caches block
		 * opening, while mod channels (voice chat, maps) and items the checker cannot decode are reported but allowed.
		 */
		public boolean strictOpenCheck = true;
	}

	public static final class Render {
		/**
		 * A render that produces no new frame for this many seconds is reported as failed (the game is then
		 * usually stuck and needs a restart). 0 turns the check off.
		 */
		public int stallTimeoutSeconds = 180;
	}
}
