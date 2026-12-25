package io.github.duzzl.flashbackmcp.integration;

import com.moulberry.flashback.keyframe.impl.CameraKeyframe;
import com.moulberry.flashback.keyframe.interpolation.InterpolationType;
import com.moulberry.flashback.keyframe.types.CameraKeyframeType;
import com.moulberry.flashback.state.EditorScene;
import com.moulberry.flashback.state.KeyframeTrack;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Putting Flashback's scenes back after a preview or render, and waiting for the moment that is possible. */
class SavedSceneTest {
	private static final UUID REPLAY = UUID.randomUUID();

	private static EditorScene own() {
		return new EditorScene(EditorBridge.SCENE_NAME);
	}

	/** What applying a plan part does: a new scene in place of the old one, made current. */
	private static void replaceOwn(List<EditorScene> scenes, int index) {
		scenes.set(index, own());
	}

	@Test
	void theSameSceneObjectComesBackWithEverythingTheUserMade() {
		EditorScene user = new EditorScene("My scene");
		EditorScene own = own();
		KeyframeTrack track = new KeyframeTrack(CameraKeyframeType.INSTANCE);
		track.keyframesByTick.put(20, new CameraKeyframe(new Vector3d(1, 2, 3), 0, 0, 0, InterpolationType.EASE_IN_OUT));
		own.keyframeTracks.add(track);
		List<EditorScene> scenes = new ArrayList<>(List.of(user, own));

		EditorBridge.SavedScene saved = new EditorBridge.SavedScene(REPLAY, scenes, 0);
		replaceOwn(scenes, 1);
		assertEquals(0, saved.putBack(scenes), "the user's scene is current again");
		assertEquals(2, scenes.size());
		assertSame(user, scenes.get(0));
		assertSame(own, scenes.get(1));
		assertEquals(InterpolationType.EASE_IN_OUT, scenes.get(1).keyframeTracks.getFirst().keyframesByTick.get(20).interpolationType(),
				"an interpolation Flashback MCP has no name for is kept");
		assertEquals(0, saved.putBack(scenes), "safe to repeat");
		assertSame(own, scenes.get(1));
	}

	@Test
	void theCurrentSceneIsFoundEvenIfTheListChanged() {
		EditorScene a = new EditorScene("a");
		EditorScene own = own();
		EditorScene b = new EditorScene("b");
		List<EditorScene> scenes = new ArrayList<>(List.of(a, own, b));
		EditorBridge.SavedScene saved = new EditorBridge.SavedScene(REPLAY, scenes, 2);
		replaceOwn(scenes, 1);
		scenes.removeFirst();
		assertEquals(1, saved.putBack(scenes), "scene b, now at another index");
		assertSame(own, scenes.get(0));

		// Loaded again from disk: equal scenes, other objects.
		List<EditorScene> reloaded = new ArrayList<>(List.of(new EditorScene("a"), own(), new EditorScene("b")));
		assertEquals(2, saved.putBack(reloaded));
		assertSame(own, reloaded.get(1));
	}

	@Test
	void withoutAnOwnSceneBeforeAnEmptyOneStays() {
		EditorScene user = new EditorScene("My scene");
		List<EditorScene> scenes = new ArrayList<>(List.of(user));
		EditorBridge.SavedScene saved = new EditorBridge.SavedScene(REPLAY, scenes, 0);
		EditorScene applied = own();
		applied.keyframeTracks.add(new KeyframeTrack(CameraKeyframeType.INSTANCE));
		scenes.add(applied);
		assertEquals(0, saved.putBack(scenes));
		assertEquals(2, scenes.size());
		assertTrue(scenes.get(1).keyframeTracks.isEmpty(), "the preview's keyframes are gone");
	}

	@Test
	void whenIdleWaitsForTheExportToEnd() throws Exception {
		AtomicBoolean busy = new AtomicBoolean(true);
		AtomicInteger runs = new AtomicInteger();
		CountDownLatch ran = new CountDownLatch(1);
		ExportBridge.whenIdle(busy::get, Runnable::run, () -> {
			runs.incrementAndGet();
			ran.countDown();
		});
		Thread.sleep(250);
		assertEquals(0, runs.get(), "the export still writes");
		busy.set(false);
		assertTrue(ran.await(5, TimeUnit.SECONDS));
		Thread.sleep(150);
		assertEquals(1, runs.get(), "once");

		Thread caller = Thread.currentThread();
		Thread[] on = {null};
		ExportBridge.whenIdle(() -> false, Runnable::run, () -> on[0] = Thread.currentThread());
		assertSame(caller, on[0], "right away when nothing is exporting");
	}
}
