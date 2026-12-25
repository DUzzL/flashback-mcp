package io.github.duzzl.flashbackmcp.mcp;

import io.github.duzzl.flashbackmcp.integration.FlashbackBridge;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for replay-identity verification guards in {@link ReplayTools}. */
class ReplayToolsSecurityTest {
	private static FlashbackBridge.State state(boolean openedByMcp, Path file, UUID uuid) {
		return new FlashbackBridge.State(true, true, openedByMcp, false, file, uuid,
				200, 0, 1.0, true, true, false, false, false, false, null);
	}

	@Test
	void matchesExpectedCopyRequiresMcpOwnershipNormalizedPathAndExactUuid() {
		Path expected = Path.of("/tmp/project/replays/r1.zip");
		Path normalized = Path.of("/tmp/project/replays/../replays/r1.zip");
		Path otherFile = Path.of("/tmp/project/replays/r2.zip");
		UUID u1 = UUID.randomUUID();
		UUID u2 = UUID.randomUUID();

		assertTrue(ReplayTools.matchesExpectedCopy(state(true, normalized, u1), expected, u1));
		assertFalse(ReplayTools.matchesExpectedCopy(state(false, expected, u1), expected, u1));
		assertFalse(ReplayTools.matchesExpectedCopy(state(true, otherFile, u1), expected, u1));
		assertFalse(ReplayTools.matchesExpectedCopy(state(true, expected, u2), expected, u1));
		assertFalse(ReplayTools.matchesExpectedCopy(state(true, null, u1), expected, u1));
		assertFalse(ReplayTools.matchesExpectedCopy(state(true, expected, null), expected, u1));
		assertFalse(ReplayTools.matchesExpectedCopy(null, expected, u1));
	}
}
