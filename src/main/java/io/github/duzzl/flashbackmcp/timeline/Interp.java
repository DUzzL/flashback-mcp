package io.github.duzzl.flashbackmcp.timeline;

/**
 * Keyframe interpolation modes needed by Flashback tracks, mirroring Flashback's {@code InterpolationType}
 * without importing Flashback classes.
 */
public enum Interp {
	/** Centripetal Catmull-Rom spline through neighbouring keyframes. */
	SMOOTH,
	/** Linear interpolation between consecutive keyframes. */
	LINEAR,
	/** Holds this keyframe's value until the next keyframe (or indefinitely when used on the last keyframe). */
	HOLD
}
