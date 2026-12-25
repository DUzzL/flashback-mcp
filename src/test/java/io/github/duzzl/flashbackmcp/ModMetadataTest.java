package io.github.duzzl.flashbackmcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the processed fabric.mod.json: placeholders expanded, and the version constraints accept the Flashback and
 * Minecraft builds we compile against and nothing older.
 */
class ModMetadataTest {
	/** fabric.mod.json of every mod on the test classpath, by mod id. */
	private static final Map<String, JsonObject> MODS = new HashMap<>();
	private static JsonObject root;
	private static JsonObject depends;

	@BeforeAll
	static void readModJsons() throws IOException {
		for (URL url : Collections.list(ModMetadataTest.class.getClassLoader().getResources("fabric.mod.json"))) {
			try (InputStream in = url.openStream()) {
				JsonObject json = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
				if (json.has("id")) {
					MODS.putIfAbsent(json.get("id").getAsString(), json);
				}
			}
		}
		root = MODS.get("flashbackmcp");
		assertNotNull(root, "our fabric.mod.json is not on the test classpath");
		depends = root.getAsJsonObject("depends");
	}

	private static boolean matches(String dependency, String version) throws VersionParsingException {
		return VersionPredicate.parse(depends.get(dependency).getAsString()).test(Version.parse(version));
	}

	@Test
	void templatesAreExpanded() {
		assertFalse(root.toString().contains("${"), "unexpanded placeholder in fabric.mod.json");
		assertEquals("client", root.get("environment").getAsString());
		assertEquals("GPL-3.0-or-later", root.get("license").getAsString());
		assertEquals("io.github.duzzl.flashbackmcp.FlashbackMcpClient",
				root.getAsJsonObject("entrypoints").getAsJsonArray("client").get(0).getAsString());
	}

	@Test
	void flashbackConstraintAcceptsTheBuildWeCompileAgainst() throws VersionParsingException {
		JsonObject flashback = MODS.get("flashback");
		assertNotNull(flashback, "the Flashback jar is not on the test classpath");
		assertTrue(matches("flashback", flashback.get("version").getAsString()), flashback.get("version").getAsString());
		assertTrue(matches("flashback", "0.50.1"));
		assertTrue(matches("flashback", "0.51.0"));
		assertFalse(matches("flashback", "0.49.9"));
		assertFalse(matches("flashback", "0.43.2"));
	}

	@Test
	void flashbackSupportsOurMinecraftVersion() throws VersionParsingException {
		// Flashback declares the Minecraft range it runs on; ours must lie inside it.
		String theirs = MODS.get("flashback").getAsJsonObject("depends").get("minecraft").getAsString();
		assertTrue(VersionPredicate.parse(theirs).test(Version.parse("26.4")), theirs);
	}

	@Test
	void minecraftConstraintIsPinnedTo264() throws VersionParsingException {
		assertTrue(matches("minecraft", "26.4"));
		assertTrue(matches("minecraft", "26.4.1"));
		assertFalse(matches("minecraft", "26.3"));
		assertFalse(matches("minecraft", "26.5"));
	}
}
