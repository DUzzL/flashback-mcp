package io.github.duzzl.flashbackmcp.mcp;

import io.github.duzzl.flashbackmcp.analysis.ReplayAnalyzer;
import io.github.duzzl.flashbackmcp.analysis.decode.McTestBootstrap;
import io.github.duzzl.flashbackmcp.analysis.decode.RecordingDecoder;
import io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import io.github.duzzl.flashbackmcp.project.FlashbackReplays;
import io.github.duzzl.mcpcore.jobs.JobContext;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;
import io.github.duzzl.replaycore.project.BusyFiles;
import io.github.duzzl.replaycore.project.ProjectStore;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.common.ClientboundResourcePackPushPacket;
import net.minecraft.network.protocol.common.custom.BrandPayload;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.resources.Identifier;
import net.minecraft.world.scores.Team;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.configuration;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.game;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.localPlayer;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.login;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.pov;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.systemChat;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.CONFIGURATION_PACKET;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.CREATE_LOCAL_PLAYER;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.GAME_PACKET;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.LEVEL_CHUNK_CACHED;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.NEXT_TICK;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.POV_CHANGES;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.REAL_TIME_CLOCK;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.varInt;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlaybackGateTest {
	private static final Path GAMETEST_RECORDING = Path.of("run/testdata/gametest-recording.zip");

	@TempDir
	Path dir;

	@BeforeAll
	static void bootstrap() {
		McTestBootstrap.init();
	}

	@Test
	void replaysWithUnsafeTextAreNotOpened() {
		ReplayAnalysis analysis = new ReplayAnalysis();
		assertDoesNotThrow(() -> PlaybackGate.check(analysis));
		analysis.unsafeTextPackets = 2;
		analysis.firstUnsafeTextMs = 1500;
		IOException e = assertThrows(IOException.class, () -> PlaybackGate.check(analysis));
		assertTrue(e.getMessage().contains("2 packet(s)") && e.getMessage().contains("1.5 s"), e.getMessage());
	}

	@Test
	void lenientCheckOnlyRefusesProvenRisks() {
		ReplayAnalysis decodeGaps = new ReplayAnalysis();
		decodeGaps.unsafeTextPackets = 9;
		decodeGaps.unsafeTextReasons.put("pov_container_invalid", 6);
		decodeGaps.unsafeTextReasons.put("entity_data_invalid", 3);
		decodeGaps.unsafeCustomPayloads = 500;
		decodeGaps.unplayableActions = 6;
		assertThrows(IOException.class, () -> PlaybackGate.check(decodeGaps, true));
		assertDoesNotThrow(() -> PlaybackGate.check(decodeGaps, false));

		ReplayAnalysis tooLarge = new ReplayAnalysis();
		tooLarge.unsafeTextPackets = 1;
		tooLarge.unsafeTextReasons.put("component_too_large", 1);
		assertThrows(IOException.class, () -> PlaybackGate.check(tooLarge, false));

		ReplayAnalysis oldCache = new ReplayAnalysis();
		oldCache.unsafeTextPackets = 1;
		assertThrows(IOException.class, () -> PlaybackGate.check(oldCache, false), "no reasons recorded: counts as unsafe");

		ReplayAnalysis pack = new ReplayAnalysis();
		pack.resourcePackPushes = 1;
		assertThrows(IOException.class, () -> PlaybackGate.check(pack, false));
	}

	@Test
	void cachesWithoutTheTextCheckAreNotUsed() throws Exception {
		// A version 2 cache has no unsafe text count; it must be analyzed again, not read as "nothing unsafe".
		Files.writeString(dir.resolve("key.json"), "{\"analyzer_version\":2,\"recording_key\":\"key\"}");
		assertTrue(ReplayAnalyzer.load(dir, "key").isEmpty());
		Files.writeString(dir.resolve("key.json"), "{\"analyzer_version\":" + ReplayAnalyzer.VERSION + ",\"recording_key\":\"key\"}");
		assertTrue(ReplayAnalyzer.load(dir, "key").isPresent());
	}

	@Test
	void safeReplaysAreAnalyzedOnceAndOpened() throws Exception {
		Fixture f = new Fixture();
		Path copy = f.add(Files.isRegularFile(GAMETEST_RECORDING) ? GAMETEST_RECORDING : replay(Component.literal("hello")));
		PlaybackGate gate = f.gate(SharedConstants.getProtocolVersion());
		gate.require(copy, f.context);
		Path analysisDir = f.projects.projectPath("p", "analysis");
		String key = ReplayAnalyzer.cacheKey(copy, f.config.analysis);
		assertTrue(ReplayAnalyzer.load(analysisDir, key).isPresent(), "the analysis is cached");
		// The loader FlashbackMcpClient hands to SpatialTools finds it as well.
		ProjectStore projects = f.projects;
		FlashbackMcpConfig config = f.config;
		SpatialTools.AnalysisLoader analyses = (project, workingCopy) -> ReplayAnalyzer.load(projects.projectPath(project, "analysis"),
				ReplayAnalyzer.cacheKey(workingCopy, config.analysis));
		assertTrue(analyses.load("p", copy).isPresent());
		assertFalse(f.busy.isBusy(copy));

		// The second check uses the cache; a cache that belongs to other content is not trusted.
		gate.require(copy, f.context);
		ReplayAnalysis cached = ReplayAnalyzer.load(analysisDir, key).orElseThrow();
		cached.recordingSha256 = "0".repeat(64);
		cached.unsafeTextPackets = 1;
		cached.firstUnsafeTextMs = 0;
		ReplayAnalyzer.save(analysisDir, cached);
		assertDoesNotThrow(() -> f.gate(SharedConstants.getProtocolVersion()).require(copy, f.context));
	}

	@Test
	void replaysWithUnsafeTextAreRefused() throws Exception {
		Fixture f = new Fixture();
		Path copy = f.add(replay(bomb()));
		IOException e = assertThrows(IOException.class, () -> f.gate(SharedConstants.getProtocolVersion()).require(copy, f.context));
		assertTrue(e.getMessage().startsWith("Flashback MCP does not open this replay: 1 packet(s)"), e.getMessage());
	}

	@Test
	void textAfterTooManyTicksOrADamagedSegmentIsStillChecked() throws Exception {
		Fixture f = new Fixture();
		FlashbackTestWriter overflow = new FlashbackTestWriter();
		overflow.segment().duration(1)
				.snapshotGame(login(1, "minecraft:overworld"))
				.ticks(5).game(systemChat(bomb(), false)).ticks(1);
		Path first = f.add(overflow.write(dir.resolve("overflow.zip")));
		IOException e = assertThrows(IOException.class, () -> f.gate(SharedConstants.getProtocolVersion()).require(first, f.context));
		assertTrue(e.getMessage().startsWith("Flashback MCP does not open this replay: 1 packet(s)"), e.getMessage());

		FlashbackTestWriter cut = new FlashbackTestWriter();
		// The first segment ends inside a record that claims 100 bytes; the reader goes on with the next segment.
		cut.segment().snapshotGame(login(1, "minecraft:overworld")).ticks(2)
				.rawAction(FlashbackTestWriter.ACTIONS.indexOf(FlashbackTestWriter.GAME_PACKET), 100, new byte[]{1, 2});
		cut.segment().ticks(1).game(systemChat(bomb(), false)).ticks(1);
		Path second = f.add(cut.write(dir.resolve("cut.zip")));
		e = assertThrows(IOException.class, () -> f.gate(SharedConstants.getProtocolVersion()).require(second, f.context));
		assertTrue(e.getMessage().startsWith("Flashback MCP does not open this replay: 1 packet(s)"), e.getMessage());
	}

	@Test
	void replaysFromOtherVersionsAreRefused() throws Exception {
		Fixture f = new Fixture();
		FlashbackTestWriter writer = new FlashbackTestWriter().protocol(SharedConstants.getProtocolVersion() - 1);
		writer.segment().snapshotGame(login(1, "minecraft:overworld")).ticks(1);
		Path copy = f.add(writer.write(dir.resolve("other.zip")));
		IOException e = assertThrows(IOException.class, () -> f.gate(SharedConstants.getProtocolVersion()).require(copy, f.context));
		assertTrue(e.getMessage().contains("recorded on this game's version"), e.getMessage());
	}

	@Test
	void filesOutsideProjectsAreRefused() throws Exception {
		Fixture f = new Fixture();
		Path loose = replay(Component.literal("hello"));
		assertThrows(IOException.class, () -> f.gate(SharedConstants.getProtocolVersion()).require(loose, f.context));
	}

	// ---- resource_pack_push ----

	@Test
	void resourcePackPushIsRefusedInConfigPlayAndSeekOnlySnapshots() throws Exception {
		Fixture f = new Fixture();
		byte[] configPush = configuration("resource_pack_push", buf -> ClientboundResourcePackPushPacket.STREAM_CODEC.encode(buf,
				new ClientboundResourcePackPushPacket(UUID.randomUUID(), "https://example.invalid/pack.zip", "0".repeat(40), true, Optional.empty())));
		byte[] playPush = game("resource_pack_push", buf -> ClientboundResourcePackPushPacket.STREAM_CODEC.encode(buf,
				new ClientboundResourcePackPushPacket(UUID.randomUUID(), "https://example.invalid/pack.zip", "0".repeat(40), false, Optional.empty())));

		assertRefused(f, base().snapshot(CONFIGURATION_PACKET, configPush).ticks(1), "resource-pack push");
		assertRefused(f, base().ticks(1).game(playPush).ticks(1), "resource-pack push");

		Base seekConfig = base().ticks(1);
		seekConfig.segment().snapshot(CONFIGURATION_PACKET, configPush).ticks(1);
		assertRefused(f, seekConfig, "resource-pack push");

		Base seekPlay = base().ticks(1);
		seekPlay.segment().snapshotGame(playPush).ticks(1);
		assertRefused(f, seekPlay, "resource-pack push");
	}

	// ---- custom payloads ----

	@Test
	void unsafeCustomPayloadsAreRefusedWhileReviewedOnesAreAccepted() throws Exception {
		Fixture f = new Fixture();
		byte[] voiceChat = game("custom_payload", buf -> {
			buf.writeIdentifier(Identifier.parse("flashback:voice_chat_sound"));
			buf.writeVarInt(Integer.MAX_VALUE);
		});
		byte[] accuratePosPayload = game("custom_payload", buf -> {
			buf.writeIdentifier(Identifier.parse("flashback:accurate_entity_position"));
			buf.writeVarInt(0);
		});
		byte[] hugePovScreen = game("custom_payload", buf -> {
			buf.writeIdentifier(Identifier.parse("flashback:set_pov_screen"));
			buf.writeIdentifier(Identifier.parse("flashback:container"));
			buf.writeBoolean(false);
			buf.writeVarInt(Integer.MAX_VALUE);
		});
		byte[] configFlashback = configuration("custom_payload", buf -> {
			buf.writeIdentifier(Identifier.parse("flashback:raw_custom_payload"));
			buf.writeByte(0);
		});

		assertRefused(f, base().snapshotGame(voiceChat).ticks(1), "custom-payload");
		assertRefused(f, base().ticks(1).game(accuratePosPayload).ticks(1), "custom-payload");
		assertRefused(f, base().ticks(1).action(POV_CHANGES, pov(UUID.randomUUID(), voiceChat)).ticks(1), "custom-payload");
		assertRefused(f, base().ticks(1).action(POV_CHANGES, pov(UUID.randomUUID(), hugePovScreen)).ticks(1), "custom-payload");
		assertRefused(f, base().snapshot(CONFIGURATION_PACKET, configFlashback).ticks(1), "custom-payload");

		Base seekPov = base().ticks(1);
		seekPov.segment().snapshot(POV_CHANGES, pov(UUID.randomUUID(), voiceChat)).ticks(1);
		assertRefused(f, seekPov, "custom-payload");

		// Allowed: reviewed pov_changes_optional container/screen packets and valid minecraft:brand in config.
		byte[] validBrand = configuration("custom_payload", buf -> {
			buf.writeIdentifier(BrandPayload.TYPE.id());
			BrandPayload.STREAM_CODEC.encode(buf, new BrandPayload("vanilla"));
		});
		byte[] validPovContainer = game("custom_payload", buf -> {
			buf.writeIdentifier(Identifier.parse("flashback:set_pov_container"));
			buf.writeIdentifier(Identifier.parse("flashback:inventory"));
		});
		byte[] validPovScreen = game("custom_payload", buf -> {
			buf.writeIdentifier(Identifier.parse("flashback:set_pov_screen"));
			buf.writeIdentifier(Identifier.parse("flashback:none"));
		});
		Base safe = base()
				.snapshot(CONFIGURATION_PACKET, validBrand)
				.ticks(1)
				.action(POV_CHANGES, pov(UUID.randomUUID(), validPovContainer, validPovScreen))
				.ticks(1);
		Path safeCopy = f.add(safe.write(dir.resolve("safe_payloads.zip")));
		assertDoesNotThrow(() -> f.gate(SharedConstants.getProtocolVersion()).require(safeCopy, f.context));
	}

	// ---- configuration packets ----

	@Test
	void invalidUnknownUnsupportedAndTrailingConfigPacketsAreRefused() throws Exception {
		Fixture f = new Fixture();
		byte[] malformedBrand = configuration("custom_payload", buf -> {
			buf.writeIdentifier(Identifier.parse("minecraft:brand"));
			buf.writeVarInt(Integer.MAX_VALUE);
		});
		byte[] unknownConfig = varInt(127);
		byte[] unsupportedKeepAlive = configuration("keep_alive", buf -> ClientboundKeepAlivePacket.STREAM_CODEC.encode(buf, new ClientboundKeepAlivePacket(1L)));
		byte[] trailingBrand = configuration("custom_payload", buf -> {
			buf.writeIdentifier(BrandPayload.TYPE.id());
			BrandPayload.STREAM_CODEC.encode(buf, new BrandPayload("vanilla"));
			buf.writeByte(0x42);
		});

		assertRefused(f, base().snapshot(CONFIGURATION_PACKET, malformedBrand).ticks(1), "unplayable");
		assertRefused(f, base().ticks(1).action(CONFIGURATION_PACKET, malformedBrand).ticks(1), "unplayable");

		Base seekConfig = base().ticks(1);
		seekConfig.segment().snapshot(CONFIGURATION_PACKET, malformedBrand).ticks(1);
		assertRefused(f, seekConfig, "unplayable");

		assertRefused(f, base().snapshot(CONFIGURATION_PACKET, unknownConfig).ticks(1), "unplayable");
		assertRefused(f, base().snapshot(CONFIGURATION_PACKET, unsupportedKeepAlive).ticks(1), "unplayable");
		assertRefused(f, base().snapshot(CONFIGURATION_PACKET, trailingBrand).ticks(1), "unplayable");
	}

	// ---- Flashback replay server preconditions ----

	@Test
	void unplayableActionsAndPacketsAreRefused() throws Exception {
		Fixture f = new Fixture();
		byte[] keepAliveGame = game("keep_alive", buf -> ClientboundKeepAlivePacket.STREAM_CODEC.encode(buf, new ClientboundKeepAlivePacket(1L)));
		byte[] pingGame = game("ping", buf -> ClientboundPingPacket.STREAM_CODEC.encode(buf, new ClientboundPingPacket(7)));
		byte[] unknownGame = varInt(100_000);

		assertRefused(f, base().snapshotGame(keepAliveGame).ticks(1), "unplayable");
		assertRefused(f, base().ticks(1).game(pingGame).ticks(1), "unplayable");
		assertRefused(f, base().ticks(1).game(unknownGame).ticks(1), "unplayable");
		assertRefused(f, base().action(NEXT_TICK, new byte[]{1}).ticks(1), "unplayable");
		assertRefused(f, base().snapshot(NEXT_TICK, new byte[0]).ticks(1), "unplayable");
		assertRefused(f, base().action(REAL_TIME_CLOCK, new byte[]{1, 2}).ticks(1), "unplayable");

		FlashbackTestWriter unknownAction = new FlashbackTestWriter();
		List<String> table = new java.util.ArrayList<>(FlashbackTestWriter.ACTIONS);
		table.add("flashback:action/not_a_real_action");
		unknownAction.segment().table(table)
				.snapshotGame(login(1, "minecraft:overworld"))
				.action("flashback:action/not_a_real_action", new byte[]{1})
				.ticks(1);
		assertRefused(f, unknownAction, "unplayable");
	}

	// ---- chunk caches ----

	@Test
	void invalidChunkCachesAndIndicesAreRefusedWhileValidOnesPass() throws Exception {
		Fixture f = new Fixture();

		// Negative entry length inside level_chunk_caches/0.
		Base negativeLen = base().chunkCacheRaw(0, new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF})
				.action(LEVEL_CHUNK_CACHED, varInt(0)).ticks(1);
		assertRefused(f, negativeLen, "chunk-cache");

		byte[] chunkPacket = chunkPacketBytes(new byte[]{1, 2, 3});

		// Negative index in seek-only snapshot.
		Base negativeIdx = base().chunkCacheEntry(0, chunkPacket).ticks(1);
		negativeIdx.segment().snapshot(LEVEL_CHUNK_CACHED, varInt(-5)).ticks(1);
		assertRefused(f, negativeIdx, "chunk-cache");

		// Out-of-bounds index referencing entry 1 in a 1-entry cache.
		Base oob = base().chunkCacheEntry(0, chunkPacket)
				.action(LEVEL_CHUNK_CACHED, varInt(1)).ticks(1);
		assertRefused(f, oob, "chunk-cache");

		// Truncated cache entry (declares 10 bytes, only 2 follow).
		Base truncated = base().chunkCacheRaw(0, new byte[]{0, 0, 0, 10, 1, 2}).ticks(1);
		assertRefused(f, truncated, "chunk-cache");

		// Invalid cache entry name.
		Base badName = base().entry("level_chunk_caches/foo", new byte[]{0, 0, 0, 0}).ticks(1);
		assertRefused(f, badName, "chunk-cache");

		// Corrupt deflated bytes inside level_chunk_caches/0.
		Path corruptZip = corruptDeflatedZip(dir.resolve("corrupt_cache.zip"), "level_chunk_caches/0",
				base().ticks(1).write(dir.resolve("corrupt_src.zip")));
		Path corruptCopy = f.add(corruptZip);
		IOException e = assertThrows(IOException.class, () -> f.gate(SharedConstants.getProtocolVersion()).require(corruptCopy, f.context));
		assertTrue(e.getMessage().contains("chunk-cache"), e.getMessage());

		// Non-level_chunk_with_light packet ID inside chunk cache is refused.
		byte[] wrongPacket = game("system_chat", buf -> {
			ComponentSerialization.STREAM_CODEC.encode(buf, Component.literal("bad"));
			buf.writeBoolean(false);
		});
		assertRefused(f, base().chunkCacheEntry(0, wrongPacket).ticks(1), "chunk-cache");

		// Empty entry and truncated VarInt inside chunk cache are refused.
		assertRefused(f, base().chunkCacheEntry(0, new byte[0]).ticks(1), "chunk-cache");
		assertRefused(f, base().chunkCacheEntry(0, new byte[]{(byte) 0x80}).ticks(1), "chunk-cache");

		// Valid cache file + in-bounds index 0 passes.
		Base valid = base().chunkCacheEntry(0, chunkPacket)
				.action(LEVEL_CHUNK_CACHED, varInt(0)).ticks(1);
		Path validCopy = f.add(valid.write(dir.resolve("valid_cache.zip")));
		assertDoesNotThrow(() -> f.gate(SharedConstants.getProtocolVersion()).require(validCopy, f.context));

		// Replacing level_chunk_caches/0 while keeping identical c0.flashback must miss cache and refuse.
		Base swapped = base().chunkCacheEntry(0, wrongPacket)
				.action(LEVEL_CHUNK_CACHED, varInt(0)).ticks(1);
		Path swappedRaw = swapped.write(dir.resolve("swapped_cache.zip"));
		assertNotEquals(ReplayAnalyzer.cacheKey(validCopy, f.config.analysis),
				ReplayAnalyzer.cacheKey(swappedRaw, f.config.analysis));
		assertNotEquals(ReplayAnalyzer.contentSha256(validCopy, () -> false),
				ReplayAnalyzer.contentSha256(swappedRaw, () -> false));
		Path swappedCopy = f.add(swappedRaw);
		IOException swapError = assertThrows(IOException.class,
				() -> f.gate(SharedConstants.getProtocolVersion()).require(swappedCopy, f.context));
		assertTrue(swapError.getMessage().contains("chunk-cache"), swapError.getMessage());
	}

	@Test
	void nonBrandConfigCustomPayloadIsRefused() throws Exception {
		Fixture f = new Fixture();
		byte[] thirdParty = configuration("custom_payload", buf -> {
			buf.writeIdentifier(Identifier.parse("othermod:custom"));
			buf.writeByte(0);
		});
		assertRefused(f, base().snapshot(CONFIGURATION_PACKET, thirdParty).ticks(1), "custom-payload");
	}

	@Test
	void hugeVoiceChatSoundOptionalActionIsRefused() throws Exception {
		Fixture f = new Fixture();
		FlashbackTestWriter writer = new FlashbackTestWriter();
		List<String> table = new ArrayList<>(FlashbackTestWriter.ACTIONS);
		String voiceAction = "flashback:action/simple_voice_chat_sound_optional";
		table.add(voiceAction);
		ByteArrayOutputStream payload = new ByteArrayOutputStream();
		payload.writeBytes(new byte[16]); // UUID
		FlashbackTestWriter.writeVarInt(payload, 0x40000000); // huge sample count
		writer.segment().table(table)
				.snapshotGame(login(1, "minecraft:overworld"))
				.snapshot(CREATE_LOCAL_PLAYER, localPlayer(UUID.randomUUID(), "Steve", 0, 64, 0))
				.action(voiceAction, payload.toByteArray())
				.ticks(1);
		assertRefused(f, writer, "unplayable");
	}

	@Test
	void hostPathMetadataKeysAreRefused() throws Exception {
		Fixture f = new Fixture();
		for (String key : List.of("distantHorizonPaths", "bobby_world_name")) {
			FlashbackTestWriter writer = new FlashbackTestWriter();
			writer.segment()
					.snapshotGame(login(1, "minecraft:overworld"))
					.snapshot(CREATE_LOCAL_PLAYER, localPlayer(UUID.randomUUID(), "Steve", 0, 64, 0))
					.ticks(1);
			var meta = writer.metadata();
			meta.addProperty(key, "/secret/host/path");
			Path copy = f.add(writer.write(dir.resolve("host_" + key + ".zip"), meta));
			// Working-copy import strips host-path keys; re-inject to verify PlaybackGate refuses tampered/legacy copies too.
			try (FileSystem zfs = FileSystems.newFileSystem(copy)) {
				Files.writeString(zfs.getPath("metadata.json"), meta.toString(), StandardCharsets.UTF_8);
			}
			IOException e = assertThrows(IOException.class,
					() -> f.gate(SharedConstants.getProtocolVersion()).require(copy, f.context));
			assertTrue(e.getMessage().contains(key), e.getMessage());
		}
	}

	private static byte[] chunkPacketBytes(byte[] body) {
		byte[] id = varInt(RecordingDecoder.levelChunkPacketId());
		byte[] out = new byte[id.length + body.length];
		System.arraycopy(id, 0, out, 0, id.length);
		System.arraycopy(body, 0, out, id.length, body.length);
		return out;
	}

	// ---- entity, team, objective, and score text ----

	@Test
	void unsafeTextInTeamObjectiveScoreAndEntityDataIsRefused() throws Exception {
		Fixture f = new Fixture();
		Component payload = bomb();

		byte[] teamPacket = game("set_player_team", buf -> {
			buf.writeUtf("t");
			buf.writeByte(0);
			ComponentSerialization.STREAM_CODEC.encode(buf, Component.literal("Team"));
			ComponentSerialization.STREAM_CODEC.encode(buf, payload);
			ComponentSerialization.STREAM_CODEC.encode(buf, Component.empty());
			Team.Visibility.STREAM_CODEC.encode(buf, Team.Visibility.ALWAYS);
			Team.CollisionRule.STREAM_CODEC.encode(buf, Team.CollisionRule.ALWAYS);
			buf.writeBoolean(false);
			buf.writeByte(0);
		});
		byte[] objectivePacket = game("set_objective", buf -> {
			buf.writeUtf("o");
			buf.writeByte(0);
			ComponentSerialization.STREAM_CODEC.encode(buf, payload);
			buf.writeEnum(ObjectiveCriteria.RenderType.INTEGER);
			buf.writeBoolean(false);
		});
		byte[] scorePacket = game("set_score", buf -> {
			buf.writeUtf("Steve");
			buf.writeUtf("o");
			buf.writeVarInt(1);
			buf.writeBoolean(true);
			ComponentSerialization.STREAM_CODEC.encode(buf, payload);
			buf.writeBoolean(false);
		});
		byte[] entityDataPacket = game("set_entity_data", buf -> {
			buf.writeVarInt(1);
			buf.writeByte(2);
			buf.writeVarInt(EntityDataSerializers.getSerializedId(EntityDataSerializers.OPTIONAL_COMPONENT));
			buf.writeBoolean(true);
			ComponentSerialization.STREAM_CODEC.encode(buf, payload);
			buf.writeByte(0xFF);
		});

		assertRefused(f, base().ticks(1).game(teamPacket).ticks(1), "packet(s)");
		assertRefused(f, base().ticks(1).game(objectivePacket).ticks(1), "packet(s)");
		assertRefused(f, base().ticks(1).game(scorePacket).ticks(1), "packet(s)");
		assertRefused(f, base().ticks(1).game(entityDataPacket).ticks(1), "packet(s)");

		Base seekEntityData = base().ticks(1);
		seekEntityData.segment().snapshotGame(entityDataPacket).ticks(1);
		assertRefused(f, seekEntityData, "packet(s)");
	}

	private Base base() {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		FlashbackTestWriter.Segment segment = writer.segment()
				.snapshotGame(login(1, "minecraft:overworld"))
				.snapshot(CREATE_LOCAL_PLAYER, localPlayer(UUID.randomUUID(), "Steve", 0, 64, 0));
		return new Base(writer, segment);
	}

	private static final class Base {
		private final FlashbackTestWriter writer;
		private final FlashbackTestWriter.Segment segment;

		Base(FlashbackTestWriter writer, FlashbackTestWriter.Segment segment) {
			this.writer = writer;
			this.segment = segment;
		}

		Base snapshot(String action, byte[] payload) {
			segment.snapshot(action, payload);
			return this;
		}

		Base snapshotGame(byte[] packet) {
			segment.snapshotGame(packet);
			return this;
		}

		Base action(String action, byte[] payload) {
			segment.action(action, payload);
			return this;
		}

		Base game(byte[] packet) {
			segment.game(packet);
			return this;
		}

		Base ticks(int count) {
			segment.ticks(count);
			return this;
		}

		Base chunkCacheEntry(int file, byte[] packet) {
			writer.chunkCacheEntry(file, packet);
			return this;
		}

		Base chunkCacheRaw(int file, byte[] bytes) {
			writer.chunkCacheRaw(file, bytes);
			return this;
		}

		Base entry(String name, byte[] data) {
			writer.entry(name, data);
			return this;
		}

		FlashbackTestWriter.Segment segment() {
			return writer.segment();
		}

		Path write(Path file) throws IOException {
			return writer.write(file);
		}
	}

	private void assertRefused(Fixture f, Base base, String expectedSubstring) throws Exception {
		assertRefused(f, base.writer, expectedSubstring);
	}

	private void assertRefused(Fixture f, FlashbackTestWriter writer, String expectedSubstring) throws Exception {
		Path copy = f.add(writer.write(dir.resolve("r" + System.nanoTime() + ".zip")));
		IOException e = assertThrows(IOException.class, () -> f.gate(SharedConstants.getProtocolVersion()).require(copy, f.context));
		assertTrue(e.getMessage().contains(expectedSubstring), "Expected '" + expectedSubstring + "' in: " + e.getMessage());
	}

	/**
	 * Copies all zip entries from {@code sourceZip} and appends a stored-header-marked DEFLATED entry with invalid
	 * deflate stream bytes, so {@link java.util.zip.ZipFile} accepts the directory and fails only when inflating it.
	 */
	private static Path corruptDeflatedZip(Path out, String entryName, Path sourceZip) throws IOException {
		byte[] nameBytes = entryName.getBytes(StandardCharsets.UTF_8);
		byte[] badDeflate = new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x00};
		CRC32 crc = new CRC32();
		crc.update(new byte[]{1, 2, 3, 4});
		int fakeCrc = (int) crc.getValue();

		ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
		List<CentralEntry> central = new ArrayList<>();
		try (java.util.zip.ZipFile src = new java.util.zip.ZipFile(sourceZip.toFile())) {
			var entries = src.entries();
			while (entries.hasMoreElements()) {
				var entry = entries.nextElement();
				byte[] data = src.getInputStream(entry).readAllBytes();
				central.add(writeStoredEntry(zipBytes, entry.getName().getBytes(StandardCharsets.UTF_8), data));
			}
		}
		int offset = zipBytes.size();
		// Local file header for DEFLATED entry with corrupt payload.
		le32(zipBytes, 0x04034b50);
		le16(zipBytes, 20);
		le16(zipBytes, 0);
		le16(zipBytes, 8); // method 8 = DEFLATED
		le16(zipBytes, 0);
		le16(zipBytes, 0);
		le32(zipBytes, fakeCrc);
		le32(zipBytes, badDeflate.length);
		le32(zipBytes, 4);
		le16(zipBytes, nameBytes.length);
		le16(zipBytes, 0);
		zipBytes.writeBytes(nameBytes);
		zipBytes.writeBytes(badDeflate);
		central.add(new CentralEntry(nameBytes, 8, fakeCrc, badDeflate.length, 4, offset));

		int cdStart = zipBytes.size();
		for (CentralEntry ce : central) {
			le32(zipBytes, 0x02014b50);
			le16(zipBytes, 20);
			le16(zipBytes, 20);
			le16(zipBytes, 0);
			le16(zipBytes, ce.method);
			le16(zipBytes, 0);
			le16(zipBytes, 0);
			le32(zipBytes, ce.crc);
			le32(zipBytes, ce.compressedSize);
			le32(zipBytes, ce.uncompressedSize);
			le16(zipBytes, ce.name.length);
			le16(zipBytes, 0);
			le16(zipBytes, 0);
			le16(zipBytes, 0);
			le16(zipBytes, 0);
			le32(zipBytes, 0);
			le32(zipBytes, ce.offset);
			zipBytes.writeBytes(ce.name);
		}
		int cdSize = zipBytes.size() - cdStart;
		le32(zipBytes, 0x06054b50);
		le16(zipBytes, 0);
		le16(zipBytes, 0);
		le16(zipBytes, central.size());
		le16(zipBytes, central.size());
		le32(zipBytes, cdSize);
		le32(zipBytes, cdStart);
		le16(zipBytes, 0);
		Files.write(out, zipBytes.toByteArray());
		return out;
	}

	private record CentralEntry(byte[] name, int method, int crc, int compressedSize, int uncompressedSize, int offset) {
	}

	private static CentralEntry writeStoredEntry(ByteArrayOutputStream out, byte[] name, byte[] data) {
		CRC32 crc = new CRC32();
		crc.update(data);
		int c = (int) crc.getValue();
		int offset = out.size();
		le32(out, 0x04034b50);
		le16(out, 20);
		le16(out, 0);
		le16(out, 0); // STORED
		le16(out, 0);
		le16(out, 0);
		le32(out, c);
		le32(out, data.length);
		le32(out, data.length);
		le16(out, name.length);
		le16(out, 0);
		out.writeBytes(name);
		out.writeBytes(data);
		return new CentralEntry(name, 0, c, data.length, data.length, offset);
	}

	private static void le16(ByteArrayOutputStream out, int v) {
		out.write(v & 0xFF);
		out.write((v >>> 8) & 0xFF);
	}

	private static void le32(ByteArrayOutputStream out, int v) {
		out.write(v & 0xFF);
		out.write((v >>> 8) & 0xFF);
		out.write((v >>> 16) & 0xFF);
		out.write((v >>> 24) & 0xFF);
	}

	private Path replay(Component chat) throws IOException {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		writer.segment()
				.snapshotGame(login(1, "minecraft:overworld"))
				.snapshot(CREATE_LOCAL_PLAYER, localPlayer(UUID.randomUUID(), "Steve", 0, 64, 0))
				.ticks(10).game(systemChat(chat, false)).ticks(10);
		return writer.write(dir.resolve("r" + System.nanoTime() + ".zip"));
	}

	private static Component bomb() {
		Component c = Component.translatable("");
		for (int i = 0; i < 40; i++) {
			c = Component.translatable("%1$s%1$s", c);
		}
		return c;
	}

	private final class Fixture {
		// Working copy paths are real paths (SafePaths), and locate() relativizes them against the root as given.
		final ProjectStore projects;
		final FlashbackMcpConfig config = new FlashbackMcpConfig();
		final BusyFiles busy = new BusyFiles();
		final AtomicInteger progress = new AtomicInteger();
		final JobContext context = new JobContext() {
			@Override
			public void progress(double fraction, String message) {
				progress.incrementAndGet();
			}

			@Override
			public boolean isCancelled() {
				return false;
			}
		};

		Fixture() throws Exception {
			projects = FlashbackReplays.store(dir.toRealPath().resolve("projects"), Clock.systemUTC());
			projects.create("p");
		}

		Path add(Path replay) throws Exception {
			ProjectStore.WorkingCopy copy = projects.addReplay("p", replay, replay.getFileName().toString(), null);
			Path path = projects.workingCopyPath("p", copy.id);
			assertEquals("p", projects.locate(path).orElseThrow()[0]);
			return path;
		}

		PlaybackGate gate(int protocol) {
			return new PlaybackGate(projects, config, protocol, busy);
		}
	}
}
