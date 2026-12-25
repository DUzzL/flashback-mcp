package io.github.duzzl.flashbackmcp.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import io.github.duzzl.flashbackmcp.integration.EditorBridge;
import io.github.duzzl.flashbackmcp.integration.ExportBridge;
import io.github.duzzl.flashbackmcp.integration.FlashbackBridge;
import io.github.duzzl.flashbackmcp.timeline.TimelinePart;
import io.github.duzzl.mcpcore.jobs.JobContext;
import io.github.duzzl.mcpcore.jobs.JobManager;
import io.github.duzzl.mcpcore.tools.ToolException;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;
import io.github.duzzl.replaycore.project.BusyFiles;
import io.github.duzzl.replaycore.project.ProjectStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Security regression tests for BriefTools (output collision/cleanup and scenes resource cap). */
class BriefToolsSecurityTest {
	@TempDir
	Path dir;

	private static final JobContext NOOP_JOB = new JobContext() {
		@Override
		public void progress(double fraction, String message) {
		}

		@Override
		public boolean isCancelled() {
			return false;
		}
	};

	@Test
	void ensureOutputFreeRefusesDifferentlyCasedExistingDirectoryAndFile() throws Exception {
		Path output = Files.createDirectories(dir.resolve("output"));
		Path existingDir = Files.createDirectory(output.resolve("Final"));
		Files.writeString(existingDir.resolve("keep.txt"), "human data");

		assertThrows(ToolException.class,
				() -> BriefTools.ensureOutputFree(output.resolve("final"), "final", "mp4"));
		assertTrue(Files.exists(existingDir.resolve("keep.txt")));

		Path existingFile = Files.writeString(output.resolve("Clip.MP4"), "video");
		assertThrows(ToolException.class,
				() -> BriefTools.ensureOutputFree(output.resolve("clip"), "clip", "mp4"));
		assertTrue(Files.exists(existingFile));

		// Unrelated name is allowed.
		BriefTools.ensureOutputFree(output.resolve("fresh"), "fresh", "mp4");
	}

	@Test
	void cleanupCreatedDeletesOnlyTrackedPathsAndHandlesRegularFiles() throws Exception {
		Path output = Files.createDirectories(dir.resolve("output"));
		Path preExisting = Files.createDirectory(output.resolve("Final"));
		Path sentinel = Files.writeString(preExisting.resolve("keep.txt"), "keep");
		Path createdDir = Files.createDirectory(output.resolve("ours"));
		Files.writeString(createdDir.resolve("0.png"), "frame");
		Path createdFile = Files.writeString(output.resolve("ours.mp4"), "partial");

		BriefTools.cleanupCreated(List.of(createdDir, createdFile));

		assertTrue(Files.exists(sentinel), "pre-existing folder must never be deleted");
		assertFalse(Files.exists(createdDir), "tracked directory must be removed");
		assertFalse(Files.exists(createdFile), "tracked regular file must be removed");
	}

	@Test
	void finishRefusesExistingCaseVariantAndNeverDeletesItOnFailure() throws Exception {
		Path output = Files.createDirectories(dir.resolve("output"));
		Path temp = Files.createDirectories(dir.resolve("tmp"));
		Path existing = Files.createDirectory(output.resolve("Final"));
		Path sentinel = Files.writeString(existing.resolve("keep.txt"), "important");

		boolean caseInsensitive = Files.exists(output.resolve("final"));

		Path part1 = Files.createDirectory(temp.resolve("part-01"));
		Files.writeString(part1.resolve("0.png"), "a");
		Path part2 = Files.createDirectory(temp.resolve("part-02"));
		Files.writeString(part2.resolve("0.png"), "b");

		BriefTools tools = newBriefTools();
		SpatialTools.Context open = new SpatialTools.Context("proj", "r1", temp.resolve("r1.zip"));
		ExportBridge.Resolved pngSeq = new ExportBridge.Resolved("png", "png", "png", 1280, 720, 30, 0, false, true, "png");
		List<Object> exported = List.of(newExported(open, part1), newExported(open, part2));

		if (caseInsensitive) {
			// Joined image sequence collision against Final/
			List<Path> createdJoined = new ArrayList<>();
			Throwable joinedErr = invokeFinish(tools, open, "final", output.resolve("final"), pngSeq, exported,
					false, true, temp, createdJoined);
			assertTrue(joinedErr instanceof FileAlreadyExistsException, () -> "unexpected: " + joinedErr);
			assertTrue(createdJoined.isEmpty());
			BriefTools.cleanupCreated(createdJoined);
			assertTrue(Files.exists(sentinel));

			// Separate-files collision against Final/
			List<Path> createdSep = new ArrayList<>();
			Throwable sepErr = invokeFinish(tools, open, "final", output.resolve("final"), pngSeq, exported,
					true, false, temp, createdSep);
			assertTrue(sepErr instanceof FileAlreadyExistsException, () -> "unexpected: " + sepErr);
			assertTrue(createdSep.isEmpty());
			BriefTools.cleanupCreated(createdSep);
			assertTrue(Files.exists(sentinel));
		}

		// Exact-name single-part collision also refuses without touching Final/
		List<Path> createdExact = new ArrayList<>();
		Throwable exactErr = invokeFinish(tools, open, "Final", output.resolve("Final"), pngSeq, List.of(newExported(open, part1)),
				false, false, temp, createdExact);
		assertTrue(exactErr instanceof FileAlreadyExistsException, () -> "unexpected: " + exactErr);
		assertTrue(createdExact.isEmpty());
		BriefTools.cleanupCreated(createdExact);
		assertTrue(Files.exists(sentinel));

		// Control: free name succeeds and leaves Final/keep.txt intact.
		Path freshPart = Files.createDirectory(temp.resolve("fresh-part"));
		Files.writeString(freshPart.resolve("0.png"), "c");
		List<Path> createdFresh = new ArrayList<>();
		Throwable ok = invokeFinish(tools, open, "fresh", output.resolve("fresh"), pngSeq, List.of(newExported(open, freshPart)),
				false, false, temp, createdFresh);
		assertEquals(null, ok);
		assertTrue(Files.exists(output.resolve("fresh").resolve("0.png")));
		assertEquals(List.of(output.resolve("fresh")), createdFresh);
		assertTrue(Files.exists(sentinel));
	}

	@Test
	void scenesResourceCapsAt200AndReportsTotals() {
		FlashbackMcpConfig config = new FlashbackMcpConfig();
		ReplayAnalysis many = new ReplayAnalysis();
		for (int i = 0; i < 250; i++) {
			ReplayAnalysis.Event event = new ReplayAnalysis.Event();
			event.type = "dimension_change";
			event.timeMs = (i + 1) * 1000;
			event.detail = i % 2 == 0 ? "minecraft:the_nether" : "minecraft:overworld";
			many.events.add(event);
		}

		JsonObject capped = BriefTools.scenesResourceJson(many, config);
		JsonArray scenes = capped.getAsJsonArray("scenes");
		assertEquals(200, scenes.size());
		assertEquals(250, capped.get("scenes_total").getAsInt());
		assertTrue(capped.get("scenes_truncated").getAsBoolean());

		ReplayAnalysis few = new ReplayAnalysis();
		for (int i = 0; i < 3; i++) {
			ReplayAnalysis.Event event = new ReplayAnalysis.Event();
			event.type = "dimension_change";
			event.timeMs = (i + 1) * 1000;
			event.detail = "minecraft:overworld";
			few.events.add(event);
		}
		JsonObject small = BriefTools.scenesResourceJson(few, config);
		assertEquals(3, small.getAsJsonArray("scenes").size());
		assertEquals(3, small.get("scenes_total").getAsInt());
		assertFalse(small.get("scenes_truncated").getAsBoolean());
	}

	private static BriefTools newBriefTools() throws Exception {
		Constructor<BriefTools> ctor = BriefTools.class.getDeclaredConstructor(
				JobManager.class, FlashbackBridge.class, EditorBridge.class, ExportBridge.class, ProjectStore.class,
				FlashbackMcpConfig.class, SpatialTools.class, ShotTools.class, BusyFiles.class, ReplayTools.OpenCheck.class);
		ctor.setAccessible(true);
		return ctor.newInstance(null, null, null, null, null, null, null, null, null, null);
	}

	private static Object newExported(SpatialTools.Context context, Path file) throws Exception {
		Class<?> clipRefClass = Class.forName(BriefTools.class.getName() + "$ClipRef");
		Constructor<?> clipRefCtor = clipRefClass.getDeclaredConstructor(double[].class, SpatialTools.Context.class);
		clipRefCtor.setAccessible(true);
		Object clipRef = clipRefCtor.newInstance(null, context);

		Class<?> unitClass = Class.forName(BriefTools.class.getName() + "$Unit");
		Constructor<?> unitCtor = unitClass.getDeclaredConstructor(clipRefClass, TimelinePart.class);
		unitCtor.setAccessible(true);
		Object unit = unitCtor.newInstance(clipRef, null);

		Class<?> exportedClass = Class.forName(BriefTools.class.getName() + "$Exported");
		Constructor<?> exportedCtor = exportedClass.getDeclaredConstructor(unitClass, Path.class, int.class, Integer.class);
		exportedCtor.setAccessible(true);
		return exportedCtor.newInstance(unit, file, 1, null);
	}

	private static Throwable invokeFinish(BriefTools tools, SpatialTools.Context open, String outputName, Path outputBase,
										  ExportBridge.Resolved resolved, List<Object> exported, boolean separate, boolean join,
										  Path temp, List<Path> created) throws Exception {
		Method finish = BriefTools.class.getDeclaredMethod("finish",
				SpatialTools.Context.class, String.class, Path.class, ExportBridge.Resolved.class, List.class,
				boolean.class, boolean.class, String.class, boolean.class, JobContext.class, List.class, Path.class, List.class);
		finish.setAccessible(true);
		try {
			finish.invoke(tools, open, outputName, outputBase, resolved, exported, separate, join, "ffmpeg", false,
					NOOP_JOB, new ArrayList<String>(), temp, created);
			return null;
		} catch (InvocationTargetException e) {
			return e.getCause();
		}
	}
}
