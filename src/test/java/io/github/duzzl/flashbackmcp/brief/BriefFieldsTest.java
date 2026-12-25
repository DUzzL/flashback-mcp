package io.github.duzzl.flashbackmcp.brief;

import com.google.gson.JsonParser;
import io.github.duzzl.flashbackmcp.project.RenderOptions;
import io.github.duzzl.flashbackmcp.project.RenderView;
import io.github.duzzl.replaycore.brief.Brief;
import io.github.duzzl.replaycore.brief.BriefValidator;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BriefFieldsTest {
	private static BriefValidator.Result validate(String json) {
		return BriefFields.validate(JsonParser.parseString(json).getAsJsonObject());
	}

	private static Brief brief(String json) {
		BriefValidator.Result result = validate(json);
		assertTrue(result.ok(), result.errors()::toString);
		return result.brief();
	}

	@Test
	void flashbackRenderFieldsAreAcceptedAndRemovedFieldsRejected() {
		Brief b = brief("""
				{"preset":"timelapse","render_preset":"default","container":"mp4","codec":"h264","encoder":"libx264",
				 "width":1920,"height":1080,"fps":60,"bitrate_kbps":20000,"audio":false,"fov":80,"brightness":true,
				 "hide":["hud","chat","nametags","particles"]}
				""");
		assertEquals("default", b.renderPreset());
		assertEquals("mp4", b.string("container", null));
		assertEquals("h264", b.string("codec", null));
		assertEquals("libx264", b.string("encoder", null));
		assertEquals(1920, b.width());
		assertEquals(1080, b.height());
		assertEquals(60, b.fps());
		assertEquals(20_000, b.bitrateKbps());
		assertEquals(Boolean.FALSE, b.bool("audio"));
		assertEquals(80, b.fov());
		assertEquals(new RenderView(true), BriefFields.renderView(b));
		assertEquals(new RenderOptions("default", "mp4", "h264", "libx264", 1920, 1080, 60, 20_000, false, false),
				BriefFields.renderOptions(b));

		BriefValidator.Result removed = validate("{\"preset\":\"cinematic\",\"render_distance\":12,\"clouds\":false}");
		assertFalse(removed.ok());
		assertTrue(removed.errors().stream().anyMatch(e -> e.contains("Unknown field 'render_distance'")
				&& e.contains("container") && !e.contains("clouds")), removed.errors().toString());
		assertTrue(removed.errors().stream().anyMatch(e -> e.contains("Unknown field 'clouds'")
				&& e.contains("brightness")), removed.errors().toString());
	}

	@Test
	void renderFieldErrorsCheckBrightnessAudioEvenSizesAndCapabilities() {
		List<String> errors = validate("""
				{"preset":"cinematic","render_preset":"mp4_custom","container":"bad/name","width":1281,"height":721,
				 "fps":300,"bitrate_kbps":0,"audio":true,"brightness":0.5}
				""").errors();
		String all = String.join("\n", errors);
		assertTrue(all.contains("Valid values: default"), all);
		assertTrue(all.contains("container must be 1..64"), all);
		assertTrue(all.contains("width must be an even number"), all);
		assertTrue(all.contains("height must be an even number"), all);
		assertTrue(all.contains("fps must be"), all);
		assertTrue(all.contains("bitrate_kbps must be"), all);
		assertTrue(all.contains("audio export is not enabled"), all);
		assertTrue(all.contains("brightness must be a boolean"), all);

		assertTrue(validate("{\"preset\":\"cinematic\",\"brightness\":false,\"audio\":null}").ok());
		assertNull(BriefFields.renderView(brief("{\"preset\":\"cinematic\"}")).brightness());

		RenderOptions.RenderCapabilities caps = new RenderOptions.RenderCapabilities(
				List.of("mp4"),
				java.util.Map.of("mp4", List.of("h264")),
				java.util.Map.of("h264", List.of("libx264")));
		assertTrue(BriefFields.validate(JsonParser.parseString(
				"{\"preset\":\"cinematic\",\"container\":\"mp4\",\"codec\":\"h264\",\"encoder\":\"libx264\"}").getAsJsonObject(),
				caps).ok());
		BriefValidator.Result mismatch = BriefFields.validate(JsonParser.parseString(
				"{\"preset\":\"cinematic\",\"container\":\"mp4\",\"codec\":\"vp9\"}").getAsJsonObject(), caps);
		assertFalse(mismatch.ok());
		assertTrue(mismatch.errors().getFirst().contains("Valid values: h264"), mismatch.errors().toString());
	}
}
