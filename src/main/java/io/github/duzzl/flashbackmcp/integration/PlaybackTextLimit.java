package io.github.duzzl.flashbackmcp.integration;

import io.github.duzzl.flashbackmcp.analysis.decode.ComponentText;
import java.util.Optional;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.util.Unit;

/**
 * Work limit for translated text while a replay opened by Flashback MCP plays. The game renders replay chat, titles,
 * boss bars, entity names, text displays, team prefixes and suffixes, scoreboard names, signs and items without an
 * effective structural limit: vanilla 26.4's bounded visit only counts text parts handed to the consumer, so a nested
 * translation referencing one argument several times around an empty leaf expands exponentially without tripping it.
 * Each translation is costed before it is rendered: one above {@link ComponentText#BUDGET}, or one that would take a
 * thread over {@link #WINDOW_BUDGET} within {@link #WINDOW_NANOS} (many translations just under the limit, or text
 * drawn every frame), is rendered as {@link ComponentText#TOO_LARGE} instead. Normal play and replays opened outside
 * Flashback MCP are untouched.
 */
public final class PlaybackTextLimit {
	static final long WINDOW_BUDGET = 2 * ComponentText.BUDGET;
	static final long WINDOW_NANOS = 50_000_000;

	/**
	 * Characters, and line breaks, of one text the game may wrap into lines while the limit is on (chat, tab list,
	 * text displays, tooltips, dialogs). Wrapping copies the rest of the text for every line it cuts, so its work grows
	 * with characters times lines; the units charged per translation are linear, and the work of one wrap is done after
	 * the charge. With these caps one wrap stays far below the {@link #WINDOW_NANOS} the window budget assumes for its
	 * units.
	 */
	static final int MAX_WRAP_CHARS = 8_192;
	static final int MAX_WRAP_BREAKS = 256;

	private static volatile boolean active;
	/** Per thread: work charged in the current window, and when the window started. */
	private static final ThreadLocal<long[]> USED = ThreadLocal.withInitial(() -> new long[]{0, Long.MIN_VALUE});

	/** Cost of one translation instance with the language it was computed for (a resource reload recomputes it). */
	public record Cost(Object language, long cost) {
	}

	private PlaybackTextLimit() {
	}

	public static boolean active() {
		return active;
	}

	public static void setActive(boolean value) {
		active = value;
	}

	public static Cost cost(TranslatableContents translatable, Object language) {
		return new Cost(language, ComponentText.translationCost(translatable));
	}

	/** Whether a translation with this cost may be rendered now; if so, its cost is charged to this thread. */
	public static boolean allow(long cost) {
		return allow(USED.get(), cost, System.nanoTime());
	}

	static boolean allow(long[] used, long cost, long now) {
		if (cost > ComponentText.BUDGET) {
			return false;
		}
		if (used[1] == Long.MIN_VALUE || now - used[1] > WINDOW_NANOS) {
			used[0] = 0;
			used[1] = now;
		}
		if (cost > WINDOW_BUDGET - used[0]) {
			return false;
		}
		used[0] += cost;
		return true;
	}

	public static String placeholder() {
		return ComponentText.TOO_LARGE;
	}

	/** Whether a text may be wrapped now; otherwise the caller wraps {@link #placeholder()} instead. */
	public static boolean wrapAllowed(FormattedText text) {
		int[] counts = new int[2];
		Optional<Unit> stopped = text.visit(part -> {
			int remaining = MAX_WRAP_CHARS - counts[0];
			if (part.length() > remaining) {
				return FormattedText.STOP_ITERATION;
			}
			counts[0] += part.length();
			for (int i = 0; i < part.length(); i++) {
				if (part.charAt(i) == '\n' && ++counts[1] > MAX_WRAP_BREAKS) {
					return FormattedText.STOP_ITERATION;
				}
			}
			return Optional.empty();
		}, Unit.INSTANCE);
		return stopped.isEmpty();
	}
}
