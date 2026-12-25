package io.github.duzzl.flashbackmcp.project;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Optional view settings scoped to Flashback MCP renders and previews.
 *
 * @param brightness Flashback night-vision override ({@code true} = full brightness, {@code false} = off,
 *                   {@code null} = keep Flashback's setting)
 */
public record RenderView(Boolean brightness) {
	public static final RenderView DEFAULT = new RenderView(null);

	public static RenderView from(JsonObject json) {
		return new RenderView(specified(json.get("brightness")) ? json.get("brightness").getAsBoolean() : null);
	}

	private static boolean specified(JsonElement value) {
		return value != null && !value.isJsonNull();
	}

	public RenderView over(RenderView defaults) {
		return new RenderView(brightness != null ? brightness : defaults.brightness);
	}
}
