package io.github.duzzl.flashbackmcp.analysis;

import io.github.duzzl.replaycore.analysis.ReplayAnalysis;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReplayAnalyzerCacheTest {
	@TempDir
	Path dir;

	@Test
	void repeatedLoadsReturnSameCachedInstanceWhileFileIsUnchanged() throws Exception {
		String key = "same_hit_" + System.nanoTime();
		save(key, 1000);
		ReplayAnalysis first = ReplayAnalyzer.load(dir, key).orElseThrow();
		ReplayAnalysis second = ReplayAnalyzer.load(dir, key).orElseThrow();
		assertSame(first, second);
		assertEquals(1000, second.durationMs);
	}

	@Test
	void modifyingCacheFileInvalidatesMemoryCache() throws Exception {
		String key = "mod_" + System.nanoTime();
		Path file = save(key, 1000);
		ReplayAnalysis first = ReplayAnalyzer.load(dir, key).orElseThrow();

		Files.writeString(file, "{\"analyzer_version\":" + ReplayAnalyzer.VERSION
				+ ",\"recording_key\":\"" + key + "\",\"duration_ms\":25000}");
		Files.setLastModifiedTime(file, FileTime.from(Instant.now().plusSeconds(10)));

		ReplayAnalysis second = ReplayAnalyzer.load(dir, key).orElseThrow();
		assertNotSame(first, second);
		assertEquals(25000, second.durationMs);
	}

	@Test
	void saveEvictsPreviousCachedInstance() throws Exception {
		String key = "evict_save_" + System.nanoTime();
		save(key, 1000);
		ReplayAnalysis first = ReplayAnalyzer.load(dir, key).orElseThrow();
		ReplayAnalysis updated = make(key, 2000);
		ReplayAnalyzer.save(dir, updated);
		ReplayAnalysis second = ReplayAnalyzer.load(dir, key).orElseThrow();
		assertNotSame(first, second);
		assertEquals(2000, second.durationMs);
	}

	@Test
	void memoryCacheIsBoundedToTwoEntries() throws Exception {
		String suffix = "_" + System.nanoTime();
		String keyA = "lru_a" + suffix;
		String keyB = "lru_b" + suffix;
		String keyC = "lru_c" + suffix;
		save(keyA, 1);
		save(keyB, 2);
		save(keyC, 3);

		ReplayAnalysis a1 = ReplayAnalyzer.load(dir, keyA).orElseThrow();
		ReplayAnalysis b1 = ReplayAnalyzer.load(dir, keyB).orElseThrow();
		assertSame(a1, ReplayAnalyzer.load(dir, keyA).orElseThrow());
		assertSame(b1, ReplayAnalyzer.load(dir, keyB).orElseThrow());

		// Loading C evicts least-recently-used A while keeping B.
		ReplayAnalysis c1 = ReplayAnalyzer.load(dir, keyC).orElseThrow();
		assertSame(b1, ReplayAnalyzer.load(dir, keyB).orElseThrow());
		assertSame(c1, ReplayAnalyzer.load(dir, keyC).orElseThrow());
		assertNotSame(a1, ReplayAnalyzer.load(dir, keyA).orElseThrow());
	}

	@Test
	void wrongVersionOrRecordingKeyReturnsEmpty() throws Exception {
		String wrongVersion = "wrong_ver_" + System.nanoTime();
		Files.writeString(dir.resolve(wrongVersion + ".json"),
				"{\"analyzer_version\":" + (ReplayAnalyzer.VERSION - 1) + ",\"recording_key\":\"" + wrongVersion + "\"}");
		assertEquals(Optional.empty(), ReplayAnalyzer.load(dir, wrongVersion));

		String wrongKey = "wrong_key_" + System.nanoTime();
		Files.writeString(dir.resolve(wrongKey + ".json"),
				"{\"analyzer_version\":" + ReplayAnalyzer.VERSION + ",\"recording_key\":\"other\"}");
		assertTrue(ReplayAnalyzer.load(dir, wrongKey).isEmpty());
	}

	private Path save(String key, int durationMs) throws Exception {
		ReplayAnalysis analysis = make(key, durationMs);
		ReplayAnalyzer.save(dir, analysis);
		return dir.resolve(key + ".json");
	}

	private static ReplayAnalysis make(String key, int durationMs) {
		ReplayAnalysis analysis = new ReplayAnalysis();
		analysis.recordingKey = key;
		analysis.durationMs = durationMs;
		return analysis;
	}
}
