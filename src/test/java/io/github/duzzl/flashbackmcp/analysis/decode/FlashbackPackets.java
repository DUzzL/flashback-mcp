package io.github.duzzl.flashbackmcp.analysis.decode;

import com.mojang.authlib.GameProfile;
import io.github.duzzl.flashbackmcp.analysis.reader.FlashbackReader;
import io.github.duzzl.replaycore.analysis.EventCollector;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.RegistrySynchronization;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.configuration.ClientboundRegistryDataPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Payloads of Flashback actions for tests: vanilla packets written with Minecraft's own codecs (or Minecraft's exact
 * field layout where a packet cannot be constructed outside a server), and synthetic Flashback action payloads.
 * Call {@link McTestBootstrap#init()} first.
 */
public final class FlashbackPackets {
	private FlashbackPackets() {
	}

	private static RegistryAccess registries() {
		McTestBootstrap.init();
		return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
	}

	private static byte[] bytes(FriendlyByteBuf buf) {
		byte[] data = new byte[buf.readableBytes()];
		buf.readBytes(data);
		return data;
	}

	/** A clientbound play packet: VarInt id + body. */
	public static byte[] game(String name, Consumer<RegistryFriendlyByteBuf> body) {
		RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries());
		int id = RecordingDecoder.ProtocolTable.get().play(name);
		if (id < 0) {
			throw new IllegalArgumentException("No play packet " + name);
		}
		buf.writeVarInt(id);
		body.accept(buf);
		return bytes(buf);
	}

	/** A clientbound configuration packet: VarInt id + body. */
	public static byte[] configuration(String name, Consumer<RegistryFriendlyByteBuf> body) {
		RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries());
		int id = RecordingDecoder.ProtocolTable.get().configuration(name);
		if (id < 0) {
			throw new IllegalArgumentException("No configuration packet " + name);
		}
		buf.writeVarInt(id);
		body.accept(buf);
		return bytes(buf);
	}

	/** Any Flashback action payload. */
	public static byte[] payload(Consumer<RegistryFriendlyByteBuf> body) {
		RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries());
		body.accept(buf);
		return bytes(buf);
	}

	/** registry_data of the damage types with the given entries (network ID = position). */
	public static byte[] damageTypes(String... names) {
		List<RegistrySynchronization.PackedRegistryEntry> entries = new ArrayList<>();
		for (String name : names) {
			entries.add(new RegistrySynchronization.PackedRegistryEntry(Identifier.parse(name), Optional.empty()));
		}
		return configuration("registry_data", buf -> ClientboundRegistryDataPacket.STREAM_CODEC.encode(buf,
				new ClientboundRegistryDataPacket(Registries.DAMAGE_TYPE, entries)));
	}

	/** ClientboundLoginPacket in its field order (its spawn info references a dimension type the test registries lack). */
	public static byte[] login(int playerId, String dimension) {
		return game("login", buf -> {
			buf.writeInt(playerId);
			buf.writeBoolean(false);
			buf.writeVarInt(1);
			buf.writeIdentifier(Identifier.parse(dimension));
			buf.writeVarInt(20);
			buf.writeVarInt(10);
			buf.writeVarInt(10);
			buf.writeBoolean(false);
			buf.writeBoolean(true);
			buf.writeBoolean(false);
			spawnInfo(buf, dimension);
			buf.writeBoolean(false);
			buf.writeBoolean(false);
		});
	}

	/** ClientboundRespawnPacket: spawn info and the data-to-keep byte. */
	public static byte[] respawn(String dimension) {
		return game("respawn", buf -> {
			spawnInfo(buf, dimension);
			buf.writeByte(0);
		});
	}

	/**
	 * CommonPlayerSpawnInfo: dimension type ID and dimension (the decoder reads only these two), then game mode, previous
	 * game mode, flat, no death location, portal cooldown and sea level.
	 */
	private static void spawnInfo(FriendlyByteBuf buf, String dimension) {
		buf.writeVarInt(0);
		buf.writeIdentifier(Identifier.parse(dimension));
		buf.writeByte(0);
		buf.writeByte(-1);
		buf.writeBoolean(false);
		buf.writeBoolean(false);
		buf.writeVarInt(0);
		buf.writeVarInt(63);
	}

	/** create_local_player: UUID, x, y, z, pitch, yaw, head yaw, velocity, game profile, game mode. */
	public static byte[] localPlayer(UUID uuid, String name, double x, double y, double z) {
		return payload(buf -> {
			buf.writeUUID(uuid);
			buf.writeDouble(x);
			buf.writeDouble(y);
			buf.writeDouble(z);
			buf.writeFloat(10);
			buf.writeFloat(90);
			buf.writeFloat(90);
			buf.writeDouble(0);
			buf.writeDouble(-0.08);
			buf.writeDouble(0);
			ByteBufCodecs.GAME_PROFILE.encode(buf, new GameProfile(uuid, name));
			buf.writeVarInt(0);
		});
	}

	/** move_entities with one level and the given entities, each {id, x, y, z}. */
	public static byte[] move(String dimension, double[]... entities) {
		return payload(buf -> {
			buf.writeVarInt(1);
			buf.writeIdentifier(Identifier.parse(dimension));
			buf.writeVarInt(entities.length);
			for (double[] entity : entities) {
				buf.writeVarInt((int) entity[0]);
				buf.writeDouble(entity[1]);
				buf.writeDouble(entity[2]);
				buf.writeDouble(entity[3]);
				buf.writeFloat(45);
				buf.writeFloat(5);
				buf.writeFloat(45);
				buf.writeBoolean(true);
			}
		});
	}

	/** accurate_player_position_optional: entity ID and samples {x, y, z}. */
	public static byte[] accurate(int entity, double[]... samples) {
		return payload(buf -> {
			buf.writeVarInt(entity);
			buf.writeVarInt(samples.length);
			for (double[] sample : samples) {
				buf.writeDouble(sample[0]);
				buf.writeDouble(sample[1]);
				buf.writeDouble(sample[2]);
				buf.writeFloat(0);
				buf.writeFloat(0);
			}
		});
	}

	/** pov_changes_optional: the player's UUID and game packets, each with a VarInt size. */
	public static byte[] pov(UUID player, byte[]... packets) {
		return payload(buf -> {
			buf.writeUUID(player);
			buf.writeVarInt(packets.length);
			for (byte[] packet : packets) {
				buf.writeVarInt(packet.length);
				buf.writeBytes(packet);
			}
		});
	}

	/** ClientboundAddEntityPacket in its field order. */
	public static byte[] addEntity(int id, UUID uuid, EntityType<?> type, double x, double y, double z) {
		return game("add_entity", buf -> {
			buf.writeVarInt(id);
			buf.writeUUID(uuid);
			buf.writeVarInt(BuiltInRegistries.ENTITY_TYPE.getId(type));
			buf.writeDouble(x);
			buf.writeDouble(y);
			buf.writeDouble(z);
			Vec3.LP_STREAM_CODEC.encode(buf, Vec3.ZERO);
			buf.writeByte(0);
			buf.writeByte(0);
			buf.writeByte(0);
			buf.writeVarInt(0);
		});
	}

	/** damage_event: victim, damage type ID (from registry_data), cause + 1, direct cause + 1, no source position. */
	public static byte[] damage(int victim, int typeId, int cause) {
		return game("damage_event", buf -> {
			buf.writeVarInt(victim);
			buf.writeVarInt(typeId);
			buf.writeVarInt(cause + 1);
			buf.writeVarInt(cause + 1);
			buf.writeBoolean(false);
		});
	}

	/** entity_event with the death status (3). */
	public static byte[] death(int entity) {
		return game("entity_event", buf -> {
			buf.writeInt(entity);
			buf.writeByte(3);
		});
	}

	public static byte[] systemChat(Component content, boolean overlay) {
		return game("system_chat", buf -> ClientboundSystemChatPacket.STREAM_CODEC.encode(buf, new ClientboundSystemChatPacket(content, overlay)));
	}

	/** set_health: health, food, saturation. */
	public static byte[] health(float health) {
		return game("set_health", buf -> {
			buf.writeFloat(health);
			buf.writeVarInt(20);
			buf.writeFloat(5);
		});
	}

	/** Runs the reader and the decoder over a replay archive, like the analyzer but without its checks and cache. */
	public static ReplayAnalysis analyze(Path replay) throws Exception {
		McTestBootstrap.init();
		EventCollector collector = new EventCollector(0.5, 16, 30, EventCollector.Limits.DEFAULT);
		RecordingDecoder decoder = new RecordingDecoder(collector);
		try (FlashbackReader reader = FlashbackReader.open(replay)) {
			reader.read(decoder, p -> { }, () -> false);
			reader.problems().forEach((kind, count) -> collector.decodeError("reader:" + kind));
			ReplayAnalysis analysis = collector.finish(reader.totalTicks() * 50, "26.4", SharedConstants.getProtocolVersion(), decoder.packetCount(), "key");
			analysis.resourcePackPushes = decoder.resourcePackPushes();
			analysis.firstResourcePackPushMs = decoder.firstResourcePackPushMs();
			analysis.unsafeCustomPayloads = decoder.unsafeCustomPayloads();
			analysis.firstUnsafeCustomPayloadMs = decoder.firstUnsafeCustomPayloadMs();
			analysis.unplayableActions = decoder.unplayableActions();
			analysis.firstUnplayableActionMs = decoder.firstUnplayableActionMs();
			analysis.firstUnplayableReason = decoder.firstUnplayableReason();
			analysis.invalidChunkCaches = reader.chunkCacheErrors();
			analysis.firstChunkCacheError = reader.firstChunkCacheError();
			return analysis;
		}
	}
}
