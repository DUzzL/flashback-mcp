package io.github.duzzl.flashbackmcp.integration;

import com.moulberry.flashback.Flashback;
import com.moulberry.flashback.screen.select_replay.SelectReplayScreen;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Render instance mode (config renderInstanceMode): a client that only renders, while the user plays in a second
 * client. It does not pause when its window loses focus (a paused game stops Flashback's replay server, so seeks and
 * exports would wait), and it shows Flashback's replay list instead of the title screen at start and after a replay
 * closes. The MCP server runs as in every client. Leaving the replay list with its back button shows the title screen
 * as usual.
 */
public final class RenderInstance {
	private static final Logger LOGGER = LoggerFactory.getLogger("Flashback MCP");
	/**
	 * Client ticks the title screen must stay before the replay list replaces it. Flashback MCP itself passes the title
	 * screen for half a second when it switches replays; the list must not open in between.
	 */
	static final int TITLE_SCREEN_TICKS = 40;

	private static boolean listPending = true;
	private static boolean replayWasOpen;
	private static int titleTicks;

	private RenderInstance() {
	}

	public static void register() {
		ClientTickEvents.END_CLIENT_TICK.register(RenderInstance::tick);
		LOGGER.info("Render instance mode: no pause on lost focus, Flashback's replay list instead of the title screen");
	}

	private static void tick(Minecraft mc) {
		// Flashback's client initialization has not run yet.
		if (Flashback.getConfig() == null) {
			return;
		}
		// Kept in memory; written to options.txt only if the user saves options in this client.
		mc.options.pauseOnLostFocus = false;
		boolean open = Flashback.isInReplay() || Flashback.getReplayServer() != null;
		if (replayWasOpen && !open) {
			listPending = true;
		}
		replayWasOpen = open;
		boolean onTitle = !open && mc.level == null && mc.gui.overlay() == null && mc.gui.screen() instanceof TitleScreen
				&& Flashback.EXPORT_JOB == null;
		titleTicks = onTitle ? titleTicks + 1 : 0;
		if (listPending && onTitle && titleTicks >= TITLE_SCREEN_TICKS) {
			listPending = false;
			mc.gui.setScreen(new SelectReplayScreen(new TitleScreen()));
		}
	}
}
