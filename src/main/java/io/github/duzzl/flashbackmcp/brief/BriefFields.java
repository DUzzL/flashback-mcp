package io.github.duzzl.flashbackmcp.brief;

import com.google.gson.JsonObject;
import io.github.duzzl.flashbackmcp.project.RenderOptions;
import io.github.duzzl.flashbackmcp.project.RenderView;
import io.github.duzzl.replaycore.brief.Brief;
import io.github.duzzl.replaycore.brief.BriefValidator;
import io.github.duzzl.replaycore.brief.FieldChecks;
import io.github.duzzl.replaycore.brief.OutputFields;

import java.util.List;
import java.util.Set;

/**
 * The output settings of a brief that Flashback exports with. Left out, Flashback's last-used export settings apply.
 */
public final class BriefFields implements OutputFields {
	public static final Set<String> HIDE_VALUES = Set.of("hud", "chat", "nametags", "players", "particles");
	private static final List<String> NAMES = List.of(
			"container", "codec", "encoder", "width", "height", "fps", "bitrate_kbps", "audio", "brightness");
	private static final BriefFields OFFLINE = new BriefFields(null);

	private final RenderOptions.RenderCapabilities capabilities;

	private BriefFields(RenderOptions.RenderCapabilities capabilities) {
		this.capabilities = capabilities;
	}

	/** All top-level fields a brief may have. */
	public static Set<String> validFields() {
		return BriefValidator.validFields(OFFLINE);
	}

	/** Validates a brief without asking Flashback which containers, codecs and encoders exist. */
	public static BriefValidator.Result validate(JsonObject input) {
		return BriefValidator.validate(input, OFFLINE);
	}

	/**
	 * Validates a brief, optionally checking {@code container}, {@code codec} and {@code encoder} against Flashback's
	 * runtime capabilities (null = only offline rules).
	 */
	public static BriefValidator.Result validate(JsonObject input, RenderOptions.RenderCapabilities capabilities) {
		return BriefValidator.validate(input, new BriefFields(capabilities));
	}

	@Override
	public List<String> names() {
		return NAMES;
	}

	@Override
	public Set<String> hideValues() {
		return HIDE_VALUES;
	}

	@Override
	public void check(JsonObject brief, List<String> errors) {
		String preset = FieldChecks.optionalString(brief, "render_preset", errors);
		String container = FieldChecks.optionalString(brief, "container", errors);
		String codec = FieldChecks.optionalString(brief, "codec", errors);
		String encoder = FieldChecks.optionalString(brief, "encoder", errors);
		Integer width = FieldChecks.optionalInteger(brief, "width", RenderOptions.MIN_WIDTH, RenderOptions.MAX_WIDTH, errors);
		Integer height = FieldChecks.optionalInteger(brief, "height", RenderOptions.MIN_HEIGHT, RenderOptions.MAX_HEIGHT, errors);
		Integer fps = FieldChecks.optionalInteger(brief, "fps", RenderOptions.MIN_FPS, RenderOptions.MAX_FPS, errors);
		Integer bitrateKbps = FieldChecks.optionalInteger(brief, "bitrate_kbps", RenderOptions.MIN_BITRATE_KBPS,
				RenderOptions.MAX_BITRATE_KBPS, errors);
		Boolean audio = FieldChecks.optionalBoolean(brief, "audio", errors);
		errors.addAll(new RenderOptions(preset, container, codec, encoder, width, height, fps, bitrateKbps, audio, null)
				.validateAll(capabilities));
		FieldChecks.optionalBoolean(brief, "brightness", errors);
	}

	/** The brief's output settings as an export request; settings it leaves out are null. */
	public static RenderOptions renderOptions(Brief brief) {
		return new RenderOptions(brief.renderPreset(), brief.string("container", null), brief.string("codec", null),
				brief.string("encoder", null), brief.width(), brief.height(), brief.fps(), brief.bitrateKbps(), brief.bool("audio"),
				brief.hide().contains("nametags") ? Boolean.FALSE : null);
	}

	/** The brief's view settings; settings it leaves out are null. */
	public static RenderView renderView(Brief brief) {
		return new RenderView(brief.bool("brightness"));
	}
}
