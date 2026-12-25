package io.github.duzzl.flashbackmcp.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import io.github.duzzl.flashbackmcp.integration.ClientThread;
import io.github.duzzl.flashbackmcp.integration.EditorBridge;
import io.github.duzzl.flashbackmcp.integration.ExportBridge;
import io.github.duzzl.flashbackmcp.integration.FlashbackBridge;
import io.github.duzzl.flashbackmcp.project.RenderOptions;
import io.github.duzzl.mcpcore.JobReply;
import io.github.duzzl.mcpcore.McpRegistry;
import io.github.duzzl.mcpcore.jobs.Job;
import io.github.duzzl.mcpcore.jobs.JobLimitException;
import io.github.duzzl.mcpcore.jobs.JobManager;
import io.github.duzzl.mcpcore.tools.Schema;
import io.github.duzzl.mcpcore.tools.Tool;
import io.github.duzzl.mcpcore.tools.ToolException;
import io.github.duzzl.mcpcore.tools.ToolResult;
import io.github.duzzl.replaycore.control.ControlMode;
import io.github.duzzl.replaycore.project.ProjectStore;
import io.github.duzzl.replaycore.project.SafePaths;

import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Function;

/**
 * Render presets, and the low-level fallback next to the shot tools: raw Flashback keyframes of Flashback MCP's own
 * scene and a raw export of a replay range (the last three only in the full tool profile).
 */
public final class KeyframeTools {
	private static final double TPS = FlashbackBridge.TICKS_PER_SECOND;
	private static final String KEYFRAMES = "Flashback keys every keyframe by replay time (rounded to ticks of 1/20 s). "
			+ "Camera positions are eye positions. A timelapse track maps replay time to video time (pairs with both "
			+ "times strictly increasing); without one, the video plays at real speed. 'hold' keeps a keyframe's value until "
			+ "the next one (a hard cut) and is needed on the last keyframe to keep its value afterwards.";

	private final JobManager jobs;
	private final FlashbackBridge bridge;
	private final EditorBridge editor;
	private final ExportBridge export;
	private final ProjectStore projects;
	private final FlashbackMcpConfig config;

	private KeyframeTools(JobManager jobs, FlashbackBridge bridge, EditorBridge editor, ExportBridge export,
						  ProjectStore projects, FlashbackMcpConfig config) {
		this.jobs = jobs;
		this.bridge = bridge;
		this.editor = editor;
		this.export = export;
		this.projects = projects;
		this.config = config;
	}

	public static void register(McpRegistry registry, JobManager jobs, FlashbackBridge bridge, EditorBridge editor,
								ExportBridge export, ProjectStore projects, FlashbackMcpConfig config) {
		KeyframeTools tools = new KeyframeTools(jobs, bridge, editor, export, projects, config);
		tools.registerPresets(registry);
		if (config.server.fullProfile()) {
			tools.registerRaw(registry);
		}
	}

	static Schema renderOptionProperties(Schema schema) {
		return schema
				.property("container", Schema.string().description("Override: container id from list_render_presets, e.g. \"mp4\"."))
				.property("codec", Schema.string().description("Override: video codec id from list_render_presets, e.g. \"h264\"."))
				.property("encoder", Schema.string().description("Override: FFmpeg encoder from list_render_presets."))
				.property("width", Schema.integer().minimum(RenderOptions.MIN_WIDTH).maximum(RenderOptions.MAX_WIDTH).description("Override: even width in pixels."))
				.property("height", Schema.integer().minimum(RenderOptions.MIN_HEIGHT).maximum(RenderOptions.MAX_HEIGHT).description("Override: even height in pixels."))
				.property("fps", Schema.integer().minimum(RenderOptions.MIN_FPS).maximum(RenderOptions.MAX_FPS).description("Override: frames per second."))
				.property("bitrate_kbps", Schema.integer().minimum(RenderOptions.MIN_BITRATE_KBPS).maximum(RenderOptions.MAX_BITRATE_KBPS)
						.description("Override: video bitrate in kbit/s (default: Flashback's setting)."));
	}

	static RenderOptions renderOptions(JsonObject args) {
		Function<String, String> str = key -> args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsString() : null;
		Function<String, Integer> num = key -> args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsInt() : null;
		return new RenderOptions(RenderOptions.DEFAULT, str.apply("container"), str.apply("codec"), str.apply("encoder"),
				num.apply("width"), num.apply("height"), num.apply("fps"), num.apply("bitrate_kbps"), null, null);
	}

	private void registerPresets(McpRegistry registry) {
		registry.tool(new Tool("list_render_presets", "List render presets",
				"Lists the export settings: render_preset 'default' (Flashback's last-used export settings) with its resolved "
						+ "values, and the containers, video codecs and FFmpeg encoders Flashback reports as working on this "
						+ "machine, which are the valid overrides. Audio is not exported.",
				Schema.object().build(), true, args -> {
					JsonObject result = ReplayTools.call(() -> ClientThread.call(() -> {
						RenderOptions.RenderCapabilities caps = export.capabilities();
						JsonObject json = new JsonObject();
						JsonObject preset = new JsonObject();
						preset.addProperty("name", RenderOptions.DEFAULT);
						preset.addProperty("description", "Flashback's last-used export settings.");
						ExportBridge.Resolved resolved = export.resolve(new RenderOptions(RenderOptions.DEFAULT, null, null, null,
								null, null, null, null, null, null));
						preset.add("resolved", resolvedJson(resolved));
						JsonArray presets = new JsonArray();
						presets.add(preset);
						json.add("render_presets", presets);
						JsonArray containers = new JsonArray();
						for (String container : caps.containers()) {
							JsonObject c = new JsonObject();
							c.addProperty("container", container);
							JsonArray codecs = new JsonArray();
							for (String codec : caps.codecsFor(container)) {
								JsonObject k = new JsonObject();
								k.addProperty("codec", codec);
								JsonArray encoders = new JsonArray();
								caps.encodersFor(codec).forEach(encoders::add);
								k.add("encoders", encoders);
								codecs.add(k);
							}
							c.add("codecs", codecs);
							containers.add(c);
						}
						json.add("containers", containers);
						json.addProperty("can_cancel_exports", ExportBridge.canCancel());
						return json;
					}, ExportBridge.CAPABILITIES_TIMEOUT));
					return ToolResult.json(result);
				}));
	}

	static JsonObject resolvedJson(ExportBridge.Resolved resolved) {
		JsonObject json = new JsonObject();
		json.addProperty("container", resolved.container());
		json.addProperty("codec", resolved.codec());
		json.addProperty("encoder", resolved.encoder());
		json.addProperty("width", resolved.width());
		json.addProperty("height", resolved.height());
		json.addProperty("fps", resolved.fps());
		json.addProperty("bitrate_kbps", resolved.bitrateBps() / 1000);
		if (resolved.bitrateBps() == 0) {
			json.addProperty("bitrate", "maximum");
		}
		json.addProperty("ssaa", resolved.ssaa());
		json.addProperty("image_sequence", resolved.imageSequence());
		return json;
	}

	private void registerRaw(McpRegistry registry) {
		Schema interp = Schema.string().enumValues("smooth", "linear", "hold").defaultValue("smooth");
		Schema cameraKey = Schema.object()
				.property("time_seconds", Schema.number().minimum(0).description("Replay time of the keyframe."))
				.property("x", ReplayTools.coordinate(false))
				.property("y", ReplayTools.coordinate(true))
				.property("z", ReplayTools.coordinate(false))
				.property("yaw", Schema.number().minimum(-3600).maximum(3600))
				.property("pitch", Schema.number().minimum(-90).maximum(90))
				.property("roll", Schema.number().minimum(-180).maximum(180).defaultValue(0))
				.property("interpolation", interp)
				.required("time_seconds", "x", "y", "z", "yaw", "pitch");
		Schema timelapseKey = Schema.object()
				.property("replay_time_seconds", Schema.number().minimum(0))
				.property("video_time_seconds", Schema.number().minimum(0).maximum(7200))
				.required("replay_time_seconds", "video_time_seconds");
		Schema fovKey = Schema.object()
				.property("time_seconds", Schema.number().minimum(0))
				.property("fov", Schema.number().minimum(1).maximum(170))
				.property("interpolation", interp)
				.required("time_seconds", "fov");

		registry.tool(new Tool("list_keyframes", "List keyframes",
				"Lists the raw Flashback keyframes of Flashback MCP's scene in the open replay. " + KEYFRAMES,
				Schema.object().property("replay_id", ReplayTools.replayIdGuardProperty()).build(), true, args -> {
					checkExpectedReplay(args);
					return ToolResult.json(keyframesJson(ReplayTools.call(() ->
							ClientThread.call(editor::read, Duration.ofSeconds(10)))));
				}));

		registry.tool(new Tool("set_keyframes", "Set keyframes",
				"Low-level fallback: replaces all keyframes of Flashback MCP's scene in the open replay (the user's own "
						+ "scenes are left alone) and makes it Flashback's current scene. Prefer the shot tools. " + KEYFRAMES,
				Schema.object()
						.property("replay_id", ReplayTools.replayIdGuardProperty())
						.property("camera", Schema.array(cameraKey).maxItems(10_000))
						.property("timelapse", Schema.array(timelapseKey).maxItems(10_000))
						.property("fov", Schema.array(fovKey).maxItems(10_000))
						.property("export_start_seconds", Schema.number().minimum(0).description("Optional in-marker (replay time)."))
						.property("export_end_seconds", Schema.number().minimum(0).description("Optional out-marker (replay time)."))
						.build(), false, this::setKeyframes));

		registry.tool(new Tool("clear_keyframes", "Clear keyframes",
				"Removes all keyframes from Flashback MCP's scene in the open replay.",
				Schema.object().property("replay_id", ReplayTools.replayIdGuardProperty()).build(), false, args -> {
					checkExpectedReplay(args);
					Thread caller = Thread.currentThread();
					ReplayTools.call(() -> {
						bridge.requireFreeFor(caller);
						return ClientThread.call(() -> {
							editor.clear(caller);
							return null;
						}, Duration.ofSeconds(10));
					});
					return ToolResult.json(keyframesJson(ReplayTools.call(() -> ClientThread.call(editor::read, Duration.ofSeconds(10)))));
				}));

		registry.tool(new Tool("export_range", "Export replay range",
				"Low-level fallback: exports the replay range [start_seconds, end_seconds) of the open working copy with "
						+ "Flashback MCP's current keyframes into the project's output folder. Runs as a job; the game shows "
						+ "Flashback's export screen and does nothing else meanwhile. Requires control_mode = autonomous; "
						+ "otherwise use the approval workflow and the render tool.",
				renderOptionProperties(Schema.object()
						.property("replay_id", ReplayTools.replayIdGuardProperty())
						.property("start_seconds", Schema.number().minimum(0))
						.property("end_seconds", Schema.number().minimum(0))
						.property("name", Schema.string().pattern("^[a-z0-9_-]{1,48}$").description("Output file name without extension. Default: export-<date>."))
						.property("wait_seconds", JobReply.waitProperty()))
						.required("start_seconds", "end_seconds").build(), false, this::exportRange));
	}

	private void checkExpectedReplay(JsonObject args) throws ToolException {
		if (args == null || !args.has("replay_id")) {
			return;
		}
		FlashbackBridge.State state = ReplayTools.call(() -> ClientThread.call(bridge::state, Duration.ofSeconds(10)));
		ReplayTools.requireExpectedReplay(args, state, projects);
	}

	private ToolResult setKeyframes(JsonObject args) throws ToolException {
		checkExpectedReplay(args);
		List<EditorBridge.CameraKey> camera = new ArrayList<>();
		List<EditorBridge.TimelapseKey> timelapse = new ArrayList<>();
		List<EditorBridge.FovKey> fov = new ArrayList<>();
		double eyeHeight = ReplayTools.call(() -> ClientThread.call(bridge::eyeHeight, Duration.ofSeconds(10)));
		for (JsonElement element : array(args, "camera")) {
			JsonObject key = element.getAsJsonObject();
			camera.add(new EditorBridge.CameraKey(tick(key, "time_seconds"), key.get("x").getAsDouble(),
					key.get("y").getAsDouble() - eyeHeight, key.get("z").getAsDouble(), key.get("yaw").getAsFloat(),
					key.get("pitch").getAsFloat(), key.has("roll") ? key.get("roll").getAsFloat() : 0, interp(key)));
		}
		for (JsonElement element : array(args, "timelapse")) {
			JsonObject key = element.getAsJsonObject();
			timelapse.add(new EditorBridge.TimelapseKey(tick(key, "replay_time_seconds"), tick(key, "video_time_seconds")));
		}
		timelapse.sort(java.util.Comparator.comparingInt(EditorBridge.TimelapseKey::replayTick));
		for (JsonElement element : array(args, "fov")) {
			JsonObject key = element.getAsJsonObject();
			fov.add(new EditorBridge.FovKey(tick(key, "time_seconds"), key.get("fov").getAsFloat(), interp(key)));
		}
		int start = args.has("export_start_seconds") ? tick(args, "export_start_seconds") : -1;
		int end = args.has("export_end_seconds") ? tick(args, "export_end_seconds") : -1;
		Thread caller = Thread.currentThread();
		ReplayTools.call(() -> {
			bridge.requireFreeFor(caller);
			return ClientThread.call(() -> {
				editor.replace(camera, timelapse, fov, start, end, caller);
				return null;
			}, Duration.ofSeconds(10));
		});
		return ToolResult.json(keyframesJson(ReplayTools.call(() -> ClientThread.call(editor::read, Duration.ofSeconds(10)))));
	}

	private void requireAutonomousForExport() throws ToolException {
		if (config.controlMode != ControlMode.AUTONOMOUS) {
			throw new ToolException("export_range is refused in control mode '" + config.controlMode.id()
					+ "': direct raw exports require control_mode = autonomous. Use the brief/shot approval workflow "
					+ "and the render tool instead.");
		}
	}

	private ToolResult exportRange(JsonObject args) throws ToolException {
		requireAutonomousForExport();
		int start = tick(args, "start_seconds");
		int end = tick(args, "end_seconds");
		if (end <= start) {
			throw new ToolException("end_seconds must be after start_seconds");
		}
		String name = args.has("name") ? args.get("name").getAsString()
				: "export-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT));
		String nameProblem = SafePaths.checkName("Output name", name);
		if (nameProblem != null) {
			throw new ToolException(nameProblem);
		}
		RenderOptions options = renderOptions(args);
		String problem = options.validate();
		if (problem != null) {
			throw new ToolException(problem);
		}
		ReplayTools.call(() -> {
			bridge.requireFree();
			return null;
		});
		FlashbackBridge.State state = ReplayTools.call(() -> ClientThread.call(bridge::state, Duration.ofSeconds(10)));
		ReplayTools.requireExpectedReplay(args, state, projects);
		if (!state.openedByMcp() || state.file() == null) {
			throw new ToolException("No replay opened by Flashback MCP. Use open_replay first.");
		}
		String project = projects.locate(state.file()).map(found -> found[0])
				.orElseThrow(() -> new ToolException("The open replay is not a project working copy."));
		Path expectedFile = state.file();
		UUID expectedUuid = state.replayUuid();
		try {
			Job job = jobs.submit("export", "Export " + start / TPS + "-" + end / TPS + " s of " + expectedFile.getFileName(), context -> bridge.exclusive(() -> {
				requireAutonomousForExport();
				Thread caller = Thread.currentThread();
				Path outputDir = projects.projectPath(project, "output");
				ExportBridge.Resolved resolved = ClientThread.call(() -> export.resolve(options), ExportBridge.CAPABILITIES_TIMEOUT);
				// Probe FFmpeg off the render thread before enqueuing the export job.
				export.probe(resolved);
				Path target = outputDir.resolve(name + (resolved.imageSequence() ? "" : "." + resolved.extension()));
				ExportBridge.Handle handle = ClientThread.call(
						() -> export.start(resolved, start, end, target, ExportBridge.Look.NONE, expectedFile, expectedUuid, caller),
						Duration.ofSeconds(30),
						ExportBridge::abandonOrphaned);
				Path output;
				try {
					output = ExportRunner.await(handle, context, name);
				} finally {
					ExportBridge.finishLook(handle, Duration.ofSeconds(10));
				}
				JsonObject result = new JsonObject();
				result.addProperty("output", output.toString());
				result.addProperty("frames", handle.framesTotal());
				return result;
			}));
			return JobReply.of(jobs, job, args);
		} catch (JobLimitException e) {
			throw new ToolException(e.getMessage());
		}
	}

	private static List<JsonElement> array(JsonObject args, String key) {
		List<JsonElement> list = new ArrayList<>();
		if (args.has(key) && args.get(key).isJsonArray()) {
			args.getAsJsonArray(key).forEach(list::add);
		}
		return list;
	}

	private static int tick(JsonObject json, String key) throws ToolException {
		double ticks = json.get(key).getAsDouble() * TPS;
		if (!(ticks >= 0 && ticks <= Integer.MAX_VALUE)) {
			throw new ToolException(key + " is out of range");
		}
		return (int) Math.round(ticks);
	}

	private static EditorBridge.Interp interp(JsonObject key) {
		return key.has("interpolation") ? EditorBridge.Interp.valueOf(key.get("interpolation").getAsString().toUpperCase(Locale.ROOT))
				: EditorBridge.Interp.SMOOTH;
	}

	static JsonObject keyframesJson(EditorBridge.Keyframes keyframes) {
		JsonObject json = new JsonObject();
		JsonArray camera = new JsonArray();
		for (EditorBridge.CameraKey key : keyframes.camera()) {
			JsonObject k = new JsonObject();
			k.addProperty("time_seconds", key.tick() / TPS);
			k.addProperty("tick", key.tick());
			k.addProperty("feet_x", ReplayTools.round(key.x()));
			k.addProperty("feet_y", ReplayTools.round(key.y()));
			k.addProperty("feet_z", ReplayTools.round(key.z()));
			k.addProperty("yaw", ReplayTools.round(key.yaw()));
			k.addProperty("pitch", ReplayTools.round(key.pitch()));
			k.addProperty("roll", ReplayTools.round(key.roll()));
			k.addProperty("interpolation", key.interp().name().toLowerCase(Locale.ROOT));
			camera.add(k);
		}
		JsonArray timelapse = new JsonArray();
		for (EditorBridge.TimelapseKey key : keyframes.timelapse()) {
			JsonObject k = new JsonObject();
			k.addProperty("replay_time_seconds", key.replayTick() / TPS);
			k.addProperty("video_time_seconds", key.videoTick() / TPS);
			timelapse.add(k);
		}
		JsonArray fov = new JsonArray();
		for (EditorBridge.FovKey key : keyframes.fov()) {
			JsonObject k = new JsonObject();
			k.addProperty("time_seconds", key.tick() / TPS);
			k.addProperty("fov", ReplayTools.round(key.fov()));
			k.addProperty("interpolation", key.interp().name().toLowerCase(Locale.ROOT));
			fov.add(k);
		}
		json.add("camera", camera);
		json.add("timelapse", timelapse);
		json.add("fov", fov);
		if (keyframes.exportStart() >= 0) {
			json.addProperty("export_start_seconds", keyframes.exportStart() / TPS);
		}
		if (keyframes.exportEnd() >= 0) {
			json.addProperty("export_end_seconds", keyframes.exportEnd() / TPS);
		}
		json.addProperty("scene_is_current", keyframes.current());
		return json;
	}
}
