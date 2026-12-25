package io.github.duzzl.flashbackmcp.integration;

import com.moulberry.flashback.editor.ui.windows.ExportDoneWindow;
import com.moulberry.flashback.exporting.ExportSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Prevents MCP-initiated Flashback exports and preview frames from accumulating entries, off-heap thumbnail
 * {@code NativeImage}s, and GPU {@code TextureResources} in Flashback's {@link ExportDoneWindow}.
 *
 * <p>Exports started by Flashback MCP are tracked by {@link ExportSettings} identity. When the optional
 * {@code ExportDoneWindowMixin} is active, {@link #interceptAdd} closes the thumbnail immediately and cancels adding
 * the entry. As a fallback (if the mixin was skipped), {@link #removeAndClose} removes any matching entry from
 * {@code ExportDoneWindow.entries} on the client thread and closes its resources. Manual exports started by the user
 * in Flashback's own UI are never tracked and pass through untouched.
 */
public final class ExportDoneCleanup {
	private static final Logger LOGGER = LoggerFactory.getLogger("Flashback MCP");
	private static final int MAX_TRACKED = 512;

	private static final class IdentityKey {
		private final ExportSettings settings;

		IdentityKey(ExportSettings settings) {
			this.settings = settings;
		}

		@Override
		public boolean equals(Object other) {
			return other instanceof IdentityKey key && key.settings == settings;
		}

		@Override
		public int hashCode() {
			return System.identityHashCode(settings);
		}
	}

	private static final Map<IdentityKey, Boolean> TRACKED = new LinkedHashMap<>(64, 0.75f, false) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<IdentityKey, Boolean> eldest) {
			return size() > MAX_TRACKED;
		}
	};

	private static final AtomicBoolean WARNED = new AtomicBoolean();
	private static volatile Fields cachedFields;

	private record Fields(Field entries, Field entrySettings, Field entryThumbnail, Field entryUploaded) {
	}

	private ExportDoneCleanup() {
	}

	/** Marks an {@link ExportSettings} created by Flashback MCP so its ExportDoneWindow entry is suppressed/cleaned. */
	static void track(ExportSettings settings) {
		if (settings == null) {
			return;
		}
		synchronized (TRACKED) {
			TRACKED.put(new IdentityKey(settings), Boolean.TRUE);
		}
	}

	/** Stops tracking {@code settings}. Returns true if it was tracked. */
	static boolean untrack(ExportSettings settings) {
		if (settings == null) {
			return false;
		}
		synchronized (TRACKED) {
			return TRACKED.remove(new IdentityKey(settings)) != null;
		}
	}

	static boolean isTracked(ExportSettings settings) {
		if (settings == null) {
			return false;
		}
		synchronized (TRACKED) {
			return TRACKED.containsKey(new IdentityKey(settings));
		}
	}

	static void clearTrackedForTest() {
		synchronized (TRACKED) {
			TRACKED.clear();
		}
	}

	/**
	 * Called by {@code ExportDoneWindowMixin} at the head of {@link ExportDoneWindow#addFinishedExportEntry}.
	 *
	 * @return true if the entry belongs to Flashback MCP (its resources were closed and the caller should cancel
	 * adding it to the window); false if it belongs to a manual user export
	 */
	public static boolean interceptAdd(ExportDoneWindow.FinishedExportEntry entry) {
		if (entry == null) {
			return false;
		}
		Fields fields = fields();
		if (fields == null) {
			return false;
		}
		try {
			Object settingsObj = fields.entrySettings().get(entry);
			if (!(settingsObj instanceof ExportSettings settings)) {
				return false;
			}
			if (!untrack(settings)) {
				return false;
			}
			closeResources(entry, fields);
			return true;
		} catch (Throwable t) {
			warnOnce("Could not intercept Flashback ExportDoneWindow entry", t);
			return false;
		}
	}

	/**
	 * Client thread fallback. Untracks {@code settings} and removes any matching entry from
	 * {@code ExportDoneWindow.entries}, closing its thumbnail and uploaded GPU texture if present.
	 */
	static boolean removeAndClose(ExportSettings settings) {
		if (settings == null) {
			return false;
		}
		untrack(settings);
		Fields fields = fields();
		if (fields == null) {
			return false;
		}
		boolean removed = false;
		try {
			Object rawEntries = fields.entries().get(null);
			if (!(rawEntries instanceof List<?> list)) {
				return false;
			}
			Iterator<?> it = list.iterator();
			while (it.hasNext()) {
				Object entry = it.next();
				if (entry != null && fields.entrySettings().get(entry) == settings) {
					closeResources(entry, fields);
					it.remove();
					removed = true;
				}
			}
		} catch (Throwable t) {
			warnOnce("Could not clean up Flashback ExportDoneWindow entry", t);
		}
		return removed;
	}

	private static void closeResources(Object entry, Fields fields) {
		try {
			Object thumbnail = fields.entryThumbnail().get(entry);
			if (thumbnail instanceof AutoCloseable closeable) {
				closeable.close();
			}
		} catch (Throwable t) {
			warnOnce("Could not close Flashback export thumbnail", t);
		}
		try {
			Object uploaded = fields.entryUploaded().get(entry);
			if (uploaded instanceof AutoCloseable closeable) {
				closeable.close();
				fields.entryUploaded().set(entry, null);
			}
		} catch (Throwable t) {
			warnOnce("Could not close Flashback export thumbnail GPU texture", t);
		}
	}

	private static Fields fields() {
		Fields resolved = cachedFields;
		if (resolved != null) {
			return resolved;
		}
		try {
			Field entries = ExportDoneWindow.class.getDeclaredField("entries");
			entries.setAccessible(true);
			Class<?> entryClass = ExportDoneWindow.FinishedExportEntry.class;
			Field settings = entryClass.getDeclaredField("settings");
			settings.setAccessible(true);
			Field thumbnail = entryClass.getDeclaredField("thumbnail");
			thumbnail.setAccessible(true);
			Field uploaded = entryClass.getDeclaredField("uploaded");
			uploaded.setAccessible(true);
			resolved = new Fields(entries, settings, thumbnail, uploaded);
			cachedFields = resolved;
			return resolved;
		} catch (Throwable t) {
			warnOnce("Flashback ExportDoneWindow fields changed; export thumbnail cleanup disabled", t);
			return null;
		}
	}

	private static void warnOnce(String message, Throwable t) {
		if (WARNED.compareAndSet(false, true)) {
			LOGGER.warn("{}: {}", message, t.toString());
		}
	}
}
