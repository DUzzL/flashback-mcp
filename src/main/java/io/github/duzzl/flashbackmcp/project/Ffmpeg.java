package io.github.duzzl.flashbackmcp.project;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Finds and runs the ffmpeg executable Flashback MCP uses to join, count and trim clips. Flashback's own bundled
 * ffmpeg is never used. ffmpeg always gets an argument list, never a shell.
 */
public final class Ffmpeg {
	/** Usual install locations that a game launcher's PATH often lacks (Homebrew on Apple silicon and on Intel). */
	public static final List<Path> WELL_KNOWN = List.of(Path.of("/opt/homebrew/bin/ffmpeg"), Path.of("/usr/local/bin/ffmpeg"));

	/** The output of a finished ffmpeg run. */
	public record Output(int exitCode, String stdout, String stderr) {
	}

	private Ffmpeg() {
	}

	/** The executable to use: {@code paths.ffmpegPath}, else Homebrew/system locations, else ffmpeg on PATH. */
	public static String locate(String configured) {
		return locate(configured, System.getenv("PATH"), WELL_KNOWN, System.getProperty("os.name", ""),
				file -> Files.isRegularFile(file) && Files.isExecutable(file));
	}

	/**
	 * @param pathEnv    the PATH variable (may be null)
	 * @param osName     for the executable name ({@code ffmpeg.exe} on Windows)
	 * @param executable tells whether a file exists and can be run
	 * @return a path to ffmpeg, or the bare name {@code ffmpeg} (left to the operating system) if none was found
	 */
	static String locate(String configured, String pathEnv, List<Path> wellKnown, String osName, Predicate<Path> executable) {
		if (configured != null && !configured.isBlank()) {
			return configured.strip();
		}
		boolean windows = osName.toLowerCase(Locale.ROOT).startsWith("windows");
		String name = windows ? "ffmpeg.exe" : "ffmpeg";
		if (!windows) {
			for (Path candidate : wellKnown) {
				if (executable.test(candidate)) {
					return candidate.toString();
				}
			}
		}
		if (pathEnv != null) {
			for (String dir : pathEnv.split(java.io.File.pathSeparator)) {
				if (dir.isBlank()) {
					continue;
				}
				try {
					// Windows accepts folders in quotes here.
					Path candidate = Path.of(windows ? dir.replace("\"", "").strip() : dir.strip()).resolve(name);
					if (executable.test(candidate)) {
						return candidate.toString();
					}
				} catch (RuntimeException e) {
					// not a usable folder name
				}
			}
		}
		return "ffmpeg";
	}

	/** True if {@code ffmpeg -version} runs. */
	public static boolean works(String ffmpeg) {
		try {
			return run(List.of(ffmpeg, "-hide_banner", "-version"), null, Duration.ofSeconds(20), () -> false).exitCode() == 0;
		} catch (IOException | InterruptedException | RuntimeException e) {
			if (e instanceof InterruptedException) {
				Thread.currentThread().interrupt();
			}
			return false;
		}
	}

	/**
	 * Runs a command to its end. Output goes to temporary files (no pipe can fill up and block ffmpeg) and is read
	 * back, at most the last 1 MiB of each.
	 *
	 * @param dir       working folder, or null for the current one
	 * @param cancelled polled while it runs; true stops it with a {@link CancellationException}
	 */
	public static Output run(List<String> command, Path dir, Duration timeout, BooleanSupplier cancelled)
			throws IOException, InterruptedException {
		return run(command, dir, timeout, cancelled, null);
	}

	/**
	 * Like {@link #run(List, Path, Duration, BooleanSupplier)}, for commands whose standard output is data rather than
	 * messages: every line of it, however long it gets, goes to {@code stdoutLines} after the command has ended, and
	 * the returned {@link Output#stdout()} is empty.
	 *
	 * @param stdoutLines receives the lines in order; null keeps the last 1 MiB in the result instead
	 */
	public static Output run(List<String> command, Path dir, Duration timeout, BooleanSupplier cancelled, Consumer<String> stdoutLines)
			throws IOException, InterruptedException {
		Path out = Files.createTempFile("flashbackmcp-ffmpeg", ".out");
		Path err = Files.createTempFile("flashbackmcp-ffmpeg", ".err");
		try {
			ProcessBuilder builder = new ProcessBuilder(new ArrayList<>(command)).redirectOutput(out.toFile()).redirectError(err.toFile());
			if (dir != null) {
				builder.directory(dir.toFile());
			}
			Process process;
			try {
				process = builder.start();
			} catch (IOException e) {
				throw new IOException("ffmpeg could not be started (" + e.getMessage() + "). Install ffmpeg or set paths.ffmpegPath in "
						+ "config/flashbackmcp.json.", e);
			}
			// ffmpeg must never wait for input.
			process.getOutputStream().close();
			long deadline = System.nanoTime() + timeout.toNanos();
			try {
				while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
					if (cancelled.getAsBoolean()) {
						process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
						throw new CancellationException("ffmpeg was stopped because the job was cancelled");
					}
					if (System.nanoTime() > deadline) {
						process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
						throw new IOException("ffmpeg did not finish within " + timeout.toSeconds() + " s");
					}
				}
			} catch (InterruptedException e) {
				process.destroyForcibly();
				throw e;
			}
			if (stdoutLines == null) {
				return new Output(process.exitValue(), tail(out), tail(err));
			}
			try (BufferedReader reader = new BufferedReader(new InputStreamReader(Files.newInputStream(out), StandardCharsets.UTF_8))) {
				for (String line = reader.readLine(); line != null; line = reader.readLine()) {
					stdoutLines.accept(line);
				}
			}
			return new Output(process.exitValue(), "", tail(err));
		} finally {
			Files.deleteIfExists(out);
			Files.deleteIfExists(err);
		}
	}

	private static final long MAX_OUTPUT = 1 << 20;

	private static String tail(Path file) throws IOException {
		long size = Files.size(file);
		if (size <= MAX_OUTPUT) {
			// Not Files.readString: messages of the system can be in another encoding, which it refuses.
			return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
		}
		try (var channel = Files.newByteChannel(file)) {
			channel.position(size - MAX_OUTPUT);
			java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate((int) MAX_OUTPUT);
			while (buffer.hasRemaining() && channel.read(buffer) > 0) {
				// read on
			}
			String text = new String(buffer.array(), 0, buffer.position(), StandardCharsets.UTF_8);
			int newline = text.indexOf('\n');
			return newline >= 0 ? text.substring(newline + 1) : text;
		}
	}
}
