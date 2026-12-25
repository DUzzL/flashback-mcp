package io.github.duzzl.flashbackmcp.integration;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.UUID;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.bytedeco.ffmpeg.global.avcodec;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for pure exclusivity, export-queue-busy, and encoder-validation helpers (no client or natives). */
class BridgeAndExportSecurityTest {
	@Test
	void exportBusyReflectsActiveJobAndQueueDrain() {
		assertFalse(FlashbackBridge.isExportBusy(false, false));
		assertTrue(FlashbackBridge.isExportBusy(true, false));
		assertTrue(FlashbackBridge.isExportBusy(false, true));
		assertTrue(FlashbackBridge.isExportBusy(true, true));
	}

	@Test
	void ownerAllowedMatchesNullOrSameCallerOnly() {
		Thread a = new Thread("owner-a");
		Thread b = new Thread("caller-b");
		assertTrue(FlashbackBridge.isOwnerAllowed(null, a));
		assertTrue(FlashbackBridge.isOwnerAllowed(a, a));
		assertFalse(FlashbackBridge.isOwnerAllowed(a, b));
	}

	@Test
	void matchesWorkingCopyNormalizesPathsAndChecksUuid() {
		Path open = Path.of("/tmp/project/replays/r1.zip");
		Path equivalent = Path.of("/tmp/project/replays/../replays/r1.zip");
		Path other = Path.of("/tmp/project/replays/r2.zip");
		UUID u1 = UUID.randomUUID();
		UUID u2 = UUID.randomUUID();

		assertTrue(FlashbackBridge.matchesWorkingCopy(open, u1, equivalent, u1));
		assertTrue(FlashbackBridge.matchesWorkingCopy(open, u1, null, u1));
		assertTrue(FlashbackBridge.matchesWorkingCopy(open, u1, open, null));
		assertFalse(FlashbackBridge.matchesWorkingCopy(open, u1, other, u1));
		assertFalse(FlashbackBridge.matchesWorkingCopy(open, u1, open, u2));
		assertFalse(FlashbackBridge.matchesWorkingCopy(null, u1, open, u1));
		assertFalse(FlashbackBridge.matchesWorkingCopy(open, null, open, u1));
	}

	@Test
	void validateDimensionsAndFpsRejectsInvalidOrOutOfQuirksBounds() {
		assertNull(ExportBridge.validateDimensionsAndFps("h264_nvenc", 1920, 1080, 60, 145, 4096, 16_777_216L));
		assertNotNull(ExportBridge.validateDimensionsAndFps("libx264", 1921, 1080, 60, 2, 16384, 268_435_456L));
		assertNotNull(ExportBridge.validateDimensionsAndFps("libx264", 1920, 1081, 60, 2, 16384, 268_435_456L));
		assertNotNull(ExportBridge.validateDimensionsAndFps("libx264", 14, 16, 60, 2, 16384, 268_435_456L));
		assertNotNull(ExportBridge.validateDimensionsAndFps("libx264", 7682, 4320, 60, 2, 16384, 268_435_456L));
		assertNotNull(ExportBridge.validateDimensionsAndFps("libx264", 1920, 4322, 60, 2, 16384, 268_435_456L));
		assertNotNull(ExportBridge.validateDimensionsAndFps("libx264", 1920, 1080, 0, 2, 16384, 268_435_456L));
		assertNotNull(ExportBridge.validateDimensionsAndFps("libx264", 1920, 1080, 241, 2, 16384, 268_435_456L));
		assertNotNull(ExportBridge.validateDimensionsAndFps("h264_nvenc", 128, 128, 60, 145, 4096, 16_777_216L));
		assertNotNull(ExportBridge.validateDimensionsAndFps("h264_nvenc", 5000, 1080, 60, 145, 4096, 16_777_216L));
		assertNotNull(ExportBridge.validateDimensionsAndFps("libopenh264", 4096, 4096, 60, 2, 16384, 9_437_184L));
	}

	@Test
	void effectiveBitrateAndGopMatchFlashbackLimits() {
		int buf1080p = 1920 * 1080 * 3 / 2;
		assertEquals(-1, ExportBridge.effectiveBitrate("libx264", 0, 0, 60));
		assertEquals(-1, ExportBridge.effectiveBitrate("libx264", 0, buf1080p, 0));
		assertEquals(20_000_000, ExportBridge.effectiveBitrate("libx264", 20_000_000, buf1080p, 60));
		assertEquals(288_000_000, ExportBridge.effectiveBitrate("libx264", 0, 7680 * 4320 * 2, 60));
		assertEquals(100_000_000, ExportBridge.effectiveBitrate("libsvtav1", 200_000_000, 7680 * 4320 * 2, 60));
		assertEquals(20, ExportBridge.gopSizeForFps(1));
		assertEquals(20, ExportBridge.gopSizeForFps(10));
		assertEquals(60, ExportBridge.gopSizeForFps(30));
		assertEquals(240, ExportBridge.gopSizeForFps(120));
		assertEquals(240, ExportBridge.gopSizeForFps(240));
	}

	@Test
	void probeCachedCachesSuccessAndFailureAndRespectsDistinctParameters() {
		AtomicInteger calls = new AtomicInteger();
		ExportBridge export = new ExportBridge(new FlashbackBridge(),
				(container, ext, codec, encoder, w, h, fps, bitrate) -> {
					calls.incrementAndGet();
					if ("av1_mf".equals(encoder) && w == 7680 && h == 4320) {
						return "unsupported size";
					}
					return null;
				});

		assertNull(export.probeCached("mp4", "mp4", "h264", "libx264", 1920, 1080, 60, 20_000_000));
		assertNull(export.probeCached("mp4", "mp4", "h264", "libx264", 1920, 1080, 60, 20_000_000));
		assertEquals(1, calls.get());

		assertEquals("unsupported size", export.probeCached("mp4", "mp4", "av1", "av1_mf", 7680, 4320, 60, 20_000_000));
		assertEquals("unsupported size", export.probeCached("mp4", "mp4", "av1", "av1_mf", 7680, 4320, 60, 20_000_000));
		assertEquals(2, calls.get());

		assertNull(export.probeCached("mp4", "mp4", "av1", "av1_mf", 1920, 1080, 60, 20_000_000));
		assertEquals(3, calls.get());
	}

	@Test
	void exclusiveOwnerSucceedsOnRenderThreadWhileNonOwnerAndDirectRenderThreadAreRejected() throws Exception {
		FlashbackBridge bridge = new FlashbackBridge(() -> false, () -> false);
		try (ExecutorService render = Executors.newSingleThreadExecutor(r -> new Thread(r, "render-test"))) {
			bridge.exclusive(() -> {
				Thread owner = Thread.currentThread();

				// Explicit caller captured before ClientThread.callOn succeeds on the render thread.
				ClientThread.callOn(render, () -> false, () -> {
					bridge.requireOwnerOnClientThread(owner);
					return null;
				}, Duration.ofSeconds(5), null);

				// Default caller via FlashbackBridge.currentCaller() (ClientThread.dispatchingCaller()) also succeeds.
				Thread resolved = ClientThread.callOn(render, () -> false, () -> {
					Thread current = FlashbackBridge.currentCaller();
					bridge.requireOwnerOnClientThread(current);
					return current;
				}, Duration.ofSeconds(5), null);
				assertSame(owner, resolved);

				// A concurrent non-owning thread dispatching to the render thread is rejected.
				AtomicReference<Throwable> otherFailure = new AtomicReference<>();
				Thread other = new Thread(() -> {
					try {
						ClientThread.callOn(render, () -> false, () -> {
							bridge.requireOwnerOnClientThread(FlashbackBridge.currentCaller());
							return null;
						}, Duration.ofSeconds(5), null);
					} catch (Throwable t) {
						otherFailure.set(t);
					}
				}, "non-owner");
				other.start();
				other.join(5_000);
				assertNotNull(otherFailure.get());
				assertEquals(FlashbackBridge.BridgeException.class, otherFailure.get().getClass());

				// A direct render-thread call outside ClientThread.callOn has dispatchingCaller == null and is rejected.
				AtomicReference<Throwable> directFailure = new AtomicReference<>();
				render.submit(() -> {
					assertNull(ClientThread.dispatchingCaller());
					try {
						bridge.requireOwnerOnClientThread(FlashbackBridge.currentCaller());
					} catch (Throwable t) {
						directFailure.set(t);
					}
				}).get();
				assertNotNull(directFailure.get());
				assertEquals(FlashbackBridge.BridgeException.class, directFailure.get().getClass());
				return null;
			});
		}
	}

	@Test
	void probeCacheUsesLruEvictionInsteadOfClearingAll() {
		AtomicInteger calls = new AtomicInteger();
		ExportBridge export = new ExportBridge(new FlashbackBridge(),
				(container, ext, codec, encoder, w, h, fps, bitrate) -> {
					calls.incrementAndGet();
					return null;
				});

		for (int i = 0; i < 256; i++) {
			export.probeCached("mp4", "mp4", "h264", "libx264", 1280 + i * 2, 720, 30, 10_000_000);
		}
		assertEquals(256, calls.get());

		// Touch entry 0 so entry 1 becomes least-recently-used.
		export.probeCached("mp4", "mp4", "h264", "libx264", 1280, 720, 30, 10_000_000);
		assertEquals(256, calls.get());

		// Inserting entry 256 evicts only entry 1.
		export.probeCached("mp4", "mp4", "h264", "libx264", 1280 + 256 * 2, 720, 30, 10_000_000);
		assertEquals(257, calls.get());

		// Entry 0 (MRU) and entry 255 (still cached) must hit without re-probing.
		export.probeCached("mp4", "mp4", "h264", "libx264", 1280, 720, 30, 10_000_000);
		export.probeCached("mp4", "mp4", "h264", "libx264", 1280 + 255 * 2, 720, 30, 10_000_000);
		assertEquals(257, calls.get());

		// Entry 1 (LRU) was evicted and must trigger a fresh probe.
		export.probeCached("mp4", "mp4", "h264", "libx264", 1282, 720, 30, 10_000_000);
		assertEquals(258, calls.get());
	}

	@Test
	void probeUsesExtensionFilenameAndConstrainedBaselineH264Profile() {
		assertEquals("probe.mkv", ExportBridge.probeFilename("mkv"));
		assertEquals("probe.mp4", ExportBridge.probeFilename("mp4"));
		assertEquals(578, ExportBridge.probeProfileForCodec(avcodec.AV_CODEC_ID_H264));
		assertEquals(avcodec.AV_PROFILE_H264_CONSTRAINED_BASELINE,
				ExportBridge.probeProfileForCodec(avcodec.AV_CODEC_ID_H264));
		assertEquals(-1, ExportBridge.probeProfileForCodec(avcodec.AV_CODEC_ID_H264 + 1));
	}

	@Test
	void abandonOrphanedCancelsAndDefersReleaseWhenExportIsStillActive() {
		// Case 1: pending export withdrawn immediately.
		AtomicBoolean cancelled = new AtomicBoolean();
		AtomicBoolean restored = new AtomicBoolean();
		AtomicBoolean released = new AtomicBoolean();
		AtomicBoolean deferred = new AtomicBoolean();
		ExportBridge.abandonOrphaned(() -> true, () -> cancelled.set(true), () -> true,
				() -> restored.set(true), () -> released.set(true), () -> deferred.set(true));
		assertFalse(cancelled.get());
		assertTrue(restored.get());
		assertTrue(released.get());
		assertFalse(deferred.get());

		// Case 2: started and still active -> cancel immediately, do NOT release or restore early, defer cleanup.
		cancelled.set(false);
		restored.set(false);
		released.set(false);
		deferred.set(false);
		ExportBridge.abandonOrphaned(() -> false, () -> cancelled.set(true), () -> true,
				() -> restored.set(true), () -> released.set(true), () -> deferred.set(true));
		assertTrue(cancelled.get());
		assertFalse(restored.get());
		assertFalse(released.get());
		assertTrue(deferred.get());

		// Case 3: started but already inactive -> cancel, restore and release immediately.
		cancelled.set(false);
		restored.set(false);
		released.set(false);
		deferred.set(false);
		ExportBridge.abandonOrphaned(() -> false, () -> cancelled.set(true), () -> false,
				() -> restored.set(true), () -> released.set(true), () -> deferred.set(true));
		assertTrue(cancelled.get());
		assertTrue(restored.get());
		assertTrue(released.get());
		assertFalse(deferred.get());
	}

	@Test
	void awaitFrameLoopCancelsOnInterruptWithoutReleasingActiveExport() {
		AtomicBoolean withdrawn = new AtomicBoolean();
		AtomicBoolean cancelled = new AtomicBoolean();
		AtomicBoolean released = new AtomicBoolean();
		AtomicBoolean restored = new AtomicBoolean();
		AtomicBoolean deferred = new AtomicBoolean();

		Thread.currentThread().interrupt();
		try {
			org.junit.jupiter.api.Assertions.assertThrows(InterruptedException.class, () ->
					ExportBridge.awaitFrameLoop(() -> true, () -> {
						withdrawn.set(true);
						return false;
					}, () -> cancelled.set(true), () -> released.set(true),
					() -> restored.set(true), () -> deferred.set(true),
					System.nanoTime() + Duration.ofSeconds(10).toNanos(), 0L));
			assertTrue(Thread.currentThread().isInterrupted(), "interrupt flag must be restored");
		} finally {
			Thread.interrupted();
		}

		assertTrue(withdrawn.get());
		assertTrue(cancelled.get());
		assertFalse(released.get(), "must not release while export is still active");
		assertFalse(restored.get());
		assertTrue(deferred.get());

		// When withdrawIfPending succeeds and job becomes inactive, release and restore run immediately.
		AtomicBoolean active = new AtomicBoolean(true);
		cancelled.set(false);
		released.set(false);
		restored.set(false);
		deferred.set(false);
		Thread.currentThread().interrupt();
		try {
			org.junit.jupiter.api.Assertions.assertThrows(InterruptedException.class, () ->
					ExportBridge.awaitFrameLoop(active::get, () -> {
						active.set(false);
						return true;
					}, () -> cancelled.set(true), () -> released.set(true),
					() -> restored.set(true), () -> deferred.set(true),
					System.nanoTime() + Duration.ofSeconds(10).toNanos(), 0L));
			assertTrue(Thread.currentThread().isInterrupted(), "interrupt flag must be restored");
		} finally {
			Thread.interrupted();
		}

		assertFalse(cancelled.get());
		assertTrue(released.get());
		assertTrue(restored.get());
		assertFalse(deferred.get());
	}

	@Test
	void finishOrDeferDefersWhenActiveOrFailingAndRunsImmediatelyWhenInactive() {
		// Case 1: export still active after stall timeout -> must defer cleanup instead of dropping look restore.
		AtomicBoolean finished = new AtomicBoolean();
		AtomicBoolean deferred = new AtomicBoolean();
		ExportBridge.finishOrDefer(() -> true, () -> {
			finished.set(true);
			return true;
		}, () -> deferred.set(true));
		assertFalse(finished.get());
		assertTrue(deferred.get());

		// Case 2: export inactive and immediate restore succeeds -> no deferred cleanup needed.
		finished.set(false);
		deferred.set(false);
		ExportBridge.finishOrDefer(() -> false, () -> {
			finished.set(true);
			return true;
		}, () -> deferred.set(true));
		assertTrue(finished.get());
		assertFalse(deferred.get());

		// Case 3: immediate restore ran while export turned out still active (returned false) -> defer cleanup.
		finished.set(false);
		deferred.set(false);
		ExportBridge.finishOrDefer(() -> false, () -> {
			finished.set(true);
			return false;
		}, () -> deferred.set(true));
		assertTrue(finished.get());
		assertTrue(deferred.get());

		// Case 4: client thread timeout/failure -> defer cleanup instead of swallowing and leaking look overrides.
		deferred.set(false);
		ExportBridge.finishOrDefer(() -> false, () -> {
			throw new java.util.concurrent.TimeoutException("client busy");
		}, () -> deferred.set(true));
		assertTrue(deferred.get());

		// Case 5: interrupted while restoring -> defer cleanup and preserve interrupt flag.
		deferred.set(false);
		try {
			ExportBridge.finishOrDefer(() -> false, () -> {
				throw new InterruptedException("cancelled");
			}, () -> deferred.set(true));
			assertTrue(deferred.get());
			assertTrue(Thread.currentThread().isInterrupted());
		} finally {
			Thread.interrupted();
		}
	}

	@Test
	void keyframeAndExportRangeErrorsNameOpenReplayAndDuration() {
		String kf = EditorBridge.formatKeyframeRangeError("camera", 2400, 2000, "r4");
		assertTrue(kf.contains("r4") && kf.contains("120") && kf.contains("100"), kf);

		String exp = EditorBridge.formatExportRangeError(1000, 2500, 2000, "r4");
		assertTrue(exp.contains("r4") && exp.contains("50") && exp.contains("125") && exp.contains("100"), exp);
	}

	@Test
	void liveLookGuardReDefersWhileAnotherExportRunsAndSkipsStaleGenerations() {
		long[] time = {-1L};
		boolean[] nv = {false};
		AtomicInteger cacheInvalidations = new AtomicInteger();
		ExportBridge.LiveLookGuard.VisualsTarget target = new ExportBridge.LiveLookGuard.VisualsTarget() {
			@Override
			public long timeOfDay() {
				return time[0];
			}

			@Override
			public boolean nightVision() {
				return nv[0];
			}

			@Override
			public void apply(long timeOfDay, boolean nightVision) {
				time[0] = timeOfDay;
				nv[0] = nightVision;
			}
		};

		ExportBridge.LiveLookGuard guard = new ExportBridge.LiveLookGuard();

		// Export A overrides time=6000 and nightVision=true.
		long tokenA = guard.begin(target, 6000L, true, cacheInvalidations::incrementAndGet);
		assertEquals(6000L, time[0]);
		assertTrue(nv[0]);
		assertTrue(guard.isPending(tokenA));

		// While another export is active (e.g. a manual user export), tryRestore must refuse and not mutate visuals.
		assertFalse(guard.tryRestore(tokenA, () -> true, cacheInvalidations::incrementAndGet));
		assertEquals(6000L, time[0]);
		assertTrue(nv[0]);
		assertTrue(guard.isPending(tokenA));
		assertEquals(0, cacheInvalidations.get());

		// Suppose Export B starts before A's deferred restore ran, overriding only time=18000.
		// Guard must restore true original baseline (-1, false) first, then apply B's (18000, false).
		long tokenB = guard.begin(target, 18000L, null, cacheInvalidations::incrementAndGet);
		assertEquals(18000L, time[0]);
		assertFalse(nv[0], "A's nightVision override must not leak into B");
		assertFalse(guard.isPending(tokenA));
		assertTrue(guard.isPending(tokenB));

		// Export A's stale deferred restore runs while B is running -> returns true without clobbering B.
		assertTrue(guard.tryRestore(tokenA, () -> true, cacheInvalidations::incrementAndGet));
		assertEquals(18000L, time[0]);
		assertFalse(nv[0]);

		// Export B finishes and restores the true original baseline (-1, false).
		assertTrue(guard.tryRestore(tokenB, () -> false, cacheInvalidations::incrementAndGet));
		assertEquals(-1L, time[0]);
		assertFalse(nv[0]);
		assertFalse(guard.isPending(tokenB));

		// Rollback on start failure immediately reverts to baseline.
		long tokenC = guard.begin(target, 12000L, true, null);
		assertEquals(12000L, time[0]);
		guard.rollback(tokenC, cacheInvalidations::incrementAndGet);
		assertEquals(-1L, time[0]);
		assertFalse(nv[0]);
	}

	@Test
	void pollCleanupStepReDefersWhenAnotherExportStartsBeforeClientThreadRuns() {
		AtomicBoolean released = new AtomicBoolean();
		AtomicInteger rescheduledAttempt = new AtomicInteger(-1);

		// busy==false when polled, but by the time client-thread callback runs, restore returns false (new export active).
		ExportBridge.pollCleanupStep(() -> false, () -> false, () -> released.set(true),
				Runnable::run, 3, rescheduledAttempt::set);
		assertFalse(released.get(), "must not release while restore was deferred");
		assertEquals(4, rescheduledAttempt.get(), "must re-defer to next attempt");

		// Once restore succeeds on client thread, release runs and no reschedule happens.
		rescheduledAttempt.set(-1);
		ExportBridge.pollCleanupStep(() -> false, () -> true, () -> released.set(true),
				Runnable::run, 4, rescheduledAttempt::set);
		assertTrue(released.get());
		assertEquals(-1, rescheduledAttempt.get());
	}

	@Test
	void awaitFrameLoopDefersCleanupWhenNonInterruptedRestoreFails() {
		AtomicBoolean released = new AtomicBoolean();
		AtomicBoolean deferred = new AtomicBoolean();

		org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.TimeoutException.class, () ->
				ExportBridge.awaitFrameLoop(() -> false, () -> false, () -> {},
						() -> released.set(true),
						() -> {
							throw new java.util.concurrent.TimeoutException("client busy");
						},
						() -> deferred.set(true),
						System.nanoTime() + Duration.ofSeconds(10).toNanos(), 0L));

		assertTrue(released.get());
		assertTrue(deferred.get(), "non-interrupted restore failure must still schedule deferred cleanup");
	}

	@Test
	void pollCleanupStepSlowsDownAndNeverDropsRestoreWhileExportRemainsBusy() {
		assertEquals(ExportBridge.CLEANUP_POLL_FAST_MS, ExportBridge.cleanupPollDelayMs(0));
		assertEquals(ExportBridge.CLEANUP_POLL_FAST_MS, ExportBridge.cleanupPollDelayMs(ExportBridge.CLEANUP_FAST_POLLS - 1));
		assertEquals(ExportBridge.CLEANUP_POLL_SLOW_MS, ExportBridge.cleanupPollDelayMs(ExportBridge.CLEANUP_FAST_POLLS));
		assertEquals(ExportBridge.CLEANUP_POLL_SLOW_MS, ExportBridge.cleanupPollDelayMs(100_000));

		// Well past the old 10-minute cap (6,000 attempts): must still keep rescheduling while busy.
		AtomicBoolean released = new AtomicBoolean();
		AtomicInteger nextAttempt = new AtomicInteger(-1);
		ExportBridge.pollCleanupStep(() -> true, () -> true, () -> released.set(true),
				Runnable::run, 10_000, nextAttempt::set);
		assertFalse(released.get(), "must not abandon deferred restore while export is still busy");
		assertEquals(10_001, nextAttempt.get());

		// Same for client-thread re-deferral past 10,000 attempts.
		nextAttempt.set(-1);
		ExportBridge.pollCleanupStep(() -> false, () -> false, () -> released.set(true),
				Runnable::run, 10_000, nextAttempt::set);
		assertFalse(released.get());
		assertEquals(10_001, nextAttempt.get());

		// On unexpected restore failure, release runs instead of spinning forever.
		nextAttempt.set(-1);
		ExportBridge.pollCleanupStep(() -> false, () -> {
			throw new IllegalStateException("shutdown");
		}, () -> released.set(true), Runnable::run, 5, nextAttempt::set);
		assertTrue(released.get());
		assertEquals(-1, nextAttempt.get());
	}

	@Test
	void aReplayClosedAfterItLoadedDidNotFailToLoad() {
		// open_replay was called: opening, the replay server exists, the world loads.
		boolean opening = FlashbackBridge.stillOpening(true, true, false);
		assertTrue(opening);
		assertFalse(FlashbackBridge.loadFailed(opening, true), "still loading");
		assertTrue(FlashbackBridge.loadFailed(opening, false), "dropped back to the menu while loading");

		opening = FlashbackBridge.stillOpening(opening, true, true);
		assertFalse(FlashbackBridge.loadFailed(opening, true));
		// The user leaves the replay in Flashback's own menu.
		opening = FlashbackBridge.stillOpening(opening, false, false);
		assertFalse(FlashbackBridge.loadFailed(opening, false), "closed by the user, not failed");

		assertTrue(FlashbackBridge.stillOpening(true, false, true), "another replay's world says nothing about ours");
	}
}
