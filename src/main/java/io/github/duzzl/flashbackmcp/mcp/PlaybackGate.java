package io.github.duzzl.flashbackmcp.mcp;

import io.github.duzzl.flashbackmcp.analysis.ReplayAnalyzer;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import io.github.duzzl.flashbackmcp.project.ReplayFiles;
import io.github.duzzl.flashbackmcp.project.ReplayInfo;
import io.github.duzzl.mcpcore.jobs.JobContext;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;
import io.github.duzzl.replaycore.project.BusyFiles;
import io.github.duzzl.replaycore.project.ProjectStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Working copies are only opened in Flashback after an analysis found no unsafe content or unplayable actions: no
 * unsafe rendered text (chat, titles, boss bars, player list, entity names, teams, objectives, scores), no recorded
 * resource-pack pushes, no unallowlisted custom payloads, no configuration packets or actions that Flashback's replay
 * server throws on, and no invalid chunk-cache files or indices. Both sequential actions and seek-only snapshots are
 * checked.
 */
public final class PlaybackGate implements ReplayTools.OpenCheck {
	private final ProjectStore projects;
	private final FlashbackMcpConfig config;
	private final int gameProtocol;
	private final BusyFiles busy;

	public PlaybackGate(ProjectStore projects, FlashbackMcpConfig config, int gameProtocol, BusyFiles busy) {
		this.projects = projects;
		this.config = config;
		this.gameProtocol = gameProtocol;
		this.busy = busy;
	}

	public BusyFiles busy() {
		return busy;
	}

	/**
	 * Uses the cached analysis of the working copy, or analyzes it first (inside the calling job). The cache is found by
	 * CRC and size from the zip directory, which a crafted file can copy from another replay, so the content's SHA-256
	 * must match as well. Throws if the replay must not be opened.
	 */
	@Override
	public void require(Path workingCopy, JobContext context) throws IOException, InterruptedException {
		String project = projects.locate(workingCopy).orElseThrow(() -> new IOException("Not a working copy of a project"))[0];
		Path analysisDir = projects.projectPath(project, "analysis");
		// Entry names the zip file system folds into one would make our reader see other bytes than Flashback.
		ReplayFiles.checkArchive(workingCopy);
		List<String> hostPathKeys = ReplayFiles.findHostPathMetadataKeys(workingCopy);
		if (!hostPathKeys.isEmpty()) {
			throw new IOException("Flashback MCP does not open this replay: metadata.json contains host-path key(s) "
					+ hostPathKeys + " (permanent error — do not retry opening this working copy). "
					+ "Re-import the original replay with add_replay_to_project (which strips host-path keys from the new copy), "
					+ "or remove those key(s) from metadata.json inside the working copy archive.");
		}
		String key = ReplayAnalyzer.cacheKey(workingCopy, config.analysis);
		context.progress(Double.NaN, "Checking " + workingCopy.getFileName() + " before opening");
		String sha256 = contentSha256(workingCopy, context);
		ReplayAnalysis analysis = ReplayAnalyzer.load(analysisDir, key).filter(cached -> sha256.equals(cached.recordingSha256)).orElse(null);
		if (analysis == null) {
			ReplayInfo info = ReplayFiles.readInfo(workingCopy);
			if (info.protocol() != gameProtocol) {
				throw new IOException("Flashback MCP only opens replays it can check first, and it can only check replays recorded "
						+ "on this game's version (this one: Minecraft " + info.mcVersion() + ", protocol "
						+ (info.protocol() == 0 ? "unknown" : info.protocol()) + ").");
			}
			if (!busy.tryHold(workingCopy)) {
				throw new IOException("This working copy is being analyzed right now. Wait for the analysis job to finish.");
			}
			try {
				analysis = ReplayAnalyzer.analyze(workingCopy, info, gameProtocol, config.analysis,
						fraction -> context.progress(Double.NaN, "Analyzing before opening (" + Math.round(fraction * 100) + "%)"),
						context::isCancelled);
				ReplayAnalyzer.save(analysisDir, analysis);
			} finally {
				busy.release(workingCopy);
			}
			if (!sha256.equals(analysis.recordingSha256)) {
				throw new IOException("The working copy changed while it was checked. Try again.");
			}
		}
		check(analysis, config.analysis.strictOpenCheck);
	}

	private record Hashed(long size, long modified, String sha256) {
	}

	/** Hashes of working copies, reused while size and modification time are unchanged. */
	private final Map<Path, Hashed> hashes = new ConcurrentHashMap<>();

	private String contentSha256(Path workingCopy, JobContext context) throws IOException, InterruptedException {
		Path key = workingCopy.toAbsolutePath().normalize();
		BasicFileAttributes attributes = Files.readAttributes(key, BasicFileAttributes.class);
		Hashed known = hashes.get(key);
		if (known != null && known.size() == attributes.size() && known.modified() == attributes.lastModifiedTime().toMillis()) {
			return known.sha256();
		}
		String sha256 = ReplayAnalyzer.contentSha256(key, context::isCancelled);
		hashes.put(key, new Hashed(attributes.size(), attributes.lastModifiedTime().toMillis(), sha256));
		return sha256;
	}

	static void check(ReplayAnalysis analysis) throws IOException {
		check(analysis, true);
	}

	/** Reasons of unsafe text that prove a render problem, as opposed to packets the checker could not decode. */
	static final java.util.Set<String> PROVEN_UNSAFE_TEXT = java.util.Set.of("component_too_large", "text_per_second", "configuration_nbt");

	/** Number of unsafe-text packets that count in the given mode. */
	public static int blockingUnsafeText(ReplayAnalysis analysis, boolean strict) {
		if (strict) {
			return analysis.unsafeTextPackets;
		}
		int proven = 0;
		for (String reason : PROVEN_UNSAFE_TEXT) {
			proven += analysis.unsafeTextReasons.getOrDefault(reason, 0);
		}
		// Analyses without reasons (older caches) cannot be told apart: count everything.
		return analysis.unsafeTextReasons.isEmpty() ? analysis.unsafeTextPackets : proven;
	}

	/**
	 * Refuses analyses that found unsafe text, resource-pack pushes, unsafe custom payloads, unplayable actions, or bad
	 * chunk caches. Not strict (strictOpenCheck false): only proven unsafe text, resource-pack pushes and bad chunk
	 * caches refuse.
	 */
	static void check(ReplayAnalysis analysis, boolean strict) throws IOException {
		if (blockingUnsafeText(analysis, strict) > 0) {
			String at = analysis.firstUnsafeTextMs != null ? (analysis.firstUnsafeTextMs / 1000.0) + " s" : "unknown time";
			throw new IOException("Flashback MCP does not open this replay: " + analysis.unsafeTextPackets + " packet(s) with chat, title, "
					+ "boss bar, player list, entity, team or scoreboard text, the first at " + at + ", expand too far to "
					+ "render safely, bring too much text within one second, or could not be checked. Rendering them could freeze "
					+ "the game.");
		}
		if (analysis.resourcePackPushes > 0) {
			String at = analysis.firstResourcePackPushMs != null ? (analysis.firstResourcePackPushMs / 1000.0) + " s" : "unknown time";
			throw new IOException("Flashback MCP does not open this replay: " + analysis.resourcePackPushes
					+ " resource-pack push packet(s), the first at " + at + ", would make the game client fetch a replay-chosen URL.");
		}
		if (strict && analysis.unsafeCustomPayloads > 0) {
			String at = analysis.firstUnsafeCustomPayloadMs != null ? (analysis.firstUnsafeCustomPayloadMs / 1000.0) + " s" : "unknown time";
			throw new IOException("Flashback MCP does not open this replay: " + analysis.unsafeCustomPayloads
					+ " unsafe custom-payload packet(s), the first at " + at + ", could be decoded by a mod codec during playback.");
		}
		if (strict && analysis.unplayableActions > 0) {
			String at = analysis.firstUnplayableActionMs != null ? " at " + (analysis.firstUnplayableActionMs / 1000.0) + " s" : "";
			String reason = analysis.firstUnplayableReason != null ? " (" + analysis.firstUnplayableReason + ")" : "";
			throw new IOException("Flashback MCP does not open this replay: " + analysis.unplayableActions
					+ " unplayable action(s) or packet(s)" + at + reason + " that Flashback's replay server cannot play safely.");
		}
		if (analysis.invalidChunkCaches > 0) {
			String reason = analysis.firstChunkCacheError != null ? " (" + analysis.firstChunkCacheError + ")" : "";
			throw new IOException("Flashback MCP does not open this replay: " + analysis.invalidChunkCaches
					+ " invalid chunk-cache file(s) or index reference(s)" + reason + ".");
		}
	}
}
