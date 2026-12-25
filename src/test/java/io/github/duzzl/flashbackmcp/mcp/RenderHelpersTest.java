package io.github.duzzl.flashbackmcp.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.duzzl.flashbackmcp.brief.BriefFields;
import io.github.duzzl.flashbackmcp.integration.ExportBridge;
import io.github.duzzl.flashbackmcp.timeline.TimelineCompiler;
import io.github.duzzl.flashbackmcp.timeline.TimelinePart;
import io.github.duzzl.mcpcore.tools.Schema;
import io.github.duzzl.mcpcore.tools.Tool;
import io.github.duzzl.mcpcore.tools.ToolException;
import io.github.duzzl.mcpcore.tools.ToolResult;
import io.github.duzzl.replaycore.brief.Brief;
import io.github.duzzl.replaycore.brief.Presets;
import io.github.duzzl.replaycore.shots.CameraKey;
import io.github.duzzl.replaycore.shots.Plan;
import io.github.duzzl.replaycore.shots.Shot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure helpers behind render, previews and the tool list. */
class RenderHelpersTest {
	@Test
	void stallMessageSaysWhatToDo() {
		String message = ExportRunner.stallMessage("part 2/3", 0, 210, 180);
		assertTrue(message.contains("part 2/3") && message.contains("frame 0/210") && message.contains("restart the game"), message);
		assertTrue(message.contains("render.stallTimeoutSeconds"), message);
		assertTrue(ExportRunner.stallMessage("x", -1, 0, 5).contains("frame 0/0"));
	}

	/** Stands in for a call on the client thread: like it, it fails at once when the thread is interrupted. */
	private static Void clientThreadCall(List<String> log, String what) throws InterruptedException {
		Thread.sleep(1);
		log.add(what);
		return null;
	}

	@Test
	void theSceneIsPutBackAfterACancelledPreview() throws Exception {
		List<String> log = new java.util.ArrayList<>();
		// Rendering a frame ends a cancelled wait with the interrupt flag set again.
		InterruptedException cancelled = assertThrows(InterruptedException.class, () -> ShotTools.withCleanup(() -> {
			Thread.currentThread().interrupt();
			throw new InterruptedException("cancelled");
		}, () -> clientThreadCall(log, "restored"), problem -> log.add("later")));
		assertEquals("cancelled", cancelled.getMessage());
		assertEquals(List.of("restored"), log);
		assertTrue(Thread.interrupted(), "the cancel stays visible to the job");

		// Cancelled a second time while the scene is being put back.
		log.clear();
		boolean[] again = {true};
		assertEquals("result", ShotTools.withCleanup(() -> "result", () -> {
			if (again[0]) {
				again[0] = false;
				Thread.currentThread().interrupt();
			}
			return clientThreadCall(log, "restored");
		}, problem -> log.add("later")));
		assertEquals(List.of("restored"), log);
		assertTrue(Thread.interrupted());
	}

	@Test
	void aSceneThatCannotBePutBackYetKeepsTheResultAndIsDeferred() throws Exception {
		List<String> log = new java.util.ArrayList<>();
		assertEquals("result", ShotTools.withCleanup(() -> "result", () -> {
			throw new java.io.IOException("Flashback is exporting a video.");
		}, problem -> log.add(problem.getMessage())));
		assertEquals(List.of("Flashback is exporting a video."), log);
		assertFalse(Thread.currentThread().isInterrupted());
		java.io.IOException stall = assertThrows(java.io.IOException.class, () -> ShotTools.withCleanup(() -> {
			throw new java.io.IOException("stalled");
		}, () -> {
			throw new IllegalStateException("busy");
		}, problem -> log.add(problem.getMessage())));
		assertEquals("stalled", stall.getMessage(), "the reason of the failure stays the one reported");
		assertEquals("busy", log.getLast());
	}

	@Test
	void renderRequestOverridesTheBrief() {
		JsonObject args = JsonParser.parseString("{\"width\":1080,\"height\":1920,\"hide\":[\"players\"],\"separate_files\":true}").getAsJsonObject();
		BriefTools.RenderRequest request = BriefTools.RenderRequest.from(args);
		assertTrue(request.overridesBrief());
		assertTrue(request.separateFiles());
		assertFalse(BriefTools.RenderRequest.from(JsonParser.parseString("{\"separate_files\":true,\"output_name\":\"a\"}").getAsJsonObject())
				.overridesBrief(), "separate files and the name change nothing that was approved");
		assertTrue(BriefTools.RenderRequest.from(JsonParser.parseString("{\"encoder\":\"libopenh264\"}").getAsJsonObject()).overridesBrief(),
				"an encoder changes the approved output");
		assertTrue(BriefTools.RenderRequest.from(JsonParser.parseString("{\"brightness\":true}").getAsJsonObject()).overridesBrief());

		Brief brief = BriefFields.validate(JsonParser.parseString(
				"{\"preset\":\"cinematic\",\"fps\":30,\"fov\":50,\"width\":1920,\"height\":1080,\"fixed_daytime\":6000,"
						+ "\"render_preset\":\"default\",\"container\":\"mp4\",\"codec\":\"h264\",\"brightness\":true}")
				.getAsJsonObject()).brief();
		BriefTools.RenderRequest effective = request.over(brief);
		assertEquals(1080, effective.width());
		assertEquals(1920, effective.height());
		assertEquals(30, effective.fps());
		assertEquals(50, effective.fov());
		assertEquals(6000L, effective.fixedDaytime());
		assertEquals("default", effective.preset());
		assertEquals("mp4", effective.container());
		assertEquals("h264", effective.codec());
		assertNull(effective.encoder());
		assertEquals(Boolean.TRUE, effective.view().brightness());
		assertEquals(List.of("players"), effective.hide(), "the call's hide list replaces the brief's");
		assertNull(effective.options().renderNameTags(), "name tags stay as Flashback has them");
		assertNull(effective.options().validate());

		BriefTools.RenderRequest fromBrief = BriefTools.RenderRequest.from(new JsonObject()).over(brief);
		assertTrue(fromBrief.hides("nametags"));
		assertEquals(Boolean.FALSE, fromBrief.options().renderNameTags());
		assertNull(BriefTools.RenderRequest.from(new JsonObject()).over(null).preset());
		assertEquals("Unknown render_preset 'mp4_custom'. Valid values: default", BriefTools.RenderRequest.from(
				JsonParser.parseString("{\"render_preset\":\"mp4_custom\"}").getAsJsonObject()).options().validate());
	}

	@Test
	void partsAreJoinedOnlyWhenFfmpegAndTheContainerAllowIt() {
		ExportBridge.Resolved mp4 = resolved("mp4", false);
		ExportBridge.Resolved gif = resolved("gif", false);
		ExportBridge.Resolved png = resolved("png_sequence", true);
		String missing = "/no/such/ffmpeg";
		assertNull(BriefTools.joinProblem(1, false, mp4, missing), "one part needs no join");
		assertNull(BriefTools.joinProblem(3, true, mp4, missing), "separate files need no join");
		assertNull(BriefTools.joinProblem(3, false, png, missing), "frames are joined without ffmpeg");
		String noFfmpeg = BriefTools.joinProblem(3, false, mp4, missing);
		assertTrue(noFfmpeg != null && noFfmpeg.contains("paths.ffmpegPath"), noFfmpeg);
		String noGif = BriefTools.joinProblem(2, false, gif, missing);
		assertTrue(noGif != null && noGif.contains("gif files cannot be joined"), noGif);
	}

	private static ExportBridge.Resolved resolved(String container, boolean sequence) {
		return new ExportBridge.Resolved(container, "h264", "libopenh264", 640, 360, 30, 0, false, sequence,
				sequence ? "png" : container);
	}

	@Test
	void framesFollowTheOutputAspectRatio() {
		assertArrayEquals(new int[]{480, 270}, SpatialTools.frameSize(null, null, 16.0 / 9, 480));
		assertArrayEquals(new int[]{270, 480}, SpatialTools.frameSize(null, null, 9.0 / 16, 480), "vertical output gives vertical previews");
		assertArrayEquals(new int[]{404, 720}, SpatialTools.frameSize(null, 720, 9.0 / 16, 480));
		assertArrayEquals(new int[]{640, 360}, SpatialTools.frameSize(640, null, 16.0 / 9, 480));
		assertArrayEquals(new int[]{720, 1280}, SpatialTools.frameSize(720, 1280, 16.0 / 9, 480));
	}

	@Test
	void sheetsStayRoughlySquare() {
		assertEquals(2, SpatialTools.sheetColumns(6, 480, 270));
		assertEquals(3, SpatialTools.sheetColumns(12, 480, 270));
		// Vertical frames need more columns than rows.
		assertEquals(4, SpatialTools.sheetColumns(6, 270, 480));
		assertEquals(1, SpatialTools.sheetColumns(1, 270, 480));
	}

	@Test
	void toolListLeavesOutWorldLimitsButToolsStillEnforceThem() {
		JsonObject schema = Schema.object()
				.property("x", ReplayTools.coordinate(false))
				.property("y", ReplayTools.coordinate(true))
				.property("yaw", Schema.number().minimum(-360).maximum(360))
				.property("points", Schema.array(Schema.object().property("z", ReplayTools.coordinate(false))))
				.build();
		Tool tool = new Tool("demo", "Demo", "Demo.", schema, true, args -> ToolResult.text("ok"));
		String listed = tool.toJson().get("inputSchema").toString();
		assertFalse(listed.contains("3.0E7") || listed.contains("30000000") || listed.contains("20000"), listed);
		assertTrue(listed.contains("-360"), "meaningful bounds stay");
		assertTrue(tool.inputSchema().toString().contains("30000000"), "the validated schema keeps the limits");
		assertFalse(listed.contains("additionalProperties"), listed);
		assertFalse(tool.toJson().getAsJsonObject("annotations").has("title"), "the title is sent once");

		JsonObject shortForm = Schema.object().allowAdditional().property("shot_id", Schema.string()).build();
		Tool update = new Tool("update_demo", "Update", "Update.", schema, shortForm, false, args -> ToolResult.text("ok"));
		assertEquals(shortForm, update.toJson().get("inputSchema"));
	}

	@Test
	void confirmBriefKeepsTheBriefsLook() {
		Brief brief = BriefFields.validate(JsonParser.parseString(
				"{\"preset\":\"cinematic\",\"hide\":[\"hud\",\"chat\",\"nametags\",\"players\"],\"fov\":70}").getAsJsonObject()).brief();
		Plan plan = new Plan();
		Shot shot = new Shot();
		shot.id = "sh1";
		plan.shots.add(shot);
		Map<String, Plan> plans = Map.of("r1", plan);
		assertNull(BriefTools.lookOverrides(brief, plans), "no look of its own");
		shot.hidePlayers = true;
		shot.fov = 70;
		assertNull(BriefTools.lookOverrides(brief, plans), "the brief's own values");
		shot.hidePlayers = false;
		String refused = BriefTools.lookOverrides(brief, plans);
		assertTrue(refused != null && refused.contains("sh1 (hide_players)"), refused);
		shot.hidePlayers = null;
		shot.fov = 30;
		refused = BriefTools.lookOverrides(brief, plans);
		assertTrue(refused != null && refused.contains("sh1 (fov)") && refused.contains("fov 70"), refused);
	}

	@Test
	void timeMapPlacesShotsInTheVideoAndMapsReplayTimes() throws Exception {
		Plan plan = new Plan();
		plan.shots.add(shot("r1", "sh1", 10_000, 14_000, 2000));
		plan.shots.add(shot("r1", "sh2", 20_000, 21_000, 4000));
		// Replay time skips ahead at the cut, so Flashback exports two parts.
		List<TimelinePart> parts = TimelineCompiler.compile(plan);
		assertEquals(2, parts.size());
		JsonArray map = BriefTools.timeMap(parts.get(0), 5000, null);
		map.addAll(BriefTools.timeMap(parts.get(1), 5000 + parts.get(0).videoLengthMs(), null));
		assertEquals(2, map.size());
		JsonObject first = map.get(0).getAsJsonObject();
		assertEquals(5.0, first.get("video_start_seconds").getAsDouble());
		assertEquals(7.0, first.get("video_end_seconds").getAsDouble());
		assertEquals(10.0, first.get("replay_start_seconds").getAsDouble());
		assertEquals(14.0, first.get("replay_end_seconds").getAsDouble());
		assertEquals(2.0, first.get("speed").getAsDouble());
		JsonObject second = map.get(1).getAsJsonObject();
		assertEquals(7.0, second.get("video_start_seconds").getAsDouble(), "the next part follows without a gap");
		assertEquals(11.0, second.get("video_end_seconds").getAsDouble());
		assertEquals(0.25, second.get("speed").getAsDouble(), "slow motion");
		assertFalse(first.has("file"));
		assertEquals("01-r1-sh1.mp4", BriefTools.timeMap(parts.get(0), 0, "01-r1-sh1.mp4").get(0).getAsJsonObject().get("file").getAsString());

		// 12 s in r1 is 2 s of replay into sh1, at 2x 1 s of video: 6 s in the video.
		JsonArray times = TimeMaps.videoTimes(map, "r1", 12_000);
		assertEquals(1, times.size());
		assertEquals(6.0, times.get(0).getAsJsonObject().get("video_seconds").getAsDouble());
		assertEquals(7.0 + 2.0, TimeMaps.videoTimes(map, "r1", 20_500).get(0).getAsJsonObject().get("video_seconds").getAsDouble(), 1e-9);
		assertTrue(TimeMaps.videoTimes(map, "r2", 12_000).isEmpty(), "another replay");
		assertTrue(TimeMaps.videoTimes(map, "r1", 16_000).isEmpty(), "between the shots");
	}

	@Test
	void timeMapUsesFlashbackTicksInsideOnePart() throws Exception {
		Plan plan = new Plan();
		// A continuous cut stays in one part; the second shot's length rounds to whole 50 ms ticks (1.03 s -> 1.05 s).
		plan.shots.add(shot("r1", "sh1", 1_000, 3_000, 2000));
		plan.shots.add(shot("r1", "sh2", 3_000, 4_000, 1030));
		List<TimelinePart> parts = TimelineCompiler.compile(plan);
		assertEquals(1, parts.size());
		JsonArray map = BriefTools.timeMap(parts.getFirst(), 0, null);
		JsonObject second = map.get(1).getAsJsonObject();
		assertEquals(2.0, second.get("video_start_seconds").getAsDouble());
		assertEquals(3.05, second.get("video_end_seconds").getAsDouble(), 1e-9);
		assertEquals(3.0, second.get("replay_start_seconds").getAsDouble());
		assertEquals(4.0, second.get("replay_end_seconds").getAsDouble());
		assertEquals(Math.round(1.0 / 1.05 * 10_000) / 10_000.0, second.get("speed").getAsDouble());
		assertEquals(parts.getFirst().videoLengthMs(), Math.round(second.get("video_end_seconds").getAsDouble() * 1000),
				"the map ends where the part ends");
	}

	@Test
	void promptsDescribeTheFlashbackWorkflow() {
		String text = BriefTools.workflow(Presets.all().get("timelapse"), "30 s of my base");
		assertTrue(text.contains("Flashback MCP") && text.contains("preset \"timelapse\"") && text.contains("30 s of my base"), text);
		assertTrue(text.contains("Never approve anything on your own"), text);
		assertFalse(text.contains("ReplayMod") || text.contains("Replay MCP"), text);
	}

	private static Shot shot(String replayId, String id, long from, long to, long duration) {
		Shot s = new Shot();
		s.id = id;
		s.replayId = replayId;
		s.type = "static";
		s.replayStartMs = from;
		s.replayEndMs = to;
		s.durationMs = duration;
		s.keys = List.of(new CameraKey(0, 0, 70, 0, 0, 0, 0), new CameraKey(duration, 1, 70, 0, 0, 0, 0));
		return s;
	}

	@Test
	void overwriteKeepsFilesThatOnlyShareTheName(@TempDir Path dir) throws Exception {
		Path output = Files.createDirectories(dir.resolve("output"));
		List<Path> own = new java.util.ArrayList<>();
		for (String name : List.of("clip.srt", "clip.wav", "clip.final.mp4", "clip.mp4.bak")) {
			own.add(Files.writeString(output.resolve(name), "the user's"));
		}
		BriefTools.ensureOutputFree(output.resolve("clip"), "clip", "mp4");

		// Earlier renders of that name in other formats, letter cases and as a folder are the output to replace.
		Path video = Files.writeString(output.resolve("Clip.MKV"), "old");
		Path frames = Files.createDirectories(output.resolve("clip"));
		Files.writeString(frames.resolve("0001.png"), "old");
		assertEquals(2, BriefTools.findExistingOutputs(output.resolve("clip"), "clip", "mp4").size());
		assertThrows(ToolException.class, () -> BriefTools.ensureOutputFree(output.resolve("clip"), "clip", "mp4"));
		BriefTools.removeExistingOutputs(output.resolve("clip"), "clip", "mp4");
		assertFalse(Files.exists(video) || Files.exists(frames));
		for (Path file : own) {
			assertTrue(Files.exists(file), file + " is no render and must stay");
		}
		// The render's own extension counts even if it is none of the usual ones.
		Files.writeString(output.resolve("clip.ts"), "old");
		assertThrows(ToolException.class, () -> BriefTools.ensureOutputFree(output.resolve("clip"), "clip", "ts"));
	}

	@Test
	void ensureOutputFreeMessageNamesPathAndPermanentErrorAndOverwriteReplacesOnlyTarget(@TempDir Path dir) throws Exception {
		Path output = Files.createDirectories(dir.resolve("output"));
		Path existing = Files.writeString(output.resolve("clip.mp4"), "old");
		Path unrelated = Files.writeString(output.resolve("clip-2.mp4"), "keep");
		Path outside = Files.writeString(dir.resolve("outside.txt"), "do not touch");
		Path link = Files.createSymbolicLink(output.resolve("clip.mov"), outside);

		ToolException ex = assertThrows(ToolException.class,
				() -> BriefTools.ensureOutputFree(output.resolve("clip"), "clip", "mp4"));
		assertTrue(ex.getMessage().contains(existing.toString()), ex.getMessage());
		assertTrue(ex.getMessage().contains("permanent") && ex.getMessage().contains("do not retry"), ex.getMessage());
		assertTrue(ex.getMessage().contains("overwrite: true"), ex.getMessage());

		BriefTools.removeExistingOutputs(output.resolve("clip"), "clip", "mp4");
		assertFalse(Files.exists(existing));
		assertFalse(Files.exists(link));
		assertTrue(Files.exists(outside), "overwrite must never delete symlink targets");
		assertTrue(Files.exists(unrelated), "overwrite must never delete unrelated siblings");

		BriefTools.RenderRequest ow = BriefTools.RenderRequest.from(JsonParser.parseString("{\"overwrite\":true}").getAsJsonObject());
		assertTrue(ow.overwrite());
		assertFalse(ow.overridesBrief());
		assertTrue(ow.over(new Brief(new JsonObject())).overwrite());
	}
}
