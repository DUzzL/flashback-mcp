package io.github.duzzl.flashbackmcp.analysis.reader;

/**
 * One action of a Flashback replay as the reader delivers it. The payload is untrusted and at most
 * {@link FlashbackReader#MAX_RECORD_BYTES} long.
 *
 * @param type        the action, resolved by name from the segment's action table
 * @param segment     index of the segment in playback order
 * @param tick        replay tick: the segment's start tick plus the {@code next_tick} actions before it in the
 *                    segment (snapshot actions have the segment's start tick)
 * @param snapshot    true for actions from a segment's snapshot section
 * @param played      true if the action is part of the state sequential playback builds: every action of the
 *                    streams, the first segment's snapshot and snapshots with {@code forcePlaySnapshot}. Other
 *                    snapshots are only applied when the viewer seeks into their segment; their actions are
 *                    delivered with false, so the text a seek would render can still be checked
 * @param payload     the action's bytes
 * @param wallClockMs recorded wall-clock time (epoch milliseconds) at this action, accumulated from
 *                    {@code real_time_clock_optional}; null before the first absolute time
 */
public record ActionRecord(ActionType type, int segment, int tick, boolean snapshot, boolean played, byte[] payload,
						   Long wallClockMs) {
	/** Replay milliseconds of the tick (50 ms per tick). */
	public int timeMs() {
		return tick * FlashbackReader.MS_PER_TICK;
	}
}
