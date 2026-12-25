package io.github.duzzl.flashbackmcp.mcp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompatWarningsTest {
	@Test
	void onlyTheTestedVersionIsSilent() {
		assertTrue(CompatWarnings.forFlashback("0.50.0").isEmpty());
		assertTrue(CompatWarnings.forFlashback("0.50.0+mc26.4").isEmpty());
		assertEquals(1, CompatWarnings.forFlashback("0.51.0").size());
		assertTrue(CompatWarnings.forFlashback("0.51.0").getFirst().contains("tested with 0.50.0"));
		assertTrue(CompatWarnings.forFlashback("unknown").getFirst().contains("not found"));
	}
}
