package io.github.duzzl.flashbackmcp.project;

import io.github.duzzl.replaycore.project.ProjectStore;
import io.github.duzzl.replaycore.project.ReplayFormat;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.UUID;

/**
 * Flashback replays as working copies of a project. Every copy gets its own uuid, because Flashback keeps the editor
 * state under it ({@code flashback/editor_states/<uuid>.json}): a copy must never share the state of the original or of
 * another copy.
 */
public final class FlashbackReplays implements ReplayFormat {
	private FlashbackReplays() {
	}

	/** The projects below {@code root}. */
	public static ProjectStore store(Path root, Clock clock) {
		return new ProjectStore(root, clock, new FlashbackReplays(), LoggerFactory.getLogger("Flashback MCP"));
	}

	@Override
	public String extension() {
		return ReplayFiles.EXTENSION;
	}

	@Override
	public Identity adopt(Path copy) throws IOException {
		ReplayFiles.checkArchive(copy);
		UUID uuid = UUID.randomUUID();
		return new Identity(ReplayFiles.rewriteIdentity(copy, uuid), uuid);
	}

	@Override
	public UUID uuidOf(Path replay) throws IOException {
		return ReplayFiles.readInfo(replay).uuid();
	}
}
