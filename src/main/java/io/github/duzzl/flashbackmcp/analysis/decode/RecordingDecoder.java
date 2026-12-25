package io.github.duzzl.flashbackmcp.analysis.decode;

import io.github.duzzl.flashbackmcp.analysis.reader.ActionRecord;
import io.github.duzzl.flashbackmcp.analysis.reader.ChunkCache;
import io.github.duzzl.flashbackmcp.analysis.reader.ReplayVisitor;
import io.github.duzzl.replaycore.analysis.EventCollector;
import io.netty.buffer.Unpooled;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CollectionTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.chat.FilterMask;
import net.minecraft.network.chat.LastSeenMessages;
import net.minecraft.network.chat.RemoteChatSession;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.chat.numbers.BlankFormat;
import net.minecraft.network.chat.numbers.FixedFormat;
import net.minecraft.network.chat.numbers.NumberFormatType;
import net.minecraft.network.chat.numbers.StyledFormat;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.configuration.ConfigurationProtocols;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSoundEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundTakeItemEntityPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.syncher.EntityDataSerializer;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.ai.attributes.DefaultAttributes;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Decodes the actions of a Flashback replay (delivered by {@link io.github.duzzl.flashbackmcp.analysis.reader.FlashbackReader})
 * with Minecraft's own packet codecs and feeds an {@link EventCollector}. Only packets of interest are decoded;
 * everything else is skipped by ID. Times are replay ticks times 50 ms.
 * <p>
 * {@code game_packet} actions are clientbound play packets and {@code configuration_packet} actions clientbound
 * configuration packets (VarInt id + body). The Flashback actions {@code create_local_player}, {@code move_entities},
 * {@code accurate_player_position_optional} and {@code pov_changes_optional} are read field by field.
 * Differences to a network recording: player chat arrives as system chat
 * (the chat decoration is baked in, there is no sender UUID), positions come from {@code move_entities} (absolute),
 * the recording player's health only from {@code pov_changes_optional}, and chunk unloads are not recorded.
 * <p>
 * Packets whose codecs reference data-driven registries (damage types, dimension types, chat types) are read field by
 * field up to what we need; their registry IDs are resolved from the replay's own {@code registry_data} (the network
 * IDs are the entry order). Static registries come from the running game ({@code customNamespacesForRegistries} in
 * the metadata tells whether the recording had modded entries). Needs a bootstrapped Minecraft (always true in the
 * client, see tests for setup).
 * <p>
 * Actions that sequential playback does not apply (snapshots of later segments, applied only when seeking) are only
 * checked for text that is unsafe to render; they produce no events.
 */
public final class RecordingDecoder implements ReplayVisitor {
	/** Entries kept of the damage type registry (vanilla has about 50). */
	static final int MAX_REGISTRY_ENTRIES = 10_000;
	/** NBT bytes of one registry_data record of damage types at most. */
	static final long MAX_REGISTRY_NBT_BYTES = 2L * 1024 * 1024;
	/** NBT bytes of one non-damage-type registry_data record validated at most. */
	static final long MAX_OTHER_REGISTRY_NBT_BYTES = 16L * 1024 * 1024;
	/** Work of all components of one action: tags weighted by how often vanilla's decoder visits them, plus string chars. */
	static final long MAX_ACTION_DECODE_WORK = 8 * ComponentText.BUDGET;
	/** Maximum nesting depth accepted before invoking vanilla's component codec. */
	static final int MAX_COMPONENT_DEPTH = 128;
	/** Maximum NBT bytes accepted for a single component, dialog, or styled number format. */
	private static final long MAX_COMPONENT_NBT_BYTES = 2L * 1024 * 1024;
	/** Maximum nesting depth of item containers/bundles validated in set_entity_data / container_set_slot. */
	private static final int MAX_ITEM_NESTING_DEPTH = 4;
	/** Maximum slot index entries allowed in flashback:set_pov_screen container payloads. */
	private static final int MAX_POV_SLOTS = 1024;
	/** Blocks in one chunk section. */
	private static final int SECTION_BLOCKS = 4096;
	/** Entity status for the death animation of living entities (net.minecraft.world.entity.EntityEvent.DEATH). */
	private static final byte DEATH_EVENT = 3;
	/** Bytes of one entity in move_entities: VarInt id (at least 1), 3 doubles, 3 floats, a boolean. */
	private static final int MOVE_ENTRY_MIN_BYTES = 1 + 24 + 12 + 1;
	/** Bytes of one sample in accurate_player_position_optional: 3 doubles, 2 floats. */
	private static final int ACCURATE_SAMPLE_BYTES = 24 + 8;
	private static final String DAMAGE_TYPES = Registries.DAMAGE_TYPE.identifier().toString();
	private static final String PLAYER_TYPE = "minecraft:player";
	/** Play packets whose text the game renders; they are checked in every action, also in snapshots only seeking applies. */
	private static final Set<String> TEXT_PACKETS = Set.of("player_info_update", "player_combat_kill", "system_chat", "player_chat",
			"disguised_chat", "set_action_bar_text", "set_title_text", "set_subtitle_text", "tab_list", "boss_event",
			"set_entity_data", "set_player_team", "set_objective", "set_score");
	/** Configuration packets whose ReplayConfigurationPacketHandler method throws UnsupportedPacketException (Flashback 0.50.0). */
	private static final Set<String> UNSUPPORTED_CONFIG_PACKETS = Set.of(
			"finish_configuration", "keep_alive", "ping", "disconnect", "store_cookie",
			"transfer", "custom_report_details", "server_links", "cookie_request");
	/** Play packets whose ReplayGamePacketHandler method throws UnsupportedPacketException (Flashback 0.50.0). */
	private static final Set<String> UNSUPPORTED_PLAY_PACKETS = Set.of(
			"award_stats", "recipe_book_add", "recipe_book_remove", "recipe_book_settings",
			"open_sign_editor", "player_chat", "delete_chat", "move_minecart_along_track",
			"container_close", "container_set_content", "mount_screen_open", "container_set_data",
			"forget_level_chunk", "move_entity_pos", "move_entity_pos_rot", "move_entity_rot",
			"player_position", "player_abilities", "ticking_state", "ticking_step",
			"player_combat_end", "player_combat_enter", "player_combat_kill", "set_camera",
			"set_cursor_item", "cooldown", "update_advancements", "select_advancements_tab",
			"place_ghost_recipe", "commands", "command_suggestions", "update_recipes",
			"tag_query", "open_book", "open_screen", "merchant_offers",
			"set_chunk_cache_radius", "set_simulation_distance", "set_chunk_cache_center",
			"block_changed_ack", "custom_chat_completions", "start_configuration",
			"chunk_batch_start", "chunk_batch_finished", "debug_sample", "keep_alive",
			"ping", "disconnect", "store_cookie", "transfer", "custom_report_details",
			"server_links", "cookie_request", "pong_response", "test_instance_block_status");
	/**
	 * Play packets that ReplayGamePacketHandler rejects but PovPlayerState.applyChanges handles directly inside
	 * pov_changes_optional (never dispatched to ReplayGamePacketHandler).
	 */
	private static final Set<String> ALLOWED_POV_UNSUPPORTED_PACKETS = Set.of(
			"container_set_content", "container_set_data", "set_cursor_item");
	private static final Set<String> ALLOWED_POV_FLASHBACK_PAYLOADS = Set.of(
			"set_pov_container", "set_pov_screen", "set_pov_mouse_offset");
	/** Dynamic-registry entity data serializers whose wire format is a single VarInt registry ID (no inline NBT). */
	private static final Set<EntityDataSerializer<?>> DYNAMIC_VARINT_SERIALIZERS = Set.of(
			EntityDataSerializers.CAT_VARIANT, EntityDataSerializers.CAT_SOUND_VARIANT,
			EntityDataSerializers.CHICKEN_VARIANT, EntityDataSerializers.CHICKEN_SOUND_VARIANT,
			EntityDataSerializers.COW_VARIANT, EntityDataSerializers.COW_SOUND_VARIANT,
			EntityDataSerializers.WOLF_VARIANT, EntityDataSerializers.WOLF_SOUND_VARIANT,
			EntityDataSerializers.FROG_VARIANT,
			EntityDataSerializers.PIG_VARIANT, EntityDataSerializers.PIG_SOUND_VARIANT,
			EntityDataSerializers.ZOMBIE_NAUTILUS_VARIANT);
	/** Translation keys of chat messages; with Flashback, player chat arrives as system chat with these. Args: sender, message. */
	private static final Set<String> CHAT_KEYS = Set.of("chat.type.text", "chat.type.emote", "chat.type.announcement");
	/** Team chat: team name, sender, message. */
	private static final Set<String> TEAM_CHAT_KEYS = Set.of("chat.type.team.text", "chat.type.team.sent");

	private final ProtocolTable ids = ProtocolTable.get();
	private final RegistryAccess registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
	private final EventCollector collector;
	private final Map<String, List<String>> dynamicRegistries = new HashMap<>();
	/** Entity ID of the recording player (from the latest login packet), or -1. */
	private int ownEntityId = -1;
	/** UUID of the recording player (from create_local_player), or null. */
	private String ownUuid;
	private int packetCount;
	private long chunkReferences;
	/** True while decoding an action sequential playback does not apply: only text is checked. */
	private boolean checkOnly;
	private boolean inPovChanges;
	private long decodeWorkLeft;
	private BooleanSupplier cancelled = () -> false;
	private int resourcePackPushes;
	private Integer firstResourcePackPushMs;
	private int unsafeCustomPayloads;
	private Integer firstUnsafeCustomPayloadMs;
	private int unplayableActions;
	private Integer firstUnplayableActionMs;
	private String firstUnplayableReason;

	/** Raised when cancellation fires inside component decode-work checking or registry validation. */
	public static final class DecodeCancelledException extends RuntimeException {
		DecodeCancelledException() {
			super("Analysis cancelled");
		}
	}

	public RecordingDecoder(EventCollector collector) {
		this.collector = collector;
	}

	/** Packet ID of {@code level_chunk_with_light} in the running game's clientbound play protocol. */
	public static int levelChunkPacketId() {
		return ProtocolTable.get().play("level_chunk_with_light");
	}

	/** Actions decoded that sequential playback applies. */
	public int packetCount() {
		return packetCount;
	}

	/** level_chunk_cached actions in the played state. */
	public long chunkReferences() {
		return chunkReferences;
	}

	/** Optional cancellation check polled inside expensive validation loops (e.g. component NBT decode-work walks). */
	public void setCancelled(BooleanSupplier cancelled) {
		this.cancelled = cancelled != null ? cancelled : () -> false;
	}

	public int resourcePackPushes() {
		return resourcePackPushes;
	}

	public Integer firstResourcePackPushMs() {
		return firstResourcePackPushMs;
	}

	public int unsafeCustomPayloads() {
		return unsafeCustomPayloads;
	}

	public Integer firstUnsafeCustomPayloadMs() {
		return firstUnsafeCustomPayloadMs;
	}

	public int unplayableActions() {
		return unplayableActions;
	}

	public Integer firstUnplayableActionMs() {
		return firstUnplayableActionMs;
	}

	public String firstUnplayableReason() {
		return firstUnplayableReason;
	}

	private void resourcePackPush(int timeMs) {
		resourcePackPushes++;
		if (firstResourcePackPushMs == null || timeMs < firstResourcePackPushMs) {
			firstResourcePackPushMs = timeMs;
		}
	}

	private void unsafeCustomPayload(int timeMs) {
		unsafeCustomPayloads++;
		if (firstUnsafeCustomPayloadMs == null || timeMs < firstUnsafeCustomPayloadMs) {
			firstUnsafeCustomPayloadMs = timeMs;
		}
	}

	private void unplayableAction(int timeMs, String reason) {
		unplayableActions++;
		if (firstUnplayableActionMs == null || timeMs < firstUnplayableActionMs) {
			firstUnplayableActionMs = timeMs;
			firstUnplayableReason = reason;
		}
	}

	@Override
	public void stateReset(int tick, ResetReason reason) {
		// The burst that follows brings new registries, a login (with the player's entity ID) and a new local player.
		dynamicRegistries.clear();
		ownEntityId = -1;
		ownUuid = null;
		collector.resetEntities(tick * 50);
	}

	@Override
	public void action(ActionRecord record) {
		decodeWorkLeft = MAX_ACTION_DECODE_WORK;
		inPovChanges = false;
		checkOnly = !record.played();
		if (!checkOnly) {
			packetCount++;
		}
		int time = record.timeMs();
		FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(record.payload()));
		switch (record.type()) {
			case GAME_PACKET -> {
				if (buf.readableBytes() > 0) {
					int id;
					try {
						id = buf.readVarInt();
					} catch (RuntimeException e) {
						collector.decodeError("game_packet");
						return;
					}
					play(time, id, buf);
				}
			}
			case CONFIGURATION_PACKET -> configuration(time, buf);
			case CREATE_LOCAL_PLAYER -> guardedAction(time, "create_local_player", "create_local_player_invalid",
					buf, () -> createLocalPlayer(time, buf));
			case MOVE_ENTITIES -> guardedAction(time, "move_entities", "move_entities_invalid",
					buf, () -> moveEntities(time, buf));
			case ACCURATE_PLAYER_POSITION -> guardedAction(time, "accurate_player_position", "accurate_player_position_invalid",
					buf, () -> accuratePosition(time, buf));
			case POV_CHANGES -> guardedAction(time, "pov_changes", "pov_changes_invalid",
					buf, () -> povChanges(time, buf));
			case LEVEL_CHUNK_CACHED -> {
				if (!checkOnly) {
					guarded("level_chunk_cached", () -> {
						if (!ChunkCache.validIndex(buf.readVarInt())) {
							throw new IllegalArgumentException("chunk cache index out of range");
						}
						chunkReferences++;
					});
				}
			}
			default -> {
				// not of interest
			}
		}
	}

	private void play(int time, int id, FriendlyByteBuf buf) {
		String name = ids.playName(id);
		if (name == null) {
			unplayableAction(time, "game_packet_unknown");
			return;
		}
		if ("resource_pack_push".equals(name)) {
			resourcePackPush(time);
			return;
		}
		if ("custom_payload".equals(name)) {
			checkPlayCustomPayload(time, buf, inPovChanges);
			return;
		}
		if (inPovChanges && "container_set_data".equals(name)) {
			try {
				buf.readContainerId();
				int propertyId = buf.readShort();
				buf.readShort();
				if (propertyId < 0) {
					unplayableAction(time, "pov_container_negative_id");
				}
				checkTrailing(time, buf);
			} catch (RuntimeException e) {
				unplayableAction(time, "pov_changes_invalid");
			}
			return;
		}
		if (inPovChanges && "container_set_slot".equals(name)) {
			try {
				RegistryFriendlyByteBuf regBuf = registryBuf(buf);
				regBuf.readContainerId();
				regBuf.readVarInt();
				int slot = regBuf.readShort();
				if (slot < 0) {
					unplayableAction(time, "pov_container_negative_slot");
				}
				checkEntityDataItemStack(time, regBuf, 0);
				checkTrailing(time, regBuf);
			} catch (DecodeCancelledException e) {
				throw e;
			} catch (RuntimeException e) {
				collector.unsafeText(time, "pov_container_invalid");
				unplayableAction(time, "pov_changes_invalid");
			}
			return;
		}
		if (UNSUPPORTED_PLAY_PACKETS.contains(name) && !(inPovChanges && ALLOWED_POV_UNSUPPORTED_PACKETS.contains(name))) {
			unplayableAction(time, "game_packet_unsupported");
		}
		if (checkOnly && !TEXT_PACKETS.contains(name)) {
			return;
		}
		switch (name) {
			case "login" -> guarded(name, () -> login(time, buf));
			case "respawn" -> guarded(name, () -> spawnInfo(time, buf));
			case "add_entity" -> guarded(name, () -> {
				addEntity(time, registryBuf(buf));
				checkTrailing(time, buf);
			});
			case "teleport_entity" -> guarded(name, () -> {
				teleport(time, buf);
				checkTrailing(time, buf);
			});
			case "entity_position_sync" -> guarded(name, () -> {
				ClientboundEntityPositionSyncPacket packet = ClientboundEntityPositionSyncPacket.STREAM_CODEC.decode(buf);
				checkTrailing(time, buf);
				Vec3 end = packet.position().endPosition();
				collector.move(time, packet.id(), end.x, end.y, end.z);
			});
			case "remove_entities" -> guarded(name, () -> {
				ClientboundRemoveEntitiesPacket packet = ClientboundRemoveEntitiesPacket.STREAM_CODEC.decode(buf);
				checkTrailing(time, buf);
				packet.entityIds().forEach(entity -> collector.remove(time, entity));
			});
			case "player_info_update" -> textPacket(time, name, () -> {
				playerInfo(time, registryBuf(buf));
				checkTrailing(time, buf);
			});
			case "damage_event" -> guarded(name, () -> {
				int victim = buf.readVarInt();
				int typeId = buf.readVarInt();
				int cause = buf.readVarInt() - 1;
				collector.damage(time, victim, dynamicName(DAMAGE_TYPES, typeId), cause);
			});
			case "entity_event" -> guarded(name, () -> {
				int entity = buf.readInt();
				byte event = buf.readByte();
				checkTrailing(time, buf);
				if (event == DEATH_EVENT) {
					collector.entityEvent(time, entity, event);
				}
			});
			case "player_combat_kill" -> textPacket(time, name, () -> {
				// Same fields as ClientboundPlayerCombatKillPacket, with the size-limited component codec. Flashback does
				// not record this packet; a replay that has it is checked all the same.
				RegistryFriendlyByteBuf regBuf = registryBuf(buf);
				int playerId = regBuf.readVarInt();
				Component message = shown(time, component(regBuf));
				checkTrailing(time, regBuf);
				if (!checkOnly) {
					collector.recordingPlayerDeath(time, playerId, ComponentText.plain(message));
				}
			});
			case "set_health" -> guarded(name, () -> {
				health(time, buf);
				checkTrailing(time, buf);
			});
			case "explode" -> guarded(name, () -> collector.explosion(time, buf.readDouble(), buf.readDouble(), buf.readDouble()));
			case "sound" -> guarded(name, () -> {
				ClientboundSoundPacket packet = ClientboundSoundPacket.STREAM_CODEC.decode(registryBuf(buf));
				checkTrailing(time, buf);
				collector.soundAt(time, soundId(packet.getSound()), packet.getX(), packet.getY(), packet.getZ(), packet.getVolume(), packet.getPitch());
			});
			case "sound_entity" -> guarded(name, () -> {
				ClientboundSoundEntityPacket packet = ClientboundSoundEntityPacket.STREAM_CODEC.decode(registryBuf(buf));
				checkTrailing(time, buf);
				collector.entitySound(time, soundId(packet.getSound()), packet.getId(), packet.getVolume(), packet.getPitch());
			});
			case "system_chat" -> textPacket(time, name, () -> {
				// Same fields as ClientboundSystemChatPacket, with the size-limited component codec. Action bar
				// messages (overlay) are checked too: the game renders them as well.
				RegistryFriendlyByteBuf regBuf = registryBuf(buf);
				Component content = shown(time, component(regBuf));
				boolean overlay = regBuf.readBoolean();
				checkTrailing(time, regBuf);
				if (!overlay && !checkOnly) {
					systemMessage(time, content);
				}
			});
			case "player_chat" -> textPacket(time, name, () -> {
				// Same fields as ClientboundPlayerChatPacket, with the size-limited component codec. Flashback records
				// player chat as system chat; a replay that has this packet is decoded all the same.
				RegistryFriendlyByteBuf regBuf = registryBuf(buf);
				regBuf.readVarInt();
				String sender = regBuf.readUUID().toString();
				regBuf.readVarInt();
				if (regBuf.readBoolean()) {
					regBuf.skipBytes(256);
				}
				String body = regBuf.readUtf(256);
				regBuf.readLong();
				regBuf.readLong();
				LastSeenMessages.Packed.STREAM_CODEC.decode(regBuf);
				optionalComponent(regBuf).ifPresent(unsigned -> shown(time, unsigned));
				FilterMask.STREAM_CODEC.decode(regBuf);
				boundChatType(time, regBuf);
				checkTrailing(time, regBuf);
				if (!checkOnly) {
					collector.playerChat(time, sender, body);
				}
			});
			case "disguised_chat" -> textPacket(time, name, () -> {
				RegistryFriendlyByteBuf regBuf = registryBuf(buf);
				Component message = shown(time, component(regBuf));
				Component sender = boundChatType(time, regBuf);
				checkTrailing(time, regBuf);
				if (!checkOnly) {
					collector.namedChat(time, ComponentText.plain(sender), ComponentText.plain(message));
				}
			});
			case "set_action_bar_text", "set_title_text", "set_subtitle_text" -> textPacket(time, name, () -> {
				RegistryFriendlyByteBuf regBuf = registryBuf(buf);
				shown(time, component(regBuf));
				checkTrailing(time, regBuf);
			});
			case "tab_list" -> textPacket(time, name, () -> {
				RegistryFriendlyByteBuf regBuf = registryBuf(buf);
				shown(time, component(regBuf));
				shown(time, component(regBuf));
				checkTrailing(time, regBuf);
			});
			case "set_entity_data" -> checkEntityData(time, registryBuf(buf));
			case "set_player_team" -> textPacket(time, name, () -> {
				RegistryFriendlyByteBuf regBuf = registryBuf(buf);
				regBuf.readUtf();
				byte method = regBuf.readByte();
				if (method == 0 || method == 2) {
					shown(time, component(regBuf));
					shown(time, component(regBuf));
					shown(time, component(regBuf));
				}
			});
			case "set_objective" -> textPacket(time, name, () -> {
				RegistryFriendlyByteBuf regBuf = registryBuf(buf);
				regBuf.readUtf();
				byte method = regBuf.readByte();
				if (method == 0 || method == 2) {
					shown(time, component(regBuf));
					regBuf.readEnum(ObjectiveCriteria.RenderType.class);
					numberFormat(time, regBuf);
				}
				checkTrailing(time, regBuf);
			});
			case "set_score" -> textPacket(time, name, () -> {
				RegistryFriendlyByteBuf regBuf = registryBuf(buf);
				regBuf.readUtf();
				regBuf.readUtf();
				regBuf.readVarInt();
				optionalComponent(regBuf).ifPresent(display -> shown(time, display));
				numberFormat(time, regBuf);
				checkTrailing(time, regBuf);
			});
			case "boss_event" -> textPacket(time, name, () -> {
				RegistryFriendlyByteBuf regBuf = registryBuf(buf);
				regBuf.readUUID();
				int operation = regBuf.readVarInt();
				// ClientboundBossEventPacket.OperationType: ADD (0) and UPDATE_NAME (3) start with the bar's name.
				if (operation == 0 || operation == 3) {
					shown(time, component(regBuf));
				}
			});
			case "take_item_entity" -> guarded(name, () -> {
				ClientboundTakeItemEntityPacket packet = ClientboundTakeItemEntityPacket.STREAM_CODEC.decode(buf);
				checkTrailing(time, buf);
				collector.itemPickup(time, packet.playerId(), packet.amount());
			});
			case "block_update" -> guarded(name, () -> {
				ClientboundBlockUpdatePacket packet = ClientboundBlockUpdatePacket.STREAM_CODEC.decode(registryBuf(buf));
				checkTrailing(time, buf);
				block(time, packet.getPos().getX(), packet.getPos().getY(), packet.getPos().getZ(), packet.getBlockState());
			});
			case "section_blocks_update" -> guarded(name, () -> {
				// The vanilla codec allocates arrays of the count it reads before reading the entries.
				int start = buf.readerIndex();
				buf.readLong();
				int count = buf.readVarInt();
				if (count < 0 || count > SECTION_BLOCKS || count > buf.readableBytes()) {
					throw new IllegalArgumentException("section_blocks_update with " + count + " entries");
				}
				buf.readerIndex(start);
				ClientboundSectionBlocksUpdatePacket packet = ClientboundSectionBlocksUpdatePacket.STREAM_CODEC.decode(buf);
				checkTrailing(time, buf);
				packet.runUpdates((pos, state) -> block(time, pos.getX(), pos.getY(), pos.getZ(), state));
			});
			default -> {
				// not of interest
			}
		}
	}

	// ---- Flashback actions ----

	/**
	 * UUID, x, y, z (doubles), pitch, yaw, head yaw (floats; pitch comes first here), velocity (3 doubles), game profile,
	 * game mode. The entity ID is the player ID of the preceding login packet.
	 */
	private void createLocalPlayer(int time, FriendlyByteBuf buf) {
		String uuid = buf.readUUID().toString();
		double x = buf.readDouble();
		double y = buf.readDouble();
		double z = buf.readDouble();
		buf.readFloat();
		buf.readFloat();
		buf.readFloat();
		buf.readDouble();
		buf.readDouble();
		buf.readDouble();
		String name = ByteBufCodecs.GAME_PROFILE.decode(buf).name();
		buf.readVarInt();
		if (!checkOnly) {
			ownUuid = uuid;
			collector.recordingPlayer(uuid);
			collector.playerInfo(uuid, name);
			if (ownEntityId >= 0) {
				collector.spawn(time, ownEntityId, uuid, PLAYER_TYPE, true, true, x, y, z);
			}
		}
	}

	/**
	 * VarInt level count; per level the dimension (identifier) and a VarInt entity count; per entity a VarInt ID, x, y, z
	 * (doubles), yaw, pitch, head yaw (floats) and on-ground (boolean). Positions are absolute.
	 */
	private void moveEntities(int time, FriendlyByteBuf buf) {
		int levels = buf.readVarInt();
		if (levels < 0 || levels > buf.readableBytes()) {
			throw new IllegalArgumentException("move_entities with " + levels + " levels");
		}
		for (int level = 0; level < levels; level++) {
			buf.readIdentifier();
			int count = buf.readVarInt();
			if (count < 0 || count > buf.readableBytes() / MOVE_ENTRY_MIN_BYTES) {
				throw new IllegalArgumentException("move_entities with " + count + " entities");
			}
			for (int i = 0; i < count; i++) {
				int entity = buf.readVarInt();
				double x = buf.readDouble();
				double y = buf.readDouble();
				double z = buf.readDouble();
				buf.readFloat();
				buf.readFloat();
				buf.readFloat();
				buf.readBoolean();
				if (!checkOnly) {
					moveOrRespawn(time, entity, x, y, z);
				}
			}
		}
	}

	/** VarInt entity ID, VarInt count, count samples of x, y, z (doubles), yaw, pitch (floats); the last is the current one. */
	private void accuratePosition(int time, FriendlyByteBuf buf) {
		int entity = buf.readVarInt();
		int count = buf.readVarInt();
		if (count < 0 || count > buf.readableBytes() / ACCURATE_SAMPLE_BYTES) {
			throw new IllegalArgumentException("accurate_player_position with " + count + " samples");
		}
		double x = 0;
		double y = 0;
		double z = 0;
		for (int i = 0; i < count; i++) {
			x = buf.readDouble();
			y = buf.readDouble();
			z = buf.readDouble();
			buf.readFloat();
			buf.readFloat();
		}
		if (count > 0 && !checkOnly) {
			moveOrRespawn(time, entity, x, y, z);
		}
	}

	/**
	 * The recording player is spawned only by create_local_player (in snapshots); after a respawn or login in the stream
	 * the client keeps its entity ID, so it is tracked again from its first position in the new world.
	 */
	private void moveOrRespawn(int time, int entity, double x, double y, double z) {
		if (entity == ownEntityId && ownUuid != null && collector.position(entity) == null) {
			collector.spawn(time, entity, ownUuid, PLAYER_TYPE, true, true, x, y, z);
		} else {
			collector.move(time, entity, x, y, z);
		}
	}

	/**
	 * UUID of the recording player, VarInt count, then count game packets, each VarInt size + VarInt id + body. Health
	 * of the recording player exists only here. Other packets are only checked for text.
	 */
	private void povChanges(int time, FriendlyByteBuf buf) {
		String povUuid = buf.readUUID().toString();
		if (!checkOnly && ownUuid == null) {
			ownUuid = povUuid;
			collector.recordingPlayer(povUuid);
		}
		int count = buf.readVarInt();
		if (count < 0 || count > buf.readableBytes()) {
			throw new IllegalArgumentException("pov_changes with " + count + " packets");
		}
		boolean outer = checkOnly;
		try {
			for (int i = 0; i < count; i++) {
				int size = buf.readVarInt();
				if (size < 0 || size > buf.readableBytes()) {
					throw new IllegalArgumentException("pov_changes packet of " + size + " bytes");
				}
				FriendlyByteBuf packet = new FriendlyByteBuf(buf.readSlice(size));
				if (size == 0) {
					unplayableAction(time, "pov_changes_invalid");
					continue;
				}
				int id;
				try {
					id = packet.readVarInt();
				} catch (RuntimeException e) {
					unplayableAction(time, "pov_changes_invalid");
					continue;
				}
				if ("set_health".equals(ids.playName(id))) {
					try {
						if (!outer) {
							health(time, packet);
						} else {
							packet.readFloat();
							packet.readVarInt();
							packet.readFloat();
						}
						checkTrailing(time, packet);
					} catch (RuntimeException e) {
						collector.decodeError("set_health");
						unplayableAction(time, "pov_changes_invalid");
					}
				} else {
					checkOnly = true;
					inPovChanges = true;
					try {
						play(time, id, packet);
					} finally {
						inPovChanges = false;
						checkOnly = outer;
					}
				}
			}
		} finally {
			inPovChanges = false;
			checkOnly = outer;
		}
	}

	/** Same fields as ClientboundSetHealthPacket: health, food, saturation. */
	private void health(int time, FriendlyByteBuf buf) {
		float health = buf.readFloat();
		buf.readVarInt();
		buf.readFloat();
		collector.health(time, ownEntityId, health);
	}

	// ---- text ----

	/**
	 * Packets whose text the game renders while a replay plays. A component that is too large to render, or that the
	 * size-limited codec refuses (the game decodes it without a limit), marks the replay as unsafe to open.
	 */
	private void textPacket(int time, String packet, Runnable action) {
		try {
			action.run();
		} catch (DecodeCancelledException e) {
			throw e;
		} catch (RuntimeException e) {
			collector.decodeError(packet);
			collector.unsafeText(time, "text_decode:" + packet);
		}
	}

	private Component shown(int time, Component component) {
		long cost = ComponentText.cost(component, new IdentityHashMap<>());
		if (cost > ComponentText.BUDGET) {
			collector.unsafeText(time, "component_too_large");
			return component;
		}
		// Text rendered per second of replay time, summed over packets: many components just under the limit at
		// once are as much work for the game as one too large. A record that goes back in time (a seek-only snapshot)
		// counts toward the latest second, so alternating times cannot restart the sum.
		int slice = time / 1000;
		if (slice > textSlice) {
			textSlice = slice;
			textSliceCost = 0;
			textSliceUnsafe = false;
		}
		textSliceCost += cost;
		if (textSliceCost > TEXT_SLICE_BUDGET && !textSliceUnsafe) {
			textSliceUnsafe = true;
			collector.unsafeText(time, "text_per_second");
		}
		return component;
	}

	/**
	 * Cost of all text the open check sees within one second of replay time at most. Busy servers stay far below
	 * (a full chat second, a large player list and animated tab lists add up to well under 1% of this).
	 */
	static final long TEXT_SLICE_BUDGET = 8 * ComponentText.BUDGET;
	private int textSlice = Integer.MIN_VALUE;
	private long textSliceCost;
	private boolean textSliceUnsafe;

	/**
	 * Same fields as ChatType.Bound: the chat type (a registry reference, or written out inline), the sender name and an
	 * optional target name. Inline chat types are not decoded and count as unsafe. Returns the sender name.
	 */
	private Component boundChatType(int time, RegistryFriendlyByteBuf buf) {
		if (buf.readVarInt() == 0) {
			throw new IllegalArgumentException("inline chat type");
		}
		Component sender = shown(time, component(buf));
		optionalComponent(buf).ifPresent(target -> shown(time, target));
		return sender;
	}

	/**
	 * A system message. Flashback records player chat as system chat whose content is the chat decoration (e.g.
	 * {@code chat.type.text} with the sender name and the message), so those become chat events by sender name.
	 */
	private void systemMessage(int time, Component content) {
		String key = null;
		List<String> args = List.of();
		if (content.getContents() instanceof TranslatableContents translatable) {
			key = translatable.getKey();
			args = ComponentText.plainArgs(translatable.getArgs());
		}
		if (key != null && CHAT_KEYS.contains(key) && args.size() >= 2) {
			collector.namedChat(time, args.get(0), args.get(1));
			return;
		}
		if (key != null && TEAM_CHAT_KEYS.contains(key) && args.size() >= 3) {
			collector.namedChat(time, args.get(1), args.get(2));
			return;
		}
		collector.systemMessage(time, key, args, ComponentText.plain(content));
	}

	// ---- safe component decode & playback checks ----

	private Component component(RegistryFriendlyByteBuf buf) {
		Tag tag = FriendlyByteBuf.readNbt(buf, NbtAccounter.create(MAX_COMPONENT_NBT_BYTES));
		if (tag == null) {
			throw new IllegalArgumentException("missing text component");
		}
		long limit = Math.min(decodeWorkLeft, ComponentText.BUDGET);
		long work = decodeWork(tag, limit, cancelled);
		if (work > limit) {
			decodeWorkLeft = 0;
			throw new IllegalArgumentException("text component too costly to decode");
		}
		decodeWorkLeft -= work;
		return ComponentSerialization.CODEC.parse(registries.createSerializationContext(NbtOps.INSTANCE), tag)
				.getOrThrow(IllegalArgumentException::new);
	}

	private Optional<Component> optionalComponent(RegistryFriendlyByteBuf buf) {
		return buf.readBoolean() ? Optional.of(component(buf)) : Optional.empty();
	}

	/**
	 * Iterative decode-work estimator for vanilla's component decoder. Without "type", StrictEither runs the fuzzy
	 * matcher across every content codec and both selector and nbt decode "separator", so an untyped "separator" child
	 * counts twice per parent visit. Strings and non-list arrays count by length on every visit.
	 */
	static long decodeWork(Tag root, long limit) {
		return decodeWork(root, limit, () -> false);
	}

	static long decodeWork(Tag root, long limit, BooleanSupplier cancelled) {
		if (limit < 0) {
			return 0;
		}
		record Item(Tag tag, long times, int depth) {
		}
		Deque<Item> todo = new ArrayDeque<>();
		todo.push(new Item(root, 1, 0));
		long work = 0;
		long steps = 0;
		long cap = limit >= Long.MAX_VALUE - 1 ? Long.MAX_VALUE : limit + 1;
		while (!todo.isEmpty()) {
			if ((steps++ & 1023) == 0 && (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())) {
				throw new DecodeCancelledException();
			}
			Item item = todo.pop();
			if (item.depth() > MAX_COMPONENT_DEPTH) {
				return cap;
			}
			long size = item.tag() instanceof StringTag string ? 1L + string.value().length()
					: item.tag() instanceof CollectionTag collection && !(item.tag() instanceof ListTag) ? 1L + collection.size() : 1L;
			long add = item.times() > 0 && size > cap / item.times() ? cap : item.times() * size;
			work = work > cap - add ? cap : work + add;
			if (work > limit) {
				return work;
			}
			if (item.tag() instanceof CompoundTag compound) {
				boolean typed = compound.contains("type");
				for (String key : compound.keySet()) {
					long times = !typed && "separator".equals(key)
							? (item.times() > cap / 2 ? cap : 2 * item.times())
							: item.times();
					Tag child = compound.get(key);
					if (child != null) {
						todo.push(new Item(child, times, item.depth() + 1));
					}
				}
			} else if (item.tag() instanceof ListTag list) {
				for (Tag child : list) {
					todo.push(new Item(child, item.times(), item.depth() + 1));
				}
			}
		}
		return work;
	}

	private void configuration(int time, FriendlyByteBuf buf) {
		if (buf.readableBytes() == 0) {
			unplayableAction(time, "configuration_packet_empty");
			return;
		}
		int start = buf.readerIndex();
		int id;
		try {
			id = buf.readVarInt();
		} catch (RuntimeException e) {
			if (!checkOnly) {
				collector.decodeError("configuration_packet");
			}
			unplayableAction(time, "configuration_packet_invalid");
			return;
		}
		String name = ids.configurationName(id);
		if (name == null) {
			unplayableAction(time, "configuration_packet_unknown");
			return;
		}
		if ("resource_pack_push".equals(name)) {
			resourcePackPush(time);
			return;
		}
		if (UNSUPPORTED_CONFIG_PACKETS.contains(name)) {
			unplayableAction(time, "configuration_packet_unsupported");
			return;
		}
		if ("registry_data".equals(name)) {
			try {
				registryData(time, buf, !checkOnly);
			} catch (DecodeCancelledException e) {
				throw e;
			} catch (RuntimeException e) {
				if (!checkOnly) {
					collector.decodeError("registry_data");
				}
				unplayableAction(time, "configuration_packet_invalid");
			}
			return;
		}
		if ("show_dialog".equals(name)) {
			// Configuration show_dialog uses ClientboundShowDialogPacket.CONTEXT_FREE_STREAM_CODEC:
			// a raw anonymous NBT tag (no Holder VarInt prefix) decoded via ByteBufCodecs.fromCodecTrusted.
			Tag tag;
			try {
				tag = FriendlyByteBuf.readNbt(buf, NbtAccounter.create(MAX_COMPONENT_NBT_BYTES));
			} catch (RuntimeException e) {
				unplayableAction(time, "configuration_packet_invalid");
				return;
			}
			if (!(tag instanceof CompoundTag)) {
				unplayableAction(time, "configuration_packet_invalid");
				return;
			}
			if (buf.isReadable()) {
				unplayableAction(time, "configuration_packet_trailing");
				return;
			}
			long limit = Math.min(decodeWorkLeft, ComponentText.BUDGET);
			long work = decodeWork(tag, limit, cancelled);
			if (work > limit) {
				decodeWorkLeft = 0;
				collector.unsafeText(time, "configuration_nbt");
				return;
			}
			decodeWorkLeft -= work;
			return;
		}
		if ("custom_payload".equals(name)) {
			try {
				Identifier channel = buf.readIdentifier();
				if (!"minecraft".equals(channel.getNamespace()) || !"brand".equals(channel.getPath())) {
					unsafeCustomPayload(time);
					return;
				}
				buf.readUtf();
				if (buf.isReadable()) {
					unplayableAction(time, "configuration_packet_trailing");
				}
			} catch (RuntimeException e) {
				unplayableAction(time, "configuration_packet_invalid");
			}
			return;
		}
		// Validate every other configuration packet with the exact codec Flashback's ReplayServer uses.
		buf.readerIndex(start);
		try {
			ConfigurationProtocols.CLIENTBOUND.codec().decode(buf);
			if (buf.isReadable()) {
				unplayableAction(time, "configuration_packet_trailing");
			}
		} catch (RuntimeException e) {
			unplayableAction(time, "configuration_packet_invalid");
		}
	}

	private void checkPlayCustomPayload(int time, FriendlyByteBuf buf, boolean allowPovPayloads) {
		Identifier channel;
		try {
			channel = buf.readIdentifier();
		} catch (RuntimeException e) {
			unsafeCustomPayload(time);
			return;
		}
		if ("minecraft".equals(channel.getNamespace()) && "brand".equals(channel.getPath())) {
			try {
				buf.readUtf();
				if (buf.isReadable()) {
					unsafeCustomPayload(time);
				}
			} catch (RuntimeException e) {
				unsafeCustomPayload(time);
			}
			return;
		}
		if (allowPovPayloads && "flashback".equals(channel.getNamespace())
				&& ALLOWED_POV_FLASHBACK_PAYLOADS.contains(channel.getPath())) {
			try {
				validatePovFlashbackPayload(time, channel.getPath(), buf);
				if (buf.isReadable()) {
					unsafeCustomPayload(time);
				}
			} catch (DecodeCancelledException e) {
				throw e;
			} catch (RuntimeException e) {
				unsafeCustomPayload(time);
			}
			return;
		}
		unsafeCustomPayload(time);
	}

	private void validatePovFlashbackPayload(int time, String path, FriendlyByteBuf buf) {
		switch (path) {
			case "set_pov_mouse_offset" -> {
				buf.readFloat();
				buf.readFloat();
			}
			case "set_pov_container" -> {
				Identifier kind = buf.readIdentifier();
				if (!"flashback".equals(kind.getNamespace())) {
					throw new IllegalArgumentException("invalid pov container kind");
				}
				switch (kind.getPath()) {
					case "inventory" -> {
						// no extra fields
					}
					case "menu" -> {
						buf.readVarInt();
						buf.readIdentifier();
					}
					case "mount" -> {
						buf.readVarInt();
						buf.readVarInt();
						buf.readVarInt();
					}
					default -> throw new IllegalArgumentException("unknown pov container kind");
				}
			}
			case "set_pov_screen" -> {
				Identifier kind = buf.readIdentifier();
				if (!"flashback".equals(kind.getNamespace())) {
					throw new IllegalArgumentException("invalid pov screen kind");
				}
				RegistryFriendlyByteBuf regBuf = registryBuf(buf);
				switch (kind.getPath()) {
					case "none" -> {
						// no extra fields
					}
					case "container" -> {
						optionalComponent(regBuf).ifPresent(title -> shown(time, title));
						int count = regBuf.readVarInt();
						if (count < 0 || count > MAX_POV_SLOTS || count > regBuf.readableBytes()) {
							throw new IllegalArgumentException("set_pov_screen slot count " + count);
						}
						for (int i = 0; i < count; i++) {
							regBuf.readVarInt();
						}
						regBuf.readBoolean();
						regBuf.readVarInt();
					}
					case "chat" -> regBuf.readUtf();
					case "death" -> {
						optionalComponent(regBuf).ifPresent(cause -> shown(time, cause));
						regBuf.readBoolean();
					}
					default -> throw new IllegalArgumentException("unknown pov screen kind");
				}
			}
			default -> throw new IllegalArgumentException("unexpected pov payload");
		}
	}

	/** SynchedEntityData ID for Entity.DATA_CUSTOM_NAME (Minecraft 26.4). */
	private static final int ENTITY_DATA_CUSTOM_NAME_ID = 2;

	private void checkEntityData(int time, RegistryFriendlyByteBuf buf) {
		try {
			int entityId = buf.readVarInt();
			int dataId;
			while ((dataId = buf.readUnsignedByte()) != 0xFF) {
				int serializerId = buf.readVarInt();
				EntityDataSerializer<?> serializer = EntityDataSerializers.getSerializer(serializerId);
				if (serializer == null) {
					collector.decodeError("set_entity_data");
					collector.unsafeText(time, "entity_data_unknown_serializer");
					return;
				}
				if (serializer == EntityDataSerializers.COMPONENT) {
					shown(time, component(buf));
				} else if (serializer == EntityDataSerializers.OPTIONAL_COMPONENT) {
					Optional<Component> optional = optionalComponent(buf);
					optional.ifPresent(c -> shown(time, c));
					if (!checkOnly && dataId == ENTITY_DATA_CUSTOM_NAME_ID && optional.isPresent()) {
						collector.entityCustomName(entityId, ComponentText.plain(optional.get()));
					}
				} else if (serializer == EntityDataSerializers.ITEM_STACK) {
					checkEntityDataItemStack(time, buf, 0);
				} else if (DYNAMIC_VARINT_SERIALIZERS.contains(serializer)) {
					buf.readVarInt();
				} else if (serializer == EntityDataSerializers.PAINTING_VARIANT) {
					if (buf.readVarInt() == 0) {
						buf.readVarInt();
						buf.readVarInt();
						buf.readIdentifier();
						optionalComponent(buf).ifPresent(c -> shown(time, c));
						optionalComponent(buf).ifPresent(c -> shown(time, c));
					}
				} else {
					serializer.codec().decode(buf);
				}
			}
			checkTrailing(time, buf);
		} catch (DecodeCancelledException e) {
			throw e;
		} catch (RuntimeException e) {
			collector.decodeError("set_entity_data");
			collector.unsafeText(time, "entity_data_invalid");
		}
	}

	private void checkEntityDataItemStack(int time, RegistryFriendlyByteBuf buf, int depth) {
		if (depth > MAX_ITEM_NESTING_DEPTH) {
			throw new IllegalArgumentException("item stack nesting too deep");
		}
		int count = buf.readVarInt();
		if (count <= 0) {
			return;
		}
		Item.STREAM_CODEC.decode(buf);
		checkDataComponentPatch(time, buf, depth);
	}

	private void checkEntityDataItemStackTemplate(int time, RegistryFriendlyByteBuf buf, int depth) {
		if (depth > MAX_ITEM_NESTING_DEPTH) {
			throw new IllegalArgumentException("item stack template nesting too deep");
		}
		Item.STREAM_CODEC.decode(buf);
		buf.readVarInt();
		checkDataComponentPatch(time, buf, depth);
	}

	private void checkDataComponentPatch(int time, RegistryFriendlyByteBuf buf, int depth) {
		int added = buf.readVarInt();
		int removed = buf.readVarInt();
		if (added < 0 || removed < 0 || added > buf.readableBytes() || removed > buf.readableBytes()) {
			throw new IllegalArgumentException("data component patch counts out of bounds");
		}
		for (int i = 0; i < added; i++) {
			if ((i & 255) == 0 && (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())) {
				throw new DecodeCancelledException();
			}
			DataComponentType<?> type = DataComponentType.STREAM_CODEC.decode(buf);
			if (type == DataComponents.CUSTOM_NAME || type == DataComponents.ITEM_NAME) {
				shown(time, component(buf));
			} else if (type == DataComponents.LORE) {
				int lines = buf.readVarInt();
				if (lines < 0 || lines > 256 || lines > buf.readableBytes()) {
					throw new IllegalArgumentException("item lore line count out of bounds");
				}
				for (int j = 0; j < lines; j++) {
					shown(time, component(buf));
				}
			} else if (type == DataComponents.WRITTEN_BOOK_CONTENT) {
				buf.readUtf(32);
				if (buf.readBoolean()) {
					buf.readUtf(32);
				}
				buf.readUtf();
				buf.readVarInt();
				int pages = buf.readVarInt();
				if (pages < 0 || pages > buf.readableBytes()) {
					throw new IllegalArgumentException("written book page count out of bounds");
				}
				for (int j = 0; j < pages; j++) {
					shown(time, component(buf));
					if (buf.readBoolean()) {
						shown(time, component(buf));
					}
				}
				buf.readBoolean();
			} else if (type == DataComponents.CUSTOM_DATA) {
				Tag tag = FriendlyByteBuf.readNbt(buf, NbtAccounter.create(MAX_COMPONENT_NBT_BYTES));
				if (!(tag instanceof CompoundTag)) {
					throw new IllegalArgumentException("expected compound tag in custom_data");
				}
			} else if (type == DataComponents.CONTAINER) {
				int slots = buf.readVarInt();
				if (slots < 0 || slots > 256 || slots > buf.readableBytes()) {
					throw new IllegalArgumentException("container component slot count out of bounds");
				}
				for (int j = 0; j < slots; j++) {
					if (buf.readBoolean()) {
						checkEntityDataItemStackTemplate(time, buf, depth + 1);
					}
				}
			} else if (type == DataComponents.BUNDLE_CONTENTS) {
				int items = buf.readVarInt();
				if (items < 0 || items > buf.readableBytes()) {
					throw new IllegalArgumentException("bundle item count out of bounds");
				}
				for (int j = 0; j < items; j++) {
					checkEntityDataItemStackTemplate(time, buf, depth + 1);
				}
			} else {
				type.streamCodec().decode(buf);
			}
		}
		for (int i = 0; i < removed; i++) {
			DataComponentType.STREAM_CODEC.decode(buf);
		}
	}

	private void numberFormat(int time, RegistryFriendlyByteBuf buf) {
		if (!buf.readBoolean()) {
			return;
		}
		NumberFormatType<?> type = BuiltInRegistries.NUMBER_FORMAT_TYPE.byIdOrThrow(buf.readVarInt());
		if (type == BlankFormat.TYPE) {
			return;
		}
		if (type == FixedFormat.TYPE) {
			shown(time, component(buf));
			return;
		}
		if (type == StyledFormat.TYPE) {
			Tag tag = FriendlyByteBuf.readNbt(buf, NbtAccounter.create(MAX_COMPONENT_NBT_BYTES));
			if (!(tag instanceof CompoundTag)) {
				throw new IllegalArgumentException("missing styled number format");
			}
			long limit = Math.min(decodeWorkLeft, ComponentText.BUDGET);
			long work = decodeWork(tag, limit, cancelled);
			if (work > limit) {
				decodeWorkLeft = 0;
				throw new IllegalArgumentException("styled number format too costly to decode");
			}
			decodeWorkLeft -= work;
			return;
		}
		throw new IllegalArgumentException("unknown number format type");
	}

	// ---- packets ----

	private void checkTrailing(int time, FriendlyByteBuf buf) {
		if (buf.isReadable()) {
			unplayableAction(time, "game_packet_trailing");
		}
	}

	private void guarded(String packet, Runnable action) {
		try {
			action.run();
		} catch (DecodeCancelledException e) {
			throw e;
		} catch (RuntimeException e) {
			collector.decodeError(packet);
		}
	}

	private void guardedAction(int time, String actionName, String unplayableReason, FriendlyByteBuf buf, Runnable action) {
		try {
			action.run();
			if (buf.isReadable()) {
				unplayableAction(time, unplayableReason + "_trailing");
			}
		} catch (DecodeCancelledException e) {
			throw e;
		} catch (RuntimeException e) {
			collector.decodeError(actionName);
			unplayableAction(time, unplayableReason);
		}
	}

	private RegistryFriendlyByteBuf registryBuf(FriendlyByteBuf buf) {
		return new RegistryFriendlyByteBuf(buf, registries);
	}

	private static String soundId(Holder<SoundEvent> sound) {
		return sound.unwrapKey().map(ResourceKey::identifier).orElseGet(() -> sound.value().location()).toString();
	}

	/**
	 * Same fields as ClientboundRegistryDataPacket (registry ID, then a list of entries: ID and optional NBT), read one by
	 * one. The vanilla codec turns every entry of the record into objects before any could be filtered, and one 16 MiB
	 * record holds millions of tiny entries.
	 */
	private void registryData(int time, FriendlyByteBuf buf, boolean recordState) {
		String registry = Identifier.STREAM_CODEC.decode(buf).toString();
		// Only damage types are looked up; keeping other registries would let a recording pile up names.
		if (!DAMAGE_TYPES.equals(registry)) {
			int count = buf.readVarInt();
			if (count < 0 || count > buf.readableBytes()) {
				throw new IllegalArgumentException("registry_data with " + count + " entries");
			}
			NbtAccounter quota = NbtAccounter.create(MAX_OTHER_REGISTRY_NBT_BYTES);
			for (int i = 0; i < count; i++) {
				if ((i & 1023) == 0 && (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())) {
					throw new DecodeCancelledException();
				}
				Identifier.STREAM_CODEC.decode(buf);
				if (buf.readBoolean()) {
					FriendlyByteBuf.readNbt(buf, quota);
				}
			}
			if (buf.isReadable()) {
				unplayableAction(time, "configuration_packet_trailing");
			}
			return;
		}
		int count = ByteBufCodecs.readCount(buf, MAX_REGISTRY_ENTRIES);
		// One quota for the NBT of all entries together (vanilla's damage types have a few KiB).
		NbtAccounter quota = NbtAccounter.create(MAX_REGISTRY_NBT_BYTES);
		List<String> entries = recordState ? new ArrayList<>(count) : null;
		for (int i = 0; i < count; i++) {
			if ((i & 1023) == 0 && (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())) {
				throw new DecodeCancelledException();
			}
			String entryId = Identifier.STREAM_CODEC.decode(buf).toString();
			if (recordState) {
				entries.add(entryId);
			}
			if (buf.readBoolean()) {
				FriendlyByteBuf.readNbt(buf, quota);
			}
		}
		if (buf.isReadable()) {
			unplayableAction(time, "configuration_packet_trailing");
		}
		if (recordState) {
			dynamicRegistries.put(registry, entries);
		}
	}

	/**
	 * Reads ClientboundPlayerInfoUpdatePacket field by field (same order as its codec) for the profile names. The
	 * vanilla codec reads display names with the unlimited-size component codec; here they use the limited one.
	 */
	private void playerInfo(int time, RegistryFriendlyByteBuf buf) {
		EnumSet<ClientboundPlayerInfoUpdatePacket.Action> actions = buf.readEnumSet(ClientboundPlayerInfoUpdatePacket.Action.class);
		int count = buf.readVarInt();
		// Every entry starts with a 16-byte UUID.
		if (count < 0 || count > buf.readableBytes() / 16) {
			throw new IllegalArgumentException("player_info_update with " + count + " entries");
		}
		for (int i = 0; i < count; i++) {
			String uuid = buf.readUUID().toString();
			for (ClientboundPlayerInfoUpdatePacket.Action action : actions) {
				switch (action) {
					case ADD_PLAYER -> {
						String playerName = ByteBufCodecs.PLAYER_NAME.decode(buf);
						ByteBufCodecs.GAME_PROFILE_PROPERTIES.decode(buf);
						if (!checkOnly) {
							collector.playerInfo(uuid, playerName);
						}
					}
					case INITIALIZE_CHAT -> buf.readNullable(RemoteChatSession.Data.STREAM_CODEC);
					case UPDATE_GAME_MODE -> GameType.STREAM_CODEC.decode(buf);
					case UPDATE_LISTED, UPDATE_HAT -> buf.readBoolean();
					case UPDATE_LATENCY, UPDATE_LIST_ORDER -> buf.readVarInt();
					case UPDATE_DISPLAY_NAME -> {
						// Shown in the player list.
						Component displayName = buf.readBoolean() ? component(buf) : null;
						if (displayName != null) {
							shown(time, displayName);
						}
					}
					default -> throw new IllegalArgumentException("Unknown player_info_update action " + action);
				}
			}
		}
	}

	/** Name of an entry in a data-driven registry by its network ID, as sent in the recording's registry_data. */
	private String dynamicName(String registry, int id) {
		List<String> entries = dynamicRegistries.get(registry);
		return entries != null && id >= 0 && id < entries.size() ? entries.get(id) : registry + "#" + id;
	}

	/** Leading fields of ClientboundLoginPacket up to the spawn info; the player ID is the recording player's entity. */
	private void login(int time, FriendlyByteBuf buf) {
		ownEntityId = buf.readInt();
		buf.readBoolean();
		int levels = buf.readVarInt();
		if (levels < 0 || levels > buf.readableBytes()) {
			throw new IllegalArgumentException("login with " + levels + " levels");
		}
		for (int i = 0; i < levels; i++) {
			buf.readIdentifier();
		}
		buf.readVarInt();
		buf.readVarInt();
		buf.readVarInt();
		buf.readBoolean();
		buf.readBoolean();
		buf.readBoolean();
		spawnInfo(time, buf);
	}

	/** Leading fields of CommonPlayerSpawnInfo: dimension type (registry ID) and dimension key. */
	private void spawnInfo(int time, FriendlyByteBuf buf) {
		buf.readVarInt();
		String dimension = buf.readIdentifier().toString();
		// Clears all entities, the recording player too; it is tracked again from its next position.
		collector.dimension(time, dimension);
	}

	private void addEntity(int time, RegistryFriendlyByteBuf buf) {
		ClientboundAddEntityPacket packet = ClientboundAddEntityPacket.STREAM_CODEC.decode(buf);
		EntityType<?> type = packet.getType();
		collector.spawn(time, packet.getId(), packet.getUUID().toString(), BuiltInRegistries.ENTITY_TYPE.getKey(type).toString(),
				type == EntityTypes.PLAYER, DefaultAttributes.hasSupplier(type), packet.getX(), packet.getY(), packet.getZ());
	}

	private void teleport(int time, FriendlyByteBuf buf) {
		ClientboundTeleportEntityPacket packet = ClientboundTeleportEntityPacket.STREAM_CODEC.decode(buf);
		double[] position = collector.position(packet.id());
		if (position == null) {
			return;
		}
		PositionMoveRotation current = new PositionMoveRotation(new Vec3(position[0], position[1], position[2]), Vec3.ZERO, 0, 0);
		Vec3 end = PositionMoveRotation.calculateAbsolute(current, packet.change(), packet.relatives()).position();
		collector.move(time, packet.id(), end.x, end.y, end.z);
	}

	private void block(int time, int x, int y, int z, BlockState state) {
		collector.blockChange(time, x, y, z, BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(), state.isAir());
	}

	/** Packet IDs by name for the protocols Flashback records, taken from Minecraft's own protocol definitions. */
	static final class ProtocolTable {
		private static volatile ProtocolTable instance;
		private final Map<String, Integer> configuration = new HashMap<>();
		private final Map<Integer, String> play = new HashMap<>();
		private final Map<String, Integer> playIds = new HashMap<>();

		static ProtocolTable get() {
			ProtocolTable table = instance;
			if (table == null) {
				table = new ProtocolTable();
				instance = table;
			}
			return table;
		}

		private ProtocolTable() {
			net.minecraft.network.protocol.configuration.ConfigurationProtocols.CLIENTBOUND_TEMPLATE.details()
					.listPackets((type, id) -> configuration.put(type.id().getPath(), id));
			net.minecraft.network.protocol.game.GameProtocols.CLIENTBOUND_TEMPLATE.details()
					.listPackets((type, id) -> {
						play.put(id, type.id().getPath());
						playIds.put(type.id().getPath(), id);
					});
		}

		int configuration(String name) {
			return configuration.getOrDefault(name, -1);
		}

		String playName(int id) {
			return play.get(id);
		}

		int play(String name) {
			return playIds.getOrDefault(name, -1);
		}

		/** Configuration packet name by ID, or null. */
		String configurationName(int id) {
			for (Map.Entry<String, Integer> entry : configuration.entrySet()) {
				if (entry.getValue() == id) {
					return entry.getKey();
				}
			}
			return null;
		}
	}

	/** Packet names the decoder depends on; checked by tests so a Minecraft update cannot silently break analysis. */
	public static final List<String> PLAY_PACKETS = List.of("login", "respawn", "add_entity", "teleport_entity",
			"entity_position_sync", "remove_entities", "player_info_update", "damage_event", "entity_event", "player_combat_kill",
			"explode", "system_chat", "player_chat", "disguised_chat", "take_item_entity", "block_update", "section_blocks_update",
			"set_action_bar_text", "set_title_text", "set_subtitle_text", "tab_list", "boss_event", "set_health", "sound",
			"sound_entity", "level_chunk_with_light");

	static boolean knowsAll() {
		ProtocolTable table = ProtocolTable.get();
		return PLAY_PACKETS.stream().allMatch(name -> table.play(name) >= 0) && table.configuration("registry_data") >= 0;
	}
}
