package io.github.duzzl.flashbackmcp.analysis.decode;

import com.mojang.serialization.MapCodec;
import io.github.duzzl.flashbackmcp.analysis.ReplayAnalyzer;
import io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import io.github.duzzl.flashbackmcp.project.ReplayFiles;
import io.github.duzzl.flashbackmcp.project.ReplayInfo;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;
import io.github.duzzl.replaycore.analysis.SceneBuilder;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.RegistrySynchronization;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.locale.Language;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentContents;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.chat.FilterMask;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.LastSeenMessages;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.ObjectContents;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.chat.contents.objects.AtlasSprite;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.configuration.ClientboundRegistryDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundTakeItemEntityPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.addEntity;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.damage;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.damageTypes;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.death;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.game;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.localPlayer;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.login;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.move;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.systemChat;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.ACCURATE_PLAYER_POSITION;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.CONFIGURATION_PACKET;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.CREATE_LOCAL_PLAYER;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.LEVEL_CHUNK_CACHED;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.MOVE_ENTITIES;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.POV_CHANGES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Builds synthetic Flashback replays (vanilla packets written with Minecraft's own codecs, plus synthetic Flashback
 * actions) and runs them through the real reader and decoder.
 */
class RecordingDecoderTest {
	private static final UUID STEVE = UUID.fromString("00000000-0000-0000-0000-000000000001");
	private static final String OVERWORLD = "minecraft:overworld";
	private static RegistryAccess registries;

	@TempDir
	Path dir;

	@BeforeAll
	static void bootstrap() {
		McTestBootstrap.init();
		registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
	}

	/** A replay whose first segment's snapshot has damage types, a login (player entity 1) and Steve as the local player. */
	private static FlashbackTestWriter.Segment start(FlashbackTestWriter writer) {
		return writer.segment()
				.snapshot(CONFIGURATION_PACKET, damageTypes("minecraft:arrow", "minecraft:player_attack"))
				.snapshotGame(login(1, OVERWORLD))
				.snapshot(CREATE_LOCAL_PLAYER, localPlayer(STEVE, "Steve", 0, 64, 0));
	}

	private ReplayAnalysis decode(FlashbackTestWriter writer) throws Exception {
		return FlashbackPackets.analyze(writer.write(dir.resolve("r" + System.nanoTime() + ".zip")));
	}

	private static FlashbackTestWriter sampleReplay() {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		FlashbackTestWriter.Segment s = start(writer);
		s.ticks(2).game(addEntity(2, UUID.randomUUID(), EntityTypes.ZOMBIE, 2, 64, 0));
		s.ticks(2).game(systemChat(Component.translatable("multiplayer.player.joined", Component.literal("Steve")), false));
		s.ticks(16).action(MOVE_ENTITIES, move(OVERWORLD, new double[]{1, 1, 64, 0}));
		s.ticks(10);
		for (int i = 0; i < 20; i++) {
			int x = i % 4;
			int z = i / 4;
			s.game(game("block_update", buf -> ClientboundBlockUpdatePacket.STREAM_CODEC.encode(buf,
					new ClientboundBlockUpdatePacket(new BlockPos(x, 64, z), Blocks.STONE_BRICKS.defaultBlockState()))));
			s.ticks(1);
		}
		s.ticks(10).game(damage(2, 1, 1));
		s.ticks(10).game(death(2));
		// Player chat as Flashback records it: system chat with the chat decoration.
		s.ticks(10).game(systemChat(Component.translatable("chat.type.text", Component.literal("Steve"), Component.literal("gg ‮ everyone")), false));
		s.ticks(10).game(game("take_item_entity", buf -> ClientboundTakeItemEntityPacket.STREAM_CODEC.encode(buf,
				new ClientboundTakeItemEntityPacket(7, 1, 3))));
		s.ticks(10).game(game("explode", buf -> {
			buf.writeDouble(10);
			buf.writeDouble(65);
			buf.writeDouble(-3);
		}));
		s.ticks(20).game(game("remove_entities", buf -> ClientboundRemoveEntitiesPacket.STREAM_CODEC.encode(buf,
				new ClientboundRemoveEntitiesPacket(2))));
		s.ticks(10).game(damage(2, 0, -1));
		// a malformed damage_event is counted, not fatal
		s.ticks(10).game(game("damage_event", buf -> buf.writeByte(0x80)));
		s.ticks(10);
		return writer;
	}

	@Test
	void minecraftKnowsEveryPacketTheDecoderNeeds() {
		assertTrue(RecordingDecoder.knowsAll(), "a packet the decoder depends on was renamed or removed in this Minecraft version");
	}

	@Test
	void decodesSyntheticReplay() throws Exception {
		ReplayAnalysis a = decode(sampleReplay());

		assertEquals(Map.of("damage_event", 1), a.decodeErrors);
		assertEquals(List.of(OVERWORLD), a.dimensions);
		List<String> types = a.events.stream().map(e -> e.type).toList();
		assertEquals(List.of("join", "damage", "death", "kill", "chat", "item_pickup", "explosion", "damage"), types);

		ReplayAnalysis.Event damage = a.events.get(1);
		assertEquals("minecraft:player_attack", damage.detail, "damage type resolved from the replay's registry_data");
		assertEquals("minecraft:zombie#2", damage.target);
		assertEquals(STEVE.toString(), damage.actor, "the local player from create_local_player, with the login's entity ID");
		assertEquals(STEVE.toString(), a.events.get(3).actor, "kill attributed to the damage cause");
		ReplayAnalysis.Event chat = a.events.get(4);
		assertEquals("gg everyone", chat.detail);
		assertEquals(STEVE.toString(), chat.actor, "the sender of system-chat player chat is resolved by name");
		assertEquals("3", a.events.get(5).detail);
		assertEquals(10.0, a.events.get(6).x);
		assertEquals("entity#2", a.events.get(7).target, "removed entities are forgotten");
		assertEquals("Steve", a.players.getFirst().name, "the name comes from the local player's game profile");

		List<double[]> path = a.playerPaths.get(STEVE.toString());
		assertEquals(0.0, path.getFirst()[1]);
		assertTrue(path.stream().anyMatch(p -> p[1] == 1.0 && p[0] == 20 * 50), "move_entities moved the player to x=1 at tick 20");
		assertEquals(1, a.blockClusters.size());
		assertEquals(20, a.blockClusters.getFirst().placed);
		assertEquals(1.0, a.blockClusters.getFirst().playerNearbyRatio);
		assertEquals("minecraft:stone_bricks", a.blockClusters.getFirst().topBlocks.keySet().iterator().next());

		FlashbackMcpConfig.Analysis config = new FlashbackMcpConfig().analysis;
		List<String> sceneTypes = new SceneBuilder(config.eventWeights, config.sceneTypeWeights).build(a).stream()
				.map(SceneBuilder.Scene::type).toList();
		assertTrue(sceneTypes.contains("building") && sceneTypes.contains("combat"), sceneTypes.toString());
	}

	@Test
	void decodesPositionalAndEntitySounds() throws Exception {
		Holder<SoundEvent> sound = Holder.direct(SoundEvent.createVariableRangeEvent(Identifier.parse("custom:pop")));
		FlashbackTestWriter writer = new FlashbackTestWriter();
		FlashbackTestWriter.Segment s = start(writer);
		s.action(MOVE_ENTITIES, move(OVERWORLD, new double[]{1, 5, 64, -6}));
		s.ticks(4).game(game("sound", buf -> ClientboundSoundPacket.STREAM_CODEC.encode(buf,
				new ClientboundSoundPacket(sound, SoundSource.BLOCKS, 1.125, 64, -2.5, 0.75f, 1.25f, 1L))));
		for (int id : List.of(1, 99)) {
			// ClientboundSoundEntityPacket's constructor requires a live entity; the wire format only stores its ID.
			s.ticks(2).game(game("sound_entity", buf -> {
				SoundEvent.STREAM_CODEC.encode(buf, sound);
				buf.writeEnum(SoundSource.PLAYERS);
				buf.writeVarInt(id);
				buf.writeFloat(1);
				buf.writeFloat(0.5f);
				buf.writeLong(2L);
			}));
		}
		s.ticks(1);
		ReplayAnalysis analysis = decode(writer);
		assertEquals(Map.of(), analysis.decodeErrors);
		assertEquals(3, analysis.sounds.size());
		ReplayAnalysis.Event at = analysis.sounds.getFirst();
		assertEquals("custom:pop", at.detail);
		assertEquals(200, at.timeMs);
		assertEquals(1.125, at.x);
		assertEquals(-2.5, at.z);
		assertEquals(0.75f, at.volume);
		assertEquals(1.25f, at.pitch);
		ReplayAnalysis.Event entity = analysis.sounds.get(1);
		assertEquals(1, entity.soundEntityId);
		assertEquals(5.0, entity.x);
		assertEquals(STEVE.toString(), entity.actor);
		assertEquals(99, analysis.sounds.getLast().soundEntityId);
		assertNull(analysis.sounds.getLast().x);
	}

	@Test
	void theLocalPlayerIsTrackedAcrossDimensionChanges() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		FlashbackTestWriter.Segment s = start(writer);
		s.ticks(10).action(MOVE_ENTITIES, move(OVERWORLD, new double[]{1, 3, 64, 3}));
		// The dimension change is recorded in the old segment; the new segment's snapshot is only for seeking.
		s.ticks(10).game(FlashbackPackets.respawn("minecraft:the_nether"));
		s.ticks(2);
		FlashbackTestWriter.Segment nether = writer.segment()
				.snapshotGame(login(1, "minecraft:the_nether"))
				.snapshot(CREATE_LOCAL_PLAYER, localPlayer(STEVE, "Steve", 99, 99, 99));
		nether.action(MOVE_ENTITIES, move("minecraft:the_nether", new double[]{1, 8, 120, 8}));
		nether.ticks(5).game(addEntity(4, UUID.randomUUID(), EntityTypes.PIGLIN, 9, 120, 8));
		nether.ticks(5).action(ACCURATE_PLAYER_POSITION, FlashbackPackets.accurate(1, new double[]{8.2, 120, 8}, new double[]{8.5, 120, 8}));
		nether.ticks(10).game(damage(4, 1, 1));
		nether.ticks(5).game(death(4));
		nether.ticks(5);
		ReplayAnalysis a = decode(writer);
		assertEquals(Map.of(), a.decodeErrors);
		assertEquals(List.of(OVERWORLD, "minecraft:the_nether"), a.dimensions);
		List<String> types = a.events.stream().map(e -> e.type).toList();
		assertEquals(List.of("dimension_change", "damage", "death", "kill"), types);
		assertEquals(STEVE.toString(), a.events.getLast().actor, "the player killed after the dimension change");
		List<double[]> path = a.playerPaths.get(STEVE.toString());
		assertTrue(path.stream().anyMatch(p -> p[0] == 22 * 50 && p[1] == 8.0 && p[2] == 120.0),
				"tracked again from its first position in the new dimension, not from the seek-only snapshot (99, 99, 99)");
		assertTrue(path.stream().noneMatch(p -> p[1] == 99.0));
		assertTrue(path.stream().anyMatch(p -> p[1] == 8.5), "sub-tick positions move the player");
	}

	@Test
	void healthComesFromPovChanges() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		FlashbackTestWriter.Segment s = start(writer).snapshot(POV_CHANGES, FlashbackPackets.pov(STEVE, FlashbackPackets.health(20),
				game("set_experience", buf -> {
					buf.writeFloat(0.5f);
					buf.writeVarInt(3);
					buf.writeVarInt(10);
				})));
		s.ticks(40).game(damage(1, 0, -1));
		s.action(POV_CHANGES, FlashbackPackets.pov(STEVE, FlashbackPackets.health(16)));
		s.ticks(1);
		ReplayAnalysis a = decode(writer);
		assertEquals(Map.of(), a.decodeErrors);
		List<ReplayAnalysis.Event> health = a.events.stream().filter(e -> "health".equals(e.type)).toList();
		assertEquals(2, health.size());
		assertEquals(20.0, health.get(0).healthAfter);
		assertEquals(20.0, health.get(1).healthBefore);
		assertEquals(16.0, health.get(1).healthAfter);
		ReplayAnalysis.Event hit = a.events.stream().filter(e -> "damage".equals(e.type)).findFirst().orElseThrow();
		assertEquals("minecraft:arrow", hit.detail);
		assertEquals(20.0, hit.healthBefore);
		assertEquals(16.0, hit.healthAfter);
	}

	@Test
	void configurationBurstsReplaceTheRegistriesAndTheLocalPlayer() throws Exception {
		UUID alex = UUID.fromString("00000000-0000-0000-0000-000000000002");
		FlashbackTestWriter writer = new FlashbackTestWriter();
		FlashbackTestWriter.Segment s = start(writer);
		s.ticks(5).game(addEntity(2, UUID.randomUUID(), EntityTypes.ZOMBIE, 2, 64, 0));
		// A server switch: new registries in another order, a new login and a new local player.
		s.ticks(5).action(CONFIGURATION_PACKET, damageTypes("minecraft:player_attack", "minecraft:arrow"))
				.game(login(7, OVERWORLD))
				.action(CREATE_LOCAL_PLAYER, localPlayer(alex, "Alex", 0, 64, 0))
				.game(addEntity(2, UUID.randomUUID(), EntityTypes.COW, 1, 64, 0));
		s.ticks(5).game(damage(2, 0, 7));
		s.ticks(1);
		ReplayAnalysis a = decode(writer);
		assertEquals(Map.of(), a.decodeErrors);
		ReplayAnalysis.Event hit = a.events.stream().filter(e -> "damage".equals(e.type)).findFirst().orElseThrow();
		assertEquals("minecraft:player_attack", hit.detail, "resolved with the new registry_data");
		assertEquals("minecraft:cow#2", hit.target);
		assertEquals(alex.toString(), hit.actor);
	}

	@Test
	void seekOnlySnapshotsAreCheckedForTextButMakeNoEvents() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		start(writer).ticks(40);
		writer.segment()
				.snapshotGame(systemChat(Component.literal("only when seeking"), false))
				.snapshotGame(game("player_info_update", buf -> playerInfo(buf, List.of(UUID.randomUUID()), List.of("Ghost"))))
				.snapshotGame(game("tab_list", buf -> {
					ComponentSerialization.STREAM_CODEC.encode(buf, Component.empty());
					ComponentSerialization.STREAM_CODEC.encode(buf, bomb());
				}))
				.snapshotGame(damage(1, 1, -1))
				.ticks(20);
		ReplayAnalysis a = decode(writer);
		assertEquals(1, a.unsafeTextPackets, "Flashback renders a later snapshot when the viewer seeks into its segment");
		assertEquals(2000, a.firstUnsafeTextMs);
		assertTrue(a.events.isEmpty(), a.events.stream().map(e -> e.type).toList().toString());
		assertEquals(List.of("Steve"), a.players.stream().map(p -> p.name).toList());

		// A forced snapshot (combined replays) is part of the sequential state.
		FlashbackTestWriter forced = new FlashbackTestWriter();
		start(forced).ticks(40);
		forced.segment().forcePlaySnapshot(true)
				.snapshotGame(login(3, OVERWORLD))
				.snapshot(CREATE_LOCAL_PLAYER, localPlayer(STEVE, "Steve", 5, 64, 5))
				.snapshotGame(systemChat(Component.literal("after the join"), false))
				.ticks(20);
		ReplayAnalysis b = decode(forced);
		assertEquals(List.of("system_message"), b.events.stream().map(e -> e.type).toList());
		assertEquals(2000, b.events.getFirst().timeMs);
	}

	@Test
	void textInsidePovChangesIsChecked() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		start(writer).ticks(10).action(POV_CHANGES, FlashbackPackets.pov(STEVE, systemChat(bomb(), true))).ticks(1);
		ReplayAnalysis a = decode(writer);
		assertEquals(1, a.unsafeTextPackets);
		assertTrue(a.events.isEmpty());
	}

	@Test
	void teamChatAndOtherChatDecorationsBecomeChatEvents() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		FlashbackTestWriter.Segment s = start(writer);
		s.ticks(1).game(systemChat(Component.translatable("chat.type.team.text", Component.literal("Red"), Component.literal("Steve"),
				Component.literal("push left")), false));
		s.ticks(1).game(systemChat(Component.translatable("chat.type.announcement", Component.literal("Server"), Component.literal("restart")), false));
		s.ticks(1).game(systemChat(Component.translatable("chat.type.emote", Component.literal("Alex"), Component.literal("waves")), false));
		s.ticks(1);
		ReplayAnalysis a = decode(writer);
		assertEquals(List.of("chat", "chat", "chat"), a.events.stream().map(e -> e.type).toList());
		assertEquals(STEVE.toString(), a.events.get(0).actor);
		assertEquals("push left", a.events.get(0).detail);
		assertEquals("name:Server", a.events.get(1).actor);
		assertEquals("name:Alex", a.events.get(2).actor);
	}

	@Test
	void malformedFlashbackActionsAreCountedNotFatal() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		FlashbackTestWriter.Segment s = start(writer);
		s.ticks(1).action(MOVE_ENTITIES, FlashbackPackets.payload(buf -> {
			buf.writeVarInt(1);
			buf.writeIdentifier(Identifier.parse(OVERWORLD));
			buf.writeVarInt(Integer.MAX_VALUE);
		}));
		s.action(MOVE_ENTITIES, FlashbackPackets.payload(buf -> buf.writeVarInt(1_000_000)));
		s.action(CREATE_LOCAL_PLAYER, new byte[]{1, 2, 3});
		s.action(ACCURATE_PLAYER_POSITION, FlashbackPackets.payload(buf -> {
			buf.writeVarInt(1);
			buf.writeVarInt(1_000_000);
		}));
		s.action(POV_CHANGES, FlashbackPackets.payload(buf -> {
			buf.writeUUID(STEVE);
			buf.writeVarInt(Integer.MAX_VALUE);
		}));
		s.action(POV_CHANGES, FlashbackPackets.payload(buf -> {
			buf.writeUUID(STEVE);
			buf.writeVarInt(1);
			buf.writeVarInt(1 << 20);
		}));
		s.action(LEVEL_CHUNK_CACHED, FlashbackTestWriter.varInt(-1));
		s.action(LEVEL_CHUNK_CACHED, FlashbackTestWriter.varInt(5));
		s.game(new byte[]{(byte) 0x80});
		s.game(new byte[0]);
		s.game(FlashbackTestWriter.varInt(100_000));
		s.action(CONFIGURATION_PACKET, new byte[]{(byte) 0x80});
		s.ticks(1);
		ReplayAnalysis a = decode(writer);
		assertEquals(Map.of("move_entities", 2, "create_local_player", 1, "accurate_player_position", 1, "pov_changes", 2,
				"level_chunk_cached", 1, "game_packet", 1, "configuration_packet", 1), a.decodeErrors);
	}

	/** player_info_update with every action, written in the field order of the vanilla codec. */
	private static void playerInfo(RegistryFriendlyByteBuf buf, List<UUID> uuids, List<String> names) {
		EnumSet<ClientboundPlayerInfoUpdatePacket.Action> actions = EnumSet.allOf(ClientboundPlayerInfoUpdatePacket.Action.class);
		buf.writeEnumSet(actions, ClientboundPlayerInfoUpdatePacket.Action.class);
		buf.writeVarInt(uuids.size());
		for (int i = 0; i < uuids.size(); i++) {
			buf.writeUUID(uuids.get(i));
			for (ClientboundPlayerInfoUpdatePacket.Action action : actions) {
				switch (action) {
					case ADD_PLAYER -> {
						ByteBufCodecs.PLAYER_NAME.encode(buf, names.get(i));
						buf.writeVarInt(0);
					}
					case INITIALIZE_CHAT -> buf.writeBoolean(false);
					case UPDATE_GAME_MODE -> GameType.STREAM_CODEC.encode(buf, GameType.SURVIVAL);
					case UPDATE_LISTED, UPDATE_HAT -> buf.writeBoolean(true);
					case UPDATE_LATENCY, UPDATE_LIST_ORDER -> buf.writeVarInt(42);
					case UPDATE_DISPLAY_NAME -> FriendlyByteBuf.writeNullable(buf, (Component) Component.literal("[" + names.get(i) + "]"),
							ComponentSerialization.TRUSTED_STREAM_CODEC);
				}
			}
		}
	}

	private static void sectionUpdate(FriendlyByteBuf buf, int count, int entries) {
		buf.writeLong(net.minecraft.core.SectionPos.asLong(0, 4, 0));
		buf.writeVarInt(count);
		for (int i = 0; i < entries; i++) {
			// x = i, z = 0, y = 1 inside the section
			buf.writeVarLong((long) Block.getId(Blocks.OAK_PLANKS.defaultBlockState()) << 12 | (i << 8) | 1);
		}
	}

	@Test
	void fieldByFieldPacketsMatchMinecraftsCodecs() throws Exception {
		UUID alex = UUID.fromString("00000000-0000-0000-0000-000000000002");
		RegistryFriendlyByteBuf info = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
		playerInfo(info, List.of(STEVE, alex), List.of("Steve", "Alex"));
		ClientboundPlayerInfoUpdatePacket vanilla = ClientboundPlayerInfoUpdatePacket.STREAM_CODEC.decode(info);
		assertEquals(List.of("Steve", "Alex"), vanilla.entries().stream().map(e -> e.profile().name()).toList(), "test data is valid vanilla");
		assertEquals(0, info.readableBytes());

		FriendlyByteBuf section = new FriendlyByteBuf(Unpooled.buffer());
		sectionUpdate(section, 3, 3);
		List<BlockPos> changed = new ArrayList<>();
		ClientboundSectionBlocksUpdatePacket.STREAM_CODEC.decode(section).runUpdates((pos, state) -> changed.add(pos.immutable()));
		assertEquals(List.of(new BlockPos(0, 65, 0), new BlockPos(1, 65, 0), new BlockPos(2, 65, 0)), changed);

		FlashbackTestWriter writer = new FlashbackTestWriter();
		FlashbackTestWriter.Segment s = start(writer);
		s.ticks(1).game(game("player_info_update", buf -> playerInfo(buf, List.of(STEVE, alex), List.of("Steve", "Alex"))));
		s.ticks(1).game(game("section_blocks_update", buf -> sectionUpdate(buf, 3, 3)));
		s.ticks(1).game(game("teleport_entity", buf -> ClientboundTeleportEntityPacket.STREAM_CODEC.encode(buf,
				new ClientboundTeleportEntityPacket(1, new PositionMoveRotation(new Vec3(2, 0, 0), Vec3.ZERO, 90, 0),
						Set.of(net.minecraft.world.entity.Relative.X, net.minecraft.world.entity.Relative.Y, net.minecraft.world.entity.Relative.Z), true))));
		s.ticks(1).game(game("player_combat_kill", buf -> ClientboundPlayerCombatKillPacket.STREAM_CODEC.encode(buf,
				new ClientboundPlayerCombatKillPacket(1, Component.literal("Steve fell")))));
		s.ticks(1);
		ReplayAnalysis a = decode(writer);
		assertEquals(Map.of(), a.decodeErrors);
		assertEquals(Set.of("Steve", "Alex"), a.players.stream().map(p -> p.name).collect(Collectors.toSet()));
		assertEquals(3, a.blockClusters.getFirst().placed);
		assertEquals(List.of("death"), a.events.stream().map(e -> e.type).toList());
		assertTrue(a.playerPaths.get(STEVE.toString()).stream().anyMatch(p -> p[1] == 2.0 && p[2] == 64.0),
				"a relative teleport moves from the tracked position");
	}

	@Test
	void craftedCountsAreRefusedBeforeAllocating() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		FlashbackTestWriter.Segment s = start(writer);
		// A component whose NBT announces a 4 GiB int array but carries no data.
		s.ticks(2).game(game("system_chat", buf -> {
			buf.writeByte(10);
			buf.writeByte(11);
			buf.writeShort(1);
			buf.writeByte('a');
			buf.writeInt(0x3fff_ffff);
		}));
		s.ticks(2).game(game("section_blocks_update", buf -> sectionUpdate(buf, 1_000_000_000, 1)));
		s.ticks(2).game(game("player_info_update", buf -> {
			buf.writeEnumSet(EnumSet.of(ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER), ClientboundPlayerInfoUpdatePacket.Action.class);
			buf.writeVarInt(Integer.MAX_VALUE);
		}));
		s.ticks(2).game(game("player_combat_kill", buf -> {
			buf.writeVarInt(1);
			buf.writeByte(10);
			buf.writeByte(12);
			buf.writeShort(1);
			buf.writeByte('a');
			buf.writeInt(0x3fff_ffff);
		}));
		s.ticks(1);
		ReplayAnalysis a = decode(writer);
		assertEquals(Map.of("system_chat", 1, "section_blocks_update", 1, "player_info_update", 1, "player_combat_kill", 1),
				a.decodeErrors);
		// The game decodes these components without a size limit, so an unreadable one may still be rendered.
		assertEquals(3, a.unsafeTextPackets);
		assertEquals(100, a.firstUnsafeTextMs);
	}

	@Test
	void onlyDamageTypesAreKeptFromRegistryData() throws Exception {
		List<RegistrySynchronization.PackedRegistryEntry> many = new ArrayList<>();
		for (int i = 0; i < 20_000; i++) {
			many.add(new RegistrySynchronization.PackedRegistryEntry(Identifier.parse("x:e" + i), Optional.empty()));
		}
		ReplayAnalysis a = decode(damageReplay(List.of(new ClientboundRegistryDataPacket(Registries.DAMAGE_TYPE, many)),
				RecordingDecoder.MAX_REGISTRY_ENTRIES + 5));
		assertEquals("unknown", a.events.getFirst().detail, "a registry with more entries than the cap is not kept");
	}

	@Test
	void registryDataIsReadEntryByEntryWithOneNbtQuota() throws Exception {
		net.minecraft.nbt.CompoundTag tag = new net.minecraft.nbt.CompoundTag();
		tag.putString("message_id", "arrow");
		List<RegistrySynchronization.PackedRegistryEntry> withTags = List.of(
				new RegistrySynchronization.PackedRegistryEntry(Identifier.parse("minecraft:arrow"), Optional.of(tag)),
				new RegistrySynchronization.PackedRegistryEntry(Identifier.parse("minecraft:player_attack"), Optional.of(tag)));
		// Another registry with many entries comes first; it is skipped after its ID.
		List<RegistrySynchronization.PackedRegistryEntry> biomes = new ArrayList<>();
		for (int i = 0; i < 50_000; i++) {
			biomes.add(new RegistrySynchronization.PackedRegistryEntry(Identifier.parse("x:b" + i), Optional.empty()));
		}
		ReplayAnalysis ok = decode(damageReplay(List.of(
				new ClientboundRegistryDataPacket(Registries.BIOME, biomes), new ClientboundRegistryDataPacket(Registries.DAMAGE_TYPE, withTags)), 1));
		assertEquals("minecraft:player_attack", ok.events.getFirst().detail, "NBT of the entries is skipped correctly");
		assertEquals(Map.of(), ok.decodeErrors);

		// Large NBT on every entry: one quota for the whole record, so the registry is not kept.
		net.minecraft.nbt.CompoundTag big = new net.minecraft.nbt.CompoundTag();
		big.putByteArray("pad", new byte[1 << 20]);
		List<RegistrySynchronization.PackedRegistryEntry> heavyTags = List.of(
				new RegistrySynchronization.PackedRegistryEntry(Identifier.parse("minecraft:arrow"), Optional.of(big)),
				new RegistrySynchronization.PackedRegistryEntry(Identifier.parse("minecraft:player_attack"), Optional.of(big)),
				new RegistrySynchronization.PackedRegistryEntry(Identifier.parse("minecraft:fall"), Optional.of(big)));
		ReplayAnalysis refused = decode(damageReplay(List.of(new ClientboundRegistryDataPacket(Registries.DAMAGE_TYPE, heavyTags)), 1));
		assertEquals("unknown", refused.events.getFirst().detail);
		assertEquals(1, refused.decodeErrors.get("registry_data"));
	}

	/** registry_data in the snapshot, then a zombie and one damage event with the given damage type ID. */
	private static FlashbackTestWriter damageReplay(List<ClientboundRegistryDataPacket> registryData, int typeId) {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		FlashbackTestWriter.Segment s = writer.segment();
		for (ClientboundRegistryDataPacket packet : registryData) {
			s.snapshot(CONFIGURATION_PACKET, FlashbackPackets.configuration("registry_data",
					buf -> ClientboundRegistryDataPacket.STREAM_CODEC.encode(buf, packet)));
		}
		s.snapshotGame(login(1, OVERWORLD));
		s.ticks(1).game(addEntity(2, UUID.randomUUID(), EntityTypes.ZOMBIE, 2, 64, 0));
		s.ticks(1).game(damage(2, typeId, -1));
		s.ticks(1);
		return writer;
	}

	@Test
	void analyzerRefusesOtherProtocolsAndCachesBySegments() throws Exception {
		FlashbackTestWriter writer = sampleReplay().protocol(SharedConstants.getProtocolVersion());
		Path replay = writer.write(dir.resolve("r1.zip"));
		ReplayInfo info = ReplayFiles.readInfo(replay);
		FlashbackMcpConfig config = new FlashbackMcpConfig();
		ReplayAnalysis analysis = ReplayAnalyzer.analyze(replay, info, SharedConstants.getProtocolVersion(), config.analysis, p -> { }, () -> false);
		Path cache = dir.resolve("analysis");
		ReplayAnalyzer.save(cache, analysis);
		String key = ReplayAnalyzer.cacheKey(replay, config.analysis);
		assertTrue(key.matches("[0-9a-f]{24}-v[0-9]+-c[0-9a-f]{8}"), key);
		assertEquals(key, analysis.recordingKey);
		assertEquals(analysis.events.size(), ReplayAnalyzer.load(cache, key).orElseThrow().events.size());
		String sha256 = ReplayAnalyzer.contentSha256(replay, () -> false);
		assertEquals(sha256, analysis.recordingSha256);
		assertEquals(sha256, ReplayAnalyzer.load(cache, key).orElseThrow().recordingSha256);
		assertEquals(info.totalTicks() * 50, analysis.durationMs);

		// A working copy gets a new uuid (and could be renamed): same segments, so the cache stays valid.
		Path renamed = writer.name("Renamed").uuid(UUID.randomUUID()).write(dir.resolve("r2.zip"));
		assertEquals(key, ReplayAnalyzer.cacheKey(renamed, config.analysis));
		assertEquals(sha256, ReplayAnalyzer.contentSha256(renamed, () -> false));

		// Settings baked into the result are part of the key.
		FlashbackMcpConfig changed = new FlashbackMcpConfig();
		changed.analysis.blockClusterRadius = 4;
		String otherKey = ReplayAnalyzer.cacheKey(replay, changed.analysis);
		assertTrue(!otherKey.equals(key));
		assertTrue(ReplayAnalyzer.load(cache, otherKey).isEmpty());

		Path old = sampleReplay().protocol(776).write(dir.resolve("old.zip"));
		IOException e = assertThrows(IOException.class, () -> ReplayAnalyzer.analyze(old, ReplayFiles.readInfo(old),
				SharedConstants.getProtocolVersion(), config.analysis, p -> { }, () -> false));
		assertTrue(e.getMessage().contains("protocol 776"), e.getMessage());
		Path unknown = sampleReplay().protocol(0).write(dir.resolve("unknown.zip"));
		e = assertThrows(IOException.class, () -> ReplayAnalyzer.analyze(unknown, ReplayFiles.readInfo(unknown),
				SharedConstants.getProtocolVersion(), config.analysis, p -> { }, () -> false));
		assertTrue(e.getMessage().contains("protocol unknown"), e.getMessage());
	}

	@Test
	void cancellationStopsTheAnalysis() throws Exception {
		Path replay = sampleReplay().protocol(SharedConstants.getProtocolVersion()).write(dir.resolve("cancel.zip"));
		assertThrows(InterruptedException.class, () -> ReplayAnalyzer.analyze(replay, ReplayFiles.readInfo(replay),
				SharedConstants.getProtocolVersion(), new FlashbackMcpConfig().analysis, p -> { }, () -> true));
	}

	// ---- text that is unsafe to render ----

	@Test
	void nestedTranslationsAreNotExpanded() {
		Component small = Component.literal("ab");
		Component huge = Component.literal("ab");
		Component silent = Component.translatable("");
		for (int i = 0; i < 40; i++) {
			huge = Component.translatable("%1$s%1$s", huge);
			silent = Component.translatable("%1$s%1$s", silent);
			if (i < 3) {
				small = Component.translatable("%1$s%1$s", small);
			}
		}
		assertEquals(small.getString(), ComponentText.plain(small));
		assertEquals("abababababababab", ComponentText.plain(small));
		// Through the network codec the nesting survives: 2^40 copies of "ab", or 2^40 parts without any text.
		RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
		ComponentSerialization.STREAM_CODEC.encode(buf, huge);
		ComponentSerialization.STREAM_CODEC.encode(buf, silent);
		assertTrue(buf.readableBytes() < 4096, "a small packet");
		long start = System.nanoTime();
		assertEquals(ComponentText.TOO_LARGE, ComponentText.plain(ComponentSerialization.STREAM_CODEC.decode(buf)));
		assertEquals(ComponentText.TOO_LARGE, ComponentText.plain(ComponentSerialization.STREAM_CODEC.decode(buf)));
		assertTrue(System.nanoTime() - start < 2_000_000_000L, "estimated without rendering");
		assertEquals(List.of("x", ComponentText.TOO_LARGE), ComponentText.plainArgs(new Object[]{"x", huge, "y"}));
	}

	@Test
	void objectFallbacksAreCostedLikeTheirComponent() {
		Component silent = Component.translatable("");
		for (int i = 0; i < 40; i++) {
			silent = Component.translatable("%1$s%1$s", silent);
		}
		AtlasSprite stone = new AtlasSprite(AtlasSprite.DEFAULT_ATLAS, Identifier.withDefaultNamespace("stone"));
		RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
		ComponentSerialization.STREAM_CODEC.encode(buf, Component.object(stone, silent));
		assertTrue(buf.readableBytes() < 4096, "a small packet");
		Component decoded = ComponentSerialization.STREAM_CODEC.decode(buf);
		assertTrue(decoded.getContents() instanceof ObjectContents);
		long start = System.nanoTime();
		assertEquals(ComponentText.TOO_LARGE, ComponentText.plain(decoded));
		assertTrue(System.nanoTime() - start < 2_000_000_000L, "estimated without rendering");
		assertEquals("[stone]", ComponentText.plain(Component.object(stone)));
		assertEquals("ab", ComponentText.plain(Component.object(stone, Component.literal("ab"))));

		// Contents are visited once, however often the translation references them.
		int[] visits = {0};
		ComponentContents counting = new ComponentContents() {
			@Override
			public <T> Optional<T> visitUnbounded(FormattedText.ContentConsumer<T> output) {
				visits[0]++;
				return output.accept("a");
			}

			@Override
			public MapCodec<? extends ComponentContents> codec() {
				throw new UnsupportedOperationException();
			}
		};
		Component nested = MutableComponent.create(counting);
		for (int i = 0; i < 21; i++) {
			nested = Component.translatable("%1$s%1$s", nested);
		}
		assertEquals(ComponentText.TOO_LARGE, ComponentText.plain(Component.object(stone, nested)));
		assertEquals(1, visits[0]);
	}

	@Test
	void translationsFromResourcePacksAreCostedWithTheCurrentLanguage() {
		Component nested = Component.literal("a");
		for (int i = 0; i < 30; i++) {
			nested = Component.translatable("flashbackmcp.test.pack_key", nested);
		}
		TranslatableContents outer = (TranslatableContents) nested.getContents();
		// Vanilla does not know the key and renders it as text: small.
		assertTrue(!ComponentText.tooLarge(outer));
		Language vanilla = Language.getInstance();
		try {
			// A resource pack inside a replay can define the key with a template that repeats its argument.
			Language.inject(new Language() {
				@Override
				public String getOrDefault(String key, String fallback) {
					return "flashbackmcp.test.pack_key".equals(key) ? "%1$s%1$s" : vanilla.getOrDefault(key, fallback);
				}

				@Override
				public boolean has(String key) {
					return "flashbackmcp.test.pack_key".equals(key) || vanilla.has(key);
				}

				@Override
				public boolean isDefaultRightToLeft() {
					return false;
				}

				@Override
				public FormattedCharSequence getVisualOrder(FormattedText text) {
					return vanilla.getVisualOrder(text);
				}
			});
			long start = System.nanoTime();
			assertTrue(ComponentText.tooLarge(outer));
			assertTrue(System.nanoTime() - start < 2_000_000_000L, "estimated without rendering");
		} finally {
			Language.inject(vanilla);
		}
	}

	@Test
	void cacheVersionIsNewerThanReplayMcps() {
		assertTrue(ReplayAnalyzer.VERSION >= ReplayAnalysis.version(8), "caches before version 8 describe ReplayMod recordings");
	}

	private static Component bomb() {
		Component c = Component.translatable("");
		for (int i = 0; i < 40; i++) {
			c = Component.translatable("%1$s%1$s", c);
		}
		return c;
	}

	/** ClientboundPlayerChatPacket by hand: its chat type is a registry reference, which the test registries lack. */
	private static void playerChat(RegistryFriendlyByteBuf buf, String body, Optional<Component> unsigned, Component sender,
								   Optional<Component> target) {
		buf.writeVarInt(0);
		buf.writeUUID(STEVE);
		buf.writeVarInt(0);
		buf.writeBoolean(false);
		buf.writeUtf(body);
		buf.writeLong(0);
		buf.writeLong(0);
		LastSeenMessages.Packed.STREAM_CODEC.encode(buf, LastSeenMessages.Packed.EMPTY);
		ComponentSerialization.OPTIONAL_STREAM_CODEC.encode(buf, unsigned);
		FilterMask.STREAM_CODEC.encode(buf, FilterMask.PASS_THROUGH);
		buf.writeVarInt(1);
		ComponentSerialization.STREAM_CODEC.encode(buf, sender);
		ComponentSerialization.OPTIONAL_STREAM_CODEC.encode(buf, target);
	}

	@Test
	void renderedTextIsChecked() throws Exception {
		Component steve = Component.literal("Steve");
		FlashbackTestWriter safe = new FlashbackTestWriter();
		FlashbackTestWriter.Segment s = start(safe);
		s.ticks(2).game(systemChat(Component.literal("hello"), true));
		s.ticks(2).game(game("player_chat", buf -> playerChat(buf, "hi", Optional.empty(), steve, Optional.empty())));
		s.ticks(2).game(game("disguised_chat", buf -> {
			ComponentSerialization.STREAM_CODEC.encode(buf, Component.literal("psst"));
			buf.writeVarInt(1);
			ComponentSerialization.STREAM_CODEC.encode(buf, steve);
			ComponentSerialization.OPTIONAL_STREAM_CODEC.encode(buf, Optional.of(Component.literal("Alex")));
		}));
		s.ticks(2).game(game("set_title_text", buf -> ComponentSerialization.STREAM_CODEC.encode(buf, Component.literal("Round 1"))));
		s.ticks(2).game(game("boss_event", buf -> {
			buf.writeUUID(STEVE);
			buf.writeVarInt(0);
			ComponentSerialization.STREAM_CODEC.encode(buf, Component.literal("Dragon"));
			buf.writeFloat(1);
			buf.writeVarInt(0);
			buf.writeVarInt(0);
			buf.writeByte(0);
		}));
		s.ticks(1);
		ReplayAnalysis a = decode(safe);
		assertEquals(0, a.unsafeTextPackets, a.decodeErrors.toString());
		assertEquals(Map.of(), a.decodeErrors);
		assertEquals(List.of("chat", "chat"), a.events.stream().map(e -> e.type).filter("chat"::equals).toList());

		FlashbackTestWriter unsafe = new FlashbackTestWriter();
		FlashbackTestWriter.Segment u = start(unsafe);
		// Action bar: not a chat event, but rendered every frame.
		u.ticks(2).game(systemChat(bomb(), true));
		u.ticks(2).game(game("player_chat", buf -> playerChat(buf, "hi", Optional.of(bomb()), steve, Optional.empty())));
		u.ticks(2).game(game("player_chat", buf -> playerChat(buf, "hi", Optional.empty(), steve, Optional.of(bomb()))));
		u.ticks(2).game(game("disguised_chat", buf -> {
			ComponentSerialization.STREAM_CODEC.encode(buf, Component.literal("psst"));
			buf.writeVarInt(1);
			ComponentSerialization.STREAM_CODEC.encode(buf, bomb());
			ComponentSerialization.OPTIONAL_STREAM_CODEC.encode(buf, Optional.empty());
		}));
		u.ticks(2);
		for (String title : List.of("set_title_text", "set_subtitle_text", "set_action_bar_text")) {
			u.game(game(title, buf -> ComponentSerialization.STREAM_CODEC.encode(buf, bomb())));
		}
		u.ticks(2).game(game("tab_list", buf -> {
			ComponentSerialization.STREAM_CODEC.encode(buf, Component.empty());
			ComponentSerialization.STREAM_CODEC.encode(buf, bomb());
		}));
		u.ticks(2).game(game("boss_event", buf -> {
			buf.writeUUID(STEVE);
			buf.writeVarInt(3);
			ComponentSerialization.STREAM_CODEC.encode(buf, bomb());
		}));
		u.ticks(2).game(game("player_info_update", buf -> {
			buf.writeEnumSet(EnumSet.of(ClientboundPlayerInfoUpdatePacket.Action.UPDATE_DISPLAY_NAME), ClientboundPlayerInfoUpdatePacket.Action.class);
			buf.writeVarInt(1);
			buf.writeUUID(STEVE);
			buf.writeBoolean(true);
			ComponentSerialization.STREAM_CODEC.encode(buf, bomb());
		}));
		// An inline chat type is not decoded: unsafe.
		u.ticks(2).game(game("disguised_chat", buf -> {
			ComponentSerialization.STREAM_CODEC.encode(buf, Component.literal("psst"));
			buf.writeVarInt(0);
		}));
		u.ticks(1);
		long start = System.nanoTime();
		ReplayAnalysis b = decode(unsafe);
		assertTrue(System.nanoTime() - start < 5_000_000_000L, "estimated without rendering");
		assertEquals(11, b.unsafeTextPackets);
		assertEquals(100, b.firstUnsafeTextMs);
	}

	/** About 905,000 parts plus characters once rendered, about 5 KB in a packet: just under the limit. */
	private static Component heavy() {
		return Component.translatableWithFallback("flashbackmcp.test.unknown", "%1$s".repeat(1000), Component.literal("a".repeat(900)));
	}

	@Test
	void muchTextWithinOneSecondIsUnsafe() throws Exception {
		assertTrue(ComponentText.cost(heavy(), new IdentityHashMap<>()) < ComponentText.BUDGET, "each one alone is allowed");
		FlashbackTestWriter burst = new FlashbackTestWriter();
		FlashbackTestWriter.Segment b = start(burst).ticks(40);
		FlashbackTestWriter spread = new FlashbackTestWriter();
		FlashbackTestWriter.Segment s = start(spread).ticks(40);
		for (int i = 0; i < 9; i++) {
			b.game(systemChat(heavy(), false));
			s.game(systemChat(heavy(), false)).ticks(20);
		}
		b.ticks(1);
		ReplayAnalysis a = decode(burst);
		assertEquals(1, a.unsafeTextPackets, "nine at once are too much for one second");
		assertEquals(2000, a.firstUnsafeTextMs);
		assertEquals(0, decode(spread).unsafeTextPackets, "one per second is fine");
	}

	@Test
	void decodesRecordingPlayerUuidMinecartMovesAndEntityCustomName() throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		UUID cartUuid = UUID.fromString("00000000-0000-0000-0000-000000000050");
		UUID puckUuid = UUID.fromString("00000000-0000-0000-0000-000000000051");
		int optionalComponentId = net.minecraft.network.syncher.EntityDataSerializers.getSerializedId(
				net.minecraft.network.syncher.EntityDataSerializers.OPTIONAL_COMPONENT);
		FlashbackTestWriter.Segment s = start(writer);
		s.game(addEntity(50, cartUuid, EntityTypes.MINECART, 0, 64, 0));
		s.game(addEntity(51, puckUuid, EntityTypes.SLIME, 10, 64, 10));
		s.game(game("set_entity_data", buf -> {
			buf.writeVarInt(51);
			buf.writeByte(2); // Entity.DATA_CUSTOM_NAME
			buf.writeVarInt(optionalComponentId);
			buf.writeBoolean(true);
			ComponentSerialization.STREAM_CODEC.encode(buf, Component.literal("Sulfur Cube"));
			buf.writeByte(0xFF);
		}));
		s.ticks(5);
		s.action(MOVE_ENTITIES, move("minecraft:overworld",
				new double[]{50, 5, 64, 0},
				new double[]{51, 14, 64, 10}));
		s.ticks(5);
		s.action(MOVE_ENTITIES, move("minecraft:overworld",
				new double[]{50, 12, 64, 0},
				new double[]{51, 18, 64, 12}));
		s.ticks(1);

		ReplayAnalysis a = decode(writer);
		assertEquals(STEVE.toString(), a.recordingPlayerUuid);
		assertEquals(0, a.unsafeTextPackets);
		assertEquals(Map.of(), a.decodeErrors);
		ReplayAnalysis.EntityTrack cart = a.entityPaths.stream()
				.filter(t -> cartUuid.toString().equals(t.uuid)).findFirst().orElseThrow();
		assertEquals("minecraft:minecart", cart.type);
		assertEquals(12.0, cart.movedBlocks, 0.01);
		assertEquals(3, cart.samples.size());

		ReplayAnalysis.EntityTrack puck = a.entityPaths.stream()
				.filter(t -> puckUuid.toString().equals(t.uuid)).findFirst().orElseThrow();
		assertEquals("minecraft:slime", puck.type);
		assertEquals("Sulfur Cube", puck.name);
		assertTrue(puck.movedBlocks > 8.0);
	}
}
