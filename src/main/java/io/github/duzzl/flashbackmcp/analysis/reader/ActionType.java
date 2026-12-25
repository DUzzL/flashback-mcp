package io.github.duzzl.flashbackmcp.analysis.reader;

import net.minecraft.resources.Identifier;

import java.util.HashMap;
import java.util.Map;

/**
 * The actions of a Flashback segment file that the reader knows. Every segment
 * file has its own action table, so the numeric id of an action is only valid inside that file; actions are always
 * resolved by name.
 */
public enum ActionType {
	/** Ends one recorded tick; empty payload. Handled by the reader. */
	NEXT_TICK("flashback:action/next_tick"),
	/** One clientbound play packet: VarInt packet id + body. */
	GAME_PACKET("flashback:action/game_packet"),
	/** One clientbound configuration packet: VarInt packet id + body. */
	CONFIGURATION_PACKET("flashback:action/configuration_packet"),
	/** Spawns the recording player (UUID, position, rotation, velocity, game profile, game mode). */
	CREATE_LOCAL_PLAYER("flashback:action/create_local_player"),
	/** Absolute positions and rotations of the entities that changed in this tick. */
	MOVE_ENTITIES("flashback:action/move_entities"),
	/** A level chunk packet stored in {@code level_chunk_caches/<n>}, by its global index. */
	LEVEL_CHUNK_CACHED("flashback:action/level_chunk_cached"),
	/** Sub-tick positions of the recording player. */
	ACCURATE_PLAYER_POSITION("flashback:action/accurate_player_position_optional"),
	/** Wall clock: a deviation from 50 ms per client tick, or an absolute time. Handled by the reader. */
	REAL_TIME_CLOCK("flashback:action/real_time_clock_optional"),
	/** First-person state of the recording player as game packets (health, experience, inventory, ...). */
	POV_CHANGES("flashback:action/pov_changes_optional"),
	/** Simple Voice Chat audio; not decoded. */
	VOICE_CHAT_SOUND("flashback:action/simple_voice_chat_sound_optional"),
	/** Any other name; skipped by its length. */
	UNKNOWN(null);

	private static final Map<String, ActionType> BY_NAME = new HashMap<>();

	static {
		for (ActionType type : values()) {
			if (type.identifier != null) {
				BY_NAME.put(type.identifier, type);
			}
		}
	}

	private final String identifier;

	ActionType(String identifier) {
		this.identifier = identifier;
	}

	/** The identifier Flashback writes into the action table, or null for {@link #UNKNOWN}. */
	public String identifier() {
		return identifier;
	}

	public static ActionType byName(String name) {
		return BY_NAME.getOrDefault(name, UNKNOWN);
	}

	/**
	 * Flashback tolerates unknown actions only if their identifier's path ends with "optional"; any other unknown
	 * action makes it refuse the segment.
	 */
	static boolean isOptionalName(String name) {
		if (name == null) {
			return false;
		}
		Identifier parsed = Identifier.tryParse(name);
		return parsed != null && parsed.getPath().endsWith("optional");
	}
}
