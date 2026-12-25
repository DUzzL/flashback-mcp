package io.github.duzzl.flashbackmcp.mcp;

import java.util.List;

/**
 * Warnings shown in server_info about the installed Flashback version. Flashback has no public API: Flashback MCP
 * reaches its internals, which can change in any release.
 */
public final class CompatWarnings {
	/** The Flashback version this integration was tested against. */
	public static final String TESTED_FLASHBACK = "0.50.0";

	private CompatWarnings() {
	}

	public static List<String> forFlashback(String installed) {
		if (installed == null || installed.isBlank() || "unknown".equals(installed)) {
			return List.of("Flashback was not found. Install Flashback " + TESTED_FLASHBACK + " for Minecraft 26.4.");
		}
		if (TESTED_FLASHBACK.equals(installed) || installed.startsWith(TESTED_FLASHBACK + "+")) {
			return List.of();
		}
		return List.of("Flashback " + installed + " is installed, but Flashback MCP was tested with " + TESTED_FLASHBACK
				+ ". Flashback has no public API, so opening, keyframes or exports may fail with this version. If they do, "
				+ "install Flashback " + TESTED_FLASHBACK + ".");
	}
}
