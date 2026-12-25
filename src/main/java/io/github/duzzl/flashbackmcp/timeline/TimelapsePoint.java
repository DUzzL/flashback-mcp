package io.github.duzzl.flashbackmcp.timeline;

/**
 * One point of a Flashback Timelapse track: maps a replay tick to a part-relative output video tick (20 ticks/s).
 * Within a {@link TimelinePart}, both {@code replayTick} and {@code videoTick} strictly increase.
 */
public record TimelapsePoint(int replayTick, int videoTick) {
}
