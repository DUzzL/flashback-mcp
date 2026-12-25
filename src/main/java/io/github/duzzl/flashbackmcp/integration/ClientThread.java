package io.github.duzzl.flashbackmcp.integration;

import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Runs code on the Minecraft client (render) thread. MCP handlers and jobs call this instead of touching
 * game state themselves.
 * <ul>
 *   <li>{@link #call} uses Minecraft's task queue, which is drained every frame and also during renders.
 *   Use it for short work.</li>
 *   <li>Long blocking work (exports) is run by the export job itself, see
 *   {@link FlashbackBridge}.</li>
 * </ul>
 */
public final class ClientThread {
	private static final Logger LOGGER = LoggerFactory.getLogger("Flashback MCP");
	private static final int PENDING = 0;
	private static final int RUNNING = 1;
	private static final int CANCELLED = 2;
	private static final ThreadLocal<Thread> DISPATCHING_CALLER = new ThreadLocal<>();

	private ClientThread() {
	}

	/**
	 * Returns the thread that submitted the currently executing {@link #call} task on the client thread, or
	 * {@code null} when not executing inside a dispatched task (e.g. a direct render-thread call).
	 */
	public static Thread dispatchingCaller() {
		return DISPATCHING_CALLER.get();
	}

	/** Thrown when the client thread did not run or finish the task in time. */
	public static final class TimeoutError extends Exception {
		TimeoutError(String message) {
			super(message);
		}
	}

	public static <T> T call(Callable<T> task, Duration timeout) throws Exception {
		return call(task, timeout, null);
	}

	/**
	 * Runs {@code task} on the client thread and waits up to {@code timeout} for the result.
	 *
	 * <p>If the caller times out or is interrupted while the task is still queued, the task is prevented from
	 * running when the client thread later drains the queue. If the task had already started running on the client
	 * thread, {@code onOrphaned} (when non-null) is invoked on the client thread with its completed result so
	 * callers can withdraw pending exports or restore modified live state.
	 *
	 * <p>On {@link InterruptedException} the interrupt flag is intentionally left cleared so callers'
	 * {@code finally} blocks can still submit cleanup work to the client thread.
	 */
	public static <T> T call(Callable<T> task, Duration timeout, Consumer<T> onOrphaned) throws Exception {
		Minecraft mc = Minecraft.getInstance();
		return callOn(mc, mc::isSameThread, () -> {
			keepFrameRate(mc);
			return task.call();
		}, timeout, onOrphaned);
	}

	/**
	 * Client thread: counts MCP work as activity for vanilla's inactivity frame limiter. Without input for 1 minute
	 * Minecraft drops to 30 fps and after 10 minutes to 10 fps; every task here waits for the next frame, so previews
	 * and screenshots (many hops) would slow down while a model works alone. A minimised window stays at 10 fps
	 * regardless.
	 */
	private static void keepFrameRate(Minecraft mc) {
		var tracker = mc.getFramerateLimitTracker();
		if (tracker != null) {
			tracker.onInputReceived();
		}
	}

	static <T> T callOn(Executor executor, BooleanSupplier isSameThread, Callable<T> task,
						Duration timeout, Consumer<T> onOrphaned) throws Exception {
		if (isSameThread.getAsBoolean()) {
			return task.call();
		}
		Thread submitting = Thread.currentThread();
		CompletableFuture<T> future = new CompletableFuture<>();
		AtomicInteger state = new AtomicInteger(PENDING);
		AtomicBoolean aborted = new AtomicBoolean(false);
		AtomicBoolean orphanHandled = new AtomicBoolean(false);
		executor.execute(() -> {
			if (!state.compareAndSet(PENDING, RUNNING)) {
				return;
			}
			Thread previous = DISPATCHING_CALLER.get();
			DISPATCHING_CALLER.set(submitting);
			try {
				T result = task.call();
				if (aborted.get()) {
					if (onOrphaned != null && orphanHandled.compareAndSet(false, true)) {
						runOrphanHandler(onOrphaned, result);
					}
					return;
				}
				if (!future.complete(result) && onOrphaned != null && orphanHandled.compareAndSet(false, true)) {
					runOrphanHandler(onOrphaned, result);
				}
			} catch (Throwable t) {
				future.completeExceptionally(t);
			} finally {
				if (previous == null) {
					DISPATCHING_CALLER.remove();
				} else {
					DISPATCHING_CALLER.set(previous);
				}
			}
		});
		try {
			return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			abortWait(executor, state, aborted, orphanHandled, future, onOrphaned);
			throw new TimeoutError("The game did not respond within " + timeout.toSeconds()
					+ " s. It may be loading a world, rendering, or frozen.");
		} catch (InterruptedException e) {
			// Leave the interrupt flag cleared so callers' finally blocks can run cleanup on the client thread.
			abortWait(executor, state, aborted, orphanHandled, future, onOrphaned);
			throw e;
		} catch (ExecutionException e) {
			Throwable cause = e.getCause();
			if (cause instanceof Exception exception) {
				throw exception;
			}
			throw new RuntimeException(cause);
		}
	}

	private static <T> void abortWait(Executor executor, AtomicInteger state, AtomicBoolean aborted,
									  AtomicBoolean orphanHandled, CompletableFuture<T> future,
									  Consumer<T> onOrphaned) {
		aborted.set(true);
		boolean cancelledBeforeStart = state.compareAndSet(PENDING, CANCELLED);
		boolean cancelledFuture = future.cancel(false);
		if (!cancelledBeforeStart && !cancelledFuture && future.isDone() && !future.isCancelled()
				&& !future.isCompletedExceptionally() && onOrphaned != null) {
			// The task finished and completed the future before abortWait set aborted and cancelled.
			T result = future.getNow(null);
			if (result != null && orphanHandled.compareAndSet(false, true)) {
				executor.execute(() -> runOrphanHandler(onOrphaned, result));
			}
		}
	}

	private static <T> void runOrphanHandler(Consumer<T> onOrphaned, T result) {
		try {
			onOrphaned.accept(result);
		} catch (Throwable t) {
			LOGGER.warn("Failed to clean up orphaned client-thread task result", t);
		}
	}

	public static void run(Runnable task, Duration timeout) throws Exception {
		call(() -> {
			task.run();
			return null;
		}, timeout);
	}

	/** Fire and forget on the client thread. */
	public static void post(Runnable task) {
		Minecraft.getInstance().execute(task);
	}
}
