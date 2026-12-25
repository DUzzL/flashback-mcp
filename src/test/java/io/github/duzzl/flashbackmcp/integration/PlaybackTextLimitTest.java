package io.github.duzzl.flashbackmcp.integration;

import io.github.duzzl.flashbackmcp.analysis.decode.ComponentText;
import io.github.duzzl.flashbackmcp.analysis.decode.McTestBootstrap;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlaybackTextLimitTest {
	@BeforeAll
	static void bootstrap() {
		McTestBootstrap.init();
	}

	private static Component chain(Component leaf, int depth) {
		Component c = leaf;
		for (int i = 0; i < depth; i++) {
			c = Component.translatable("%1$s%1$s", c);
		}
		return c;
	}

	@Test
	void activeDefaultsFalseAndToggles() {
		assertFalse(PlaybackTextLimit.active());
		try {
			PlaybackTextLimit.setActive(true);
			assertTrue(PlaybackTextLimit.active());
			PlaybackTextLimit.setActive(false);
			assertFalse(PlaybackTextLimit.active());
		} finally {
			PlaybackTextLimit.setActive(false);
		}
	}

	@Test
	void manyTranslationsJustUnderTheLimitAddUp() {
		// Each sibling is a fresh chain of about 0.43M parts: under the limit on its own, not together.
		MutableComponent root = Component.literal("");
		for (int i = 0; i < 20; i++) {
			root.append(chain(Component.literal("a"), 15));
		}
		long[] used = {0, Long.MIN_VALUE};
		int allowed = 0;
		int refused = 0;
		long charged = 0;
		for (Component sibling : root.getSiblings()) {
			long cost = ComponentText.translationCost((TranslatableContents) sibling.getContents());
			assertTrue(cost <= ComponentText.BUDGET, "each one alone is allowed");
			if (PlaybackTextLimit.allow(used, cost, 1_000)) {
				allowed++;
				charged += cost;
			} else {
				refused++;
			}
		}
		assertTrue(allowed > 0 && refused > 0, allowed + " allowed, " + refused + " refused");
		assertTrue(charged <= PlaybackTextLimit.WINDOW_BUDGET, String.valueOf(charged));
	}

	@Test
	void hollowTranslationIsOverBudget() {
		Component hollow = chain(Component.translatable(""), 40);
		long cost = ComponentText.translationCost((TranslatableContents) hollow.getContents());
		assertTrue(cost > ComponentText.BUDGET, "hollow nested translation must exceed BUDGET: " + cost);
		long[] used = {0, Long.MIN_VALUE};
		assertFalse(PlaybackTextLimit.allow(used, cost, 0));
		assertEquals(0, used[0], "refused oversized translation must not charge the window");
	}

	@Test
	void theWindowStartsAgainLater() {
		long[] used = {0, Long.MIN_VALUE};
		assertFalse(PlaybackTextLimit.allow(used, ComponentText.BUDGET + 1, 0), "too large on its own");
		assertTrue(PlaybackTextLimit.allow(used, ComponentText.BUDGET, 0));
		assertTrue(PlaybackTextLimit.allow(used, ComponentText.BUDGET, 10));
		assertFalse(PlaybackTextLimit.allow(used, 1, 20), "window budget used up");
		assertTrue(PlaybackTextLimit.allow(used, 1, PlaybackTextLimit.WINDOW_NANOS + 1), "next window");
	}

	@Test
	void longTextsAreNotWrapped() {
		assertTrue(PlaybackTextLimit.wrapAllowed(FormattedText.of("hello\nworld")));
		assertTrue(PlaybackTextLimit.wrapAllowed(Component.literal("a".repeat(PlaybackTextLimit.MAX_WRAP_CHARS))));
		assertFalse(PlaybackTextLimit.wrapAllowed(Component.literal("a".repeat(PlaybackTextLimit.MAX_WRAP_CHARS))
				.append(Component.literal("b"))), "characters of all parts count");
		assertTrue(PlaybackTextLimit.wrapAllowed(Component.literal("\n".repeat(PlaybackTextLimit.MAX_WRAP_BREAKS))),
				"exact line-break limit is allowed");
		assertFalse(PlaybackTextLimit.wrapAllowed(Component.literal("\n".repeat(PlaybackTextLimit.MAX_WRAP_BREAKS + 1))),
				"line breaks are counted too");
		// Wrapping copies the rest of the text for every line: 659,000 characters in one message are refused.
		assertFalse(PlaybackTextLimit.wrapAllowed(Component.translatableWithFallback("flashbackmcp.test.unknown",
				"%1$s".repeat(1000), Component.literal("a".repeat(659)))));
	}

	@Test
	void costRecordsLanguageAndMatchesComponentText() {
		Language language = Language.getInstance();
		TranslatableContents translatable = (TranslatableContents) Component.translatableWithFallback(
				"flashbackmcp.test.unknown", "Hello %1$s", Component.literal("world")).getContents();
		PlaybackTextLimit.Cost cost = PlaybackTextLimit.cost(translatable, language);
		assertSame(language, cost.language());
		assertEquals(ComponentText.translationCost(translatable), cost.cost());
		assertEquals(ComponentText.TOO_LARGE, PlaybackTextLimit.placeholder());
	}
}
