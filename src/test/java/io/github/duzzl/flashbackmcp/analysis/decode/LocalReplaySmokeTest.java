package io.github.duzzl.flashbackmcp.analysis.decode;

import io.github.duzzl.flashbackmcp.analysis.ReplayAnalyzer;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import io.github.duzzl.flashbackmcp.project.ReplayFiles;
import io.github.duzzl.flashbackmcp.project.ReplayInfo;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;
import io.github.duzzl.replaycore.analysis.SceneBuilder;
import net.minecraft.SharedConstants;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Opt-in: analyzes a real Flashback replay (.zip) given with -Dflashbackmcp.smokeReplay=path. Skipped otherwise.
 */
class LocalReplaySmokeTest {
	@Test
	void analyzeLocalReplay() throws Exception {
		String location = System.getProperty("flashbackmcp.smokeReplay");
		Assumptions.assumeTrue(location != null && Files.exists(Path.of(location)), "no local replay given");
		McTestBootstrap.init();
		Path file = Path.of(location);
		ReplayInfo info = ReplayFiles.readInfo(file);
		FlashbackMcpConfig config = new FlashbackMcpConfig();
		ReplayAnalysis analysis = ReplayAnalyzer.analyze(file, info, SharedConstants.getProtocolVersion(), config.analysis,
				p -> { }, () -> false);
		System.out.println("actions=" + analysis.packetCount + " duration_ms=" + analysis.durationMs + " players=" + analysis.players.size() + " events=" + analysis.events.size()
				+ " clusters=" + analysis.blockClusters.size() + " decodeErrors=" + analysis.decodeErrors + " dims=" + analysis.dimensions
				+ " truncated=" + analysis.truncated);
		System.out.println("security unplayableActions=" + analysis.unplayableActions
				+ " firstUnplayableReason=" + analysis.firstUnplayableReason
				+ " firstUnplayableActionMs=" + analysis.firstUnplayableActionMs
				+ " unsafeText=" + analysis.unsafeTextPackets + " reasons=" + analysis.unsafeTextReasons
				+ " unsafeCustomPayloads=" + analysis.unsafeCustomPayloads
				+ " invalidChunkCaches=" + analysis.invalidChunkCaches
				+ " firstChunkCacheError=" + analysis.firstChunkCacheError
				+ " resourcePackPushes=" + analysis.resourcePackPushes
				+ " hostPathKeys=" + ReplayFiles.findHostPathMetadataKeys(file));
		analysis.players.forEach(p -> System.out.println("player " + p.uuid + " " + p.name + " samples="
				+ analysis.playerPaths.getOrDefault(p.uuid, java.util.List.of()).size()));
		analysis.playerPaths.forEach((uuid, path) -> {
			if (!path.isEmpty()) {
				double[] first = path.getFirst();
				double[] last = path.getLast();
				System.out.println("path " + uuid + " first=" + java.util.Arrays.toString(first) + " last=" + java.util.Arrays.toString(last));
			}
		});
		java.util.Map<String, Integer> types = new java.util.TreeMap<>();
		analysis.events.forEach(e -> types.merge(e.type, 1, Integer::sum));
		System.out.println("event types " + types);
		analysis.events.stream().limit(15).forEach(e -> System.out.println("  " + e.timeMs + " " + e.type + " actor=" + e.actor
				+ " target=" + e.target + " detail=" + e.detail));
		analysis.blockClusters.stream().limit(10).forEach(c -> System.out.println("cluster " + c.id + " " + c.startMs + "-" + c.endMs
				+ " placed=" + c.placed + " broken=" + c.broken + " ratio=" + c.playerNearbyRatio + " box=" + c.minX + "," + c.minY + ","
				+ c.minZ + ".." + c.maxX + "," + c.maxY + "," + c.maxZ + " top=" + c.topBlocks));
		new SceneBuilder(config.analysis.eventWeights, config.analysis.sceneTypeWeights).build(analysis)
				.forEach(s -> System.out.println("scene " + s.id() + " " + s.type() + " " + s.startMs() + "-" + s.endMs() + " score="
						+ s.score() + " " + s.summary()));
	}
}
