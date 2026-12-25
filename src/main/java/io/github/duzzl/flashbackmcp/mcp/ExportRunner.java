package io.github.duzzl.flashbackmcp.mcp;

import io.github.duzzl.flashbackmcp.integration.ClientThread;
import io.github.duzzl.flashbackmcp.integration.ExportBridge;
import io.github.duzzl.mcpcore.jobs.JobContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Waits for an export started through {@link ExportBridge} inside a job: progress, cancellation and the result check.
 * Runs on the job thread and never calls into the game while the export runs (the export owns the render thread).
 */
final class ExportRunner {
	private static final Logger LOGGER = LoggerFactory.getLogger("Flashback MCP");
	/** Flashback starts an assigned export on the next frame; much longer means something keeps it from starting. */
	private static final long START_TIMEOUT_MS = 30_000;

	/** How often to try to remove an export that has not started while the game does not respond (each try waits 10 s). */
	private static final int MAX_WITHDRAW_FAILURES = 6;

	private ExportRunner() {
	}

	/** What this class needs of an {@link ExportBridge.Handle}. */
	interface Export {
		boolean pending();

		boolean active();

		int framesDone();

		int framesTotal();

		Path output();

		/** Removes the export if it has not started yet; waits for the client thread. */
		boolean withdraw() throws Exception;

		/** Asks the export to stop; returns false if a running export cannot be stopped. */
		boolean cancel();

		/** Gives the export up although it is still active: it is stopped and its output deleted as soon as the game allows. */
		void abandon();

		void release();
	}

	private static Export of(ExportBridge.Handle handle) {
		return new Export() {
			@Override
			public boolean pending() {
				return handle.pending();
			}

			@Override
			public boolean active() {
				return handle.active();
			}

			@Override
			public int framesDone() {
				return handle.framesDone();
			}

			@Override
			public int framesTotal() {
				return handle.framesTotal();
			}

			@Override
			public Path output() {
				return handle.output();
			}

			@Override
			public boolean withdraw() throws Exception {
				return ClientThread.call(handle::withdrawIfPending, Duration.ofSeconds(10));
			}

			@Override
			public boolean cancel() {
				if (!ExportBridge.canCancel()) {
					return false;
				}
				handle.cancel();
				return true;
			}

			@Override
			public void abandon() {
				cancel();
				ClientThread.post(handle::withdrawIfPending);
				handle.whenOver(() -> deleteOutput(handle.output()));
			}

			@Override
			public void release() {
				handle.release();
			}
		};
	}

	/**
	 * Waits until the export has finished and checks its output.
	 *
	 * @param label shown in progress messages, e.g. "part 2/3"
	 * @return the output file or folder
	 */
	static Path await(ExportBridge.Handle handle, JobContext context, String label) throws Exception {
		return await(handle, context, label, 0);
	}

	/**
	 * As {@link #await(ExportBridge.Handle, JobContext, String)}, but gives up waiting when the export shows no
	 * progress (frame count) for {@code stallSeconds} (0 = never). It holds the render thread, so the game is most likely
	 * stuck; should it go on after all, the export is stopped then.
	 *
	 * <p>Callers finish with {@link ExportBridge#finishLook}, which also releases the handle of an export that is still
	 * active when this method gives up, and must not delete files in the output folder before
	 * {@link ExportBridge#whenIdle}.
	 */
	static Path await(ExportBridge.Handle handle, JobContext context, String label, int stallSeconds) throws Exception {
		return await(of(handle), context, label, stallSeconds);
	}

	static Path await(Export handle, JobContext context, String label, int stallSeconds) throws Exception {
		long startDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(START_TIMEOUT_MS);
		boolean cancelAsked = false;
		// A cancelled job is interrupted. The export runs on the render thread and goes on regardless, so an interrupt
		// only means "cancel": the export is asked to stop and this thread keeps waiting until it has.
		boolean interrupted = false;
		int withdrawFailures = 0;
		try {
			while (handle.pending()) {
				if (interrupted || context.isCancelled() || System.nanoTime() > startDeadline) {
					boolean withdrawn = false;
					try {
						withdrawn = handle.withdraw();
					} catch (InterruptedException e) {
						// Cancelled (again) while waiting for the client thread: the export is still there, so try again.
						interrupted = true;
						continue;
					} catch (Exception e) {
						LOGGER.warn("Could not remove the waiting export ({}): {}", label, e.toString());
						if (++withdrawFailures >= MAX_WITHDRAW_FAILURES) {
							throw new IOException("Flashback did not start the export (" + label + ") and the game does not respond. "
									+ "The export is removed as soon as it does; if it stays frozen, ask the user to restart the game.", e);
						}
					}
					if (withdrawn) {
						deleteOutput(handle.output());
						if (interrupted || context.isCancelled()) {
							throw new CancellationException("Export cancelled before it started");
						}
						throw new IOException("Flashback did not start the export within " + START_TIMEOUT_MS / 1000
								+ " s (a screen or the editor may be blocking it).");
					}
				}
				context.progress(0, "Waiting for Flashback to start the export (" + label + ")");
				interrupted |= pause(100);
			}
			long lastChange = System.nanoTime();
			long lastProgress = -1;
			while (handle.active()) {
				long progress = ((long) handle.framesTotal() << 32) | (handle.framesDone() & 0xffffffffL);
				if (progress != lastProgress) {
					lastProgress = progress;
					lastChange = System.nanoTime();
				} else if (stallSeconds > 0 && System.nanoTime() - lastChange > TimeUnit.SECONDS.toNanos(stallSeconds)) {
					throw new IOException(stallMessage(label, handle.framesDone(), handle.framesTotal(), stallSeconds));
				}
				if ((interrupted || context.isCancelled()) && !cancelAsked) {
					cancelAsked = true;
					if (!handle.cancel()) {
						LOGGER.warn("Cannot stop the running Flashback export from Flashback MCP; it runs to the end");
					}
				}
				int total = handle.framesTotal();
				int done = handle.framesDone();
				if (total > 0) {
					context.progress(Math.min(0.99, done / (double) total), "Exporting " + label + ": frame " + done + "/" + total);
				} else {
					context.progress(0, "Exporting " + label + ": warming up");
				}
				interrupted |= pause(200);
			}
			if (cancelAsked || interrupted || context.isCancelled()) {
				deleteOutput(handle.output());
				throw new CancellationException("Export cancelled");
			}
			Path output = handle.output();
			if (!Files.exists(output, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException("Flashback finished without writing " + output.getFileName() + " (see the game log).");
			}
			if (Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS) && Files.size(output) == 0) {
				throw new IOException("Flashback wrote an empty file " + output.getFileName() + ".");
			}
			if (Files.isDirectory(output, LinkOption.NOFOLLOW_LINKS)) {
				try (Stream<Path> files = Files.list(output)) {
					if (files.findAny().isEmpty()) {
						throw new IOException("Flashback wrote no frames into " + output.getFileName() + ".");
					}
				}
			}
			return output;
		} finally {
			if (handle.active()) {
				// Released once it is over (ExportBridge.finishLook); releasing it now would forget the cancel request.
				handle.abandon();
			} else {
				handle.release();
			}
		}
	}

	static String stallMessage(String label, int frame, int total, int seconds) {
		return "The export (" + label + ") made no progress for " + seconds + " s (frame " + Math.max(0, frame) + "/" + total
				+ "). The game is most likely stuck: Flashback MCP stays busy until the export ends or Minecraft is restarted, so "
				+ "ask the user to restart the game. If the game window still shows Flashback's export progress moving, the "
				+ "export is only slow (e.g. a slow encoder): it was asked to stop, so raise render.stallTimeoutSeconds in "
				+ "config/flashbackmcp.json and render again.";
	}

	/** Sleeps; returns true if the thread was interrupted (the interrupt is consumed). */
	private static boolean pause(long millis) {
		try {
			Thread.sleep(millis);
			return false;
		} catch (InterruptedException e) {
			return true;
		}
	}

	/** Removes a partial or cancelled output (a file, or an image-sequence folder). */
	static void deleteOutput(Path output) {
		try {
			if (Files.isDirectory(output, LinkOption.NOFOLLOW_LINKS)) {
				try (Stream<Path> files = Files.walk(output)) {
					for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
						Files.deleteIfExists(path);
					}
				}
			} else {
				Files.deleteIfExists(output);
			}
		} catch (IOException e) {
			LOGGER.warn("Could not delete {}: {}", output, e.getMessage());
		}
	}
}
