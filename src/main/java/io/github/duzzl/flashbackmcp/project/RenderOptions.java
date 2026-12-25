package io.github.duzzl.flashbackmcp.project;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Export request as given by the model. {@code preset} must be {@code "default"} (Flashback's last-used export
 * settings) or {@code null} (meaning {@code "default"}). Non-null overrides replace individual Flashback settings.
 */
public record RenderOptions(
		String preset,
		String container,
		String codec,
		String encoder,
		Integer width,
		Integer height,
		Integer fps,
		Integer bitrateKbps,
		Boolean audio,
		Boolean renderNameTags) {
	public static final String DEFAULT = "default";
	public static final int MIN_WIDTH = 16;
	public static final int MAX_WIDTH = 7680;
	public static final int MIN_HEIGHT = 16;
	public static final int MAX_HEIGHT = 4320;
	public static final int MIN_FPS = 1;
	public static final int MAX_FPS = 240;
	public static final int MIN_BITRATE_KBPS = 100;
	public static final int MAX_BITRATE_KBPS = 500_000;
	private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

	/**
	 * Runtime export capabilities reported by Flashback: available containers, supported video codecs per container
	 * and working FFmpeg encoders per codec.
	 */
	public record RenderCapabilities(
			List<String> containers,
			Map<String, List<String>> codecsByContainer,
			Map<String, List<String>> encodersByCodec) {
		public RenderCapabilities {
			containers = containers == null ? List.of() : List.copyOf(containers);
			codecsByContainer = copyListMap(codecsByContainer);
			encodersByCodec = copyListMap(encodersByCodec);
		}

		public List<String> codecsFor(String container) {
			return codecsByContainer.getOrDefault(container, List.of());
		}

		public List<String> encodersFor(String codec) {
			return encodersByCodec.getOrDefault(codec, List.of());
		}

		public List<String> allCodecs() {
			Set<String> all = new LinkedHashSet<>();
			codecsByContainer.values().forEach(all::addAll);
			all.addAll(encodersByCodec.keySet());
			return List.copyOf(all);
		}

		public List<String> allEncoders() {
			Set<String> all = new LinkedHashSet<>();
			encodersByCodec.values().forEach(all::addAll);
			return List.copyOf(all);
		}

		private static Map<String, List<String>> copyListMap(Map<String, List<String>> source) {
			if (source == null || source.isEmpty()) {
				return Map.of();
			}
			Map<String, List<String>> copy = new LinkedHashMap<>();
			for (Map.Entry<String, List<String>> entry : source.entrySet()) {
				copy.put(entry.getKey(), entry.getValue() == null ? List.of() : List.copyOf(entry.getValue()));
			}
			return Collections.unmodifiableMap(copy);
		}
	}

	/** @return true if {@code value} is a plain 1..64 character token of letters, digits, {@code _}, {@code -} or {@code .} */
	public static boolean isValidToken(String value) {
		return value != null && TOKEN.matcher(value).matches();
	}

	/** @return null if valid without a running game, otherwise an English explanation */
	public String validate() {
		return firstOrNull(validateAll());
	}

	/**
	 * Validates offline rules and checks {@code container}, {@code codec} and {@code encoder} against Flashback's
	 * runtime capabilities. If {@code capabilities} is null, only offline rules are checked.
	 *
	 * @return null if valid, otherwise an English explanation listing valid values on mismatch
	 */
	public String validate(RenderCapabilities capabilities) {
		return firstOrNull(validateAll(capabilities));
	}

	/** @return all offline validation problems (empty if valid) */
	public List<String> validateAll() {
		List<String> errors = new ArrayList<>();
		if (preset != null && !DEFAULT.equals(preset)) {
			errors.add("Unknown render_preset '" + preset + "'. Valid values: " + DEFAULT);
		}
		checkToken("container", container, errors);
		checkToken("codec", codec, errors);
		checkToken("encoder", encoder, errors);
		if (width != null) {
			if (width < MIN_WIDTH || width > MAX_WIDTH) {
				errors.add("width must be an integer from " + MIN_WIDTH + " to " + MAX_WIDTH);
			} else if (width % 2 != 0) {
				errors.add("width must be an even number (Flashback requires even dimensions >= " + MIN_WIDTH + ")");
			}
		}
		if (height != null) {
			if (height < MIN_HEIGHT || height > MAX_HEIGHT) {
				errors.add("height must be an integer from " + MIN_HEIGHT + " to " + MAX_HEIGHT);
			} else if (height % 2 != 0) {
				errors.add("height must be an even number (Flashback requires even dimensions >= " + MIN_HEIGHT + ")");
			}
		}
		if (fps != null && (fps < MIN_FPS || fps > MAX_FPS)) {
			errors.add("fps must be an integer from " + MIN_FPS + " to " + MAX_FPS);
		}
		if (bitrateKbps != null && (bitrateKbps < MIN_BITRATE_KBPS || bitrateKbps > MAX_BITRATE_KBPS)) {
			errors.add("bitrate_kbps must be an integer from " + MIN_BITRATE_KBPS + " to " + MAX_BITRATE_KBPS);
		}
		if (Boolean.TRUE.equals(audio)) {
			errors.add("audio export is not enabled yet (set audio to false or omit it)");
		}
		return List.copyOf(errors);
	}

	/** @return all offline and runtime capability validation problems (empty if valid) */
	public List<String> validateAll(RenderCapabilities capabilities) {
		List<String> errors = new ArrayList<>(validateAll());
		if (capabilities == null) {
			return List.copyOf(errors);
		}
		boolean containerValid = false;
		if (container != null && isValidToken(container)) {
			if (capabilities.containers().contains(container)) {
				containerValid = true;
			} else if (capabilities.containers().isEmpty()) {
				errors.add("No export containers are available in Flashback");
			} else {
				errors.add("Unknown container '" + container + "'. Valid values: " + String.join(", ", capabilities.containers()));
			}
		}
		boolean codecValid = false;
		if (codec != null && isValidToken(codec)) {
			if (container != null) {
				if (containerValid) {
					List<String> validCodecs = capabilities.codecsFor(container);
					if (validCodecs.contains(codec)) {
						codecValid = true;
					} else if (validCodecs.isEmpty()) {
						errors.add("Container '" + container + "' has no supported video codecs");
					} else {
						errors.add("Codec '" + codec + "' is not supported for container '" + container
								+ "'. Valid values: " + String.join(", ", validCodecs));
					}
				}
			} else {
				List<String> validCodecs = capabilities.allCodecs();
				if (validCodecs.contains(codec)) {
					codecValid = true;
				} else if (validCodecs.isEmpty()) {
					errors.add("No export video codecs are available in Flashback");
				} else {
					errors.add("Unknown codec '" + codec + "'. Valid values: " + String.join(", ", validCodecs));
				}
			}
		}
		if (encoder != null && isValidToken(encoder)) {
			if (codec != null) {
				if (codecValid) {
					List<String> validEncoders = capabilities.encodersFor(codec);
					if (!validEncoders.contains(encoder)) {
						if (validEncoders.isEmpty()) {
							errors.add("Codec '" + codec + "' has no available encoders");
						} else {
							errors.add("Encoder '" + encoder + "' is not supported for codec '" + codec
									+ "'. Valid values: " + String.join(", ", validEncoders));
						}
					}
				}
			} else if (container != null) {
				if (containerValid) {
					Set<String> validEncoders = new LinkedHashSet<>();
					for (String supportedCodec : capabilities.codecsFor(container)) {
						validEncoders.addAll(capabilities.encodersFor(supportedCodec));
					}
					if (!validEncoders.contains(encoder)) {
						if (validEncoders.isEmpty()) {
							errors.add("Container '" + container + "' has no available encoders");
						} else {
							errors.add("Encoder '" + encoder + "' is not supported for container '" + container
									+ "'. Valid values: " + String.join(", ", validEncoders));
						}
					}
				}
			} else {
				List<String> validEncoders = capabilities.allEncoders();
				if (!validEncoders.contains(encoder)) {
					if (validEncoders.isEmpty()) {
						errors.add("No export encoders are available in Flashback");
					} else {
						errors.add("Unknown encoder '" + encoder + "'. Valid values: " + String.join(", ", validEncoders));
					}
				}
			}
		}
		return List.copyOf(errors);
	}

	public String presetOrDefault() {
		return preset == null ? DEFAULT : preset;
	}

	private static void checkToken(String field, String value, List<String> errors) {
		if (value != null && !isValidToken(value)) {
			errors.add(field + " must be 1..64 characters of letters, digits, '_', '-' or '.'");
		}
	}

	private static String firstOrNull(List<String> errors) {
		return errors.isEmpty() ? null : errors.getFirst();
	}
}
