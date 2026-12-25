package io.github.duzzl.flashbackmcp.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.duzzl.flashbackmcp.brief.BriefFields;
import io.github.duzzl.mcpcore.McpRegistry;
import io.github.duzzl.replaycore.brief.Brief;
import io.github.duzzl.replaycore.check.ShotChecks;
import io.github.duzzl.replaycore.shots.CameraKey;
import io.github.duzzl.replaycore.shots.Plan;
import io.github.duzzl.replaycore.shots.Shot;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShotToolsTest {
	@Test
	void planJsonUsesBriefAspectsAndFovForShotFraming() {
		Plan plan = new Plan();
		Shot shot = new Shot();
		shot.id = "sh1";
		shot.type = "static";
		shot.durationMs = 4_000;
		shot.replayStartMs = 0;
		shot.replayEndMs = 4_000;
		shot.target = new double[]{0, 67, 0};
		shot.bounds = new int[]{-6, 64, -2, 6, 70, 2};
		shot.keys = List.of(new CameraKey(0, 0, 67, -14, 0, 0, 0));
		plan.shots.add(shot);

		Brief portrait = BriefFields.validate(JsonParser.parseString(
				"{\"preset\":\"cinematic\",\"duration\":10,\"width\":1080,\"height\":1920,\"fov\":50}").getAsJsonObject()).brief();
		assertNotNull(portrait);
		ShotChecks.applyFramingWarnings(shot, portrait);

		ShotTools tools = ShotTools.register(new McpRegistry(),
				null, null, null, null, null, new io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig(), null, null, null);
		JsonObject json = tools.planJson(plan, portrait);
		JsonObject serializedShot = json.getAsJsonArray("shots").get(0).getAsJsonObject();
		assertTrue(serializedShot.has("framing"));
		JsonObject framing = serializedShot.getAsJsonObject("framing");
		assertTrue(framing.has("9:16"), "planJson with portrait brief must serialize 9:16 framing: " + framing);
		assertFalse(framing.has("16:9"), "planJson with portrait brief must not fall back to 16:9: " + framing);
		assertTrue(framing.getAsJsonObject("9:16").get("cropped").getAsBoolean());
	}
}
