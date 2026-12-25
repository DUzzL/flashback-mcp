package io.github.duzzl.flashbackmcp.integration;

import com.moulberry.flashback.Flashback;
import com.moulberry.flashback.exporting.ExportJobQueue;
import com.moulberry.flashback.playback.ReplayServer;
import com.moulberry.flashback.state.EditorState;
import com.moulberry.flashback.state.EditorStateManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * The only place that talks to Flashback's playback: opening and closing replays, seeking, speed and the camera.
 * Targets Flashback 0.50.0.
 *
 * <p>Methods marked "client thread" must run on the render thread (use {@link ClientThread}). Methods marked
 * "caller thread" must not run on the render thread, because they wait for it or for the replay server.
 */
public final class FlashbackBridge {
	/** Replay ticks per second. */
	public static final int TICKS_PER_SECOND = 20;
	/** The highest playback speed accepted by {@link #setSpeed}. */
	public static final double MAX_SPEED = 16;

	/** Thrown for refusals and failures the model can act on; the message is shown as the tool error. */
	public static final class BridgeException extends Exception {
		public BridgeException(String message) {
			super(message);
		}
	}

	/** Camera pose with the EYE position (Flashback itself works with the feet position). */
	public record CameraPose(double x, double y, double z, float yaw, float pitch, float roll) {
	}

	/**
	 * A snapshot of the viewer.
	 *
	 * @param ready                Flashback finished starting and no resource reload is running
	 * @param replayOpen           a Flashback replay is open (or opening)
	 * @param openedByMcp          the open replay is the working copy Flashback MCP opened
	 * @param inWorldOutsideReplay the player is in a normal world or on a server
	 * @param file                 the working copy, when opened by Flashback MCP
	 * @param worldLoaded          the replay world is loaded and the camera exists
	 * @param loadFailed           Flashback MCP asked Flashback to open a replay, and it closed before its world loaded
	 * @param exporting            a Flashback export job exists or Flashback's export queue is draining
	 * @param recording            Flashback is recording
	 * @param gamePaused           the game is paused (pause menu), so the replay server does not tick
	 * @param camera               the camera pose (eye position), or null
	 */
	public record State(boolean ready, boolean replayOpen, boolean openedByMcp, boolean inWorldOutsideReplay, Path file,
						UUID replayUuid, int totalTicks, int currentTick, double speed, boolean paused, boolean worldLoaded,
						boolean loadFailed, boolean exporting, boolean recording, boolean gamePaused, CameraPose camera) {
	}

	/** Working copy label (e.g. "r7") derived from the currently opened working copy file, or null. */
	String openReplayLabel() {
		Path file = openedFile;
		if (file == null || file.getFileName() == null) {
			return null;
		}
		String name = file.getFileName().toString();
		return name.endsWith(".zip") ? name.substring(0, name.length() - 4) : name;
	}

	/** The working copy Flashback MCP opened and the replay UUID in its metadata (the editor-state key). */
	private volatile Path openedFile;
	private volatile UUID openedUuid;
	private volatile boolean openRequested;

	/** Thread of a job that holds the replay exclusively (e.g. a contact sheet or open_replay), or null. */
	private final AtomicReference<Thread> exclusiveOwner = new AtomicReference<>();
	private final BooleanSupplier exportingCheck;
	private final BooleanSupplier recordingCheck;

	public FlashbackBridge() {
		this(() -> isExportBusy(Flashback.EXPORT_JOB != null, ExportJobQueue.drainingQueue),
				() -> Flashback.RECORDER != null);
	}

	FlashbackBridge(BooleanSupplier exportingCheck, BooleanSupplier recordingCheck) {
		this.exportingCheck = exportingCheck;
		this.recordingCheck = recordingCheck;
	}

	@FunctionalInterface
	public interface ExclusiveTask<T> {
		T run() throws Exception;
	}

	/**
	 * Caller thread. Runs a multi-step task (seek, screenshot, seek, ...) on the calling thread while other callers
	 * are refused, so nobody moves the replay between the steps.
	 */
	public <T> T exclusive(ExclusiveTask<T> task) throws Exception {
		Thread current = Thread.currentThread();
		if (isExporting() || !exclusiveOwner.compareAndSet(null, current)) {
			throw new BridgeException("The replay is busy (an export or another vision job is running). Try again later.");
		}
		try {
			return task.run();
		} finally {
			exclusiveOwner.compareAndSet(current, null);
		}
	}

	/** True while an export runs, the export queue drains, or a job holds the replay exclusively. Any thread. */
	public boolean isBusy() {
		return isExporting() || exclusiveOwner.get() != null;
	}

	/** Caller thread. Refuses while an export runs (or queue drains) or another thread holds the replay exclusively. */
	public void requireFree() throws BridgeException {
		requireFreeFor(Thread.currentThread());
	}

	/** Any thread. Refuses while an export runs (or queue drains) or a thread other than {@code caller} holds exclusivity. */
	public void requireFreeFor(Thread caller) throws BridgeException {
		if (isExporting()) {
			throw new BridgeException("Flashback is exporting a video. Wait for it to finish.");
		}
		if (!isOwnerAllowed(exclusiveOwner.get(), caller)) {
			throw new BridgeException("The replay is busy (a vision or preview job is running). Try again later.");
		}
	}

	/** Client thread. Re-checks idle state and exclusive ownership against the calling thread captured before queueing. */
	public void requireOwnerOnClientThread(Thread caller) throws BridgeException {
		requireIdle();
		if (!isOwnerAllowed(exclusiveOwner.get(), caller)) {
			throw new BridgeException("The replay is busy (a vision or preview job is running). Try again later.");
		}
	}

	/** Flashback's replay folder ({@code <gameDir>/flashback/replays}). Any thread. */
	public Path replayFolder() {
		return Flashback.getReplayFolder();
	}

	/** True while a Flashback export job exists or Flashback's export queue is draining. Any thread. */
	public boolean isExporting() {
		return exportingCheck.getAsBoolean();
	}

	static boolean isExportBusy(boolean hasActiveExportJob, boolean drainingQueue) {
		return hasActiveExportJob || drainingQueue;
	}

	static Thread currentCaller() {
		Thread dispatching = ClientThread.dispatchingCaller();
		return dispatching != null ? dispatching : Thread.currentThread();
	}

	static boolean isOwnerAllowed(Thread owner, Thread caller) {
		return owner == null || owner == caller;
	}

	static boolean matchesWorkingCopy(Path openedFile, UUID openedUuid, Path expectedFile, UUID expectedUuid) {
		if (expectedFile != null) {
			if (openedFile == null || !openedFile.toAbsolutePath().normalize().equals(expectedFile.toAbsolutePath().normalize())) {
				return false;
			}
		}
		if (expectedUuid != null) {
			if (openedUuid == null || !openedUuid.equals(expectedUuid)) {
				return false;
			}
		}
		return true;
	}

	/** Client thread. */
	public State state() {
		Minecraft mc = Minecraft.getInstance();
		ReplayServer server = Flashback.getReplayServer();
		boolean ready = Flashback.getConfig() != null && mc.gui.overlay() == null;
		boolean replayOpen = server != null || Flashback.isInReplay();
		UUID uuid = server == null ? null : server.getMetadata().replayIdentifier;
		boolean ours = uuid != null && uuid.equals(openedUuid);
		if (!ours) {
			PlaybackTextLimit.setActive(false);
		}
		LocalPlayer player = mc.player;
		boolean worldLoaded = server != null && server.isReady() && mc.level != null && player != null;
		openRequested = stillOpening(openRequested, ours, worldLoaded);
		CameraPose camera = null;
		if (worldLoaded) {
			EditorState editor = EditorStateManager.getCurrent();
			float roll = editor != null && editor.replayVisuals.overrideRoll ? editor.replayVisuals.overrideRollAmount : 0;
			camera = new CameraPose(player.getX(), player.getY() + player.getEyeHeight(), player.getZ(),
					player.getYRot(), player.getXRot(), roll);
		}
		return new State(ready, replayOpen, ours, mc.level != null && !replayOpen, ours ? openedFile : null, uuid,
				server == null ? 0 : server.getTotalReplayTicks(), server == null ? 0 : server.getReplayTick(),
				server == null ? 0 : server.getDesiredTickRate(true) / TICKS_PER_SECOND,
				server == null || server.replayPaused, worldLoaded, loadFailed(openRequested, replayOpen),
				isExporting(), Flashback.RECORDER != null, mc.isPaused(), camera);
	}

	/**
	 * Whether an opened replay is still on its way: until its world has loaded once. After that, a closed replay was
	 * closed by the user and did not fail to load.
	 */
	static boolean stillOpening(boolean openRequested, boolean ours, boolean worldLoaded) {
		return openRequested && !(ours && worldLoaded);
	}

	/** Flashback drops back to the menu without an error when it cannot load a replay. */
	static boolean loadFailed(boolean openRequested, boolean replayOpen) {
		return openRequested && !replayOpen;
	}

	/**
	 * Client thread. Starts opening a working copy. Flashback loads the world while this runs and fails silently
	 * on unreadable files, so callers poll {@link #state()} afterwards.
	 *
	 * @param uuid the replay UUID in the working copy's metadata (unique per working copy)
	 */
	public void open(Path file, UUID uuid) throws BridgeException {
		open(file, uuid, currentCaller());
	}

	/** Client thread. As {@link #open(Path, UUID)}, re-checking exclusive ownership against {@code caller}. */
	public void open(Path file, UUID uuid, Thread caller) throws BridgeException {
		Minecraft mc = Minecraft.getInstance();
		requireOwnerOnClientThread(caller);
		ReplayServer server = Flashback.getReplayServer();
		if (server != null || Flashback.isInReplay()) {
			throw new BridgeException("A replay is already open. Close it first.");
		}
		if (mc.level != null) {
			throw new BridgeException("The player is in a world or on a server. Leave to the main menu first.");
		}
		openedFile = file;
		openedUuid = uuid;
		openRequested = true;
		// Before openReplayWorld: packets start decoding as soon as the replay server starts.
		PlaybackTextLimit.setActive(true);
		try {
			Flashback.openReplayWorld(file);
		} catch (RuntimeException | Error e) {
			PlaybackTextLimit.setActive(false);
			openRequested = false;
			openedFile = null;
			openedUuid = null;
			throw e;
		}
		if (Flashback.getReplayServer() == null) {
			PlaybackTextLimit.setActive(false);
			openRequested = false;
			openedFile = null;
			openedUuid = null;
			throw new BridgeException("Flashback could not open " + file.getFileName() + " (see the game log).");
		}
	}

	/** Client thread. Leaves the replay Flashback MCP opened and shows the title screen. */
	public void close() throws BridgeException {
		close(currentCaller());
	}

	/** Client thread. As {@link #close()}, re-checking exclusive ownership against {@code caller}. */
	public void close(Thread caller) throws BridgeException {
		requireOwnerOnClientThread(caller);
		State state = state();
		if (!state.replayOpen()) {
			openRequested = false;
			openedFile = null;
			openedUuid = null;
			PlaybackTextLimit.setActive(false);
			return;
		}
		if (!state.openedByMcp()) {
			throw new BridgeException("The open replay was not opened by Flashback MCP; it is left alone.");
		}
		openRequested = false;
		leaveWorld();
		openedFile = null;
		openedUuid = null;
		PlaybackTextLimit.setActive(false);
	}

	/** The steps of Flashback's own "Exit replay" menu item. Client thread. */
	private static void leaveWorld() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level != null) {
			mc.level.disconnect(Component.empty());
		}
		mc.disconnectWithProgressScreen();
		mc.gui.setScreen(new TitleScreen());
	}

	/**
	 * Caller thread. Jumps to a replay tick and waits until the replay server has finished the jump and the client
	 * had a moment to apply it. While paused, keyframes are applied once at the new tick.
	 */
	public State seek(int tick, Duration timeout) throws Exception {
		if (Minecraft.getInstance().isSameThread()) {
			throw new IllegalStateException("seek waits for the game and must not run on the render thread");
		}
		Thread caller = Thread.currentThread();
		requireFreeFor(caller);
		ReplayServer server = ClientThread.call(() -> {
			ReplayServer s = requireOwnerAndWorld(caller);
			if (Minecraft.getInstance().isPaused()) {
				throw new BridgeException("The game is paused (pause menu open), so the replay cannot move. Close the "
						+ "pause menu or turn off pause on lost focus.");
			}
			if (tick < 0 || tick > s.getTotalReplayTicks()) {
				throw new BridgeException("Tick " + tick + " is outside the replay (0-" + s.getTotalReplayTicks() + ").");
			}
			s.forceApplyKeyframes.set(true);
			s.goToReplayTick(tick);
			return s;
		}, Duration.ofSeconds(10));
		long deadline = System.nanoTime() + timeout.toNanos();
		int settledAt = -1;
		while (true) {
			if (Flashback.getReplayServer() != server) {
				throw new BridgeException("The replay was closed during the seek.");
			}
			boolean done = server.jumpToTick == -1 && !server.fastForwarding
					&& (server.replayPaused ? server.getReplayTick() == tick : server.getReplayTick() >= tick);
			if (!done) {
				settledAt = -1;
			} else if (settledAt < 0) {
				settledAt = server.getTickCount();
			} else if (server.getTickCount() >= settledAt + 2) {
				// Two more server ticks started, so the tick that did the jump is over and its packets were sent.
				break;
			}
			if (System.nanoTime() > deadline) {
				throw new BridgeException("The seek did not finish within " + timeout.toSeconds() + " s.");
			}
			TimeUnit.MILLISECONDS.sleep(20);
		}
		// Let the client process the packets of the jump (chunk resends, entity snapping).
		ClientThread.run(() -> {
		}, Duration.ofSeconds(10));
		TimeUnit.MILLISECONDS.sleep(100);
		return ClientThread.call(this::state, Duration.ofSeconds(10));
	}

	/** Client thread. 0 pauses; otherwise plays at the given speed. */
	public void setSpeed(double speed) throws BridgeException {
		setSpeed(speed, currentCaller());
	}

	/** Client thread. As {@link #setSpeed(double)}, re-checking exclusive ownership against {@code caller}. */
	public void setSpeed(double speed, Thread caller) throws BridgeException {
		ReplayServer server = requireOwnerAndWorld(caller);
		if (!(speed >= 0 && speed <= MAX_SPEED)) {
			throw new BridgeException("Speed must be between 0 and " + MAX_SPEED + ".");
		}
		if (speed == 0) {
			server.replayPaused = true;
			return;
		}
		server.setDesiredTickRate((float) (TICKS_PER_SECOND * speed), true);
		server.replayPaused = false;
	}

	/** Client thread. Places the camera like Flashback's own keyframe handler does. */
	public void moveCamera(CameraPose pose) throws BridgeException {
		moveCamera(pose, currentCaller());
	}

	/** Client thread. As {@link #moveCamera(CameraPose)}, re-checking exclusive ownership against {@code caller}. */
	public void moveCamera(CameraPose pose, Thread caller) throws BridgeException {
		requireOwnerAndWorld(caller);
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null) {
			throw new BridgeException("The replay world is not loaded yet.");
		}
		if (mc.getCameraEntity() != player) {
			// Stop spectating an entity, as Flashback does before moving the free camera.
			player.connection.sendCommand("spectate");
		}
		player.snapTo(pose.x(), pose.y() - player.getEyeHeight(), pose.z(), pose.yaw(), pose.pitch());
		player.getInterpolation().cancel();
		player.setDeltaMovement(Vec3.ZERO);
		EditorState editor = EditorStateManager.getCurrent();
		if (editor != null) {
			editor.replayVisuals.overrideRoll = Math.abs(pose.roll()) >= 0.01f;
			editor.replayVisuals.overrideRollAmount = editor.replayVisuals.overrideRoll ? pose.roll() : 0;
		}
	}

	/** Eye height of the camera player, for converting eye positions to Flashback's feet positions. Client thread. */
	public double eyeHeight() throws BridgeException {
		requireOurWorld();
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null) {
			throw new BridgeException("The replay world is not loaded yet.");
		}
		return player.getEyeHeight();
	}

	/**
	 * Client thread. Verifies that the exact expected working copy (file and/or UUID) is currently open and loaded.
	 */
	public ReplayServer requireOpenWorkingCopy(Path expectedFile, UUID expectedUuid) throws BridgeException {
		return requireOpenWorkingCopy(expectedFile, expectedUuid, currentCaller());
	}

	/**
	 * Client thread. Verifies exclusive ownership for {@code caller} and that the exact expected working copy
	 * (file and/or UUID) is currently open and loaded.
	 */
	public ReplayServer requireOpenWorkingCopy(Path expectedFile, UUID expectedUuid, Thread caller) throws BridgeException {
		ReplayServer server = requireOwnerAndWorld(caller);
		if (!matchesWorkingCopy(openedFile, openedUuid, expectedFile, expectedUuid)) {
			throw new BridgeException("The open replay changed unexpectedly; expected "
					+ (expectedFile != null ? expectedFile.getFileName() : expectedUuid) + ".");
		}
		return server;
	}

	/** Client thread. Re-checks idle state, exclusive ownership for {@code caller}, and our loaded replay world. */
	ReplayServer requireOwnerAndWorld(Thread caller) throws BridgeException {
		requireOwnerOnClientThread(caller);
		return requireOurWorld();
	}

	/** The replay server of the working copy Flashback MCP opened, with its world loaded. Client thread. */
	ReplayServer requireOurWorld() throws BridgeException {
		requireIdle();
		State state = state();
		if (!state.replayOpen()) {
			throw new BridgeException("No replay is open. Use open_replay first.");
		}
		if (!state.openedByMcp()) {
			throw new BridgeException("The open replay was not opened by Flashback MCP. Close it in Flashback and use open_replay.");
		}
		if (!state.worldLoaded()) {
			throw new BridgeException("The replay world is still loading.");
		}
		return Flashback.getReplayServer();
	}

	private void requireIdle() throws BridgeException {
		if (isExporting()) {
			throw new BridgeException("Flashback is exporting a video. Wait for it to finish.");
		}
		if (recordingCheck.getAsBoolean()) {
			throw new BridgeException("Flashback is recording. Finish or cancel the recording first.");
		}
	}
}
