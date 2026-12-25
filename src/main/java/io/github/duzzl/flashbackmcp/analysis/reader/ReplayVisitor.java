package io.github.duzzl.flashbackmcp.analysis.reader;

import io.github.duzzl.flashbackmcp.project.ReplayFiles;

/**
 * Receives the actions of a Flashback replay in playback order. {@code next_tick} and {@code real_time_clock_optional}
 * are consumed by the reader (see {@link ActionRecord#tick()} and {@link ActionRecord#wallClockMs()}); unknown and
 * voice chat actions are skipped.
 */
public interface ReplayVisitor {
	/** Why the state built so far no longer applies. */
	enum ResetReason {
		/** Start of the first segment's snapshot. */
		INITIAL,
		/** A later segment's snapshot that sequential playback applies ({@code forcePlaySnapshot}, combined replays). */
		FORCED_SNAPSHOT,
		/**
		 * A configuration burst inside a stream: a reconfiguration (server switch) or the state dump Flashback writes
		 * inline at the start of a segment after a pause. A {@code login} packet and re-spawns of known entities follow.
		 */
		CONFIGURATION
	}

	/**
	 * A segment starts.
	 *
	 * @param snapshotPlayed whether its snapshot belongs to the sequential state (see {@link ActionRecord#played()})
	 */
	default void segmentStart(int index, ReplayFiles.Segment segment, int startTick, boolean snapshotPlayed) {
	}

	/** Called before the actions that rebuild the state. */
	default void stateReset(int tick, ResetReason reason) {
	}

	void action(ActionRecord record);
}
