package io.github.duzzl.flashbackmcp.integration;

import com.moulberry.flashback.keyframe.Keyframe;
import com.moulberry.flashback.keyframe.impl.CameraKeyframe;
import com.moulberry.flashback.keyframe.impl.FOVKeyframe;
import com.moulberry.flashback.keyframe.impl.TimelapseKeyframe;
import com.moulberry.flashback.keyframe.interpolation.InterpolationType;
import com.moulberry.flashback.keyframe.types.CameraKeyframeType;
import com.moulberry.flashback.keyframe.types.FOVKeyframeType;
import com.moulberry.flashback.keyframe.types.TimelapseKeyframeType;
import com.moulberry.flashback.playback.ReplayServer;
import com.moulberry.flashback.state.EditorScene;
import com.moulberry.flashback.state.EditorState;
import com.moulberry.flashback.state.EditorStateManager;
import com.moulberry.flashback.state.KeyframeTrack;
import com.moulberry.flashback.visuals.ReplayVisuals;
import org.joml.Vector3d;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Flashback's editor state for the replay Flashback MCP opened: keyframes and visuals.
 *
 * <p>Flashback MCP keeps its keyframes in a scene of its own ({@value #SCENE_NAME}) and makes it the current scene,
 * because only the current scene plays and exports (previews and renders put both the scene and the choice of the
 * current one back afterwards, see {@link #capture}). The user's other scenes are never touched. Every change replaces
 * that scene with a new one built from scratch: a fresh scene has an empty undo history, so building its tracks
 * directly cannot desynchronise Flashback's index-based history. The replaced scene object itself is never changed.
 *
 * <p>All methods run on the client thread, never while an export runs (Flashback then hands out the export's copy of
 * the state). The scene lock is a non-reentrant {@code StampedLock}: inside a held stamp only scene accessors that
 * take the stamp are called.
 */
public final class EditorBridge {
	public static final String SCENE_NAME = "Flashback MCP";

	public enum Interp {
		SMOOTH(InterpolationType.SMOOTH), LINEAR(InterpolationType.LINEAR), HOLD(InterpolationType.HOLD);

		final InterpolationType flashback;

		Interp(InterpolationType flashback) {
			this.flashback = flashback;
		}

		static Interp of(InterpolationType type) {
			for (Interp interp : values()) {
				if (interp.flashback == type) {
					return interp;
				}
			}
			return SMOOTH;
		}
	}

	/** A camera keyframe at a replay tick. The position is the FEET position, as Flashback stores it. */
	public record CameraKey(int tick, double x, double y, double z, float yaw, float pitch, float roll, Interp interp) {
	}

	/** A timelapse keyframe: replay tick {@code replayTick} is shown at video tick {@code videoTick}. */
	public record TimelapseKey(int replayTick, int videoTick) {
	}

	public record FovKey(int tick, float fov, Interp interp) {
	}

	/**
	 * The keyframes of Flashback MCP's scene.
	 *
	 * @param exportStart in-marker in replay ticks, -1 if unset
	 * @param exportEnd   out-marker in replay ticks, -1 if unset
	 * @param current     Flashback MCP's scene exists and is the current scene
	 */
	public record Keyframes(List<CameraKey> camera, List<TimelapseKey> timelapse, List<FovKey> fov, int exportStart,
							int exportEnd, boolean current) {
		public static final Keyframes EMPTY = new Keyframes(List.of(), List.of(), List.of(), -1, -1, false);

		public boolean isEmpty() {
			return camera.isEmpty() && timelapse.isEmpty() && fov.isEmpty();
		}
	}

	/**
	 * Visual overrides Flashback MCP sets for previews and exports. A null field leaves Flashback's value alone.
	 *
	 * @param fixedTimeOfDay overworld clock ticks (6000 = noon), or -1 to turn the override off
	 */
	public record Visuals(Long fixedTimeOfDay, Boolean nightVision, Boolean nameTags, Boolean particles, Boolean sky) {
	}

	/**
	 * Flashback MCP's scene and the current scene of a replay as they were before a preview or render. Holds the scene
	 * objects themselves, not a copy of what {@link Keyframes} knows: keyframe types, interpolations and the undo history
	 * the user made in Flashback's editor come back exactly.
	 */
	public static final class SavedScene {
		private final UUID replay;
		/** Null if the replay had no scene of Flashback MCP. */
		private final EditorScene own;
		private final EditorScene current;
		private final int currentIndex;

		SavedScene(UUID replay, List<EditorScene> scenes, int currentIndex) {
			int index = indexOf(scenes);
			this.replay = replay;
			this.own = index < 0 ? null : scenes.get(index);
			this.current = currentIndex >= 0 && currentIndex < scenes.size() ? scenes.get(currentIndex) : null;
			this.currentIndex = currentIndex;
		}

		/**
		 * Puts Flashback MCP's scene back into {@code scenes} (an empty one if there was none before).
		 *
		 * @return index of the scene to make current, or -1 to leave that as it is
		 */
		int putBack(List<EditorScene> scenes) {
			int index = indexOf(scenes);
			if (index >= 0) {
				scenes.set(index, own != null ? own : new EditorScene(SCENE_NAME));
			} else if (own != null) {
				scenes.add(own);
			}
			for (int i = 0; i < scenes.size(); i++) {
				if (scenes.get(i) == current) {
					return i;
				}
			}
			// The editor state was reloaded since, so its scenes are other objects in the same order.
			return currentIndex < scenes.size() ? currentIndex : -1;
		}
	}

	/** Scenes that could not be put back yet (see {@link #restoreLater}), by replay UUID. */
	private static final Map<UUID, SavedScene> PENDING_RESTORES = new ConcurrentHashMap<>();

	private final FlashbackBridge bridge;

	public EditorBridge(FlashbackBridge bridge) {
		this.bridge = bridge;
	}

	/** Client thread. The keyframes of Flashback MCP's scene (empty if it has none). */
	public Keyframes read() throws FlashbackBridge.BridgeException {
		EditorState state = editorState();
		long stamp = state.acquireRead();
		try {
			List<EditorScene> scenes = state.getScenes(stamp);
			int index = indexOf(scenes);
			if (index < 0) {
				return Keyframes.EMPTY;
			}
			EditorScene scene = scenes.get(index);
			List<CameraKey> camera = new ArrayList<>();
			List<TimelapseKey> timelapse = new ArrayList<>();
			List<FovKey> fov = new ArrayList<>();
			for (KeyframeTrack track : scene.keyframeTracks) {
				for (Map.Entry<Integer, Keyframe> entry : track.keyframesByTick.entrySet()) {
					int tick = entry.getKey();
					Keyframe keyframe = entry.getValue();
					if (keyframe instanceof CameraKeyframe c) {
						camera.add(new CameraKey(tick, c.position.x, c.position.y, c.position.z, c.yaw, c.pitch, c.roll,
								Interp.of(c.interpolationType())));
					} else if (keyframe instanceof TimelapseKeyframe t) {
						timelapse.add(new TimelapseKey(tick, t.ticks));
					} else if (keyframe instanceof FOVKeyframe f) {
						fov.add(new FovKey(tick, f.fov, Interp.of(f.interpolationType())));
					}
				}
			}
			return new Keyframes(camera, timelapse, fov, scene.exportStartTicks, scene.exportEndTicks,
					state.getSceneIndex() == index);
		} finally {
			state.release(stamp);
		}
	}

	/**
	 * Client thread. Replaces Flashback MCP's scene with one holding exactly these keyframes and makes it current.
	 *
	 * @param exportStart in-marker in replay ticks, or -1
	 * @param exportEnd   out-marker in replay ticks, or -1
	 */
	public void replace(List<CameraKey> camera, List<TimelapseKey> timelapse, List<FovKey> fov, int exportStart, int exportEnd)
			throws FlashbackBridge.BridgeException {
		replace(camera, timelapse, fov, exportStart, exportEnd, FlashbackBridge.currentCaller());
	}

	/**
	 * Client thread. As {@link #replace(List, List, List, int, int)}, re-checking exclusive ownership against
	 * {@code caller}.
	 */
	public void replace(List<CameraKey> camera, List<TimelapseKey> timelapse, List<FovKey> fov, int exportStart, int exportEnd,
						Thread caller) throws FlashbackBridge.BridgeException {
		ReplayServer server = bridge.requireOwnerAndWorld(caller);
		check(new Keyframes(camera, timelapse, fov, exportStart, exportEnd, true), server.getTotalReplayTicks(), bridge.openReplayLabel());

		// Keyframes are built before the lock is taken: some keyframe classes create UI objects.
		EditorScene scene = new EditorScene(SCENE_NAME);
		if (!camera.isEmpty()) {
			KeyframeTrack track = new KeyframeTrack(CameraKeyframeType.INSTANCE);
			for (CameraKey key : camera) {
				track.keyframesByTick.put(key.tick(), new CameraKeyframe(new Vector3d(key.x(), key.y(), key.z()), key.yaw(),
						key.pitch(), key.roll(), key.interp().flashback));
			}
			scene.keyframeTracks.add(track);
		}
		if (!fov.isEmpty()) {
			KeyframeTrack track = new KeyframeTrack(FOVKeyframeType.INSTANCE);
			for (FovKey key : fov) {
				track.keyframesByTick.put(key.tick(), new FOVKeyframe(key.fov(), key.interp().flashback));
			}
			scene.keyframeTracks.add(track);
		}
		if (!timelapse.isEmpty()) {
			KeyframeTrack track = new KeyframeTrack(TimelapseKeyframeType.INSTANCE);
			for (TimelapseKey key : timelapse) {
				track.keyframesByTick.put(key.replayTick(), new TimelapseKeyframe(key.videoTick()));
			}
			scene.keyframeTracks.add(track);
		}
		scene.exportStartTicks = exportStart;
		scene.exportEndTicks = exportEnd;

		EditorState state = editorState();
		long stamp = state.acquireWrite();
		try {
			List<EditorScene> scenes = state.getScenes(stamp);
			int index = indexOf(scenes);
			if (index < 0) {
				scenes.add(scene);
				index = scenes.size() - 1;
			} else {
				scenes.set(index, scene);
			}
			state.setSceneIndex(index, stamp);
		} finally {
			state.release(stamp);
		}
		state.markDirty();
	}

	/**
	 * Client thread. Puts one compiled part of a plan into Flashback MCP's scene: camera, FOV and timelapse tracks and
	 * the part's replay range as in/out markers.
	 */
	public void applyPart(io.github.duzzl.flashbackmcp.timeline.TimelinePart part) throws FlashbackBridge.BridgeException {
		applyPart(part, FlashbackBridge.currentCaller());
	}

	/** Client thread. As {@link #applyPart(io.github.duzzl.flashbackmcp.timeline.TimelinePart)}, re-checking exclusive ownership against {@code caller}. */
	public void applyPart(io.github.duzzl.flashbackmcp.timeline.TimelinePart part, Thread caller) throws FlashbackBridge.BridgeException {
		List<CameraKey> camera = part.cameraPoints().stream().map(p -> new CameraKey(p.replayTick(), p.x(), p.y(), p.z(),
				p.yaw(), p.pitch(), p.roll(), Interp.valueOf(p.interp().name()))).toList();
		List<FovKey> fov = part.fovPoints().stream().map(p -> new FovKey(p.replayTick(), p.fov(), Interp.valueOf(p.interp().name()))).toList();
		List<TimelapseKey> timelapse = part.timelapsePoints().stream().map(p -> new TimelapseKey(p.replayTick(), p.videoTick())).toList();
		replace(camera, timelapse, fov, part.replayStartTick(), part.replayEndTick(), caller);
	}

	/**
	 * Client thread. Makes Flashback MCP's scene the current one as it is, so its keyframes render exactly as Flashback's
	 * editor shows them. The keyframes are checked like those given to {@link #replace}.
	 */
	public void useOwnScene(Thread caller) throws FlashbackBridge.BridgeException {
		ReplayServer server = bridge.requireOwnerAndWorld(caller);
		check(read(), server.getTotalReplayTicks(), bridge.openReplayLabel());
		EditorState state = editorState();
		long stamp = state.acquireWrite();
		try {
			int index = indexOf(state.getScenes(stamp));
			if (index < 0) {
				throw new FlashbackBridge.BridgeException("Flashback MCP has no keyframe scene in the open replay.");
			}
			if (state.getSceneIndex() == index) {
				return;
			}
			state.setSceneIndex(index, stamp);
		} finally {
			state.release(stamp);
		}
		state.markDirty();
	}

	/** Client thread. Remembers Flashback MCP's scene and the current scene of the open replay, for {@link #restore}. */
	public SavedScene capture() throws FlashbackBridge.BridgeException {
		EditorState state = editorState();
		UUID replay = bridge.state().replayUuid();
		long stamp = state.acquireRead();
		try {
			return new SavedScene(replay, state.getScenes(stamp), state.getSceneIndex());
		} finally {
			state.release(stamp);
		}
	}

	/** Client thread. Puts back what {@link #capture} remembered; safe to repeat. Fails if another replay is open now. */
	public void restore(SavedScene saved, Thread caller) throws FlashbackBridge.BridgeException {
		bridge.requireOwnerAndWorld(caller);
		EditorState state = editorState();
		if (!saved.replay.equals(bridge.state().replayUuid())) {
			throw new FlashbackBridge.BridgeException("Another replay is open than the one whose scene should be put back.");
		}
		restore(saved, state);
	}

	private static void restore(SavedScene saved, EditorState state) {
		long stamp = state.acquireWrite();
		try {
			int current = saved.putBack(state.getScenes(stamp));
			if (current >= 0 && state.getSceneIndex() != current) {
				state.setSceneIndex(current, stamp);
			}
		} finally {
			state.release(stamp);
		}
		state.markDirty();
	}

	/**
	 * Any thread. For when {@link #restore} is not possible right now (a stuck export still runs, or the game does not
	 * respond): does it as soon as no export runs, and at the latest before the editor state of that replay is used
	 * again, so what a preview or render left behind is never taken for the user's keyframes.
	 */
	public void restoreLater(SavedScene saved) {
		PENDING_RESTORES.putIfAbsent(saved.replay, saved);
		ExportBridge.whenIdle(ClientThread::post, () -> {
			try {
				editorState();
			} catch (FlashbackBridge.BridgeException e) {
				// Another replay or none is open; the scene is put back when this one is used again.
			}
		});
	}

	/** Client thread. Empties Flashback MCP's scene (it stays the current scene). */
	public void clear() throws FlashbackBridge.BridgeException {
		clear(FlashbackBridge.currentCaller());
	}

	/** Client thread. As {@link #clear()}, re-checking exclusive ownership against {@code caller}. */
	public void clear(Thread caller) throws FlashbackBridge.BridgeException {
		replace(List.of(), List.of(), List.of(), -1, -1, caller);
	}

	/** Client thread. Sets visual overrides on the live editor state. */
	public void setVisuals(Visuals visuals) throws FlashbackBridge.BridgeException {
		setVisuals(visuals, FlashbackBridge.currentCaller());
	}

	/** Client thread. As {@link #setVisuals(Visuals)}, re-checking exclusive ownership against {@code caller}. */
	public void setVisuals(Visuals visuals, Thread caller) throws FlashbackBridge.BridgeException {
		bridge.requireOwnerAndWorld(caller);
		EditorState state = editorState();
		ReplayVisuals v = state.replayVisuals;
		if (visuals.fixedTimeOfDay() != null) {
			v.overrideTimeOfDay = visuals.fixedTimeOfDay() < 0 ? -1 : visuals.fixedTimeOfDay();
		}
		if (visuals.nightVision() != null) {
			v.overrideNightVision = visuals.nightVision();
		}
		if (visuals.nameTags() != null) {
			v.renderNametags = visuals.nameTags();
		}
		if (visuals.particles() != null) {
			v.renderParticles = visuals.particles();
		}
		if (visuals.sky() != null) {
			v.renderSky = visuals.sky();
		}
		state.markDirty();
	}

	/** Client thread. The current visual overrides. */
	public Visuals visuals() throws FlashbackBridge.BridgeException {
		ReplayVisuals v = editorState().replayVisuals;
		return new Visuals(v.overrideTimeOfDay, v.overrideNightVision, v.renderNametags, v.renderParticles, v.renderSky);
	}

	/** The live editor state of the replay Flashback MCP opened, with any pending scene put back. Client thread. */
	EditorState editorState() throws FlashbackBridge.BridgeException {
		ReplayServer server = bridge.requireOurWorld();
		EditorState state = EditorStateManager.getCurrent();
		if (state == null) {
			throw new FlashbackBridge.BridgeException("Flashback has no editor state for the open replay.");
		}
		SavedScene pending = PENDING_RESTORES.remove(server.getMetadata().replayIdentifier);
		if (pending != null) {
			restore(pending, state);
		}
		return state;
	}

	private static int indexOf(List<EditorScene> scenes) {
		for (int i = 0; i < scenes.size(); i++) {
			if (SCENE_NAME.equals(scenes.get(i).name)) {
				return i;
			}
		}
		return -1;
	}

	/** Checks that Flashback can play and export these keyframes in a replay of {@code total} ticks. */
	private static void check(Keyframes keyframes, int total, String replayLabel) throws FlashbackBridge.BridgeException {
		check(keyframes.camera().stream().map(CameraKey::tick).toList(), total, "camera", replayLabel);
		check(keyframes.timelapse().stream().map(TimelapseKey::replayTick).toList(), total, "timelapse", replayLabel);
		check(keyframes.fov().stream().map(FovKey::tick).toList(), total, "fov", replayLabel);
		List<TimelapseKey> timelapse = keyframes.timelapse();
		for (int i = 1; i < timelapse.size(); i++) {
			if (timelapse.get(i).videoTick() <= timelapse.get(i - 1).videoTick()) {
				throw new FlashbackBridge.BridgeException("Timelapse keyframes must have strictly increasing video times.");
			}
		}
		int exportStart = keyframes.exportStart();
		int exportEnd = keyframes.exportEnd();
		if (exportStart > total || exportEnd > total || (exportStart >= 0 && exportEnd >= 0 && exportEnd < exportStart)) {
			throw new FlashbackBridge.BridgeException(formatExportRangeError(exportStart, exportEnd, total, replayLabel));
		}
	}

	private static void check(List<Integer> ticks, int total, String kind, String replayLabel) throws FlashbackBridge.BridgeException {
		List<Integer> sorted = ticks.stream().sorted(Comparator.naturalOrder()).toList();
		for (int i = 0; i < sorted.size(); i++) {
			int tick = sorted.get(i);
			if (tick < 0 || tick > total) {
				throw new FlashbackBridge.BridgeException(formatKeyframeRangeError(kind, tick, total, replayLabel));
			}
			if (i > 0 && sorted.get(i - 1) == tick) {
				throw new FlashbackBridge.BridgeException("Two " + kind + " keyframes on tick " + tick + "; Flashback allows one per tick.");
			}
		}
	}

	static String formatKeyframeRangeError(String kind, int tick, int total, String replayLabel) {
		String replay = replayLabel != null ? "currently open replay " + replayLabel : "the currently open replay";
		return String.format(Locale.ROOT,
				"A %s keyframe at tick %d (%.2f s) is outside %s (0-%d ticks, 0-%.2f s). Open the intended replay first or adjust the keyframe time.",
				kind, tick, tick / (double) FlashbackBridge.TICKS_PER_SECOND,
				replay, total, total / (double) FlashbackBridge.TICKS_PER_SECOND);
	}

	static String formatExportRangeError(int exportStart, int exportEnd, int total, String replayLabel) {
		String replay = replayLabel != null ? "currently open replay " + replayLabel : "the currently open replay";
		return String.format(Locale.ROOT,
				"Export range %d-%d (%.2f-%.2f s) is outside %s (0-%d ticks, 0-%.2f s). Open the intended replay first or adjust the range.",
				exportStart, exportEnd,
				exportStart / (double) FlashbackBridge.TICKS_PER_SECOND,
				exportEnd / (double) FlashbackBridge.TICKS_PER_SECOND,
				replay, total, total / (double) FlashbackBridge.TICKS_PER_SECOND);
	}
}
