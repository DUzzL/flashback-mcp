package io.github.duzzl.flashbackmcp.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import io.github.duzzl.flashbackmcp.integration.ClientThread;
import io.github.duzzl.flashbackmcp.integration.EditorBridge;
import io.github.duzzl.flashbackmcp.integration.ExportBridge;
import io.github.duzzl.flashbackmcp.integration.FlashbackBridge;
import io.github.duzzl.flashbackmcp.integration.WorldProbe;
import io.github.duzzl.flashbackmcp.timeline.TimelineCompiler;
import io.github.duzzl.flashbackmcp.timeline.TimelinePart;
import io.github.duzzl.mcpcore.JobReply;
import io.github.duzzl.mcpcore.McpRegistry;
import io.github.duzzl.mcpcore.jobs.Job;
import io.github.duzzl.mcpcore.jobs.JobContext;
import io.github.duzzl.mcpcore.jobs.JobLimitException;
import io.github.duzzl.mcpcore.jobs.JobManager;
import io.github.duzzl.mcpcore.tools.Schema;
import io.github.duzzl.mcpcore.tools.Tool;
import io.github.duzzl.mcpcore.tools.ToolException;
import io.github.duzzl.mcpcore.tools.ToolResult;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;
import io.github.duzzl.replaycore.analysis.SceneBuilder;
import io.github.duzzl.replaycore.brief.Brief;
import io.github.duzzl.replaycore.brief.BriefValidator;
import io.github.duzzl.replaycore.check.Actors;
import io.github.duzzl.replaycore.check.ShotChecks;
import io.github.duzzl.replaycore.check.ShotJson;
import io.github.duzzl.replaycore.control.ContentHash;
import io.github.duzzl.replaycore.project.BusyFiles;
import io.github.duzzl.replaycore.project.ProjectStore;
import io.github.duzzl.replaycore.shots.CameraKey;
import io.github.duzzl.replaycore.shots.Plan;
import io.github.duzzl.replaycore.shots.PlanCompiler;
import io.github.duzzl.replaycore.shots.Shot;
import io.github.duzzl.replaycore.shots.ShotMath;
import io.github.duzzl.replaycore.spatial.CameraFraming;
import io.github.duzzl.replaycore.spatial.CameraGeometry;
import io.github.duzzl.replaycore.vision.Images;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

/**
 * Tools for the shot plan of a project. The model describes what to show (replay, shot type, target, actor, replay
 * time range, video duration); the mod computes camera keyframes, checks the path against the world and reports
 * problems. One plan holds the shots of every working copy of the project; render switches replays itself.
 * apply_plan writes the open replay's shots into Flashback MCP's keyframe scene.
 */
public final class ShotTools {
	private static final Logger LOGGER = LoggerFactory.getLogger("Flashback MCP");
	static final long CHECK_STEP_MS = 250;
	static final double FAST_CAMERA = 30;
	/** Serializes every load-modify-save of plan files, so concurrent tool calls cannot lose or reissue shots. */
	static final Object PLAN_LOCK = new Object();
	/** Pause after opening a replay for a preview, so chunks and entities have arrived. */
	static final long OPEN_SETTLE_MS = 3000;
	private static final Duration CLIENT_TIMEOUT = Duration.ofSeconds(10);
	private static final Duration FRAME_TIMEOUT = Duration.ofSeconds(60);
	private static final Duration EXPORT_END_WAIT = Duration.ofSeconds(30);

	private final JobManager jobs;
	private final FlashbackBridge bridge;
	private final EditorBridge editor;
	private final ExportBridge export;
	private final ProjectStore projects;
	private final FlashbackMcpConfig config;
	private final SpatialTools spatial;
	private final BusyFiles busy;
	private final ReplayTools.OpenCheck openCheck;

	private ShotTools(JobManager jobs, FlashbackBridge bridge, EditorBridge editor, ExportBridge export, ProjectStore projects,
					  FlashbackMcpConfig config, SpatialTools spatial, BusyFiles busy, ReplayTools.OpenCheck openCheck) {
		this.jobs = jobs;
		this.bridge = bridge;
		this.editor = editor;
		this.export = export;
		this.projects = projects;
		this.config = config;
		this.spatial = spatial;
		this.busy = busy;
		this.openCheck = openCheck;
	}

	public static ShotTools register(McpRegistry registry, JobManager jobs, FlashbackBridge bridge, EditorBridge editor,
									 ExportBridge export, ProjectStore projects, FlashbackMcpConfig config, SpatialTools spatial,
									 BusyFiles busy, ReplayTools.OpenCheck openCheck) {
		ShotTools tools = new ShotTools(jobs, bridge, editor, export, projects, config, spatial, busy, openCheck);
		tools.registerAll(registry);
		return tools;
	}

	private static Schema point(String description) {
		return Schema.object().property("x", ReplayTools.coordinate(false)).property("y", ReplayTools.coordinate(true))
				.property("z", ReplayTools.coordinate(false))
				.required("x", "y", "z").description(description);
	}

	private static Schema shotFields(Schema schema) {
		return schema
				.property("type", Schema.string().enumValues(ShotMath.TYPES.toArray(String[]::new)))
				.property("transition", Schema.string().enumValues("cut", "smooth").defaultValue("cut").description(
						"How this shot starts: 'cut' = hard cut from the previous shot; 'smooth' = camera keeps moving (replay time "
								+ "must continue where the previous shot ended)."))
				.property("replay_start_seconds", Schema.number().minimum(0).description("Start of the shown replay time range."))
				.property("replay_end_seconds", Schema.number().minimum(0).description("End of the shown replay time range."))
				.property("duration_seconds", Schema.number().minimum(0.5).maximum(600).description(
						"Length in the video. Default: same as the replay range (real time). Shorter = faster (timelapse), longer = slow motion."))
				.property("scene_id", Schema.string().pattern("^s[0-9]{1,6}$").description("Target = center and bounds of this scene."))
				.property("target", point("Point the camera looks at / orbits (instead of scene_id)."))
				.property("target_bounds", SpatialTools.targetBoundsSchema())
				.property("actor", Schema.string().maxLength(160).description("track/follow/over_shoulder: player name/UUID, or tracked moving entity actor_id (e.g. \"minecraft:slime#42\"), UUID, #id, or unique custom name."))
				.property("entity_id", Schema.integer().minimum(0).description("track/follow/over_shoulder: numeric entity ID of a tracked moving non-player entity (alternative to actor)."))
				.property("position", point("static/track: fixed camera position."))
				.property("look_at", point("static/dolly/over_shoulder: point to look at (in over_shoulder, anchors the shoulder axis so walking backwards never places the camera in front of the face)."))
				.property("from", point("dolly/track: start position."))
				.property("to", point("dolly/track: end position."))
				.property("radius", Schema.number().minimum(1).maximum(512).description("orbit/establishing: distance from the target in blocks."))
				.property("degrees", Schema.number().minimum(-720).maximum(720).description("orbit/establishing: how far to turn; negative = counter-clockwise from above. Default 90 (orbit) / 60 (establishing)."))
				.property("start_angle", Schema.number().minimum(-360).maximum(360).description("orbit/establishing: start position around the target; 0 = south of it, 90 = west. follow and over_shoulder: heading used if the actor stands still at the start; default: the way it last walked."))
				.property("height", Schema.number().minimum(-64).maximum(256).description("orbit/establishing: blocks above the target; follow/over_shoulder: above the actor's eyes; track: vertical look-target offset above entity feet."))
				.property("distance", Schema.number().minimum(0.5).maximum(64).description("follow/over_shoulder: blocks behind the actor."))
				.property("side", Schema.string().enumValues("left", "right").description("over_shoulder: which shoulder (default right)."))
				.property("waypoints", Schema.array(point("A point the camera flies through.")).minItems(2).maxItems(ShotMath.MAX_WAYPOINTS)
						.description("path/track: points the camera flies through on a smooth curve at constant speed."))
				.property("pitch", Schema.number().minimum(-90).maximum(90).description("dolly/path without look_at or target: fixed pitch while looking along the travel direction (default 0)."))
				.property("ease", Schema.string().enumValues(ShotMath.EASES.toArray(String[]::new)).description("dolly/path/track: slow start (in), slow end (out) or both (in_out). Default none."))
				.property("min_pitch", Schema.number().minimum(-90).maximum(90).description("track/follow/over_shoulder: minimum camera pitch in degrees (-90 = straight up, default -60)."))
				.property("max_pitch", Schema.number().minimum(-90).maximum(90).description("track/follow/over_shoulder: maximum camera pitch in degrees (+90 = straight down, default 60)."))
				.property("max_turn_deg_per_sec", Schema.number().minimum(1).maximum(720).description("track/follow/over_shoulder: maximum angular turn rate in degrees per video second."))
				.property("look_smoothing_seconds", Schema.number().minimum(0).maximum(10).description("track/follow/over_shoulder: time-based look/path smoothing window in video seconds (default 0.4, 0 disables)."))
				.property("lead_seconds", Schema.number().minimum(-10).maximum(10).description("track/follow/over_shoulder: optional look-ahead in replay seconds along target motion (default 0)."))
				.property("hide_players", Schema.bool().description("Hide all players in this shot (overrides the brief/render setting; can only change at a cut; in confirm_brief it must match the brief)."))
				.property("fov", Schema.integer().minimum(BriefValidator.MIN_FOV).maximum(BriefValidator.MAX_FOV).description("Vertical field of view in degrees for this shot (can only change at a cut; in confirm_brief it must match the brief)."))
				.property("check_collisions", Schema.bool().defaultValue(true).description("Check the camera path against the world "
						+ "(seeks the viewer to the middle of the shot)."));
	}

	static final String REPLAY_ID_PATTERN = "^r[0-9]{1,6}$";

	/** add_shot and set_plan items: the replay a new shot shows. */
	private static Schema withReplay(Schema schema) {
		return schema.property("replay_id", Schema.string().pattern(REPLAY_ID_PATTERN).description(
				"Working copy this shot shows (default: the open replay). Shots of other replays are checked against the world "
						+ "only when their replay is open."));
	}

	private void registerAll(McpRegistry registry) {
		String types = "Shot types and their inputs: static (position, look_at or target); dolly (from, to, optional look_at or "
				+ "target); path (waypoints, optional look_at or target: a smooth curve through the points, for fly-overs); orbit "
				+ "(target or scene_id, radius, degrees, start_angle, height); establishing (target or scene_id: a wide, high, "
				+ "slowly descending arc); track (actor or entity_id plus fixed position, dolly from+to, or waypoints: pans to keep "
				+ "a moving player or non-player entity in frame); follow (actor or entity_id: camera behind the target, distance, "
				+ "height); over_shoulder (actor or entity_id, side, optional look_at). track/follow/over_shoulder work for both "
				+ "players and tracked moving non-player entities, and accept min_pitch/max_pitch (default -60..60), "
				+ "max_turn_deg_per_sec, look_smoothing_seconds and lead_seconds. ";
		String checks = "The mod computes the camera keyframes and checks the path against the world at the shot's middle replay "
				+ "time. The check is coarse, so its problems are hints, not findings (inside_block, in_see_through_block, in_fluid, "
				+ "dark, unloaded, target_hidden, target_behind_leaves, with time ranges); a warning tells when the picture shows "
				+ "places the replay has no chunks for (see get_loaded_area). Look at preview_shot or preview_plan before "
				+ "rendering. ";
		registry.tool(new Tool("add_shot", "Add shot",
				"Adds a shot to the project's plan. " + checks + "Shots play in plan order and may show different replays of the "
						+ "project (replay_id). Flashback exports one continuous replay range at a time, so render exports the plan "
						+ "in parts (a new part where the replay changes, replay time jumps back or skips ahead at a cut, or "
						+ "hide_players/fov change) and joins them. Times are rounded to Flashback's 50 ms ticks. Shot IDs are "
						+ "unique in the project. " + types,
				withReplay(shotFields(Schema.object()))
						.property("insert_after", Schema.string().pattern("^sh[0-9]{1,6}$").description("Insert after this shot instead of appending."))
						.required("type", "replay_start_seconds", "replay_end_seconds").build(), false, args -> addOrUpdate(args, null)));

		registry.tool(new Tool("update_shot", "Update shot",
				"Changes fields of a shot (shot_id plus any add_shot field; omitted fields keep their value) and recomputes it. "
						+ "The shot's revision increases, so earlier approvals of it no longer apply.",
				shotFields(Schema.object()).property("shot_id", Schema.string().pattern("^sh[0-9]{1,6}$")).required("shot_id").build(),
				Schema.object().allowAdditional().property("shot_id", Schema.string().pattern("^sh[0-9]{1,6}$")).required("shot_id").build(),
				false, args -> addOrUpdate(args, args.get("shot_id").getAsString())));

		registry.tool(new Tool("set_plan", "Set plan",
				"Sets the shot plan in one call: shots is a list of add_shot argument objects (each may name its replay_id), in "
						+ "video order. Replaces the shots of the replays in the list (other replays keep theirs, the new shots "
						+ "take the place of the first replaced one) unless append is true. Nothing is saved if any shot is "
						+ "invalid. Returns the plan like get_plan.",
				Schema.object()
						.property("shots", Schema.array(withReplay(shotFields(Schema.object())).required("type", "replay_start_seconds", "replay_end_seconds"))
								.minItems(1).maxItems(MAX_PLAN_SHOTS))
						.property("append", Schema.bool().defaultValue(false).description("Add to the existing plan instead of replacing it."))
						.required("shots").build(),
				Schema.object()
						.property("shots", Schema.array(Schema.object().allowAdditional()).minItems(1).maxItems(MAX_PLAN_SHOTS)
								.description("add_shot argument objects."))
						.property("append", Schema.bool().defaultValue(false).description("Add to the existing plan instead of replacing it."))
						.required("shots").build(),
				false, this::setPlan));

		registry.tool(new Tool("remove_shot", "Remove shot", "Removes a shot from the plan.",
				Schema.object().property("shot_id", Schema.string().pattern("^sh[0-9]{1,6}$")).required("shot_id").build(), false, args -> {
					SpatialTools.Context context = spatial.context();
					synchronized (PLAN_LOCK) {
						Plan plan = loadProject(context.project());
						Shot shot = find(plan, args.get("shot_id").getAsString());
						plan.shots.remove(shot);
						saveProject(context.project(), plan);
						return ToolResult.json(planJson(plan, spatial.loadBrief(context)));
					}
				}));

		registry.tool(new Tool("get_plan", "Get plan",
				"Returns the project's shot plan (or only the shots of replay_id, e.g. a clip of a multi-replay brief): shots "
						+ "in video order with replay, video start time, duration, replay range, speed, problems and warnings, plus "
						+ "the total video length, the number of export parts and whether the plan compiles.",
				Schema.object().property("replay_id", Schema.string().pattern(REPLAY_ID_PATTERN).description("Default: every replay."))
						.build(), true, args -> {
					SpatialTools.Context context = spatial.context();
					Brief brief = spatial.loadBrief(context);
					if (!args.has("replay_id")) {
						return ToolResult.json(planJson(loadProject(context.project()), brief));
					}
					context = spatial.contextOf(context.project(), args.get("replay_id").getAsString());
					JsonObject json = planJson(loadPlan(context), brief);
					json.addProperty("replay_id", context.replayId());
					return ToolResult.json(json);
				}));

		registry.tool(new Tool("clear_plan", "Clear plan",
				"Removes all shots from the project's plan, or only those of replay_id. Shot IDs are not reused.",
				Schema.object().property("replay_id", Schema.string().pattern(REPLAY_ID_PATTERN).description("Default: every replay."))
						.build(), false, args -> {
					SpatialTools.Context context = spatial.context();
					synchronized (PLAN_LOCK) {
						Plan plan = loadProject(context.project());
						if (args.has("replay_id")) {
							String replayId = args.get("replay_id").getAsString();
							plan.shots.removeIf(s -> replayId.equals(s.replayId));
						} else {
							plan.shots.clear();
						}
						saveProject(context.project(), plan);
						return ToolResult.json(planJson(plan, spatial.loadBrief(context)));
					}
				}));

		if (!config.server.fullProfile()) {
			registerPreview(registry);
			return;
		}
		registry.tool(new Tool("apply_plan", "Apply plan",
				"Replaces the keyframes of Flashback MCP's scene in the open replay with its shots of the plan, as render will "
						+ "export them: camera, timelapse (replay to video time) and FOV keyframes, and the part's replay range as "
						+ "the export in/out markers. If the open replay's shots export in several parts, the first part is "
						+ "applied and the others are listed (render exports each part separately). Check with list_keyframes. "
						+ "Refused while an export or vision job runs.",
				Schema.object().build(), false, args -> applyPlan()));

		registerPreview(registry);
	}

	private static final int PLAN_SHEET_WIDTH = 1600;
	/** Only if putting the user's scene back failed: previews write Flashback MCP's scene, which makes it current. */
	static final String SCENE_PENDING = "Flashback MCP's keyframe scene could not be put back yet, because the game did not "
			+ "respond or was still exporting: Flashback's current scene still holds the last part that was rendered. It is put "
			+ "back as soon as the game allows it, and before Flashback MCP uses its keyframes again.";
	private static final int PLAN_SHEET_HEIGHT = 2400;

	private void registerPreview(McpRegistry registry) {
		registry.tool(new Tool("preview_plan", "Preview plan",
				"Renders a few frames of every shot of the plan (or of shot_ids) into one "
						+ "image: one row per shot in plan order, frames from start to end, the row labelled with the shot's "
						+ "number (sh12 = 12). Opens the replays of the shots in turn and the open replay again at the end. Inherits "
						+ "the project brief's look (hide, fixed_daytime, brightness, fov) and uses the same nametag default as "
						+ "render (Flashback's export default) unless overridden. Same look and timing as preview_shot. Runs as a "
						+ "job; with wait_seconds the image comes back in the same answer.",
				SpatialTools.withRenderView(Schema.object())
						.property("shot_ids", Schema.array(Schema.string().pattern("^sh[0-9]{1,6}$")).minItems(1).maxItems(MAX_PLAN_SHOTS))
						.property("frames", Schema.integer().minimum(2).maximum(6).defaultValue(3))
						.property("width", Schema.integer().minimum(64).maximum(SpatialTools.MAX_FRAME_SIDE).description("Frame width; default: the brief's aspect ratio at preview size."))
						.property("height", Schema.integer().minimum(64).maximum(SpatialTools.MAX_FRAME_SIDE))
						.property("hide", SpatialTools.hideProperty())
						.property("hide_players", Schema.bool().description("Alias for hide: [\"players\"]. Overrides the shot and brief."))
						.property("render_nametags", Schema.bool().description("Alias for nametags visibility (false hides nametags; default matches render / brief)."))
						.property("fixed_daytime", Schema.integer().minimum(0).maximum(24000))
						.property("fov", Schema.integer().minimum(BriefValidator.MIN_FOV).maximum(BriefValidator.MAX_FOV).description("Vertical field of view override in degrees."))
						.property("aspect", SpatialTools.aspectSchema().description("Preview aspect ratio (e.g. \"16:9\", \"9:16\") when no brief is set or to preview another format."))
						.property("guides", SpatialTools.guidesProperty())
						.property("wait_seconds", JobReply.waitProperty())
						.build(), false, this::previewPlan));

		registry.tool(new Tool("preview_shot", "Preview shot",
				"Renders a few low-resolution frames of a shot exactly as Flashback will export them (the shot's part is put "
						+ "into Flashback MCP's scene and single frames are exported at the matching replay ticks, in the output's "
						+ "aspect ratio, inheriting the project brief's hide, fixed_daytime, brightness and fov plus the shot's "
						+ "fov and hide_players unless overridden; nametag default matches render) and combines them into a numbered "
						+ "sheet. The keyframes that were applied before stay as they were. Runs as a job; with wait_seconds the "
						+ "image comes back in the same answer, otherwise fetch it with get_image using result.image_id.",
				SpatialTools.withRenderView(Schema.object())
						.property("shot_id", Schema.string().pattern("^sh[0-9]{1,6}$"))
						.property("frames", Schema.integer().minimum(2).maximum(config.vision.contactSheetMaxFrames).defaultValue(Math.min(6, config.vision.contactSheetMaxFrames)))
						.property("width", Schema.integer().minimum(64).maximum(SpatialTools.MAX_FRAME_SIDE).description("Frame width; default: the brief's aspect ratio at preview size."))
						.property("height", Schema.integer().minimum(64).maximum(SpatialTools.MAX_FRAME_SIDE))
						.property("hide", SpatialTools.hideProperty())
						.property("hide_players", Schema.bool().description("Alias for hide: [\"players\"]. Overrides the shot and brief."))
						.property("render_nametags", Schema.bool().description("Alias for nametags visibility (false hides nametags; default matches render / brief)."))
						.property("fixed_daytime", Schema.integer().minimum(0).maximum(24000))
						.property("fov", Schema.integer().minimum(BriefValidator.MIN_FOV).maximum(BriefValidator.MAX_FOV).description("Vertical field of view override in degrees."))
						.property("aspect", SpatialTools.aspectSchema().description("Preview aspect ratio (e.g. \"16:9\", \"9:16\") when no brief is set or to preview another format."))
						.property("guides", SpatialTools.guidesProperty())
						.property("wait_seconds", JobReply.waitProperty())
						.required("shot_id").build(), false, this::preview));
	}

	// ---- add / update ----

	static final int MAX_PLAN_SHOTS = 100;

	private ToolResult addOrUpdate(JsonObject args, String updateId) throws ToolException {
		SpatialTools.Context context = spatial.context();
		synchronized (PLAN_LOCK) {
			Plan plan = loadProject(context.project());
			Shot shot = apply(plan, args, updateId, context, null);
			List<TimelinePart> parts = parts(plan);
			saveProject(context.project(), plan);
			JsonObject json = ShotJson.of(shot, PartFrames.videoStarts(parts), spatial.loadBrief(context));
			json.addProperty("plan_video_seconds", videoMs(parts) / 1000.0);
			return ToolResult.json(json);
		}
	}

	private ToolResult setPlan(JsonObject args) throws ToolException {
		SpatialTools.Context context = spatial.context();
		synchronized (PLAN_LOCK) {
			Plan plan = loadProject(context.project());
			JsonArray items = args.getAsJsonArray("shots");
			int insertAt = plan.shots.size();
			if (!args.has("append") || !args.get("append").getAsBoolean()) {
				java.util.Set<String> replaced = new java.util.HashSet<>();
				for (JsonElement element : items) {
					JsonObject item = element.getAsJsonObject();
					replaced.add(item.has("replay_id") ? item.get("replay_id").getAsString() : context.replayId());
				}
				insertAt = -1;
				for (int i = 0; i < plan.shots.size() && insertAt < 0; i++) {
					if (replaced.contains(plan.shots.get(i).replayId)) {
						insertAt = i;
					}
				}
				plan.shots.removeIf(s -> replaced.contains(s.replayId));
				insertAt = insertAt < 0 ? plan.shots.size() : insertAt;
			}
			int number = 0;
			for (JsonElement element : items) {
				number++;
				try {
					apply(plan, element.getAsJsonObject(), null, context, insertAt++);
				} catch (ToolException e) {
					throw new ToolException("Shot " + number + " of the list: " + e.getMessage() + " Nothing was saved.");
				}
			}
			saveProject(context.project(), plan);
			return ToolResult.json(planJson(plan, spatial.loadBrief(context)));
		}
	}

	/**
	 * Adds a shot to the project plan in memory or changes one, computes its camera path and checks it. Does not save.
	 *
	 * @param open     the open replay; a shot of another replay is computed from that replay's analysis and not checked
	 *                 against the world
	 * @param insertAt position of a new shot in the plan; null = after insert_after, else at the end
	 */
	private Shot apply(Plan plan, JsonObject args, String updateId, SpatialTools.Context open, Integer insertAt) throws ToolException {
		Shot shot;
		String replayId;
		if (updateId != null) {
			shot = find(plan, updateId);
			replayId = shot.replayId != null ? shot.replayId : open.replayId();
			if (args.has("replay_id") && !args.get("replay_id").getAsString().equals(replayId)) {
				throw new ToolException("A shot cannot move to another replay; remove it and add a new one.");
			}
		} else {
			shot = new Shot();
			replayId = args.has("replay_id") ? args.get("replay_id").getAsString() : open.replayId();
		}
		SpatialTools.Context context = replayId.equals(open.replayId()) ? open : spatial.contextOf(open.project(), replayId);
		boolean isOpen = context == open;
		String before = shotHash(shot);
		shot.replayId = replayId;
		ReplayAnalysis analysis = null;
		if (args.has("type")) {
			shot.type = args.get("type").getAsString().toLowerCase(Locale.ROOT);
		}
		if (args.has("transition")) {
			shot.transition = args.get("transition").getAsString();
		}
		if (args.has("replay_start_seconds")) {
			shot.replayStartMs = Math.round(args.get("replay_start_seconds").getAsDouble() * 1000);
		}
		if (args.has("replay_end_seconds")) {
			shot.replayEndMs = Math.round(args.get("replay_end_seconds").getAsDouble() * 1000);
		}
		if (args.has("duration_seconds")) {
			shot.durationMs = Math.round(args.get("duration_seconds").getAsDouble() * 1000);
		} else if (updateId == null) {
			// New shots default to real time; updates keep their duration.
			shot.durationMs = shot.replayEndMs - shot.replayStartMs;
		}
		if (args.has("scene_id")) {
			analysis = spatial.analysis(context);
			String sceneId = args.get("scene_id").getAsString();
			SceneBuilder.Scene scene = new SceneBuilder(config.analysis.eventWeights, config.analysis.sceneTypeWeights).build(analysis)
					.stream().filter(s -> s.id().equals(sceneId)).findFirst()
					.orElseThrow(() -> new ToolException("Unknown scene_id '" + sceneId + "'. Use get_overview."));
			if (scene.center() == null) {
				throw new ToolException("Scene " + sceneId + " has no position. Give target instead.");
			}
			shot.sceneId = sceneId;
			shot.target = scene.center().clone();
			shot.bounds = scene.bounds() == null ? null : scene.bounds().clone();
		}
		if (args.has("target")) {
			shot.target = vec(args, "target");
			shot.sceneId = null;
			shot.bounds = null;
		}
		if (args.has("target_bounds")) {
			int[] bounds = SpatialTools.parseIntBounds(args.getAsJsonObject("target_bounds"));
			shot.bounds = bounds;
			shot.sceneId = null;
			if (!args.has("target") && (updateId == null || shot.target == null)) {
				shot.target = new double[]{(bounds[0] + bounds[3] + 1) / 2.0, (bounds[1] + bounds[4] + 1) / 2.0, (bounds[2] + bounds[5] + 1) / 2.0};
			}
		}
		if (args.has("actor")) {
			if (analysis == null) {
				analysis = spatial.analysis(context);
			}
			shot.actor = Actors.resolve(analysis, args.get("actor").getAsString(), shot.replayStartMs, shot.replayEndMs);
		} else if (args.has("entity_id")) {
			if (analysis == null) {
				analysis = spatial.analysis(context);
			}
			shot.actor = Actors.resolveEntityId(analysis, args.get("entity_id").getAsInt(), shot.replayStartMs, shot.replayEndMs);
		}
		if (args.has("position")) {
			shot.position = vec(args, "position");
		}
		if (args.has("look_at")) {
			shot.lookAt = vec(args, "look_at");
		}
		if (args.has("from")) {
			shot.from = vec(args, "from");
		}
		if (args.has("to")) {
			shot.to = vec(args, "to");
		}
		shot.radius = optDouble(args, "radius", shot.radius);
		shot.degrees = optDouble(args, "degrees", shot.degrees);
		shot.startAngle = optDouble(args, "start_angle", shot.startAngle);
		shot.height = optDouble(args, "height", shot.height);
		shot.distance = optDouble(args, "distance", shot.distance);
		shot.pitch = optDouble(args, "pitch", shot.pitch);
		shot.minPitch = optDouble(args, "min_pitch", shot.minPitch);
		shot.maxPitch = optDouble(args, "max_pitch", shot.maxPitch);
		shot.maxTurnDegPerSec = optDouble(args, "max_turn_deg_per_sec", shot.maxTurnDegPerSec);
		shot.lookSmoothingSeconds = optDouble(args, "look_smoothing_seconds", shot.lookSmoothingSeconds);
		shot.leadSeconds = optDouble(args, "lead_seconds", shot.leadSeconds);
		if (args.has("side")) {
			shot.side = args.get("side").getAsString();
		}
		if (args.has("waypoints")) {
			shot.waypoints = new ArrayList<>();
			for (JsonElement element : args.getAsJsonArray("waypoints")) {
				JsonObject p = element.getAsJsonObject();
				shot.waypoints.add(new double[]{p.get("x").getAsDouble(), p.get("y").getAsDouble(), p.get("z").getAsDouble()});
			}
		}
		if (args.has("ease")) {
			shot.ease = "none".equals(args.get("ease").getAsString()) ? null : args.get("ease").getAsString();
		}
		if (args.has("hide_players")) {
			shot.hidePlayers = args.get("hide_players").getAsBoolean();
		}
		if (args.has("fov")) {
			shot.fov = args.get("fov").getAsInt();
		}

		validateTimes(shot, isOpen ? null : spatial.analysis(context));
		if (("follow".equals(shot.type) || "over_shoulder".equals(shot.type) || "track".equals(shot.type)) && analysis == null) {
			analysis = spatial.analysis(context);
		}
		ReplayAnalysis paths = analysis;
		Brief brief = spatial.loadBrief(open);
		double defaultFov = brief != null && brief.fov() != null ? brief.fov() : DEFAULT_FOV;
		List<CameraFraming.Aspect> aspects = brief != null
				? brief.aspects() : List.of(CameraFraming.SIXTEEN_BY_NINE);
		shot.warnings = new ArrayList<>();
		try {
			shot.keys = ShotMath.keys(shot, Actors.paths(paths), defaultFov, aspects);
		} catch (IllegalArgumentException e) {
			throw new ToolException(e.getMessage());
		}
		ShotChecks.lintShot(shot);
		ShotChecks.applyFramingWarnings(shot, brief);

		if (updateId == null) {
			shot.id = plan.newId();
			if (insertAt != null) {
				plan.shots.add(insertAt, shot);
			} else if (args.has("insert_after")) {
				String after = args.get("insert_after").getAsString();
				Shot anchor = plan.shot(after).orElseThrow(() -> new ToolException("Unknown insert_after shot '" + after + "'"));
				plan.shots.add(plan.shots.indexOf(anchor) + 1, shot);
			} else {
				plan.shots.add(shot);
			}
		}
		PlanCompiler.Compiled compiled;
		try {
			compiled = PlanCompiler.compile(plan);
			// Flashback's tick rules (50 ms ticks, at most one camera keyframe per tick) are checked here too.
			TimelineCompiler.compile(plan);
		} catch (PlanCompiler.PlanException e) {
			throw new ToolException("The shot was not saved: " + e.getMessage());
		}

		shot.problems = new ArrayList<>();
		boolean check = !args.has("check_collisions") || args.get("check_collisions").getAsBoolean();
		shot.warnings.removeIf(w -> w.startsWith(NOT_CHECKED_WARNING));
		if (check && isOpen) {
			checkCollisions(shot, compiled, brief);
		} else if (check) {
			shot.warnings.add(NOT_CHECKED_WARNING + " (" + replayId + " is not open). Check it with preview_shot or preview_plan, "
					+ "or open " + replayId + " and update the shot.");
		}
		// Any change of what renders (inputs or camera keys) is a new revision.
		if (updateId == null || !before.equals(shotHash(shot))) {
			shot.revision++;
		}
		return shot;
	}

	static final String NOT_CHECKED_WARNING = "Not checked against the world";

	/** @param analysis the shot's replay if it is not the open one, else null (the open replay's length is used) */
	private void validateTimes(Shot shot, ReplayAnalysis analysis) throws ToolException {
		ShotChecks.validateShape(shot);
		long duration = analysis != null ? analysis.durationMs
				: SpatialTools.call(spatial::state).totalTicks() * 1000L / FlashbackBridge.TICKS_PER_SECOND;
		if (duration > 0 && shot.replayEndMs > duration) {
			throw new ToolException("replay_end_seconds is after the end of the replay (" + duration / 1000.0 + " s)");
		}
		if (shot.durationMs < 500 || shot.durationMs > 600_000) {
			throw new ToolException("duration_seconds must be between 0.5 and 600");
		}
		double speed = shot.speed();
		if (speed < 0.05 || speed > 1000) {
			throw new ToolException(String.format(Locale.ROOT, "The replay range plays at %.3fx in this duration; allowed are 0.05x to 1000x.", speed));
		}
	}

	static final String VIEW_WARNING = ShotChecks.VIEW_WARNING;
	static final double VIEW_DISTANCE = 512;
	static final int DEFAULT_FOV = 70;

	/**
	 * Samples the shot's planned camera path and checks each sample in the world at the shot's middle replay time:
	 * where the camera is (problems) and whether it shows places without chunks (a warning). The samples follow the
	 * planned keys linearly; Flashback's smooth spline through the same keys differs only slightly.
	 *
	 * @param brief the project's brief, whose field of view and frame size the render uses, or null
	 */
	String checkCollisions(Shot shot, PlanCompiler.Compiled compiled, Brief brief) throws ToolException {
		shot.warnings.removeIf(w -> w.startsWith(VIEW_WARNING));
		try {
			// Lets the thread that holds the replay exclusively through (a job that checks its own shots).
			bridge.requireFree();
		} catch (FlashbackBridge.BridgeException e) {
			shot.warnings.add("Collision check skipped: an export or a vision job is running.");
			return null;
		}
		Long shotStart = compiled.shotStarts().get(shot.id);
		long start = shotStart == null ? 0 : shotStart;
		List<Long> times = new ArrayList<>();
		List<double[]> positions = new ArrayList<>();
		List<double[]> poses = new ArrayList<>();
		for (long t = 0; t <= shot.durationMs; t += CHECK_STEP_MS) {
			CameraKey pose = ShotChecks.poseAt(compiled.cameraKeys(), start + t);
			if (pose != null) {
				times.add(t);
				positions.add(new double[]{pose.x(), pose.y(), pose.z()});
				poses.add(new double[]{pose.x(), pose.y(), pose.z(), pose.yaw(), pose.pitch(), pose.roll()});
			}
		}
		double[] lookTarget = "follow".equals(shot.type) || "over_shoulder".equals(shot.type) || "track".equals(shot.type) ? null
				: shot.lookAt != null ? shot.lookAt : shot.target;
		ShotChecks.Lens lens = ShotChecks.lens(shot, brief, (double) config.vision.previewWidth / config.vision.previewHeight);
		double fov = lens.fov();
		double aspect = lens.aspect();
		double halfFovY = fov / 2.0;
		double halfFovX = CameraGeometry.halfFovX(fov, aspect);
		List<CameraGeometry.TimeBucket> buckets = CameraGeometry.collisionCheckBuckets(
				shot.replayStartMs, shot.replayEndMs, times, shot.durationMs);
		CameraGeometry.PathSample[] samples = new CameraGeometry.PathSample[poses.size()];
		double[] view = new double[poses.size()];
		int[] targetBounds = lookTarget == shot.target ? shot.bounds : null;
		// Caller thread: the seek waits for the game; the world probes hop to the client thread themselves.
		SpatialTools.call(() -> {
			for (CameraGeometry.TimeBucket bucket : buckets) {
				spatial.seekAndSettle(bucket.replayTimeMs());
				List<double[]> bucketPoses = new ArrayList<>(bucket.sampleIndices().size());
				for (int idx : bucket.sampleIndices()) {
					bucketPoses.add(poses.get(idx));
				}
				double[] bucketView = WorldProbe.unloadedInView(bucketPoses, halfFovX, halfFovY, VIEW_DISTANCE);
				// Hits inside the target's bounds count as visible (scene centers are often inside a build).
				List<CameraGeometry.PathSample> bucketSamples = WorldProbe.checkCameraPath(
						bucketPoses, fov, aspect, lookTarget, targetBounds);
				for (int k = 0; k < bucket.sampleIndices().size(); k++) {
					int idx = bucket.sampleIndices().get(k);
					view[idx] = bucketView[k];
					samples[idx] = bucketSamples.get(k);
				}
			}
			return null;
		});
		shot.problems = CameraGeometry.groupCameraIssues(times, java.util.Arrays.asList(samples), positions);
		String warning = ShotChecks.viewWarning(times, view);
		if (warning != null) {
			shot.warnings.add(warning);
		}
		if (buckets.size() == 1) {
			return "world at replay time " + buckets.getFirst().replayTimeMs() / 1000.0 + " s, " + positions.size() + " samples every " + CHECK_STEP_MS + " ms";
		}
		return String.format(java.util.Locale.ROOT, "world at %d replay times (%.1f-%.1f s), %d samples every %d ms",
				buckets.size(), buckets.getFirst().replayTimeMs() / 1000.0, buckets.getLast().replayTimeMs() / 1000.0,
				positions.size(), CHECK_STEP_MS);
	}

	// ---- apply ----

	private ToolResult applyPlan() throws ToolException {
		SpatialTools.Context context = spatial.context();
		Plan plan = loadProject(context.project());
		compile(plan);
		double eyeHeight = eyeHeight();
		List<TimelinePart> parts = replayParts(parts(plan, eyeHeight), context.replayId());
		if (parts.isEmpty()) {
			throw new ToolException("The plan has no shots of the open replay " + context.replayId() + ". Add shots with add_shot "
					+ "or open the replay of the plan's shots.");
		}
		TimelinePart part = parts.getFirst();
		Thread caller = Thread.currentThread();
		SpatialTools.call(() -> {
			bridge.requireFreeFor(caller);
			return ClientThread.call(() -> {
				editor.applyPart(part, caller);
				return null;
			}, CLIENT_TIMEOUT);
		});
		JsonObject json = partJson(part);
		json.addProperty("applied_part", 1);
		json.addProperty("parts", parts.size());
		if (parts.size() > 1) {
			JsonArray others = new JsonArray();
			for (TimelinePart other : parts.subList(1, parts.size())) {
				others.add(partJson(other));
			}
			json.add("not_applied", others);
			json.addProperty("note", "The shots of " + context.replayId() + " export in " + parts.size() + " parts (the replay "
					+ "changes, replay time jumps back or skips ahead at a cut, or hide_players/fov change), and one Flashback "
					+ "scene holds one part. Only part 1 was applied; render exports every part separately and joins them.");
		}
		json.addProperty("next", "Check with list_keyframes, then render.");
		return ToolResult.json(json);
	}

	private static JsonObject partJson(TimelinePart part) {
		JsonObject json = new JsonObject();
		JsonArray shots = new JsonArray();
		part.shots().forEach(s -> shots.add(s.id));
		json.add("shots", shots);
		json.addProperty("replay_start_seconds", part.replayStartTick() / (double) FlashbackBridge.TICKS_PER_SECOND);
		json.addProperty("replay_end_seconds", part.replayEndTick() / (double) FlashbackBridge.TICKS_PER_SECOND);
		json.addProperty("video_start_seconds", part.videoStartMs() / 1000.0);
		json.addProperty("video_seconds", part.videoLengthMs() / 1000.0);
		json.addProperty("camera_keyframes", part.cameraPoints().size());
		json.addProperty("timelapse_keyframes", part.timelapsePoints().size());
		json.addProperty("fov_keyframes", part.fovPoints().size());
		json.addProperty("cuts", part.cutTimesMs().size());
		if (!part.warnings().isEmpty()) {
			JsonArray warnings = new JsonArray();
			part.warnings().forEach(warnings::add);
			json.add("warnings", warnings);
		}
		return json;
	}

	// ---- preview ----

	/** One frame of preview_plan: the shot, its frame number, where it renders and how it looks. */
	private record PreviewItem(TimelinePart part, Shot shot, int index, PartFrames.PreviewFrame frame, ExportBridge.Look look) {
	}

	private ToolResult preview(JsonObject args) throws ToolException {
		SpatialTools.Context open = spatial.context();
		Plan plan = loadProject(open.project());
		Shot shot = find(plan, args.get("shot_id").getAsString());
		SpatialTools.Context context = shot.replayId == null || shot.replayId.equals(open.replayId()) ? open
				: spatial.contextOf(open.project(), shot.replayId);
		compile(plan);
		List<TimelinePart> parts = parts(plan, eyeHeight());
		TimelinePart part = partOf(parts, shot);
		int frames = args.has("frames") ? args.get("frames").getAsInt() : Math.min(6, config.vision.contactSheetMaxFrames);
		List<PartFrames.PreviewFrame> at = PartFrames.previewFrames(part, shot, frames);
		int[] size = spatial.frameSize(args, context);
		List<String> guides = SpatialTools.parseGuides(args);
		Brief brief = spatial.loadBrief(open);
		ExportBridge.Look look = spatial.previewLook(args, context, brief, shot.hidePlayers, shot.fov);
		Job job;
		try {
			boolean[] scenePending = {false};
			job = jobs.submit("preview", "Preview " + shot.id + " (" + shot.type + ")", jobContext -> bridge.exclusive(() -> inReplay(open, context, jobContext,
					() -> withSceneNote(scenePending, () -> {
						Thread caller = Thread.currentThread();
						ClientThread.call(() -> {
							editor.applyPart(part, caller);
							return null;
						}, CLIENT_TIMEOUT);
						List<BufferedImage> images = new ArrayList<>();
						JsonArray list = new JsonArray();
						for (int i = 0; i < at.size(); i++) {
							PartFrames.PreviewFrame frame = at.get(i);
							jobContext.checkCancelled();
							jobContext.progress((double) i / at.size(), "Rendering frame " + (i + 1) + "/" + at.size());
							CameraKey planned = ShotChecks.poseAt(shot.keys, frame.shotMs());
							images.add(renderAt(context, frame.replayTick(), size[0], size[1], look, planned));
							JsonObject item = new JsonObject();
							item.addProperty("number", i + 1);
							item.addProperty("shot_time_seconds", frame.shotMs() / 1000.0);
							item.addProperty("replay_time_seconds", frame.replayTick() / (double) FlashbackBridge.TICKS_PER_SECOND);
							if (planned != null) {
								item.add("camera", ShotJson.pose(planned));
							}
							list.add(item);
						}
						BufferedImage sheet = Images.contactSheet(images, SpatialTools.sheetColumns(images.size(), size[0], size[1]), 1600, 1600, guides);
						byte[] jpeg = Images.jpeg(sheet, config.vision.jpegQuality);
						jobContext.attachImage(jpeg, "image/jpeg");
						JsonObject result = new JsonObject();
						result.addProperty("image_id", spatial.store(context.project(), "sheet", jpeg, "jpg"));
						result.addProperty("project", context.project());
						result.addProperty("shot_id", shot.id);
						result.addProperty("shot_revision", shot.revision);
						result.add("frames", list);
						result.addProperty("camera_note", "camera is the planned pose at that time; the image shows Flashback's "
								+ "smooth path through the planned keys.");
						JsonArray warnings = new JsonArray();
						part.warnings().stream().filter(w -> w.startsWith("Shot " + shot.id + ":")).forEach(warnings::add);
						if (!warnings.isEmpty()) {
							result.add("warnings", warnings);
						}
						if (context != open) {
							result.addProperty("note", "Opened " + context.replayId() + " for the preview, then " + open.replayId() + " again.");
						}
						return result;
					}))));
		} catch (JobLimitException e) {
			throw new ToolException(e.getMessage());
		}
		return JobReply.of(jobs, job, args);
	}

	private ToolResult previewPlan(JsonObject args) throws ToolException {
		SpatialTools.Context open = spatial.context();
		Plan plan = loadProject(open.project());
		compile(plan);
		List<Shot> chosen = new ArrayList<>();
		if (args.has("shot_ids")) {
			for (JsonElement id : args.getAsJsonArray("shot_ids")) {
				Shot shot = find(plan, id.getAsString());
				if (!chosen.contains(shot)) {
					chosen.add(shot);
				}
			}
			chosen.sort(java.util.Comparator.comparingInt(plan.shots::indexOf));
		} else {
			chosen.addAll(plan.shots);
		}
		int frames = args.has("frames") ? args.get("frames").getAsInt() : 3;
		List<TimelinePart> parts = parts(plan, eyeHeight());
		// Shots of the open replay first, then replay by replay, so each replay is opened once.
		List<String> replays = new ArrayList<>();
		replays.add(open.replayId());
		for (Shot shot : chosen) {
			String id = shot.replayId == null ? open.replayId() : shot.replayId;
			if (!replays.contains(id)) {
				replays.add(id);
			}
		}
		Map<String, SpatialTools.Context> contexts = new java.util.LinkedHashMap<>();
		for (String id : replays) {
			contexts.put(id, id.equals(open.replayId()) ? open : spatial.contextOf(open.project(), id));
		}
		// Per replay: frames grouped by part (each part is applied once) in replay time order (a jump back in replay
		// time replays a snapshot and reloads the world).
		Brief brief = spatial.loadBrief(open);
		Map<String, List<PreviewItem>> order = new java.util.LinkedHashMap<>();
		for (String replayId : replays) {
			SpatialTools.Context context = contexts.get(replayId);
			List<PreviewItem> items = new ArrayList<>();
			for (Shot shot : chosen) {
				if (!replayId.equals(shot.replayId == null ? open.replayId() : shot.replayId)) {
					continue;
				}
				TimelinePart part = partOf(parts, shot);
				ExportBridge.Look look = spatial.previewLook(args, context, brief, shot.hidePlayers, shot.fov);
				List<PartFrames.PreviewFrame> at = PartFrames.previewFrames(part, shot, frames);
				for (int i = 0; i < at.size(); i++) {
					items.add(new PreviewItem(part, shot, i, at.get(i), look));
				}
			}
			items.sort(java.util.Comparator.<PreviewItem>comparingInt(item -> item.part().replayStartTick())
					.thenComparingInt(item -> item.part().index())
					.thenComparingInt(item -> item.frame().replayTick()));
			if (!items.isEmpty()) {
				order.put(replayId, items);
			}
		}
		int[] size = spatial.frameSize(args, open);
		List<String> guides = SpatialTools.parseGuides(args);
		int[] tile = Images.rowTileSize(size[0], size[1], chosen.size(), frames, PLAN_SHEET_WIDTH, PLAN_SHEET_HEIGHT);
		int skipped = plan.shots.size() - chosen.size();
		Job job;
		try {
			job = jobs.submit("preview", "Preview plan (" + chosen.size() + " shots)", jobContext -> bridge.exclusive(() -> {
				Map<Shot, List<BufferedImage>> images = new java.util.HashMap<>();
				for (Shot shot : chosen) {
					images.put(shot, new ArrayList<>(java.util.Collections.nCopies(frames, (BufferedImage) null)));
				}
				String current = open.replayId();
				boolean switched = false;
				int[] done = {0};
				boolean[] scenePending = {false};
				Throwable failure = null;
				try {
					for (Map.Entry<String, List<PreviewItem>> entry : order.entrySet()) {
						String replayId = entry.getKey();
						SpatialTools.Context context = contexts.get(replayId);
						if (!replayId.equals(current)) {
							switched = true;
							ReplayTools.openAndWait(bridge, busy, openCheck, context.workingCopy(), jobContext);
							current = replayId;
							jobContext.progress(Double.NaN, "Letting the world settle");
							Thread.sleep(OPEN_SETTLE_MS);
						}
						withPlanScene(scenePending, () -> {
							TimelinePart applied = null;
							for (PreviewItem item : entry.getValue()) {
								jobContext.checkCancelled();
								jobContext.progress((double) done[0] / (chosen.size() * frames),
										"Shot " + item.shot().id + ", frame " + (item.index() + 1) + "/" + frames);
								if (item.part() != applied) {
									TimelinePart next = item.part();
									Thread caller = Thread.currentThread();
									ClientThread.call(() -> {
										editor.applyPart(next, caller);
										return null;
									}, CLIENT_TIMEOUT);
									applied = next;
								}
								BufferedImage frame = renderAt(context, item.frame().replayTick(), size[0], size[1], item.look(),
										ShotChecks.poseAt(item.shot().keys, item.frame().shotMs()));
								images.get(item.shot()).set(item.index(), Images.fit(frame, tile[0], tile[1]));
								done[0]++;
							}
							return null;
						});
					}
				} catch (Exception | Error e) {
					failure = e;
					throw e;
				} finally {
					if (switched) {
						restoreReplay(open, jobContext, failure);
					}
				}
				List<List<BufferedImage>> rows = new ArrayList<>();
				List<String> labels = new ArrayList<>();
				JsonArray rowList = new JsonArray();
				for (Shot shot : chosen) {
					rows.add(images.get(shot));
					labels.add(shot.id.substring(2));
					JsonObject row = new JsonObject();
					row.addProperty("row", rows.size());
					row.addProperty("shot_id", shot.id);
					if (shot.replayId != null) {
						row.addProperty("replay_id", shot.replayId);
					}
					row.addProperty("revision", shot.revision);
					row.addProperty("type", shot.type);
					if (shot.problems != null && !shot.problems.isEmpty()) {
						JsonArray hints = new JsonArray();
						shot.problems.forEach(hints::add);
						row.add("problems", hints);
					}
					rowList.add(row);
				}
				BufferedImage sheet = Images.rowSheet(rows, labels, PLAN_SHEET_WIDTH, PLAN_SHEET_HEIGHT, guides);
				byte[] jpeg = Images.jpeg(sheet, config.vision.jpegQuality);
				jobContext.attachImage(jpeg, "image/jpeg");
				JsonObject result = new JsonObject();
				result.addProperty("image_id", spatial.store(open.project(), "sheet", jpeg, "jpg"));
				result.addProperty("project", open.project());
				result.add("rows", rowList);
				if (skipped > 0) {
					result.addProperty("note", skipped + " more shots are not in the image; pass shot_ids for them.");
				}
				if (scenePending[0]) {
					result.addProperty("scene_note", SCENE_PENDING);
				}
				return result;
			}));
		} catch (JobLimitException e) {
			throw new ToolException(e.getMessage());
		}
		return JobReply.of(jobs, job, args);
	}

	/**
	 * Caller thread, inside an exclusive job. Renders replay tick {@code tick} with the keyframes of Flashback MCP's
	 * scene (the frame an export of that tick shows), reads the PNG back and deletes it.
	 *
	 * @param planned the planned camera at that moment; if the live camera is far from it, the camera is moved there
	 *                first so the chunks around it are built before the frame
	 */
	private BufferedImage renderAt(SpatialTools.Context context, int tick, int width, int height, ExportBridge.Look look,
								   CameraKey planned) throws Exception {
		Path temp = SpatialTools.io(() -> projects.projectPath(context.project(), "tmp/frame-" + UUID.randomUUID() + ".png"));
		try {
			Files.createDirectories(temp.getParent());
			FlashbackBridge.CameraPose now = spatial.state().camera();
			if (planned != null && (now == null || Math.hypot(now.x() - planned.x(), now.z() - planned.z()) > SpatialTools.FAR_MOVE_BLOCKS)) {
				// Chunks around a camera that jumped far are not built yet; the frame would have holes.
				FlashbackBridge.CameraPose pose = new FlashbackBridge.CameraPose(planned.x(), planned.y(), planned.z(),
						planned.yaw(), planned.pitch(), planned.roll());
				Thread caller = Thread.currentThread();
				ClientThread.call(() -> {
					bridge.moveCamera(pose, caller);
					return null;
				}, CLIENT_TIMEOUT);
				Thread.sleep(SpatialTools.FAR_MOVE_SETTLE_MS);
			}
			export.frameAt(tick, width, height, look, temp, FRAME_TIMEOUT);
			BufferedImage image = SpatialTools.image(() -> ImageIO.read(temp.toFile()));
			if (image == null) {
				throw new ToolException("The rendered frame could not be read");
			}
			return Images.fit(image, width, height);
		} finally {
			try {
				Files.deleteIfExists(temp);
			} catch (IOException e) {
				LOGGER.debug("Could not delete {}", temp, e);
			}
		}
	}

	/**
	 * Caller thread, inside an exclusive job, with the replay open whose scene is used. Runs {@code work}, which may
	 * put plan parts into Flashback MCP's scene, and puts the scene and the choice of the current scene back as they
	 * were afterwards (also on failure or cancel), so a preview or render does not change what the user has in
	 * Flashback's editor. If that is not possible yet, {@code scenePending[0]} is set (see {@link #SCENE_PENDING}) and
	 * {@link EditorBridge#restoreLater} does it.
	 */
	<T> T withPlanScene(boolean[] scenePending, Callable<T> work) throws Exception {
		EditorBridge.SavedScene saved = ClientThread.call(editor::capture, CLIENT_TIMEOUT);
		Thread caller = Thread.currentThread();
		return withCleanup(work, () -> {
			ClientThread.call(() -> {
				editor.restore(saved, caller);
				return null;
			}, CLIENT_TIMEOUT);
			return null;
		}, problem -> {
			LOGGER.warn("Flashback MCP's keyframe scene is put back later: {}", problem.toString());
			scenePending[0] = true;
			editor.restoreLater(saved);
		});
	}

	/** As {@link #withPlanScene} for a job result, which then says if the scene could not be put back yet. */
	private JsonObject withSceneNote(boolean[] scenePending, Callable<JsonObject> work) throws Exception {
		JsonObject result = withPlanScene(scenePending, work);
		if (scenePending[0]) {
			result.addProperty("scene_note", SCENE_PENDING);
		}
		return result;
	}

	/**
	 * Runs {@code work} and then {@code cleanup}, also after a failure and with the thread interrupted by a cancel (see
	 * {@link Uninterrupted}). A cleanup that fails goes to {@code later} instead of hiding the result or the failure.
	 */
	static <T> T withCleanup(Callable<T> work, Callable<?> cleanup, java.util.function.Consumer<Exception> later) throws Exception {
		try {
			return work.call();
		} finally {
			try {
				Uninterrupted.call(cleanup);
			} catch (Exception e) {
				later.accept(e);
			}
		}
	}

	// ---- helpers ----

	static PlanCompiler.Compiled compile(Plan plan) throws ToolException {
		try {
			return PlanCompiler.compile(plan);
		} catch (PlanCompiler.PlanException e) {
			throw new ToolException(e.getMessage());
		}
	}

	/** The plan as Flashback export parts, with the standard eye height (for video times and part counts). */
	static List<TimelinePart> parts(Plan plan) throws ToolException {
		return parts(plan, TimelineCompiler.DEFAULT_EYE_HEIGHT);
	}

	/** The plan as Flashback export parts, with the camera player's eye height (for keyframes that are applied). */
	static List<TimelinePart> parts(Plan plan, double eyeHeight) throws ToolException {
		return parts(plan, eyeHeight, false);
	}

	/** @param everyCut a new part at every cut (render with separate_files) */
	static List<TimelinePart> parts(Plan plan, double eyeHeight, boolean everyCut) throws ToolException {
		try {
			return TimelineCompiler.compile(plan, eyeHeight, everyCut);
		} catch (PlanCompiler.PlanException e) {
			throw new ToolException(e.getMessage());
		}
	}

	/** The parts of one working copy, in plan order (parts of plans that name no replay count as the open one). */
	static List<TimelinePart> replayParts(List<TimelinePart> parts, String replayId) {
		return parts.stream().filter(p -> p.replayId() == null || p.replayId().equals(replayId)).toList();
	}

	/** The part a shot was compiled into. */
	static TimelinePart partOf(List<TimelinePart> parts, Shot shot) throws ToolException {
		for (TimelinePart part : parts) {
			for (Shot s : part.shots()) {
				if (s.id != null && s.id.equals(shot.id)) {
					return part;
				}
			}
		}
		throw new ToolException("Shot " + shot.id + " is in no export part of the plan. Use get_plan.");
	}

	/** Length of the joined video of these parts in ms. */
	static long videoMs(List<TimelinePart> parts) {
		return parts.isEmpty() ? 0 : parts.getLast().videoEndMs();
	}

	/** Eye height of the camera player (to convert eye positions to Flashback's feet positions). */
	double eyeHeight() throws ToolException {
		return SpatialTools.call(() -> ClientThread.call(bridge::eyeHeight, CLIENT_TIMEOUT));
	}

	/** The shot with this ID in the project plan. */
	static Shot find(Plan plan, String id) throws ToolException {
		return plan.shot(id).orElseThrow(() -> new ToolException("Unknown shot_id '" + id + "'. Use get_plan."));
	}

	/**
	 * Runs {@code work} with {@code target} open: opens it first if it is not the open replay, and opens {@code open}
	 * again afterwards (also on failure). For jobs that hold the bridge exclusively.
	 */
	<T> T inReplay(SpatialTools.Context open, SpatialTools.Context target, JobContext job, Callable<T> work) throws Exception {
		if (target == open || target.replayId().equals(open.replayId())) {
			return work.call();
		}
		Throwable failure = null;
		try {
			ReplayTools.openAndWait(bridge, busy, openCheck, target.workingCopy(), job);
			job.progress(Double.NaN, "Letting the world settle");
			Thread.sleep(OPEN_SETTLE_MS);
			return work.call();
		} catch (Exception | Error e) {
			failure = e;
			throw e;
		} finally {
			restoreReplay(open, job, failure);
		}
	}

	/** Opens {@code open} again unless it is the loaded replay; a failure is added to {@code failure} if there is one. */
	void restoreReplay(SpatialTools.Context open, JobContext job, Throwable failure) throws Exception {
		// Not cancellable: the user's replay must come back even if the job was cancelled.
		JobContext uncancellable = new JobContext() {
			@Override
			public void progress(double fraction, String message) {
				job.progress(Double.NaN, message);
			}

			@Override
			public boolean isCancelled() {
				return false;
			}
		};
		try {
			Uninterrupted.call(() -> {
				// The frame a cancelled job was rendering may take a moment longer; no replay can be opened meanwhile.
				long idleDeadline = System.nanoTime() + EXPORT_END_WAIT.toNanos();
				while (bridge.isExporting() && System.nanoTime() < idleDeadline) {
					Thread.sleep(100);
				}
				// Long wait: a cancelled job may have left the game loading another replay, which blocks the client thread.
				FlashbackBridge.State state = ClientThread.call(bridge::state, Duration.ofMinutes(3));
				if (!state.worldLoaded() || state.file() == null
						|| !open.workingCopy().toAbsolutePath().normalize().equals(state.file().toAbsolutePath().normalize())) {
					ReplayTools.openAndWait(bridge, busy, openCheck, open.workingCopy(), uncancellable);
				}
				return null;
			});
		} catch (Exception e) {
			if (failure == null) {
				throw e;
			}
			failure.addSuppressed(e);
		}
	}

	static final String PROJECT_PLAN = "plans/plan.json";

	/** The project plan (empty if the project has none yet). */
	Plan loadProject(String project) throws ToolException {
		synchronized (PLAN_LOCK) {
			Path file = SpatialTools.io(() -> projects.projectPath(project, PROJECT_PLAN));
			if (Files.isRegularFile(file)) {
				return SpatialTools.io(() -> Plan.load(file));
			}
			return new Plan();
		}
	}

	void saveProject(String project, Plan plan) throws ToolException {
		synchronized (PLAN_LOCK) {
			Path file = SpatialTools.io(() -> projects.projectPath(project, PROJECT_PLAN));
			SpatialTools.io(() -> {
				plan.save(file);
				return null;
			});
		}
	}

	/** The shots of one working copy (see {@link Plan#forReplay}). */
	Plan loadPlan(SpatialTools.Context context) throws ToolException {
		return loadProject(context.project()).forReplay(context.replayId());
	}

	/** Puts the shots of one working copy back into the project plan (see {@link Plan#replaceReplay}). */
	void savePlan(SpatialTools.Context context, Plan view) throws ToolException {
		synchronized (PLAN_LOCK) {
			Plan plan = loadProject(context.project());
			plan.replaceReplay(context.replayId(), view);
			saveProject(context.project(), plan);
		}
	}

	JsonObject planJson(Plan plan, Brief brief) {
		JsonObject json = new JsonObject();
		JsonArray shots = new JsonArray();
		PlanCompiler.Compiled compiled = null;
		List<TimelinePart> parts = null;
		String error = null;
		if (!plan.shots.isEmpty()) {
			try {
				compiled = PlanCompiler.compile(plan);
				parts = TimelineCompiler.compile(plan);
			} catch (PlanCompiler.PlanException e) {
				error = e.getMessage();
			}
		}
		// Video times as Flashback exports them (50 ms ticks, no gaps at cuts); the generic timeline otherwise.
		Map<String, Long> starts = parts != null ? PartFrames.videoStarts(parts) : compiled != null ? compiled.shotStarts() : Map.of();
		for (Shot shot : plan.shots) {
			shots.add(ShotJson.of(shot, starts, brief));
		}
		json.add("shots", shots);
		json.addProperty("shot_count", plan.shots.size());
		if (parts != null) {
			json.addProperty("video_seconds", videoMs(parts) / 1000.0);
			if (parts.size() > 1) {
				json.addProperty("render_parts", parts.size());
			}
		} else if (compiled != null) {
			json.addProperty("video_seconds", compiled.totalMs() / 1000.0);
		}
		json.addProperty("compiles", error == null && !plan.shots.isEmpty());
		if (error != null) {
			json.addProperty("error", error);
		}
		return json;
	}

	private static double[] vec(JsonObject args, String key) {
		JsonObject p = args.getAsJsonObject(key);
		return new double[]{p.get("x").getAsDouble(), p.get("y").getAsDouble(), p.get("z").getAsDouble()};
	}

	private static Double optDouble(JsonObject args, String key, Double fallback) {
		JsonElement value = args.get(key);
		return value == null || value.isJsonNull() ? fallback : Double.valueOf(value.getAsDouble());
	}

	/** {@link ContentHash} of the shot's own content; a change is a new revision. */
	static String shotHash(Shot shot) {
		return ContentHash.of(Plan.content(shot));
	}

	/** {@link ContentHash} of what the shot renders in this plan, smooth joins with its neighbours included; approvals store it. */
	static String approvalHash(Plan plan, Shot shot) {
		return ContentHash.of(Plan.approvalContent(plan.shots, plan.shots.indexOf(shot)));
	}
}
