package io.github.duzzl.flashbackmcp.analysis.decode;

import io.github.duzzl.flashbackmcp.analysis.ReplayAnalyzer;
import io.github.duzzl.flashbackmcp.analysis.reader.ActionRecord;
import io.github.duzzl.flashbackmcp.analysis.reader.ActionType;
import io.github.duzzl.flashbackmcp.analysis.reader.FlashbackReader;
import io.github.duzzl.flashbackmcp.analysis.reader.ReplayVisitor;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import io.github.duzzl.flashbackmcp.project.ReplayFiles;
import io.github.duzzl.flashbackmcp.project.ReplayInfo;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the reader and the analyzer over the recording our client game test makes ({@code run/testdata/gametest-recording.zip}:
 * about 585 ticks, a few more or less per run, in 3 segments: overworld, nether, overworld). Skipped if the file does not exist.
 */
class GametestRecordingTest {
	private static final Path RECORDING = Path.of("run/testdata/gametest-recording.zip");
	private static final String CHAT = "Hello from the Flashback MCP game test";

	@BeforeAll
	static void bootstrap() {
		McTestBootstrap.init();
	}

	private static Path recording() {
		Assumptions.assumeTrue(Files.isRegularFile(RECORDING), "no game test recording in run/testdata");
		return RECORDING;
	}

	@Test
	void readerWalksAllSegmentsAndResolvesTheChunkCache() throws Exception {
		Path file = recording();
		RecordingDecoder.ProtocolTable ids = RecordingDecoder.ProtocolTable.get();
		Map<ActionType, Integer> types = new TreeMap<>();
		List<Integer> chunkIndices = new ArrayList<>();
		List<int[]> respawns = new ArrayList<>();
		int[] lastTick = {-1};
		try (FlashbackReader reader = FlashbackReader.open(file)) {
			int total = reader.totalTicks();
			assertTrue(total >= 575 && total <= 600, "total ticks " + total);
			assertEquals(3, reader.segments().size());
			reader.read(new ReplayVisitor() {
				@Override
				public void action(ActionRecord record) {
					types.merge(record.type(), 1, Integer::sum);
					assertTrue(record.tick() >= lastTick[0], "ticks never go back");
					lastTick[0] = record.tick();
					FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(record.payload()));
					if (record.type() == ActionType.LEVEL_CHUNK_CACHED) {
						chunkIndices.add(buf.readVarInt());
					} else if (record.type() == ActionType.GAME_PACKET && "respawn".equals(ids.playName(buf.readVarInt()))) {
						respawns.add(new int[]{record.segment(), record.tick()});
					}
				}
			}, p -> { }, () -> false);

			assertEquals(Map.of(), reader.problems());
			assertFalse(reader.truncated());
			assertTrue(lastTick[0] >= total - 5 && lastTick[0] <= total, "the last actions are at the end: " + lastTick[0]);
			assertTrue(types.getOrDefault(ActionType.CREATE_LOCAL_PLAYER, 0) >= 3, "one local player per segment snapshot: " + types);
			assertTrue(types.getOrDefault(ActionType.MOVE_ENTITIES, 0) > 0, types.toString());
			assertTrue(types.getOrDefault(ActionType.ACCURATE_PLAYER_POSITION, 0) > 0, types.toString());
			// The respawns are recorded in the stream of the segment before the dimension change, shortly before its end.
			List<Integer> cuts = cuts(reader.segments());
			assertEquals(2, respawns.size());
			for (int i = 0; i < 2; i++) {
				assertEquals(i, respawns.get(i)[0]);
				int tick = respawns.get(i)[1];
				assertTrue(tick < cuts.get(i) && tick >= cuts.get(i) - 10, "respawn at " + tick + ", cut at " + cuts.get(i));
			}

			assertNotNull(reader.firstWallClockMs());
			long wall = reader.lastWallClockMs() - reader.firstWallClockMs();
			assertTrue(wall > 25_000 && wall < 60_000, "wall time " + wall);
			assertEquals(FlashbackReader.contentSha256(file, () -> false), reader.contentSha256());

			assertFalse(chunkIndices.isEmpty());
			RegistryAccess registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
			for (int index : List.of(chunkIndices.getFirst(), chunkIndices.getLast())) {
				byte[] packet = reader.chunkCache().packet(index);
				RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(packet), registries);
				assertEquals("level_chunk_with_light", ids.playName(buf.readVarInt()));
				ClientboundLevelChunkWithLightPacket chunk = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf);
				assertEquals(0, buf.readableBytes(), "the cached chunk packet is read to its end");
				assertTrue(Math.abs(chunk.x()) < 64 && Math.abs(chunk.z()) < 64, chunk.x() + "," + chunk.z());
			}
		}
	}

	@Test
	void analysisFindsWhatTheGameTestDid() throws Exception {
		Path file = recording();
		ReplayInfo info = ReplayFiles.readInfo(file);
		ReplayAnalysis a = ReplayAnalyzer.analyze(file, info, SharedConstants.getProtocolVersion(), new FlashbackMcpConfig().analysis,
				p -> { }, () -> false);

		assertEquals(info.totalTicks() * 50, a.durationMs);
		assertTrue(a.durationMs >= 575 * 50 && a.durationMs <= 600 * 50, "duration " + a.durationMs);
		assertEquals(Map.of(), a.decodeErrors);
		assertFalse(a.truncated);
		assertEquals(0, a.unsafeTextPackets);
		assertEquals(ReplayAnalyzer.contentSha256(file, () -> false), a.recordingSha256);
		assertNotNull(a.recordedStartEpochMs);
		assertTrue(a.recordedEndEpochMs > a.recordedStartEpochMs);
		assertEquals(List.of("minecraft:overworld", "minecraft:the_nether"), a.dimensions);

		assertEquals(1, a.players.size());
		ReplayAnalysis.Player player = a.players.getFirst();
		assertEquals("Player0", player.name);
		String me = player.uuid;
		assertEquals(me, a.recordingPlayerUuid);
		assertFalse(player.presence.isEmpty(), "recording player presence intervals tracked");

		List<ReplayAnalysis.Event> chat = of(a, "chat");
		assertTrue(chat.stream().anyMatch(e -> e.detail != null && e.detail.contains(CHAT) && e.timeMs >= 3000 && e.timeMs <= 4000),
				"chat line: " + describe(chat));

		// The zombie may also burn in the daylight, which is damage nobody caused.
		List<ReplayAnalysis.Event> damage = of(a, "damage").stream().filter(e -> !"minecraft:on_fire".equals(e.detail)).toList();
		assertFalse(damage.isEmpty());
		for (ReplayAnalysis.Event e : damage) {
			assertEquals(me, e.actor);
			assertTrue(e.target.startsWith("minecraft:zombie#"), e.target);
			assertEquals("minecraft:player_attack", e.detail);
		}
		List<ReplayAnalysis.Event> kills = of(a, "kill");
		assertEquals(1, kills.size(), describe(kills));
		assertEquals(me, kills.getFirst().actor);
		assertTrue(kills.getFirst().target.startsWith("minecraft:zombie#"), kills.getFirst().target);
		assertEquals(1, of(a, "death").size());

		List<ReplayAnalysis.Event> explosions = of(a, "explosion");
		assertEquals(1, explosions.size());
		ReplayAnalysis.Event boom = explosions.getFirst();
		assertTrue(Math.abs(boom.x + 1) < 2 && Math.abs(boom.y + 60) < 2 && Math.abs(boom.z + 7.6) < 2, describe(explosions));

		List<ReplayAnalysis.Event> dims = of(a, "dimension_change");
		assertEquals(2, dims.size(), describe(dims));
		List<Integer> cuts = cuts(ReplayFiles.readSegments(file));
		for (int i = 0; i < 2; i++) {
			int cutMs = cuts.get(i) * 50;
			assertTrue(dims.get(i).timeMs < cutMs && dims.get(i).timeMs >= cutMs - 500, describe(dims) + " cuts " + cuts);
		}
		assertEquals("minecraft:the_nether", dims.get(0).detail);
		assertEquals("minecraft:overworld", dims.get(1).detail);
		int netherFrom = dims.get(0).timeMs;
		int netherTo = dims.get(1).timeMs;

		assertEquals(1, a.blockClusters.size());
		ReplayAnalysis.BlockCluster cluster = a.blockClusters.getFirst();
		assertEquals("minecraft:overworld", cluster.dimension);
		assertTrue(cluster.topBlocks.getOrDefault("minecraft:stone_bricks", 0) >= 194, cluster.topBlocks.toString());
		assertTrue(cluster.nearbyPlayers.contains(me), cluster.nearbyPlayers.toString());

		List<double[]> path = a.playerPaths.get(me);
		assertNotNull(path);
		assertTrue(path.stream().anyMatch(s -> s[0] > netherFrom && s[0] < netherTo && Math.abs(s[2] - 120) < 2), "nether sample");
		assertTrue(path.stream().anyMatch(s -> s[0] > netherTo && s[2] < 100), "overworld samples after the return");
		assertTrue(path.stream().anyMatch(s -> s[0] > 4_000 && s[0] < 8_000), "samples while walking");
	}

	/** Ticks at which the second, third, ... segment start. */
	private static List<Integer> cuts(List<ReplayFiles.Segment> segments) {
		List<Integer> cuts = new ArrayList<>();
		int tick = 0;
		for (ReplayFiles.Segment segment : segments.subList(0, segments.size() - 1)) {
			tick += segment.durationTicks();
			cuts.add(tick);
		}
		return cuts;
	}

	private static List<ReplayAnalysis.Event> of(ReplayAnalysis analysis, String type) {
		return analysis.events.stream().filter(e -> type.equals(e.type)).toList();
	}

	private static String describe(List<ReplayAnalysis.Event> events) {
		StringBuilder out = new StringBuilder();
		events.forEach(e -> out.append(e.timeMs).append(' ').append(e.actor).append(' ').append(e.target).append(' ').append(e.detail)
				.append(" at ").append(e.x).append(',').append(e.y).append(',').append(e.z).append("; "));
		return out.toString();
	}
}
