package io.github.duzzl.flashbackmcp.integration;

import com.moulberry.flashback.Flashback;
import com.moulberry.flashback.combo_options.ExportProjection;
import com.moulberry.flashback.combo_options.VideoCodec;
import com.moulberry.flashback.combo_options.VideoContainer;
import com.moulberry.flashback.configuration.FlashbackConfigV1;
import com.moulberry.flashback.configuration.ForceDefaultExportSettings;
import com.moulberry.flashback.exporting.EncoderQuirks;
import com.moulberry.flashback.exporting.ExportJob;
import com.moulberry.flashback.exporting.ExportJobQueue;
import com.moulberry.flashback.exporting.ExportSettings;
import com.moulberry.flashback.exporting.PixelFormatHelper;
import com.moulberry.flashback.state.EditorState;
import io.github.duzzl.flashbackmcp.project.RenderOptions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avformat.AVOutputFormat;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.ffmpeg.avutil.AVRational;
import org.bytedeco.ffmpeg.global.avcodec;
import org.bytedeco.ffmpeg.global.avformat;
import org.bytedeco.ffmpeg.global.avutil;
import org.bytedeco.javacpp.Pointer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Video export through Flashback's own export job.
 *
 * <p>An export blocks the render thread until the file is written and drains Minecraft's task queue between frames,
 * so nothing may touch game state while {@link FlashbackBridge#isExporting()} holds. Uncaught exceptions inside the
 * export crash the client, so everything is validated and encoder-probed before the job is assigned.
 */
public final class ExportBridge {
	private static final Logger LOGGER = LoggerFactory.getLogger("Flashback MCP");
	/** FFmpeg image2 pattern for image sequences. */
	static final String SEQUENCE_PATTERN = "%04d";
	private static final int MAX_PROBE_CACHE = 256;
	private static final int MAX_BITRATE_BPS = 288_000_000;
	private static final int MAX_SVTAV1_BITRATE_BPS = 100_000_000;
	private static final int UNSUPPORTED_PIX_FMT_179 = 179;
	private static final int UNSUPPORTED_PIX_FMT_190 = 190;

	/** Export settings after the default preset and the overrides were combined and checked. */
	public record Resolved(String container, String codec, String encoder, int width, int height, int fps,
						   int bitrateBps, boolean ssaa, boolean imageSequence, String extension) {
	}

	private record ProbeKey(String container, String extension, String codec, String encoder,
							int width, int height, int fps, int bitrateBps) {
	}

	@FunctionalInterface
	interface EncoderProbe {
		/** Returns null if the encoder opens cleanly with these settings, or a human-readable error message. */
		String probe(String container, String extension, String codec, String encoder,
					 int width, int height, int fps, int bitrateBps);
	}

	static final long CLEANUP_POLL_FAST_MS = 100L;
	static final long CLEANUP_POLL_SLOW_MS = 1_000L;
	static final int CLEANUP_FAST_POLLS = 600;
	private static final long INTERRUPT_WAIT_MS = 2_000L;
	/**
	 * How long to wait for {@link #capabilities} and {@link #resolve} on the client thread. The first call opens every
	 * encoder once, which can take well over 10 s; later calls answer from the cached result.
	 */
	public static final Duration CAPABILITIES_TIMEOUT = Duration.ofMinutes(1);

	private final FlashbackBridge bridge;
	private final EncoderProbe encoderProbe;
	private final Map<ProbeKey, String> probeCache = Collections.synchronizedMap(
			new LinkedHashMap<>(MAX_PROBE_CACHE, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<ProbeKey, String> eldest) {
					return size() > MAX_PROBE_CACHE;
				}
			});
	private volatile RenderOptions.RenderCapabilities capabilities;

	/** Jobs whose cancellation was requested; read by the optional cancel mixin. */
	private static final Set<ExportJob> CANCELLED = ConcurrentHashMap.newKeySet();
	private static final LiveLookGuard LIVE_LOOK = new LiveLookGuard();
	private static final ScheduledExecutorService CLEANUP_SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread thread = new Thread(r, "Flashback MCP Export Cleanup");
		thread.setDaemon(true);
		return thread;
	});

	public ExportBridge(FlashbackBridge bridge) {
		this(bridge, ExportBridge::probeWithFfmpeg);
	}

	ExportBridge(FlashbackBridge bridge, EncoderProbe encoderProbe) {
		this.bridge = bridge;
		this.encoderProbe = encoderProbe;
	}

	public static String id(Enum<?> value) {
		return value.name().toLowerCase(Locale.ROOT);
	}

	/**
	 * Client thread. Containers, codecs and encoders Flashback reports as working. Flashback fills these lists lazily
	 * by test-opening encoders, so they are read once, from the render thread.
	 */
	public synchronized RenderOptions.RenderCapabilities capabilities() {
		if (capabilities == null) {
			List<String> containers = new ArrayList<>();
			Map<String, List<String>> codecs = new LinkedHashMap<>();
			Map<String, List<String>> encoders = new LinkedHashMap<>();
			for (VideoContainer container : VideoContainer.findSupportedContainers(false)) {
				List<String> list = new ArrayList<>();
				for (VideoCodec codec : container.getSupportedVideoCodecs(false)) {
					list.add(id(codec));
					encoders.computeIfAbsent(id(codec), key -> Arrays.asList(codec.getEncoders()));
				}
				if (!list.isEmpty()) {
					containers.add(id(container));
					codecs.put(id(container), list);
				}
			}
			capabilities = new RenderOptions.RenderCapabilities(containers, codecs, encoders);
		}
		return capabilities;
	}

	/**
	 * Client thread. The "default" preset (Flashback's last-used export settings, completed as its export window
	 * completes them) with the given overrides. Probes the exact encoder, size, fps and bitrate combination via FFmpeg
	 * before returning so unsupported settings fail cleanly instead of crashing inside Flashback's export job.
	 */
	public Resolved resolve(RenderOptions options) throws FlashbackBridge.BridgeException {
		RenderOptions.RenderCapabilities caps = capabilities();
		String problem = options.validate(caps);
		if (problem != null) {
			throw new FlashbackBridge.BridgeException(problem);
		}
		FlashbackConfigV1 config = Flashback.getConfig();
		if (config == null) {
			throw new FlashbackBridge.BridgeException("Flashback has not finished starting.");
		}
		FlashbackConfigV1.SubcategoryInternalExport last = config.internalExport;
		ForceDefaultExportSettings force = config.forceDefaultExportSettings;

		int[] resolution = force != null && force.resolution != null ? force.resolution : last.resolution;
		float[] framerate = force != null && force.framerate != null ? force.framerate : last.framerate;
		VideoContainer lastContainer = force != null && force.container != null ? force.container : last.container;
		VideoCodec lastCodec = force != null && force.videoCodec != null ? force.videoCodec : last.videoCodec;
		String lastEncoder = force != null && force.selectedVideoEncoder != null ? force.selectedVideoEncoder : last.selectedVideoEncoder;
		boolean maxBitrate = force != null && force.useMaximumBitrate != null ? force.useMaximumBitrate : last.useMaximumBitrate;
		boolean ssaa = force != null && force.ssaa != null ? force.ssaa : last.ssaa;

		String container = options.container() != null ? options.container()
				: lastContainer != null && caps.containers().contains(id(lastContainer)) ? id(lastContainer)
				: caps.containers().isEmpty() ? null : caps.containers().getFirst();
		if (container == null) {
			throw new FlashbackBridge.BridgeException("Flashback reports no working export container.");
		}
		List<String> codecs = caps.codecsFor(container);
		String codec = options.codec() != null ? options.codec()
				: lastCodec != null && codecs.contains(id(lastCodec)) ? id(lastCodec) : codecs.getFirst();
		if (!codecs.contains(codec)) {
			throw new FlashbackBridge.BridgeException("Codec '" + codec + "' is not supported for container '" + container
					+ "'. Valid values: " + String.join(", ", codecs));
		}
		List<String> encoders = caps.encodersFor(codec);
		if (encoders.isEmpty()) {
			throw new FlashbackBridge.BridgeException("Codec '" + codec + "' has no working encoder.");
		}
		String encoder = options.encoder() != null ? options.encoder()
				: lastEncoder != null && encoders.contains(lastEncoder) ? lastEncoder : encoders.getFirst();
		if (!encoders.contains(encoder)) {
			throw new FlashbackBridge.BridgeException("Encoder '" + encoder + "' is not supported for codec '" + codec
					+ "'. Valid values: " + String.join(", ", encoders));
		}

		int width = options.width() != null ? options.width() : evenAtLeast16(resolution != null && resolution.length == 2 ? resolution[0] : 1920);
		int height = options.height() != null ? options.height() : evenAtLeast16(resolution != null && resolution.length == 2 ? resolution[1] : 1080);
		int fps = options.fps() != null ? options.fps()
				: Math.max(1, Math.round(framerate != null && framerate.length == 1 ? framerate[0] : 60));
		String boundsError = validateDimensionsAndFps(encoder, width, height, fps,
				EncoderQuirks.minimumFrameSize(encoder),
				EncoderQuirks.maximumFrameSize(encoder),
				EncoderQuirks.maximumFrameArea(encoder));
		if (boundsError != null) {
			throw new FlashbackBridge.BridgeException(boundsError);
		}
		int bitrate = options.bitrateKbps() != null ? options.bitrateKbps() * 1000 : maxBitrate ? 0 : 20_000_000;
		VideoContainer flashbackContainer = VideoContainer.valueOf(container.toUpperCase(Locale.ROOT));
		String extension = flashbackContainer.extension();
		probeOrThrow(container, extension, codec, encoder, width, height, fps, bitrate);
		return new Resolved(container, codec, encoder, width, height, fps, bitrate, ssaa,
				flashbackContainer.isImageSequence(), extension);
	}

	static String validateDimensionsAndFps(String encoder, int width, int height, int fps,
										   int minSize, int maxSize, long maxArea) {
		if (width < RenderOptions.MIN_WIDTH || width > RenderOptions.MAX_WIDTH
				|| height < RenderOptions.MIN_HEIGHT || height > RenderOptions.MAX_HEIGHT) {
			return "Frame size " + width + "x" + height + " is outside "
					+ RenderOptions.MIN_WIDTH + "x" + RenderOptions.MIN_HEIGHT + "-"
					+ RenderOptions.MAX_WIDTH + "x" + RenderOptions.MAX_HEIGHT + ".";
		}
		if (width % 2 != 0 || height % 2 != 0) {
			return "Frame dimensions must be even numbers; got " + width + "x" + height + ".";
		}
		if (fps < RenderOptions.MIN_FPS || fps > RenderOptions.MAX_FPS) {
			return "Frame rate " + fps + " fps is outside "
					+ RenderOptions.MIN_FPS + "-" + RenderOptions.MAX_FPS + " fps.";
		}
		if (width < minSize || height < minSize || width > maxSize || height > maxSize || (long) width * height > maxArea) {
			return "Encoder '" + encoder + "' supports " + minSize + "-" + maxSize
					+ " pixels per side and at most " + maxArea + " pixels; " + width + "x" + height + " is outside that.";
		}
		return null;
	}

	static int effectiveBitrate(String encoder, int requestedBitrateBps, int bufferSize, int fps) {
		if (bufferSize <= 0 || fps <= 0) {
			return -1;
		}
		int maxBitrate = (int) Math.min(MAX_BITRATE_BPS, 4096.0 + (long) bufferSize * 8L * fps);
		if ("libsvtav1".equals(encoder)) {
			maxBitrate = Math.min(MAX_SVTAV1_BITRATE_BPS, maxBitrate);
		}
		return requestedBitrateBps <= 0 ? maxBitrate : Math.min(requestedBitrateBps, maxBitrate);
	}

	static int gopSizeForFps(int fps) {
		return (int) Math.max(20.0, Math.min(240.0, Math.ceil(fps * 2.0)));
	}

	/**
	 * Validates encoder bounds and probes the FFmpeg encoder with {@code settings}. Call this off the render thread
	 * before dispatching {@link #start} so slow native encoder initialization never stalls game ticks.
	 */
	public void probe(Resolved settings) throws FlashbackBridge.BridgeException {
		String boundsError = validateDimensionsAndFps(settings.encoder(), settings.width(), settings.height(), settings.fps(),
				EncoderQuirks.minimumFrameSize(settings.encoder()),
				EncoderQuirks.maximumFrameSize(settings.encoder()),
				EncoderQuirks.maximumFrameArea(settings.encoder()));
		if (boundsError != null) {
			throw new FlashbackBridge.BridgeException(boundsError);
		}
		probeOrThrow(settings.container(), settings.extension(), settings.codec(), settings.encoder(),
				settings.width(), settings.height(), settings.fps(), settings.bitrateBps());
	}

	private RenderOptions.RenderCapabilities ensureCapabilities() throws Exception {
		RenderOptions.RenderCapabilities cached = capabilities;
		if (cached != null) {
			return cached;
		}
		return ClientThread.call(this::capabilities, CAPABILITIES_TIMEOUT);
	}

	static String probeFilename(String extension) {
		return "probe." + extension;
	}

	static int probeProfileForCodec(int codecId) {
		return codecId == avcodec.AV_CODEC_ID_H264 ? avcodec.AV_PROFILE_H264_CONSTRAINED_BASELINE : -1;
	}

	private void probeOrThrow(String container, String extension, String codec, String encoder,
							  int width, int height, int fps, int bitrateBps) throws FlashbackBridge.BridgeException {
		String error = probeCached(container, extension, codec, encoder, width, height, fps, bitrateBps);
		if (error != null) {
			throw new FlashbackBridge.BridgeException(error);
		}
	}

	String probeCached(String container, String extension, String codec, String encoder,
					   int width, int height, int fps, int bitrateBps) {
		ProbeKey key = new ProbeKey(container, extension, codec, encoder, width, height, fps, bitrateBps);
		String cached = probeCache.get(key);
		if (cached != null) {
			return cached.isEmpty() ? null : cached;
		}
		String error = encoderProbe.probe(container, extension, codec, encoder, width, height, fps, bitrateBps);
		probeCache.put(key, error == null ? "" : error);
		return error;
	}

	/**
	 * Opens and immediately closes an FFmpeg codec context with the same parameters Flashback's
	 * {@code AsyncFFmpegVideoWriter.tryStart} uses, catching unsupported encoder/size/fps combinations before export.
	 */
	private static String probeWithFfmpeg(String container, String extension, String codec, String encoder,
										  int width, int height, int fps, int bitrateBps) {
		AVCodec avCodec = null;
		AVCodecContext ctx = null;
		AVDictionary dict = null;
		try {
			avCodec = avcodec.avcodec_find_encoder_by_name(encoder);
			if (avCodec == null || avCodec.isNull()) {
				return "Encoder '" + encoder + "' was not found by FFmpeg.";
			}
			ctx = avcodec.avcodec_alloc_context3(avCodec);
			if (ctx == null || ctx.isNull()) {
				return "Could not allocate FFmpeg context for encoder '" + encoder + "'.";
			}
			dict = new AVDictionary((Pointer) null);
			int pixFmt = PixelFormatHelper.getBestPixelFormat(encoder, avutil.AV_PIX_FMT_RGBA, false);
			if (pixFmt < 0 || pixFmt == UNSUPPORTED_PIX_FMT_179 || pixFmt == UNSUPPORTED_PIX_FMT_190) {
				return "Encoder '" + encoder + "' has no supported pixel format for export.";
			}
			int bufSize = avutil.av_image_get_buffer_size(pixFmt, width, height, 1);
			int effectiveBitrate = effectiveBitrate(encoder, bitrateBps, bufSize, fps);
			if (effectiveBitrate <= 0) {
				return "Invalid frame buffer size for encoder '" + encoder + "' at " + width + "x" + height + ".";
			}
			ctx.codec_id(avCodec.id());
			ctx.codec_type(0);
			ctx.width(width);
			ctx.height(height);
			ctx.pix_fmt(pixFmt);
			ctx.bit_rate(effectiveBitrate);
			ctx.gop_size(gopSizeForFps(fps));
			int profile = probeProfileForCodec(avCodec.id());
			if (profile >= 0) {
				ctx.profile(profile);
			}

			AVRational frameRate = avutil.av_d2q(fps, 1_001_000);
			AVRational supportedRates = avCodec.supported_framerates();
			if (supportedRates != null && !supportedRates.isNull()) {
				int nearest = avutil.av_find_nearest_q_idx(frameRate, supportedRates);
				if (nearest >= 0) {
					frameRate = supportedRates.position(nearest);
				}
			}
			if (frameRate.num() <= 0 || frameRate.den() <= 0) {
				return "Invalid frame rate for encoder '" + encoder + "' at " + fps + " fps.";
			}
			ctx.time_base(avutil.av_inv_q(frameRate));

			AVOutputFormat format = avformat.av_guess_format(extension, probeFilename(extension), null);
			if (format != null && !format.isNull() && (format.flags() & avformat.AVFMT_GLOBALHEADER) != 0) {
				ctx.flags(ctx.flags() | avcodec.AV_CODEC_FLAG_GLOBAL_HEADER);
			}
			if ((avCodec.capabilities() & avcodec.AV_CODEC_CAP_EXPERIMENTAL) != 0) {
				ctx.strict_std_compliance(avcodec.FF_COMPLIANCE_EXPERIMENTAL);
			}
			if ("exr".equals(encoder)) {
				avutil.av_dict_set(dict, "compression", "zip1", 0);
			}
			if (bitrateBps == 0) {
				if (encoder.endsWith("_nvenc")) {
					avutil.av_dict_set(dict, "preset", "p7", 0);
				} else if (encoder.endsWith("_amf")) {
					avutil.av_dict_set(dict, "quality", "quality", 0);
				} else if ("libx264".equals(encoder)) {
					avutil.av_dict_set(dict, "preset", "slower", 0);
				}
			}
			int err = avcodec.avcodec_open2(ctx, avCodec, dict);
			if (err < 0) {
				return "Encoder '" + encoder + "' rejected " + width + "x" + height + " at " + fps
						+ " fps (" + formatAvError(err) + ").";
			}
			return null;
		} catch (Throwable t) {
			return "Could not probe encoder '" + encoder + "' at " + width + "x" + height + " " + fps + " fps: "
					+ (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
		} finally {
			if (ctx != null && !ctx.isNull()) {
				avcodec.avcodec_free_context(ctx);
				ctx.close();
			}
			if (dict != null) {
				avutil.av_dict_free(dict);
			}
			if (avCodec != null && !avCodec.isNull()) {
				avCodec.close();
			}
		}
	}

	private static String formatAvError(int err) {
		byte[] buf = new byte[128];
		if (avutil.av_strerror(err, buf, buf.length) == 0) {
			int len = 0;
			while (len < buf.length && buf[len] != 0) {
				len++;
			}
			if (len > 0) {
				return new String(buf, 0, len, StandardCharsets.UTF_8);
			}
		}
		return "FFmpeg error " + err;
	}

	private static int evenAtLeast16(int value) {
		int clamped = Math.max(16, value);
		return clamped % 2 == 0 ? clamped : clamped + 1;
	}

	/**
	 * Tracks live time-of-day and night-vision overrides applied on the client thread while an export starts.
	 * Uses a generation counter so a stale deferred restore from an older export cannot overwrite a newer export's
	 * state, and refuses to mutate visuals while any export is active.
	 */
	static final class LiveLookGuard {
		interface VisualsTarget {
			long timeOfDay();

			boolean nightVision();

			void apply(long timeOfDay, boolean nightVision);
		}

		private long generation;
		private long activeGeneration;
		private VisualsTarget activeTarget;
		private long savedTimeOfDay;
		private boolean savedNightVision;

		/**
		 * Client thread, when no export is running. Restores any un-restored override from an earlier export back
		 * to the true original baseline so subsequent snapshots and baselines do not inherit leaked values.
		 */
		synchronized void flushPending(Runnable onRestore) {
			if (activeTarget != null) {
				activeTarget.apply(savedTimeOfDay, savedNightVision);
				activeTarget = null;
				activeGeneration = 0;
				if (onRestore != null) {
					onRestore.run();
				}
			}
		}

		/**
		 * Client thread, when no export is running. Flushes any pending override from an earlier export, then
		 * captures the baseline and applies {@code fixedTimeOfDay}/{@code brightness} if present, returning the
		 * generation token (or 0 if no live override was applied).
		 */
		synchronized long begin(VisualsTarget target, Long fixedTimeOfDay, Boolean brightness, Runnable onRestore) {
			flushPending(onRestore);
			if (fixedTimeOfDay == null && brightness == null) {
				return 0;
			}
			savedTimeOfDay = target.timeOfDay();
			savedNightVision = target.nightVision();
			long newTime = fixedTimeOfDay != null ? fixedTimeOfDay : savedTimeOfDay;
			boolean newNv = brightness != null ? brightness : savedNightVision;
			target.apply(newTime, newNv);
			activeTarget = target;
			activeGeneration = ++generation;
			return activeGeneration;
		}

		/** Client thread. Reverts the override for {@code token} if starting the export failed before handoff. */
		synchronized void rollback(long token, Runnable onRestore) {
			if (token == 0 || activeTarget == null || activeGeneration != token) {
				return;
			}
			activeTarget.apply(savedTimeOfDay, savedNightVision);
			activeTarget = null;
			activeGeneration = 0;
			if (onRestore != null) {
				onRestore.run();
			}
		}

		/**
		 * Client thread. Restores the override for {@code token} if it is still the active generation and no export
		 * is active. Returns {@code true} when done (restored, or already superseded by a newer generation), or
		 * {@code false} if an export is active and the caller must re-defer.
		 */
		synchronized boolean tryRestore(long token, BooleanSupplier anyExportActive, Runnable onRestore) {
			if (token == 0 || activeTarget == null || activeGeneration != token) {
				return true;
			}
			if (anyExportActive.getAsBoolean()) {
				return false;
			}
			activeTarget.apply(savedTimeOfDay, savedNightVision);
			activeTarget = null;
			activeGeneration = 0;
			if (onRestore != null) {
				onRestore.run();
			}
			return true;
		}

		synchronized boolean isPending(long token) {
			return token != 0 && activeTarget != null && activeGeneration == token;
		}
	}

	private static LiveLookGuard.VisualsTarget visualsTarget(EditorState live) {
		return new LiveLookGuard.VisualsTarget() {
			@Override
			public long timeOfDay() {
				return live.replayVisuals.overrideTimeOfDay;
			}

			@Override
			public boolean nightVision() {
				return live.replayVisuals.overrideNightVision;
			}

			@Override
			public void apply(long timeOfDay, boolean nightVision) {
				live.replayVisuals.overrideTimeOfDay = timeOfDay;
				live.replayVisuals.overrideNightVision = nightVision;
			}
		};
	}

	/** A running or finished export started by Flashback MCP. */
	public static final class Handle {
		private final ExportJob job;
		private final ExportSettings exportSettings;
		private final Path output;
		/** Generation token in {@link #LIVE_LOOK} for live visuals modified by this export, or 0. */
		private volatile long lookToken;

		Handle(ExportJob job, ExportSettings exportSettings, Path output) {
			this.job = job;
			this.exportSettings = exportSettings;
			this.output = output;
		}

		/**
		 * Client thread, after the export ended. Puts back the live time-of-day and night-vision values that
		 * {@link #start(Resolved, int, int, Path, Look)} set for the export's first frames. Does nothing if none were set,
		 * they were already put back or superseded by a newer export, or any export is currently active.
		 */
		public void restoreLook() {
			tryRestoreLook();
		}

		boolean tryRestoreLook() {
			long token = lookToken;
			if (token == 0) {
				return true;
			}
			boolean done = LIVE_LOOK.tryRestore(token,
					() -> active() || Flashback.EXPORT_JOB != null,
					ExportBridge::invalidateEnvironmentCache);
			if (done) {
				lookToken = 0;
			}
			return done;
		}

		/** Client thread. Removes any leftover Flashback ExportDoneWindow entry for this export and closes its thumbnail. */
		public void cleanupDoneEntry() {
			ExportDoneCleanup.removeAndClose(exportSettings);
		}

		/**
		 * Client thread, after the export ended. Restores live visuals and cleans up any export-done entry.
		 * Returns {@code false} without mutating state if this or another Flashback export is currently active.
		 */
		boolean finishOnClientThread() {
			if (active() || Flashback.EXPORT_JOB != null) {
				return false;
			}
			boolean restored;
			try {
				restored = tryRestoreLook();
			} finally {
				cleanupDoneEntry();
			}
			return restored;
		}

		boolean hasPendingLook() {
			return LIVE_LOOK.isPending(lookToken);
		}

		/** The video file, or the folder of an image sequence. */
		public Path output() {
			return output;
		}

		/** The export was assigned but has not started yet. Any thread. */
		public boolean pending() {
			return Flashback.EXPORT_JOB == job && !job.isRunning();
		}

		/** The export is assigned or running. Any thread. */
		public boolean active() {
			return Flashback.EXPORT_JOB == job || job.isRunning();
		}

		/** Frames written so far and the frame count (0/0 while warming up). Any thread; values may lag. */
		public int framesDone() {
			return job.progressCount;
		}

		public int framesTotal() {
			return job.progressOutOf;
		}

		/** Any thread. Runs {@code task} on a background thread once this export is over, or right away if it is. */
		public void whenOver(Runnable task) {
			whenIdle(this::active, Runnable::run, task);
		}

		/** Asks the running export to stop after the current frame (needs the cancel mixin). Any thread. */
		public void cancel() {
			CANCELLED.add(job);
		}

		public boolean cancelRequested() {
			return CANCELLED.contains(job);
		}

		/** Client thread. Removes an export that never started (Flashback starts it on the next frame). */
		public boolean withdrawIfPending() {
			if (Flashback.EXPORT_JOB == job && !job.isRunning()) {
				Flashback.EXPORT_JOB = null;
				return true;
			}
			return false;
		}

		void attachLiveLook(long token) {
			this.lookToken = token;
		}

		/** Forgets the cancel request once the job is over. */
		public void release() {
			CANCELLED.remove(job);
		}
	}

	/**
	 * Client thread. Withdraws a pending orphaned export or cancels a running one immediately without releasing
	 * it while it is still active. Once no export is active, live visuals are restored and the handle is
	 * released on the client thread.
	 */
	public static void abandonOrphaned(Handle orphaned) {
		abandonOrphaned(orphaned::withdrawIfPending, orphaned::cancel,
				() -> orphaned.active() || Flashback.EXPORT_JOB != null,
				() -> {
					if (!orphaned.finishOnClientThread()) {
						scheduleCleanup(orphaned);
					}
				},
				orphaned::release,
				() -> scheduleCleanup(orphaned));
	}

	/**
	 * Caller thread, after waiting for an export returns or throws. Restores the live time-of-day and night-vision
	 * overrides set for this export and cleans up any leftover {@code ExportDoneWindow} entry. If any export is still
	 * active (for example after a stall timeout or a follow-up export) or the client thread does not respond in time,
	 * cleanup is deferred until no export is active so live visuals are neither mutated mid-export nor left leaked.
	 */
	public static void finishLook(Handle handle, Duration timeout) {
		if (handle == null) {
			return;
		}
		finishOrDefer(
				() -> handle.active() || Flashback.EXPORT_JOB != null,
				() -> ClientThread.call(handle::finishOnClientThread, timeout),
				() -> scheduleCleanup(handle));
	}

	static void finishOrDefer(BooleanSupplier active, BooleanCall finishNow, Runnable deferCleanup) {
		if (active.getAsBoolean()) {
			deferCleanup.run();
			return;
		}
		boolean interrupted = false;
		try {
			if (!finishNow.get()) {
				deferCleanup.run();
			}
		} catch (InterruptedException e) {
			interrupted = true;
			deferCleanup.run();
		} catch (Exception e) {
			LOGGER.warn("Could not restore export visuals immediately; deferring cleanup: {}", e.toString());
			deferCleanup.run();
		} finally {
			if (interrupted) {
				Thread.currentThread().interrupt();
			}
		}
	}

	static void abandonOrphaned(BooleanSupplier withdrawIfPending, Runnable cancel, BooleanSupplier active,
								Runnable restoreLook, Runnable release, Runnable deferCleanup) {
		if (withdrawIfPending.getAsBoolean()) {
			restoreLook.run();
			release.run();
			return;
		}
		cancel.run();
		if (!active.getAsBoolean()) {
			restoreLook.run();
			release.run();
			return;
		}
		deferCleanup.run();
	}

	/** True while an export is assigned or running, ours or the user's. Any thread. */
	public static boolean anyExportActive() {
		return FlashbackBridge.isExportBusy(Flashback.EXPORT_JOB != null, ExportJobQueue.drainingQueue);
	}

	/**
	 * Any thread. Runs {@code task} through {@code executor} once no export is active, e.g. to delete files a stuck
	 * export may still write to. Runs it right away if none is active now. A failure is logged.
	 */
	public static void whenIdle(Consumer<Runnable> executor, Runnable task) {
		whenIdle(ExportBridge::anyExportActive, executor, task);
	}

	static void whenIdle(BooleanSupplier busy, Consumer<Runnable> executor, Runnable task) {
		BooleanSupplier once = () -> {
			task.run();
			return true;
		};
		Runnable nothing = () -> {
		};
		pollCleanupStep(busy, once, nothing, executor, 0, attempt -> pollCleanup(busy, once, nothing, executor, attempt));
	}

	private static void scheduleCleanup(Handle handle) {
		scheduleCleanup(() -> handle.active() || Flashback.EXPORT_JOB != null,
				handle::finishOnClientThread, handle::release, ClientThread::post);
	}

	private static void scheduleCleanup(BooleanSupplier busy, BooleanSupplier restoreLook, Runnable release,
										Consumer<Runnable> onClientThread) {
		pollCleanup(busy, restoreLook, release, onClientThread, 0);
	}

	/** Fast polling for the first minute, then 1 s intervals while a long export continues running. */
	static long cleanupPollDelayMs(int attempt) {
		return attempt < CLEANUP_FAST_POLLS ? CLEANUP_POLL_FAST_MS : CLEANUP_POLL_SLOW_MS;
	}

	private static void pollCleanup(BooleanSupplier busy, BooleanSupplier restoreLook, Runnable release,
									Consumer<Runnable> onClientThread, int attempt) {
		CLEANUP_SCHEDULER.schedule(() -> pollCleanupStep(busy, restoreLook, release, onClientThread, attempt,
				nextAttempt -> pollCleanup(busy, restoreLook, release, onClientThread, nextAttempt)),
				cleanupPollDelayMs(attempt), TimeUnit.MILLISECONDS);
	}

	static void pollCleanupStep(BooleanSupplier busy, BooleanSupplier restoreLook, Runnable release,
								Consumer<Runnable> onClientThread, int attempt, IntConsumer reschedule) {
		int nextAttempt = attempt < Integer.MAX_VALUE ? attempt + 1 : attempt;
		boolean stillBusy;
		try {
			stillBusy = busy.getAsBoolean();
		} catch (Throwable t) {
			LOGGER.warn("Deferred export cleanup stopped: busy check failed on attempt {}", attempt, t);
			release.run();
			return;
		}
		if (!stillBusy) {
			try {
				onClientThread.accept(() -> {
					boolean done = false;
					boolean failed = false;
					try {
						done = restoreLook.getAsBoolean();
					} catch (Throwable t) {
						failed = true;
						LOGGER.warn("Deferred export cleanup stopped: restore failed on attempt {}", attempt, t);
					} finally {
						if (done || failed) {
							release.run();
						} else {
							reschedule.accept(nextAttempt);
						}
					}
				});
			} catch (Throwable t) {
				LOGGER.warn("Deferred export cleanup stopped: client-thread dispatch failed on attempt {}", attempt, t);
				release.run();
			}
			return;
		}
		reschedule.accept(nextAttempt);
	}

	/**
	 * How a frame or an export looks, applied to the export's own copy of the editor state (time of day and
	 * brightness also to the live state while the export starts, see {@link #start(Resolved, int, int, Path, Look)}).
	 *
	 * @param fixedTimeOfDay overworld clock ticks (6000 = noon), or null for the replay's time
	 * @param hideEntities   entities not drawn; the UUID 0-0 hides every player in the world
	 * @param fov            vertical field of view in degrees, or null for the current one
	 * @param brightness     true: full brightness (night vision), false: off, null: unchanged
	 * @param nameTags       true: name tags drawn, false: hidden, null: unchanged
	 * @param particles      true: particles drawn, false: hidden, null: unchanged
	 */
	public record Look(Long fixedTimeOfDay, java.util.Set<java.util.UUID> hideEntities, Float fov, Boolean brightness,
					   Boolean nameTags, Boolean particles) {
		public static final Look NONE = new Look(null, java.util.Set.of(), null, null, null, null);

		public Look(Long fixedTimeOfDay, java.util.Set<java.util.UUID> hideEntities, Float fov, Boolean brightness, Boolean nameTags) {
			this(fixedTimeOfDay, hideEntities, fov, brightness, nameTags, null);
		}
	}

	/**
	 * Caller thread. Renders the current replay tick as one PNG through Flashback's export (its screenshot mode,
	 * keyframes left out), from {@code pose} if given, else from the current camera.
	 *
	 * @param output a .png file that does not exist yet, in an existing folder
	 */
	public void screenshot(FlashbackBridge.CameraPose pose, int width, int height, Look look, Path output,
						   java.time.Duration timeout) throws Exception {
		frame(pose, null, width, height, look, output, timeout);
	}

	/**
	 * Caller thread. Renders replay tick {@code tick} as one PNG with Flashback MCP's current keyframes, exactly as an
	 * export of that tick shows it (camera, FOV and time from the keyframes). Flashback seeks there itself.
	 */
	public void frameAt(int tick, int width, int height, Look look, Path output, java.time.Duration timeout) throws Exception {
		frame(null, tick, width, height, look, output, timeout);
	}

	/** @param tick null: the current tick without keyframes (screenshot); else that tick with keyframes */
	private void frame(FlashbackBridge.CameraPose pose, Integer tick, int width, int height, Look look, Path output,
					   java.time.Duration timeout) throws Exception {
		Thread caller = Thread.currentThread();
		bridge.requireFreeFor(caller);
		Look applied = look == null ? Look.NONE : look;
		if (width < 16 || height < 16 || width > 7680 || height > 4320) {
			throw new FlashbackBridge.BridgeException("Frame size " + width + "x" + height + " is outside 16x16-7680x4320.");
		}
		int evenWidth = width + (width & 1);
		int evenHeight = height + (height & 1);
		RenderOptions.RenderCapabilities caps = ensureCapabilities();
		if (!caps.encodersFor(id(VideoCodec.PNG)).contains("png")) {
			throw new FlashbackBridge.BridgeException("Flashback reports no working PNG encoder.");
		}
		String boundsError = validateDimensionsAndFps("png", evenWidth, evenHeight, 30,
				EncoderQuirks.minimumFrameSize("png"),
				EncoderQuirks.maximumFrameSize("png"),
				EncoderQuirks.maximumFrameArea("png"));
		if (boundsError != null) {
			throw new FlashbackBridge.BridgeException(boundsError);
		}
		probeOrThrow(id(VideoContainer.PNG_SEQUENCE), VideoContainer.PNG_SEQUENCE.extension(),
				id(VideoCodec.PNG), "png", evenWidth, evenHeight, 30, 0);
		Handle handle = ClientThread.call(() -> {
			bridge.requireOwnerOnClientThread(caller);
			if (bridge.isExporting()) {
				throw new FlashbackBridge.BridgeException("Flashback is already exporting.");
			}
			if (pose != null) {
				bridge.moveCamera(pose, caller);
			}
			// A one-frame export runs no client tick, so sky and light come from the values cached for the last tick.
			// The live state gets the frame's time and brightness and the cache is rebuilt; both are restored below.
			EditorState live = new EditorBridge(bridge).editorState();
			long lookToken = LIVE_LOOK.begin(visualsTarget(live), applied.fixedTimeOfDay(), applied.brightness(), null);
			invalidateEnvironmentCache();
			try {
				Handle created = startFrame(evenWidth, evenHeight, applied, output, tick, null, null, caller);
				created.attachLiveLook(lookToken);
				return created;
			} catch (FlashbackBridge.BridgeException | RuntimeException e) {
				LIVE_LOOK.rollback(lookToken, ExportBridge::invalidateEnvironmentCache);
				throw e;
			}
		}, Duration.ofSeconds(30), ExportBridge::abandonOrphaned);
		awaitFrame(handle, timeout);
		if (!Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS) || Files.size(output) == 0) {
			Files.deleteIfExists(output);
			throw new FlashbackBridge.BridgeException("Flashback did not write the screenshot (see the game log).");
		}
	}

	private void awaitFrame(Handle handle, Duration timeout) throws Exception {
		long deadline = System.nanoTime() + timeout.toNanos();
		awaitFrameLoop(handle::active, () -> ClientThread.call(handle::withdrawIfPending, Duration.ofSeconds(10)),
				handle::cancel, handle::release,
				() -> {
					boolean finished = ClientThread.call(handle::finishOnClientThread, Duration.ofSeconds(30));
					if (!finished) {
						scheduleCleanup(handle);
					}
				},
				() -> scheduleCleanup(handle),
				deadline, INTERRUPT_WAIT_MS);
	}

	@FunctionalInterface
	interface BooleanCall {
		boolean get() throws Exception;
	}

	@FunctionalInterface
	interface VoidCall {
		void run() throws Exception;
	}

	static void awaitFrameLoop(BooleanSupplier active, BooleanCall withdrawIfPending, Runnable cancel,
							   Runnable release, VoidCall restoreOnClientThread, Runnable deferCleanup,
							   long deadlineNanos, long interruptWaitMs) throws Exception {
		boolean interrupted = false;
		try {
			while (active.getAsBoolean()) {
				if (System.nanoTime() > deadlineNanos) {
					if (withdrawIfPending.get()) {
						throw new FlashbackBridge.BridgeException("Flashback did not start the screenshot (a screen or the editor may be blocking it).");
					}
					cancel.run();
				}
				Thread.sleep(50);
			}
		} catch (InterruptedException e) {
			interrupted = true;
			boolean withdrawn;
			try {
				withdrawn = withdrawIfPending.get();
			} catch (Exception ignored) {
				withdrawn = false;
			}
			if (!withdrawn) {
				cancel.run();
			}
			long waitEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(interruptWaitMs);
			while (active.getAsBoolean() && System.nanoTime() < waitEnd) {
				try {
					Thread.sleep(50);
				} catch (InterruptedException ignored) {
				}
			}
			throw e;
		} finally {
			try {
				if (!active.getAsBoolean()) {
					release.run();
					try {
						restoreOnClientThread.run();
					} catch (Exception e) {
						try {
							deferCleanup.run();
						} catch (RuntimeException suppressed) {
							e.addSuppressed(suppressed);
						}
						if (!interrupted) {
							throw e;
						}
					}
				} else {
					cancel.run();
					deferCleanup.run();
				}
			} finally {
				if (interrupted) {
					Thread.currentThread().interrupt();
				}
			}
		}
	}

	/**
	 * Client thread. Sky and light values are cached per tick (level and camera probe), and a paused replay does not
	 * tick; rebuilding them makes the next frame use the current time-of-day override.
	 */
	static void invalidateEnvironmentCache() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level != null) {
			mc.level.environmentAttributes().invalidateTickCache();
			net.minecraft.client.Camera camera = mc.gameRenderer.mainCamera();
			camera.attributeProbe().reset();
			camera.attributeProbe().tick(mc.level, camera.position());
		}
	}

	/** Client thread. Assigns a one-frame PNG export of the current tick. */
	private Handle startFrame(int width, int height, Look look, Path output, Integer atTick,
							  Path expectedFile, UUID expectedUuid, Thread caller) throws FlashbackBridge.BridgeException {
		var server = (expectedFile != null || expectedUuid != null)
				? bridge.requireOpenWorkingCopy(expectedFile, expectedUuid, caller)
				: bridge.requireOwnerAndWorld(caller);
		if (bridge.isExporting()) {
			throw new FlashbackBridge.BridgeException("Flashback is already exporting.");
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.getWindow().isExclusiveFullscreen()) {
			throw new FlashbackBridge.BridgeException("Flashback cannot render while the game is in exclusive fullscreen. Leave fullscreen first.");
		}
		LocalPlayer player = mc.player;
		if (player == null) {
			throw new FlashbackBridge.BridgeException("The replay world is not loaded yet.");
		}
		if (width < 16 || height < 16 || width > 7680 || height > 4320) {
			throw new FlashbackBridge.BridgeException("Frame size " + width + "x" + height + " is outside 16x16-7680x4320.");
		}
		int evenWidth = width + (width & 1);
		int evenHeight = height + (height & 1);
		Path parent = output.toAbsolutePath().getParent();
		if (parent == null || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) || Files.exists(output, LinkOption.NOFOLLOW_LINKS)) {
			throw new FlashbackBridge.BridgeException("Invalid screenshot target " + output.getFileName() + ".");
		}
		String boundsError = validateDimensionsAndFps("png", evenWidth, evenHeight, 30,
				EncoderQuirks.minimumFrameSize("png"),
				EncoderQuirks.maximumFrameSize("png"),
				EncoderQuirks.maximumFrameArea("png"));
		if (boundsError != null) {
			throw new FlashbackBridge.BridgeException(boundsError);
		}
		EditorState live = new EditorBridge(bridge).editorState();
		EditorState snapshot = atTick == null ? live.copyWithoutKeyframes() : live.copy();
		applyLook(snapshot, look, mc, player);
		int tick = atTick == null ? server.getReplayTick() : atTick;
		if (tick < 0 || tick > server.getTotalReplayTicks()) {
			throw new FlashbackBridge.BridgeException("Tick " + tick + " is outside the replay (0-" + server.getTotalReplayTicks() + ").");
		}
		ExportSettings exportSettings = new ExportSettings(null, snapshot, player.position(), player.getYRot(), player.getXRot(),
				evenWidth, evenHeight, tick, tick, ExportProjection.PERSPECTIVE, 1.0f, 30, false, false,
				VideoContainer.PNG_SEQUENCE, VideoCodec.PNG, "png", 0, false, false, true, false, null,
				output.toAbsolutePath(), null);
		ExportJob job = new ExportJob(exportSettings);
		ExportDoneCleanup.track(exportSettings);
		Flashback.EXPORT_JOB = job;
		return new Handle(job, exportSettings, output);
	}

	/**
	 * Client thread. Puts a look into an export's own copy of the editor state. The copy is only used by that export,
	 * so nothing has to be restored.
	 */
	private static void applyLook(EditorState snapshot, Look look, Minecraft mc, LocalPlayer player) {
		if (look.fixedTimeOfDay() != null) {
			snapshot.replayVisuals.overrideTimeOfDay = look.fixedTimeOfDay();
		}
		if (look.fov() != null) {
			snapshot.replayVisuals.setFov(look.fov());
		}
		if (look.brightness() != null) {
			snapshot.replayVisuals.overrideNightVision = look.brightness();
		}
		if (look.nameTags() != null) {
			snapshot.replayVisuals.renderNametags = look.nameTags();
		}
		if (look.particles() != null) {
			snapshot.replayVisuals.renderParticles = look.particles();
		}
		java.util.UUID allPlayers = new java.util.UUID(0, 0);
		for (java.util.UUID uuid : look.hideEntities()) {
			if (!uuid.equals(allPlayers)) {
				snapshot.hideDuringExport.add(uuid);
			}
		}
		if (look.hideEntities().contains(allPlayers) && mc.level != null) {
			// The marker UUID 0-0 stands for every player in the world (the camera player is never drawn).
			for (var other : mc.level.players()) {
				if (other != player) {
					snapshot.hideDuringExport.add(other.getUUID());
				}
			}
		}
	}

	/** True if a cancel was requested for this job. Called by the cancel mixin on the render thread. */
	public static boolean cancelRequested(ExportJob job) {
		return CANCELLED.contains(job);
	}

	/** True if the optional cancel mixin was applied to Flashback's export job. */
	public static boolean canCancel() {
		for (Method method : ExportJob.class.getDeclaredMethods()) {
			if (method.getName().contains("flashbackmcp$cancel")) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Client thread. Starts exporting {@code [startTick, endTick)} of Flashback MCP's current scene to {@code output}.
	 * The camera, time and visuals come from the scene's keyframes and the editor state at this moment.
	 *
	 * @param output a file that does not exist yet (a folder that does not exist yet for image sequences); its parent
	 *               folder must exist
	 */
	public Handle start(Resolved settings, int startTick, int endTick, Path output) throws FlashbackBridge.BridgeException {
		return start(settings, startTick, endTick, output, Look.NONE, null, null, FlashbackBridge.currentCaller());
	}

	/**
	 * Client thread. As {@link #start(Resolved, int, int, Path)}, with a look applied to the export's copy of the
	 * editor state (hidden entities, FOV, name tags, particles, time of day, brightness).
	 *
	 * <p>Sky and light are cached per client tick, and an export that starts on the replay's current tick runs no
	 * client tick before its first frame. So a fixed time of day or brightness is also set on the live state and the
	 * cache rebuilt before the export starts; the caller puts the live values back with {@link Handle#restoreLook()}
	 * once the export has ended.
	 */
	public Handle start(Resolved settings, int startTick, int endTick, Path output, Look look) throws FlashbackBridge.BridgeException {
		return start(settings, startTick, endTick, output, look, null, null, FlashbackBridge.currentCaller());
	}

	/**
	 * Client thread. As {@link #start(Resolved, int, int, Path, Look)}, and also verifies on the render thread that
	 * the open working copy matches {@code expectedFile} and/or {@code expectedUuid}.
	 */
	public Handle start(Resolved settings, int startTick, int endTick, Path output, Look look,
						Path expectedFile, UUID expectedUuid) throws FlashbackBridge.BridgeException {
		return start(settings, startTick, endTick, output, look, expectedFile, expectedUuid, FlashbackBridge.currentCaller());
	}

	/**
	 * Client thread. As {@link #start(Resolved, int, int, Path, Look, Path, UUID)}, also re-checking exclusive
	 * ownership against {@code caller}.
	 */
	public Handle start(Resolved settings, int startTick, int endTick, Path output, Look look,
						Path expectedFile, UUID expectedUuid, Thread caller) throws FlashbackBridge.BridgeException {
		Look applied = look == null ? Look.NONE : look;
		var server = (expectedFile != null || expectedUuid != null)
				? bridge.requireOpenWorkingCopy(expectedFile, expectedUuid, caller)
				: bridge.requireOwnerAndWorld(caller);
		if (bridge.isExporting()) {
			throw new FlashbackBridge.BridgeException("Flashback is already exporting.");
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.getWindow().isExclusiveFullscreen()) {
			throw new FlashbackBridge.BridgeException("Flashback cannot export while the game is in exclusive fullscreen. Leave fullscreen first.");
		}
		LocalPlayer player = mc.player;
		if (player == null) {
			throw new FlashbackBridge.BridgeException("The replay world is not loaded yet.");
		}
		int total = server.getTotalReplayTicks();
		if (startTick < 0 || endTick > total || endTick < startTick) {
			throw new FlashbackBridge.BridgeException("Export range " + startTick + "-" + endTick + " is outside the replay (0-" + total + ").");
		}
		Path parent = output.toAbsolutePath().getParent();
		if (parent == null || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) || !Files.isWritable(parent)) {
			throw new FlashbackBridge.BridgeException("The output folder " + parent + " does not exist or is not writable.");
		}
		if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)) {
			throw new FlashbackBridge.BridgeException("The output " + output.getFileName() + " already exists.");
		}
		String boundsError = validateDimensionsAndFps(settings.encoder(), settings.width(), settings.height(), settings.fps(),
				EncoderQuirks.minimumFrameSize(settings.encoder()),
				EncoderQuirks.maximumFrameSize(settings.encoder()),
				EncoderQuirks.maximumFrameArea(settings.encoder()));
		if (boundsError != null) {
			throw new FlashbackBridge.BridgeException(boundsError);
		}
		if (settings.imageSequence()) {
			try {
				Files.createDirectory(output);
			} catch (java.io.IOException e) {
				throw new FlashbackBridge.BridgeException("Could not create the output folder: " + e.getMessage());
			}
		}
		EditorState live = new EditorBridge(bridge).editorState();
		// Flush any un-restored live look override from an earlier export before copying live state.
		LIVE_LOOK.flushPending(null);
		// A deep copy, as Flashback's export window makes: later edits do not change a running export.
		EditorState snapshot = live.copy();
		applyLook(snapshot, applied, mc, player);
		VideoContainer container = VideoContainer.valueOf(settings.container().toUpperCase(Locale.ROOT));
		VideoCodec codec = VideoCodec.valueOf(settings.codec().toUpperCase(Locale.ROOT));
		ExportSettings exportSettings = new ExportSettings("Flashback MCP", snapshot, player.position(), player.getYRot(),
				player.getXRot(), settings.width(), settings.height(), startTick, endTick, ExportProjection.PERSPECTIVE, 1.0f,
				settings.fps(), false, false, container, codec, settings.encoder(), settings.bitrateBps(), false,
				settings.ssaa(), true, false, null, output.toAbsolutePath(), settings.imageSequence() ? SEQUENCE_PATTERN : null);
		ExportJob job = new ExportJob(exportSettings);
		Handle handle = new Handle(job, exportSettings, output);
		long lookToken = LIVE_LOOK.begin(visualsTarget(live), applied.fixedTimeOfDay(), applied.brightness(), null);
		handle.attachLiveLook(lookToken);
		invalidateEnvironmentCache();
		ExportDoneCleanup.track(exportSettings);
		Flashback.EXPORT_JOB = job;
		return handle;
	}
}
