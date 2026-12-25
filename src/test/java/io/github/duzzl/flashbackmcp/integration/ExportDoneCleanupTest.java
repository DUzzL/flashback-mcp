package io.github.duzzl.flashbackmcp.integration;

import com.mojang.blaze3d.platform.NativeImage;
import com.moulberry.flashback.combo_options.ExportProjection;
import com.moulberry.flashback.combo_options.VideoCodec;
import com.moulberry.flashback.combo_options.VideoContainer;
import com.moulberry.flashback.editor.ui.windows.ExportDoneWindow;
import com.moulberry.flashback.exporting.ExportSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExportDoneCleanupTest {
	@TempDir
	Path tempDir;

	@AfterEach
	void cleanWindow() throws Exception {
		ExportDoneCleanup.clearTrackedForTest();
		Field entriesField = ExportDoneWindow.class.getDeclaredField("entries");
		entriesField.setAccessible(true);
		@SuppressWarnings("unchecked")
		List<Object> entries = (List<Object>) entriesField.get(null);
		Field thumbField = ExportDoneWindow.FinishedExportEntry.class.getDeclaredField("thumbnail");
		thumbField.setAccessible(true);
		for (Object entry : entries) {
			Object thumb = thumbField.get(entry);
			if (thumb instanceof AutoCloseable c) {
				c.close();
			}
		}
		entries.clear();
	}

	private ExportSettings settings(String name, String filename) {
		return new ExportSettings(name, null, null, 0f, 0f, 16, 16, 0, 0,
				ExportProjection.PERSPECTIVE, 1.0f, 30, false, false,
				VideoContainer.PNG_SEQUENCE, VideoCodec.PNG, "png", 0, false, false, true, false,
				null, tempDir.resolve(filename), null);
	}

	private static long nativePixels(NativeImage image) throws Exception {
		Field pixels = NativeImage.class.getDeclaredField("pixels");
		pixels.setAccessible(true);
		return pixels.getLong(image);
	}

	@Test
	void interceptAddClosesTrackedMcpThumbnailAndIgnoresManualUserExport() throws Exception {
		ExportSettings mcp = settings("Flashback MCP", "preview.png");
		ExportSettings manual = settings("Manual Export", "manual.mp4");
		ExportDoneCleanup.track(mcp);

		NativeImage mcpThumb = new NativeImage(4, 4, false);
		NativeImage manualThumb = new NativeImage(4, 4, false);
		try {
			assertTrue(nativePixels(mcpThumb) != 0L);
			var mcpEntry = new ExportDoneWindow.FinishedExportEntry(mcp, mcp.output(), false, mcpThumb, 0.1, 128);
			var manualEntry = new ExportDoneWindow.FinishedExportEntry(manual, manual.output(), false, manualThumb, 1.0, 1024);

			assertTrue(ExportDoneCleanup.interceptAdd(mcpEntry));
			assertFalse(ExportDoneCleanup.isTracked(mcp));
			assertEquals(0L, nativePixels(mcpThumb), "MCP thumbnail must be closed immediately");

			assertFalse(ExportDoneCleanup.interceptAdd(manualEntry));
			assertTrue(nativePixels(manualThumb) != 0L, "Manual user export thumbnail must stay open");
		} finally {
			mcpThumb.close();
			manualThumb.close();
		}
	}

	@Test
	void removeAndCloseFallbackCleansOnlyMcpEntryFromExportDoneWindow() throws Exception {
		ExportSettings mcp = settings("Flashback MCP", "preview2.png");
		ExportSettings manual = settings("User Render", "user.mp4");
		ExportDoneCleanup.track(mcp);

		NativeImage mcpThumb = new NativeImage(4, 4, false);
		NativeImage manualThumb = new NativeImage(4, 4, false);
		try {
			var mcpEntry = new ExportDoneWindow.FinishedExportEntry(mcp, mcp.output(), false, mcpThumb, 0.1, 128);
			var manualEntry = new ExportDoneWindow.FinishedExportEntry(manual, manual.output(), false, manualThumb, 2.0, 2048);

			// Simulate mixin not applied: both entries land directly in ExportDoneWindow.entries.
			ExportDoneWindow.addFinishedExportEntry(manualEntry);
			ExportDoneWindow.addFinishedExportEntry(mcpEntry);
			assertTrue(ExportDoneWindow.isDone());

			assertTrue(ExportDoneCleanup.removeAndClose(mcp));
			assertEquals(0L, nativePixels(mcpThumb), "MCP thumbnail must be closed on fallback cleanup");
			assertTrue(nativePixels(manualThumb) != 0L, "Manual export thumbnail must remain open");
			assertTrue(ExportDoneWindow.isDone(), "Manual export entry must stay in ExportDoneWindow");

			// Second cleanup call is a harmless no-op.
			assertFalse(ExportDoneCleanup.removeAndClose(mcp));
		} finally {
			mcpThumb.close();
			manualThumb.close();
		}
	}

	@Test
	void trackedSetIsBounded() {
		ExportSettings first = settings("Flashback MCP", "f0.png");
		ExportDoneCleanup.track(first);
		ExportSettings last = first;
		for (int i = 1; i <= 520; i++) {
			last = settings("Flashback MCP", "f" + i + ".png");
			ExportDoneCleanup.track(last);
		}
		assertFalse(ExportDoneCleanup.isTracked(first), "Oldest tracked entry must be evicted past cap");
		assertTrue(ExportDoneCleanup.isTracked(last), "Newest tracked entry must remain tracked");
	}
}
