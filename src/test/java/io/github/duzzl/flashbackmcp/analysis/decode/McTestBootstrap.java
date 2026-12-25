package io.github.duzzl.flashbackmcp.analysis.decode;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

/**
 * Bootstraps vanilla Minecraft once per test JVM so registries and packet codecs can be used.
 */
public final class McTestBootstrap {
	private static boolean done;

	private McTestBootstrap() {
	}

	public static synchronized void init() {
		if (!done) {
			SharedConstants.tryDetectVersion();
			Bootstrap.bootStrap();
			done = true;
		}
	}
}
