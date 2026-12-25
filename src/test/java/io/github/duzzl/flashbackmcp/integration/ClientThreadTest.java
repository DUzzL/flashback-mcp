package io.github.duzzl.flashbackmcp.integration;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for {@link ClientThread#callOn} cancellation, timeout, and orphan cleanup semantics. */
class ClientThreadTest {
	private static final class ManualExecutor implements Executor {
		private final Deque<Runnable> queue = new ArrayDeque<>();

		@Override
		public void execute(Runnable command) {
			queue.addLast(command);
		}

		void drain() {
			while (!queue.isEmpty()) {
				queue.removeFirst().run();
			}
		}
	}

	@Test
	void returnsValueWhenTaskRunsOnExecutor() throws Exception {
		try (ExecutorService exec = Executors.newSingleThreadExecutor()) {
			String value = ClientThread.callOn(exec, () -> false, () -> "ok", Duration.ofSeconds(5), null);
			assertEquals("ok", value);
		}
	}

	@Test
	void runsInlineWhenAlreadyOnClientThread() throws Exception {
		ManualExecutor exec = new ManualExecutor();
		String value = ClientThread.callOn(exec, () -> true, () -> "inline", Duration.ofSeconds(1), null);
		assertEquals("inline", value);
		assertTrue(exec.queue.isEmpty());
	}

	@Test
	void propagatesExceptionFromTask() {
		try (ExecutorService exec = Executors.newSingleThreadExecutor()) {
			IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
					ClientThread.callOn(exec, () -> false, () -> {
						throw new IllegalStateException("boom");
					}, Duration.ofSeconds(5), null));
			assertEquals("boom", thrown.getMessage());
		}
	}

	@Test
	void wrapsErrorFromTaskInRuntimeException() {
		try (ExecutorService exec = Executors.newSingleThreadExecutor()) {
			RuntimeException thrown = assertThrows(RuntimeException.class, () ->
					ClientThread.callOn(exec, () -> false, () -> {
						throw new AssertionError("bad");
					}, Duration.ofSeconds(5), null));
			assertInstanceOf(AssertionError.class, thrown.getCause());
		}
	}

	@Test
	void timedOutCallerPreventsQueuedTaskFromRunning() {
		ManualExecutor exec = new ManualExecutor();
		AtomicBoolean ran = new AtomicBoolean();
		AtomicBoolean orphaned = new AtomicBoolean();

		assertThrows(ClientThread.TimeoutError.class, () ->
				ClientThread.callOn(exec, () -> false, () -> {
					ran.set(true);
					return "late";
				}, Duration.ofMillis(30), v -> orphaned.set(true)));

		exec.drain();
		assertFalse(ran.get(), "timed-out queued task must not run when drained later");
		assertFalse(orphaned.get());
	}

	@Test
	void interruptedCallerPreventsQueuedTaskFromRunningAndLeavesInterruptCleared() throws Exception {
		ManualExecutor exec = new ManualExecutor();
		AtomicBoolean ran = new AtomicBoolean();
		AtomicBoolean orphaned = new AtomicBoolean();
		AtomicBoolean flagInFinally = new AtomicBoolean(true);
		AtomicReference<Throwable> failure = new AtomicReference<>();
		List<String> order = new ArrayList<>();

		Thread caller = new Thread(() -> {
			try {
				ClientThread.callOn(exec, () -> false, () -> {
					ran.set(true);
					order.add("start");
					return "late";
				}, Duration.ofSeconds(5), v -> orphaned.set(true));
			} catch (Throwable t) {
				failure.set(t);
			} finally {
				flagInFinally.set(Thread.currentThread().isInterrupted());
				exec.execute(() -> order.add("restore-ok"));
			}
		});
		caller.start();
		Thread.sleep(40);
		caller.interrupt();
		caller.join(5_000);

		assertFalse(caller.isAlive());
		assertInstanceOf(InterruptedException.class, failure.get());
		assertFalse(flagInFinally.get(), "interrupt flag must stay cleared so finally cleanup can run");
		exec.drain();
		assertFalse(ran.get(), "interrupted queued task must not run when drained later");
		assertFalse(orphaned.get());
		assertEquals(List.of("restore-ok"), order);
	}

	@Test
	void interruptedCallerWhileTaskIsRunningInvokesOrphanHandler() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch orphanDone = new CountDownLatch(1);
		AtomicReference<String> orphanedValue = new AtomicReference<>();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		AtomicBoolean flagAfter = new AtomicBoolean(true);

		try (ExecutorService exec = Executors.newSingleThreadExecutor()) {
			Thread caller = new Thread(() -> {
				try {
					ClientThread.callOn(exec, () -> false, () -> {
						started.countDown();
						release.await(5, TimeUnit.SECONDS);
						return "handle-1";
					}, Duration.ofSeconds(5), result -> {
						orphanedValue.set(result);
						orphanDone.countDown();
					});
				} catch (Throwable t) {
					failure.set(t);
				} finally {
					flagAfter.set(Thread.currentThread().isInterrupted());
				}
			});
			caller.start();
			assertTrue(started.await(5, TimeUnit.SECONDS));
			caller.interrupt();
			caller.join(5_000);
			release.countDown();
			assertTrue(orphanDone.await(5, TimeUnit.SECONDS));
		}

		assertInstanceOf(InterruptedException.class, failure.get());
		assertFalse(flagAfter.get());
		assertEquals("handle-1", orphanedValue.get());
	}

	@Test
	void timedOutCallerWhileTaskIsRunningInvokesOrphanHandler() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch orphanDone = new CountDownLatch(1);
		AtomicReference<String> orphanedValue = new AtomicReference<>();

		try (ExecutorService exec = Executors.newSingleThreadExecutor()) {
			Thread caller = new Thread(() -> assertThrows(ClientThread.TimeoutError.class, () ->
					ClientThread.callOn(exec, () -> false, () -> {
						started.countDown();
						release.await(5, TimeUnit.SECONDS);
						return "handle-2";
					}, Duration.ofMillis(60), result -> {
						orphanedValue.set(result);
						orphanDone.countDown();
					})));
			caller.start();
			assertTrue(started.await(5, TimeUnit.SECONDS));
			caller.join(5_000);
			release.countDown();
			assertTrue(orphanDone.await(5, TimeUnit.SECONDS));
		}

		assertEquals("handle-2", orphanedValue.get());
	}

	@Test
	void orphanHandlerExceptionDoesNotBreakExecutor() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch orphanRan = new CountDownLatch(1);

		try (ExecutorService exec = Executors.newSingleThreadExecutor()) {
			Thread caller = new Thread(() -> assertThrows(ClientThread.TimeoutError.class, () ->
					ClientThread.callOn(exec, () -> false, () -> {
						started.countDown();
						release.await(5, TimeUnit.SECONDS);
						return "handle-3";
					}, Duration.ofMillis(40), result -> {
						orphanRan.countDown();
						throw new RuntimeException("cleanup error");
					})));
			caller.start();
			assertTrue(started.await(5, TimeUnit.SECONDS));
			caller.join(5_000);
			release.countDown();
			assertTrue(orphanRan.await(5, TimeUnit.SECONDS));
			assertEquals("still-alive", ClientThread.callOn(exec, () -> false, () -> "still-alive",
					Duration.ofSeconds(5), null));
		}
	}

	@Test
	void dispatchingCallerIsVisibleDuringTaskAndRestoredInFinally() throws Exception {
		Thread caller = Thread.currentThread();
		assertNull(ClientThread.dispatchingCaller());
		try (ExecutorService render = Executors.newSingleThreadExecutor(r -> new Thread(r, "render-test"))) {
			AtomicReference<Thread> seenOnRender = new AtomicReference<>();
			AtomicReference<Thread> seenNestedInline = new AtomicReference<>();
			ClientThread.callOn(render, () -> false, () -> {
				seenOnRender.set(ClientThread.dispatchingCaller());
				seenNestedInline.set(ClientThread.callOn(render, () -> true,
						ClientThread::dispatchingCaller, Duration.ofSeconds(1), null));
				return null;
			}, Duration.ofSeconds(5), null);
			assertSame(caller, seenOnRender.get());
			assertSame(caller, seenNestedInline.get());

			assertThrows(IllegalStateException.class, () -> ClientThread.callOn(render, () -> false, () -> {
				assertSame(caller, ClientThread.dispatchingCaller());
				throw new IllegalStateException("boom");
			}, Duration.ofSeconds(5), null));

			// Direct inline call on the render thread after the failing task sees null (cleaned up).
			AtomicReference<Thread> afterFailure = new AtomicReference<>(caller);
			render.submit(() -> afterFailure.set(ClientThread.dispatchingCaller())).get(5, TimeUnit.SECONDS);
			assertNull(afterFailure.get());
		}
		assertNull(ClientThread.dispatchingCaller());
	}

	@Test
	void dispatchingCallerRestoresPreviousValueOnNestedDispatch() throws Exception {
		Thread outerCaller = Thread.currentThread();
		Executor inline = Runnable::run;
		try (ExecutorService render = Executors.newSingleThreadExecutor(r -> new Thread(r, "render-test"))) {
			AtomicReference<Thread> renderThread = new AtomicReference<>();
			AtomicReference<Thread> seenInNested = new AtomicReference<>();
			AtomicReference<Thread> restoredAfterNested = new AtomicReference<>();
			ClientThread.callOn(render, () -> false, () -> {
				renderThread.set(Thread.currentThread());
				assertSame(outerCaller, ClientThread.dispatchingCaller());
				// Nested dispatch on the same thread overwrites dispatchingCaller with the inner caller, then restores outerCaller.
				assertThrows(IllegalStateException.class, () -> ClientThread.callOn(inline, () -> false, () -> {
					seenInNested.set(ClientThread.dispatchingCaller());
					throw new IllegalStateException("nested-boom");
				}, Duration.ofSeconds(1), null));
				restoredAfterNested.set(ClientThread.dispatchingCaller());
				return null;
			}, Duration.ofSeconds(5), null);
			assertSame(renderThread.get(), seenInNested.get());
			assertSame(outerCaller, restoredAfterNested.get());
		}
		assertNull(ClientThread.dispatchingCaller());
	}

	@Test
	void abortedBeforeCompletionRunsOrphanHandlerInlineOnRenderThreadExactlyOnce() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch orphanDone = new CountDownLatch(1);
		AtomicInteger orphanCalls = new AtomicInteger();
		AtomicReference<Thread> orphanThread = new AtomicReference<>();
		AtomicReference<Thread> renderThread = new AtomicReference<>();

		try (ExecutorService exec = Executors.newSingleThreadExecutor(r -> new Thread(r, "render-inline"))) {
			Thread caller = new Thread(() -> assertThrows(ClientThread.TimeoutError.class, () ->
					ClientThread.callOn(exec, () -> false, () -> {
						renderThread.set(Thread.currentThread());
						started.countDown();
						release.await(5, TimeUnit.SECONDS);
						return "orphan-handle";
					}, Duration.ofMillis(50), result -> {
						assertEquals("orphan-handle", result);
						orphanThread.set(Thread.currentThread());
						orphanCalls.incrementAndGet();
						orphanDone.countDown();
					})));
			caller.start();
			assertTrue(started.await(5, TimeUnit.SECONDS));
			caller.join(5_000);
			release.countDown();
			assertTrue(orphanDone.await(5, TimeUnit.SECONDS));
		}

		assertEquals(1, orphanCalls.get());
		assertSame(renderThread.get(), orphanThread.get(), "orphan handler should run inline on render thread");
	}
}
