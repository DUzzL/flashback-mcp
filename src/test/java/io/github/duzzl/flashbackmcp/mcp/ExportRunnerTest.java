package io.github.duzzl.flashbackmcp.mcp;

import io.github.duzzl.mcpcore.jobs.JobContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Waiting for an export: it is never left behind unnoticed when the wait ends early. */
class ExportRunnerTest {
	@TempDir
	Path dir;

	/** An export whose state the test sets; {@code withdraws} are the results of the attempts to remove it. */
	private final class FakeExport implements ExportRunner.Export {
		volatile boolean pending;
		volatile boolean running;
		final Deque<Callable<Boolean>> withdraws = new ArrayDeque<>();
		final List<String> calls = new ArrayList<>();
		final Path output = dir.resolve("part-01.mp4");

		@Override
		public boolean pending() {
			return pending;
		}

		@Override
		public boolean active() {
			return pending || running;
		}

		@Override
		public int framesDone() {
			return 3;
		}

		@Override
		public int framesTotal() {
			return 10;
		}

		@Override
		public Path output() {
			return output;
		}

		@Override
		public boolean withdraw() throws Exception {
			calls.add("withdraw");
			boolean withdrawn = withdraws.removeFirst().call();
			if (withdrawn) {
				pending = false;
			}
			return withdrawn;
		}

		@Override
		public boolean cancel() {
			calls.add("cancel");
			running = false;
			return true;
		}

		@Override
		public void abandon() {
			calls.add("abandon");
		}

		@Override
		public void release() {
			calls.add("release");
		}
	}

	private static JobContext job(boolean cancelled) {
		return new JobContext() {
			@Override
			public void progress(double fraction, String message) {
			}

			@Override
			public boolean isCancelled() {
				return cancelled;
			}
		};
	}

	@Test
	void aBusyGameOrASecondCancelDoesNotLeaveThePendingExportBehind() {
		FakeExport export = new FakeExport();
		export.pending = true;
		export.withdraws.add(() -> {
			throw new Exception("The game did not respond within 10 s.");
		});
		export.withdraws.add(() -> {
			throw new InterruptedException();
		});
		export.withdraws.add(() -> true);
		CancellationException e = assertThrows(CancellationException.class, () -> ExportRunner.await(export, job(true), "part 1/1", 0));
		assertTrue(e.getMessage().contains("before it started"), e.getMessage());
		assertEquals(List.of("withdraw", "withdraw", "withdraw", "release"), export.calls);
	}

	@Test
	void anExportThatStartsWhileItIsBeingRemovedIsCancelledAndAwaited() throws Exception {
		FakeExport export = new FakeExport();
		export.pending = true;
		Files.writeString(export.output, "partial");
		export.withdraws.add(() -> {
			export.pending = false;
			export.running = true;
			throw new Exception("The game did not respond within 10 s.");
		});
		assertThrows(CancellationException.class, () -> ExportRunner.await(export, job(true), "part 1/1", 0));
		assertEquals(List.of("withdraw", "cancel", "release"), export.calls);
		assertFalse(Files.exists(export.output), "the partial file is removed");
	}

	@Test
	void aFrozenGameIsReportedAndTheExportAbandoned() {
		FakeExport export = new FakeExport();
		export.pending = true;
		for (int i = 0; i < 20; i++) {
			export.withdraws.add(() -> {
				throw new Exception("The game did not respond within 10 s.");
			});
		}
		IOException e = assertThrows(IOException.class, () -> ExportRunner.await(export, job(true), "part 1/1", 0));
		assertTrue(e.getMessage().contains("does not respond"), e.getMessage());
		assertEquals("abandon", export.calls.getLast());
		assertFalse(export.calls.contains("release"), "a pending export still needs its cancel request");
	}

	@Test
	void aStalledExportIsAbandonedNotReleased() {
		FakeExport export = new FakeExport();
		export.running = true;
		IOException e = assertThrows(IOException.class, () -> ExportRunner.await(export, job(false), "part 1/1", 1));
		assertTrue(e.getMessage().contains("no progress for 1 s"), e.getMessage());
		assertEquals(List.of("abandon"), export.calls);
	}

	@Test
	void aFinishedExportReturnsItsFile() throws Exception {
		FakeExport export = new FakeExport();
		Files.writeString(export.output, "video");
		assertEquals(export.output, ExportRunner.await(export, job(false), "the video", 0));
		assertEquals(List.of("release"), export.calls);
	}
}
