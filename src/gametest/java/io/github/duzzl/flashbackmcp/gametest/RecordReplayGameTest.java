package io.github.duzzl.flashbackmcp.gametest;

import com.moulberry.flashback.Flashback;
import io.github.duzzl.flashbackmcp.project.ReplayFiles;
import io.github.duzzl.flashbackmcp.project.ReplayInfo;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.client.gui.screens.TitleScreen;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.stream.Stream;

/**
 * Records a short Flashback replay in a fresh singleplayer world (block changes, a kill, chat, an explosion, a
 * dimension change for a second segment), saves it, checks it with our reader of the archive and copies it to the test
 * data folder and the dev client's replay folder.
 *
 * <p>Test code: it may touch Flashback directly. The mod itself only does that through {@code integration/}.
 */
public class RecordReplayGameTest implements FabricClientGameTest {
	private static final Logger LOGGER = LoggerFactory.getLogger("Flashback MCP game test");
	public static final String RECORDING_NAME = "gametest-recording.zip";

	@Override
	public void runTest(ClientGameTestContext context) {
		Path testData = testDataFolder();
		context.runOnClient(mc -> {
			mc.options.pauseOnLostFocus = false;
			Flashback.getConfig().recordingControls.quicksave = true;
			Flashback.getConfig().recordingControls.showRecordingToasts = false;
			Flashback.getConfig().recordingControls.automaticallyStart = false;
		});

		Path recording;
		try (TestSingleplayerContext singleplayer = context.worldBuilder().create()) {
			TestServerContext server = singleplayer.getServer();
			server.runCommand("gamerule doDaylightCycle false");
			server.runCommand("time set 1000");
			context.waitTicks(40);
			context.runOnClient(mc -> Flashback.startRecordingReplay());
			context.waitFor(mc -> Flashback.RECORDER != null, 200);
			record(context, server);
			context.runOnClient(mc -> Flashback.finishRecordingReplay());
			recording = waitForReplayFile(context);
			LOGGER.info("Recorded {}", recording);
		}
		context.waitForScreen(TitleScreen.class);

		try {
			Files.createDirectories(testData);
			Path kept = testData.resolve(RECORDING_NAME);
			Files.copy(recording, kept, StandardCopyOption.REPLACE_EXISTING);
			ReplayFiles.checkArchive(kept);
			ReplayInfo info = ReplayFiles.readInfo(kept);
			LOGGER.info("Recording: {} ticks, {} segments, {} markers, protocol {}, version {}", info.totalTicks(),
					info.segmentCount(), info.markers().size(), info.protocol(), info.mcVersion());
			check(info.segmentCount() >= 2, "expected at least two segments (dimension change), got " + info.segmentCount());
			check(info.totalTicks() > 400, "recording too short: " + info.totalTicks());

			// The dev client (./gradlew runClient, game dir run/) lists it, so MCP tools can be checked against it.
			Path devReplays = testData.getParent().resolve("flashback/replays");
			Files.createDirectories(devReplays);
			Files.copy(kept, devReplays.resolve(RECORDING_NAME), StandardCopyOption.REPLACE_EXISTING);
			// Opening replays is checked with the dev client over MCP: Fabric's client game tests drive the integrated
			// server's ticks, and Flashback's replay server never gets ready under that control.
		} catch (IOException e) {
			throw new AssertionError("Test data handling failed", e);
		}
	}

	/** About 45 s of recorded play with events the analyzer should find. */
	private static void record(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("gamemode creative @p");
		context.waitTicks(20);
		// A small building.
		server.runCommand("execute at @p run fill ~3 ~ ~3 ~9 ~5 ~9 minecraft:stone_bricks hollow");
		context.waitTicks(10);
		for (int i = 0; i < 8; i++) {
			server.runCommand("execute at @p run setblock ~" + (-3 - i) + " ~ ~-3 minecraft:oak_planks");
			context.waitTicks(5);
		}
		server.runCommand("say Hello from the Flashback MCP game test");
		context.waitTicks(20);
		// Walk around (teleport steps, recorded as entity moves).
		for (int i = 0; i < 20; i++) {
			server.runCommand("execute as @p at @s run tp @s ~0.5 ~ ~0.3 ~9 ~");
			context.waitTicks(2);
		}
		// A fight: a zombie the player kills.
		server.runCommand("execute at @p run summon minecraft:zombie ~4 ~ ~ {NoAI:1b,PersistenceRequired:1b,CustomName:'Target'}");
		context.waitTicks(30);
		server.runCommand("execute as @p run damage @e[type=minecraft:zombie,limit=1,sort=nearest] 5 minecraft:player_attack by @s");
		context.waitTicks(10);
		server.runCommand("execute as @p run damage @e[type=minecraft:zombie,limit=1,sort=nearest] 100 minecraft:player_attack by @s");
		context.waitTicks(40);
		// An explosion away from the building.
		server.runCommand("execute at @p run summon minecraft:tnt ~-12 ~ ~-12 {fuse:30}");
		context.waitTicks(80);
		server.runCommand("execute as @p run damage @s 2 minecraft:generic");
		context.waitTicks(40);
		// A dimension change starts a new segment.
		server.runCommand("execute in minecraft:the_nether run tp @p 0 120 0");
		context.waitTicks(120);
		server.runCommand("execute in minecraft:overworld run tp @p 0 100 0");
		context.waitTicks(120);
		server.runCommand("say Done");
		context.waitTicks(20);
	}

	private static Path waitForReplayFile(ClientGameTestContext context) {
		Path folder = context.computeOnClient(mc -> Flashback.getReplayFolder());
		context.waitFor(mc -> newestReplay(folder) != null, 1200);
		Path found = newestReplay(folder);
		// The exporter writes the zip in one go; wait until its size stops changing.
		long size = -1;
		for (int i = 0; i < 100; i++) {
			context.waitTicks(5);
			long now = sizeOf(found);
			if (now > 0 && now == size) {
				return found;
			}
			size = now;
		}
		throw new AssertionError("The replay file did not settle: " + found);
	}

	private static Path newestReplay(Path folder) {
		if (!Files.isDirectory(folder)) {
			return null;
		}
		try (Stream<Path> files = Files.list(folder)) {
			return files.filter(p -> p.getFileName().toString().endsWith(".zip")).findFirst().orElse(null);
		} catch (IOException e) {
			return null;
		}
	}

	private static long sizeOf(Path file) {
		try {
			return Files.size(file);
		} catch (IOException e) {
			return -1;
		}
	}

	private static void check(boolean condition, String message) {
		if (!condition) {
			throw new AssertionError(message);
		}
	}

	private static Path testDataFolder() {
		String configured = System.getenv("FLASHBACKMCP_TESTDATA");
		return configured != null ? Path.of(configured) : Path.of("testdata").toAbsolutePath();
	}
}
