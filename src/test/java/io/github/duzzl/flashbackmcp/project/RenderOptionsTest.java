package io.github.duzzl.flashbackmcp.project;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RenderOptionsTest {
	private static RenderOptions.RenderCapabilities sampleCapabilities() {
		Map<String, List<String>> codecs = new LinkedHashMap<>();
		codecs.put("mp4", List.of("h264", "h265", "av1"));
		codecs.put("webm", List.of("vp9"));
		codecs.put("png_sequence", List.of("png"));

		Map<String, List<String>> encoders = new LinkedHashMap<>();
		encoders.put("h264", List.of("h264_videotoolbox", "libx264"));
		encoders.put("h265", List.of("hevc_videotoolbox", "libx265"));
		encoders.put("av1", List.of("libsvtav1"));
		encoders.put("vp9", List.of("libvpx-vp9"));
		encoders.put("png", List.of("png"));

		return new RenderOptions.RenderCapabilities(List.of("mp4", "webm", "png_sequence"), codecs, encoders);
	}

	private static RenderOptions defaults() {
		return new RenderOptions(null, null, null, null, null, null, null, null, null, null);
	}

	@Test
	void defaultAndNullPresetAreValid() {
		assertNull(defaults().validate());
		assertEquals("default", defaults().presetOrDefault());
		RenderOptions explicit = new RenderOptions("default", "mp4", "h264", "libx264", 1920, 1080, 60, 20_000, false, false);
		assertNull(explicit.validate());
		assertEquals("default", explicit.presetOrDefault());
	}

	@Test
	void nonDefaultPresetsAreRejected() {
		for (String bad : List.of("mp4_custom", "png", "blend", "youtube", "DEFAULT", "")) {
			String error = new RenderOptions(bad, null, null, null, null, null, null, null, null, null).validate();
			assertNotNull(error, bad);
			assertTrue(error.contains("Valid values: default"), bad + " -> " + error);
		}
	}

	@Test
	void dimensionsMustBeEvenAndWithinBounds() {
		assertNull(new RenderOptions("default", null, null, null, 16, 16, null, null, null, null).validate());
		assertNull(new RenderOptions("default", null, null, null, 7680, 4320, null, null, null, null).validate());

		for (int badWidth : List.of(-16, 0, 14, 15, 7682)) {
			String error = new RenderOptions("default", null, null, null, badWidth, 1080, null, null, null, null).validate();
			assertNotNull(error, "width=" + badWidth);
			assertTrue(error.contains("width") && error.contains("16") && error.contains("7680"), error);
		}
		for (int badHeight : List.of(-16, 0, 14, 15, 4322)) {
			String error = new RenderOptions("default", null, null, null, 1920, badHeight, null, null, null, null).validate();
			assertNotNull(error, "height=" + badHeight);
			assertTrue(error.contains("height") && error.contains("16") && error.contains("4320"), error);
		}
		String oddWidth = new RenderOptions("default", "png_sequence", "png", "png", 1281, 720, null, null, null, null).validate();
		assertNotNull(oddWidth, "Flashback forces even dimensions for all exports");
		assertTrue(oddWidth.contains("width") && oddWidth.contains("even"), oddWidth);

		String oddHeight = new RenderOptions("default", null, null, null, 1280, 721, null, null, null, null).validate();
		assertNotNull(oddHeight);
		assertTrue(oddHeight.contains("height") && oddHeight.contains("even"), oddHeight);
	}

	@Test
	void fpsAndBitrateBoundsAreChecked() {
		assertNull(new RenderOptions("default", null, null, null, null, null, 1, 100, null, null).validate());
		assertNull(new RenderOptions("default", null, null, null, null, null, 240, 500_000, null, null).validate());

		for (int badFps : List.of(-1, 0, 241)) {
			String error = new RenderOptions("default", null, null, null, null, null, badFps, null, null, null).validate();
			assertNotNull(error, "fps=" + badFps);
			assertTrue(error.contains("fps") && error.contains("240"), error);
		}
		for (int badBitrate : List.of(-100, 0, 99, 500_001)) {
			String error = new RenderOptions("default", null, null, null, null, null, null, badBitrate, null, null).validate();
			assertNotNull(error, "bitrate=" + badBitrate);
			assertTrue(error.contains("bitrate_kbps"), error);
		}
	}

	@Test
	void containerCodecAndEncoderMustBePlainTokens() {
		String maxLen = "a".repeat(64);
		assertNull(new RenderOptions("default", maxLen, "H.264_main-1", "libvpx-vp9", null, null, null, null, null, null).validate());
		assertTrue(RenderOptions.isValidToken("h264_videotoolbox"));

		for (String bad : List.of("", "a".repeat(65), "mp4 ", "h 264", "../mp4", "mp4\\n", "mp4\n", "mp4;rm", "h264/nvenc")) {
			assertFalse(RenderOptions.isValidToken(bad), bad);
			assertNotNull(new RenderOptions("default", bad, null, null, null, null, null, null, null, null).validate(), "container=" + bad);
			assertNotNull(new RenderOptions("default", null, bad, null, null, null, null, null, null, null).validate(), "codec=" + bad);
			assertNotNull(new RenderOptions("default", null, null, bad, null, null, null, null, null, null).validate(), "encoder=" + bad);
		}
	}

	@Test
	void audioTrueIsRejectedWhileFalseAndNullAreAllowed() {
		assertNull(new RenderOptions("default", null, null, null, null, null, null, null, null, true).validate());
		assertNull(new RenderOptions("default", null, null, null, null, null, null, null, false, false).validate());
		String error = new RenderOptions("default", null, null, null, null, null, null, null, true, null).validate();
		assertNotNull(error);
		assertTrue(error.contains("audio export is not enabled"), error);
	}

	@Test
	void runtimeCapabilitiesValidateValidAndInvalidCombinations() {
		RenderOptions.RenderCapabilities caps = sampleCapabilities();

		// Valid full and partial overrides
		assertNull(defaults().validate(caps));
		assertNull(new RenderOptions("default", "mp4", "h264", "h264_videotoolbox", 1920, 1080, 60, 20_000, false, null).validate(caps));
		assertNull(new RenderOptions("default", null, "vp9", "libvpx-vp9", null, null, null, null, null, null).validate(caps));
		assertNull(new RenderOptions("default", "webm", null, "libvpx-vp9", null, null, null, null, null, null).validate(caps));
		assertNull(new RenderOptions("default", null, null, "libx264", null, null, null, null, null, null).validate(caps));

		// Unknown container lists valid containers
		String badContainer = new RenderOptions("default", "avi", "h264", "libx264", null, null, null, null, null, null).validate(caps);
		assertNotNull(badContainer);
		assertTrue(badContainer.contains("Unknown container 'avi'") && badContainer.contains("mp4, webm, png_sequence"), badContainer);
		assertEquals(1, new RenderOptions("default", "avi", "h264", "libx264", null, null, null, null, null, null).validateAll(caps).size(),
				"invalid container does not emit redundant codec/encoder mismatch errors");

		// Unsupported codec for chosen container lists valid codecs for that container
		String badCodecForContainer = new RenderOptions("default", "mp4", "vp9", "libvpx-vp9", null, null, null, null, null, null).validate(caps);
		assertNotNull(badCodecForContainer);
		assertTrue(badCodecForContainer.contains("Codec 'vp9'") && badCodecForContainer.contains("container 'mp4'")
				&& badCodecForContainer.contains("h264, h265, av1"), badCodecForContainer);

		// Unknown codec without container lists all valid codecs
		String badCodec = new RenderOptions("default", null, "mpeg2", null, null, null, null, null, null, null).validate(caps);
		assertNotNull(badCodec);
		assertTrue(badCodec.contains("Unknown codec 'mpeg2'") && badCodec.contains("h264") && badCodec.contains("vp9"), badCodec);

		// Unsupported encoder for chosen codec lists valid encoders for that codec
		String badEncoderForCodec = new RenderOptions("default", "mp4", "h264", "libx265", null, null, null, null, null, null).validate(caps);
		assertNotNull(badEncoderForCodec);
		assertTrue(badEncoderForCodec.contains("Encoder 'libx265'") && badEncoderForCodec.contains("codec 'h264'")
				&& badEncoderForCodec.contains("h264_videotoolbox, libx264"), badEncoderForCodec);

		// Encoder incompatible with container (when codec is omitted) lists container's encoders
		String badEncoderForContainer = new RenderOptions("default", "webm", null, "libx264", null, null, null, null, null, null).validate(caps);
		assertNotNull(badEncoderForContainer);
		assertTrue(badEncoderForContainer.contains("Encoder 'libx264'") && badEncoderForContainer.contains("container 'webm'")
				&& badEncoderForContainer.contains("libvpx-vp9"), badEncoderForContainer);

		// Unknown encoder alone lists all encoders
		String badEncoder = new RenderOptions("default", null, null, "h264_nvenc", null, null, null, null, null, null).validate(caps);
		assertNotNull(badEncoder);
		assertTrue(badEncoder.contains("Unknown encoder 'h264_nvenc'") && badEncoder.contains("h264_videotoolbox"), badEncoder);

		// Invalid token is not reported twice when capabilities are given
		List<String> invalidTokenErrors = new RenderOptions("default", "bad/container", null, null, null, null, null, null, null, null)
				.validateAll(caps);
		assertEquals(1, invalidTokenErrors.size(), invalidTokenErrors.toString());

		// Null capabilities falls back to offline checks only
		assertNull(new RenderOptions("default", "avi", null, null, null, null, null, null, null, null).validate(null));

		// Empty capabilities fail cleanly
		RenderOptions.RenderCapabilities empty = new RenderOptions.RenderCapabilities(List.of(), Map.of(), Map.of());
		assertTrue(new RenderOptions("default", "mp4", null, null, null, null, null, null, null, null).validate(empty)
				.contains("No export containers"));
	}

	@Test
	void renderCapabilitiesCopiesInputsDefensively() {
		List<String> containers = new ArrayList<>(List.of("mp4"));
		List<String> mp4Codecs = new ArrayList<>(List.of("h264"));
		Map<String, List<String>> codecsByContainer = new LinkedHashMap<>();
		codecsByContainer.put("mp4", mp4Codecs);
		Map<String, List<String>> encodersByCodec = new LinkedHashMap<>();
		encodersByCodec.put("h264", new ArrayList<>(List.of("libx264")));

		RenderOptions.RenderCapabilities caps = new RenderOptions.RenderCapabilities(containers, codecsByContainer, encodersByCodec);
		containers.add("mkv");
		mp4Codecs.add("av1");
		codecsByContainer.put("mkv", List.of("h264"));

		assertEquals(List.of("mp4"), caps.containers());
		assertEquals(List.of("h264"), caps.codecsFor("mp4"));
		assertEquals(List.of(), caps.codecsFor("mkv"));
	}

	@Test
	void renderViewHandlesBooleanBrightnessAndDefaults() {
		assertNull(RenderView.DEFAULT.brightness());
		assertEquals(new RenderView(true), RenderView.from(JsonParser.parseString("{\"brightness\":true}").getAsJsonObject()));
		assertEquals(new RenderView(false), RenderView.from(JsonParser.parseString("{\"brightness\":false}").getAsJsonObject()));
		assertEquals(RenderView.DEFAULT, RenderView.from(JsonParser.parseString("{\"brightness\":null}").getAsJsonObject()));
		assertEquals(RenderView.DEFAULT, RenderView.from(JsonParser.parseString("{}").getAsJsonObject()));

		assertEquals(new RenderView(true), RenderView.DEFAULT.over(new RenderView(true)));
		assertEquals(new RenderView(false), new RenderView(false).over(new RenderView(true)));
	}
}
