package io.github.duzzl.flashbackmcp.timeline;

/**
 * One Flashback camera keyframe keyed by integer replay tick.
 *
 * @param replayTick replay tick at which this keyframe sits
 * @param x          world X coordinate (feet position)
 * @param y          world Y coordinate (feet position, eye height already subtracted)
 * @param z          world Z coordinate (feet position)
 * @param yaw        horizontal rotation in degrees (Minecraft convention, unwrapped within smooth chains)
 * @param pitch      vertical rotation in degrees
 * @param roll       camera roll in degrees
 * @param interp     interpolation mode for this keyframe
 */
public record CameraPoint(int replayTick, double x, double y, double z, float yaw, float pitch, float roll, Interp interp) {
}
