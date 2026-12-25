package io.github.duzzl.flashbackmcp.mcp;

/**
 * Conventions every tool shares, repeated in the server instructions and in server_info.
 */
public final class Conventions {
	public static final String TEXT = "Coordinates are Minecraft world coordinates in blocks (x east, y up, z south). "
			+ "yaw and pitch are degrees in Minecraft's convention: yaw 0 looks south (+z), 90 west (-x), 180 north (-z), "
			+ "-90 east (+x); pitch -90 looks straight up, 0 at the horizon, 90 straight down; roll tilts the image, 0 is level. "
			+ "Times are seconds: replay time is the time in the recording, video time the time in the exported video. "
			+ "Only chunks the recording player had loaded exist in a replay (see get_loaded_area).";

	private Conventions() {
	}
}
