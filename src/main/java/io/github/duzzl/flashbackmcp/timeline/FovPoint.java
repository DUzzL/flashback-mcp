package io.github.duzzl.flashbackmcp.timeline;

/**
 * One Flashback FOV keyframe keyed by integer replay tick.
 *
 * @param replayTick replay tick at which this keyframe sits
 * @param fov        vertical field of view in degrees
 * @param interp     interpolation mode for this keyframe
 */
public record FovPoint(int replayTick, float fov, Interp interp) {
}
