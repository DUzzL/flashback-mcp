package io.github.duzzl.flashbackmcp.mcp;

import java.util.concurrent.Callable;

/**
 * Cleanup steps that must also run when their job was cancelled. Cancelling a job interrupts its thread, and a wait for
 * the client thread fails at once while the interrupt flag is set, so cleanup would be skipped exactly when it matters.
 */
final class Uninterrupted {
	private Uninterrupted() {
	}

	/**
	 * Runs {@code task} with the interrupt flag cleared and sets it again afterwards if the thread was interrupted. A
	 * further interrupt while it runs (cancelling twice) starts the task again, so it must be safe to repeat.
	 */
	static <T> T call(Callable<T> task) throws Exception {
		boolean interrupted = Thread.interrupted();
		try {
			while (true) {
				try {
					return task.call();
				} catch (InterruptedException e) {
					interrupted = true;
				}
			}
		} finally {
			if (interrupted) {
				Thread.currentThread().interrupt();
			}
		}
	}
}
