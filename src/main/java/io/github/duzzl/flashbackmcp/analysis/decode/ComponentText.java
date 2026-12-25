package io.github.duzzl.flashbackmcp.analysis.decode;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.ObjectContents;
import net.minecraft.network.chat.contents.TranslatableContents;

/**
 * Plain text of components from a recording, with a work budget. A translatable component can reference one
 * argument many times, so a small nested component expands to exponentially much text, and
 * {@link Component#getString()} would render all of it. {@link #cost} is also what the playback gate's text check
 * uses.
 */
public final class ComponentText {
	/** Visited parts plus characters a component may expand to; larger ones are replaced by {@link #TOO_LARGE}. */
	public static final long BUDGET = 1_000_000;
	public static final String TOO_LARGE = "[text too large]";
	/** Same pattern as TranslatableContents.FORMAT_PATTERN. */
	private static final Pattern FORMAT = Pattern.compile("%(?:(\\d+)\\$)?([A-Za-z%]|$)");

	private ComponentText() {
	}

	static String plain(Component component) {
		return cost(component, new IdentityHashMap<>()) <= BUDGET ? component.getString() : TOO_LARGE;
	}

	/** Plain text of translation arguments, within one budget for all of them (the rest is cut off). */
	static List<String> plainArgs(Object[] args) {
		Map<Component, Long> known = new IdentityHashMap<>();
		List<String> result = new ArrayList<>();
		long total = 0;
		for (Object arg : args) {
			String text = arg instanceof Component component ? null : String.valueOf(arg);
			total = add(total, text != null ? text.length() : cost((Component) arg, known));
			if (total > BUDGET) {
				result.add(TOO_LARGE);
				break;
			}
			result.add(text != null ? text : ((Component) arg).getString());
		}
		return result;
	}

	/**
	 * Upper bound of the work {@code getString()} does for this component. Each component is costed once, so this
	 * is linear in the size of the component even when its arguments are referenced many times.
	 */
	static long cost(Component component, Map<Component, Long> known) {
		Long cached = known.get(component);
		if (cached != null) {
			return cached;
		}
		// A component that contains itself (impossible from the codec) counts as too large.
		known.put(component, BUDGET + 1);
		long cost = 1;
		if (component.getContents() instanceof TranslatableContents translatable) {
			cost = add(cost, templateCost(translatable, known));
		} else if (component.getContents() instanceof ObjectContents object) {
			// Renders as its fallback, which can be any component, so cost it like a sibling.
			cost = add(cost, object.fallback().isPresent()
					? cost(object.fallback().get(), known)
					: object.contents().defaultFallback().length());
		} else {
			// Other contents resolve locally (keybind names) or are plain text; stop visiting once over budget.
			long[] visited = {0};
			component.getContents().visitUnbounded(text -> {
				visited[0] = add(visited[0] + 1, text.length());
				return visited[0] > BUDGET ? Optional.of(Boolean.TRUE) : Optional.empty();
			});
			cost = add(cost, visited[0]);
		}
		for (Component sibling : component.getSiblings()) {
			if (cost > BUDGET) {
				break;
			}
			cost = add(cost, cost(sibling, known));
		}
		known.put(component, cost);
		return cost;
	}

	/**
	 * Upper bound of the work rendering this translation does, with the current language (resource packs included),
	 * capped at {@link #BUDGET} + 1.
	 */
	public static long translationCost(TranslatableContents translatable) {
		return add(1, templateCost(translatable, new IdentityHashMap<>()));
	}

	static boolean tooLarge(TranslatableContents translatable) {
		return translationCost(translatable) > BUDGET;
	}

	/** Mirrors TranslatableContents.decomposeTemplate, counting each argument reference with the argument's cost. */
	private static long templateCost(TranslatableContents translatable, Map<Component, Long> known) {
		Language language = Language.getInstance();
		String template = translatable.getFallback() != null
				? language.getOrDefault(translatable.getKey(), translatable.getFallback())
				: language.getOrDefault(translatable.getKey());
		Object[] args = translatable.getArgs();
		// Covers the literal parts, and the whole template when it is malformed and rendered as text.
		long cost = template.length();
		Matcher matcher = FORMAT.matcher(template);
		int next = 0;
		while (matcher.find() && cost <= BUDGET) {
			if (!"s".equals(matcher.group(2))) {
				continue;
			}
			int index;
			try {
				index = matcher.group(1) != null ? Integer.parseInt(matcher.group(1)) - 1 : next++;
			} catch (NumberFormatException e) {
				break;
			}
			if (index < 0 || index >= args.length) {
				continue;
			}
			Object arg = args[index];
			cost = add(cost + 1, arg instanceof Component argComponent ? cost(argComponent, known) : String.valueOf(arg).length());
		}
		return cost;
	}

	private static long add(long a, long b) {
		return Math.min(a + b, BUDGET + 1);
	}
}
