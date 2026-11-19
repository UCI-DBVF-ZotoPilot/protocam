package com.sam6fa50.protocam

import android.content.Intent
import android.graphics.ImageFormat
import com.sam6fa50.protocam.cv.CapturePreset
import com.sam6fa50.protocam.cv.IspControls
import com.sam6fa50.protocam.take.TakeLabels

/**
 * Explicit GPU-output overrides from launch extras. Encoder checks and the
 * default rotation need the chosen mode, so they are applied later.
 */
internal data class OutputRequest(
    val width: Int?,
    val height: Int?,
    /** 0/90/180/270, or null for the upright default. */
    val rotationDegrees: Int?,
    val mirror: Boolean,
    val scaleMode: ScaleMode,
    val effect: FrameEffect,
    val testPattern: Boolean,
    val forceGpu: Boolean,
    /** Built-in emulation profile id (`ov9281` or `ov9281-b0332`), resolved later. */
    val profileId: String?,
    /** `key=value,key=value` overrides for the profile, for sweeps. */
    val profileParams: String?
)

/**
 * Everything ADB can ask for through `am start` extras. All fields are
 * optional; explicit values always win over detection.
 */
internal data class LaunchRequest(
    val backendId: String?,
    val mode: ModeRequest,
    val output: OutputRequest?,
    val rescanModes: Boolean,
    val dumpQualification: Boolean,
    val dumpCatalog: Boolean,
    /** Read-only camera capability dump (`CAPS` lines) for the RAW/NIR/480 FPS objectives. */
    val dumpCapabilities: Boolean,
    /** Test-only: pin the activity to a display rotation (0/90/180/270). */
    val testOrientation: Int?,
    val run: RunOptions,
    /** `--ef zoom_ratio 0.6`: `CONTROL_ZOOM_RATIO` for capture requests. */
    val zoomRatio: Float?,
    /** `--ez raw_probe true`: run the RAW probe instead of high-speed capture. */
    val rawProbe: RawProbeRequest?,
    /** Any extra at all: an automated run that should show over the lock screen. */
    val fromAutomation: Boolean,
    /** `encoder_*` extras: codec, bitrate, GOP, profile and rate-mode overrides for sweeps. */
    val encoder: EncoderSettings = EncoderSettings(),
    /** `capture_preset`: null when absent (the in-app setting then decides). */
    val capturePreset: CapturePreset? = null,
    /** `exposure_ns`, `iso`, `focus_diopters`, `tone_curve`: explicit ISP controls. */
    val isp: IspControls = IspControls(),
    /** `take_labels`: `key=value;…` merged into the operator labels. */
    val takeLabels: TakeLabels = TakeLabels()
) {
    companion object {
        const val EXTRA_CAPTURE_BACKEND = "capture_backend"
        const val EXTRA_CAMERA_ID = "camera_id"
        const val EXTRA_HIGH_SPEED_FPS = "high_speed_fps"
        const val EXTRA_CAPTURE_WIDTH = "capture_width"
        const val EXTRA_CAPTURE_HEIGHT = "capture_height"
        const val EXTRA_OUTPUT_WIDTH = "output_width"
        const val EXTRA_OUTPUT_HEIGHT = "output_height"
        const val EXTRA_OUTPUT_ROTATION = "output_rotation"
        const val EXTRA_OUTPUT_MIRROR = "output_mirror"
        const val EXTRA_OUTPUT_SCALE = "output_scale"
        const val EXTRA_OUTPUT_EFFECT = "output_effect"
        const val EXTRA_TEST_PATTERN = "test_pattern"
        const val EXTRA_FORCE_GPU = "force_gpu"
        const val EXTRA_RESCAN_MODES = "rescan_modes"
        const val EXTRA_DUMP_QUALIFICATION = "dump_qualification"
        const val EXTRA_DUMP_CATALOG = "dump_catalog"
        const val EXTRA_DUMP_CAPABILITIES = "dump_capabilities"
        const val EXTRA_TEST_ORIENTATION = "test_orientation"
        const val EXTRA_EMULATION_PROFILE = "emulation_profile"
        const val EXTRA_PROFILE_PARAMS = "profile_params"
        const val EXTRA_ZOOM_RATIO = "zoom_ratio"
        const val EXTRA_RAW_PROBE = "raw_probe"
        const val EXTRA_RAW_CAMERA = "raw_camera"
        const val EXTRA_RAW_SECONDS = "raw_seconds"
        const val EXTRA_RAW_FORMAT = "raw_format"
        const val EXTRA_RAW_SESSION_TYPE = "raw_session_type"
        const val EXTRA_RAW_EXPOSURE_NS = "raw_exposure_ns"
        const val EXTRA_RAW_ISO = "raw_iso"
        const val EXTRA_RAW_VENDOR = "raw_vendor"
        const val EXTRA_RAW_DNG = "raw_dng"
        const val EXTRA_RAW_CONFIGURE_ONLY = "raw_configure_only"
        const val EXTRA_RAW_PRIVATE_SIZE = "raw_private_size"
        const val EXTRA_RAW_FORCE_HIGH_SPEED = "raw_force_hs"
        const val EXTRA_RAW_PRIVATE_ENCODER = "raw_private_encoder"
        const val EXTRA_RAW_FPS = "raw_fps"
        const val EXTRA_RAW_RECORD_FRAMES = "raw_record_frames"
        const val EXTRA_RAW_RECORD_BUFFERS = "raw_record_buffers"
        const val EXTRA_RAW_RECORD_RING = "raw_record_ring"
        const val EXTRA_RAW_SIZE = "raw_size"
        const val EXTRA_RAW_SHADING_MAP = "raw_shading_map"

        private val QUARTER_TURNS = setOf(0, 90, 180, 270)

        /** Storage is checked again on the phone; this only bounds a typo. */
        const val MAX_RAW_RECORD_FRAMES = 12_000

        /** `WxH` (case-insensitive), both positive; otherwise null. */
        fun parseSize(text: String?): CaptureResolution? {
            val parts = text?.lowercase()?.split('x')?.mapNotNull { it.trim().toIntOrNull() } ?: return null
            return if (parts.size == 2 && parts.all { it > 0 }) CaptureResolution(parts[0], parts[1]) else null
        }

        private fun rawProbe(intent: Intent): RawProbeRequest? {
            if (!intent.getBooleanExtra(EXTRA_RAW_PROBE, false)) return null
            return RawProbeRequest(
                cameraId = intent.getStringExtra(EXTRA_RAW_CAMERA) ?: intent.getStringExtra(EXTRA_CAMERA_ID) ?: "2",
                seconds = intent.getIntExtra(EXTRA_RAW_SECONDS, 6).coerceIn(1, 120),
                // Unknown names fall back to RAW_SENSOR; the probe logs the format it used.
                format = RawFormats.parse(intent.getStringExtra(EXTRA_RAW_FORMAT)) ?: ImageFormat.RAW_SENSOR,
                sessionType = intent.getIntExtra(EXTRA_RAW_SESSION_TYPE, 0).coerceAtLeast(0),
                exposureNs = intent.getLongExtra(EXTRA_RAW_EXPOSURE_NS, 0L).takeIf { it > 0L },
                iso = intent.getIntExtra(EXTRA_RAW_ISO, 0).takeIf { it > 0 },
                vendorSpec = intent.getStringExtra(EXTRA_RAW_VENDOR)?.takeIf { it.isNotBlank() },
                saveDng = intent.getBooleanExtra(EXTRA_RAW_DNG, true),
                configureOnly = intent.getBooleanExtra(EXTRA_RAW_CONFIGURE_ONLY, false),
                privateSize = parseSize(intent.getStringExtra(EXTRA_RAW_PRIVATE_SIZE)),
                forceHighSpeed = intent.getBooleanExtra(EXTRA_RAW_FORCE_HIGH_SPEED, false),
                privateEncoder = intent.getBooleanExtra(EXTRA_RAW_PRIVATE_ENCODER, false),
                fps = intent.getIntExtra(EXTRA_RAW_FPS, 0).takeIf { it > 0 },
                recordFrames = intent.getIntExtra(EXTRA_RAW_RECORD_FRAMES, 0).coerceIn(0, MAX_RAW_RECORD_FRAMES),
                recordBuffers = intent.getIntExtra(EXTRA_RAW_RECORD_BUFFERS, 16).coerceIn(2, 96),
                recordRing = intent.getBooleanExtra(EXTRA_RAW_RECORD_RING, false),
                forcedSize = parseSize(intent.getStringExtra(EXTRA_RAW_SIZE)),
                shadingMap = intent.getBooleanExtra(EXTRA_RAW_SHADING_MAP, false)
            )
        }

        fun from(intent: Intent): LaunchRequest {
            fun positive(name: String) = intent.getIntExtra(name, 0).takeIf { it > 0 }
            /** `--el` or `--ei`; null when absent. */
            fun longOrInt(name: String): Long? = if (intent.hasExtra(name)) {
                intent.getLongExtra(name, Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }
                    ?: intent.getIntExtra(name, 0).toLong()
            } else {
                null
            }
            fun quarterTurn(name: String) =
                intent.getIntExtra(name, -1).takeIf { it in QUARTER_TURNS }

            val output = OutputRequest(
                width = positive(EXTRA_OUTPUT_WIDTH),
                height = positive(EXTRA_OUTPUT_HEIGHT),
                rotationDegrees = quarterTurn(EXTRA_OUTPUT_ROTATION),
                mirror = intent.getBooleanExtra(EXTRA_OUTPUT_MIRROR, false),
                scaleMode = if (intent.getStringExtra(EXTRA_OUTPUT_SCALE)?.lowercase() == "fit") {
                    ScaleMode.FIT
                } else {
                    ScaleMode.CROP
                },
                effect = when (intent.getStringExtra(EXTRA_OUTPUT_EFFECT)?.lowercase()) {
                    "mono", "monochrome" -> FrameEffect.MONOCHROME
                    else -> FrameEffect.NONE
                },
                testPattern = intent.getBooleanExtra(EXTRA_TEST_PATTERN, false),
                forceGpu = intent.getBooleanExtra(EXTRA_FORCE_GPU, false),
                profileId = intent.getStringExtra(EXTRA_EMULATION_PROFILE)?.takeIf { it.isNotBlank() },
                profileParams = intent.getStringExtra(EXTRA_PROFILE_PARAMS)?.takeIf { it.isNotBlank() }
            )
            val hasOutput = output.width != null || output.height != null ||
                    output.rotationDegrees != null || output.mirror ||
                    output.effect != FrameEffect.NONE || output.testPattern || output.forceGpu ||
                    output.profileId != null
            return LaunchRequest(
                backendId = intent.getStringExtra(EXTRA_CAPTURE_BACKEND),
                mode = ModeRequest(
                    cameraId = intent.getStringExtra(EXTRA_CAMERA_ID),
                    fps = if (intent.hasExtra(EXTRA_HIGH_SPEED_FPS)) {
                        intent.getIntExtra(EXTRA_HIGH_SPEED_FPS, 0)
                    } else {
                        null
                    },
                    width = positive(EXTRA_CAPTURE_WIDTH),
                    height = positive(EXTRA_CAPTURE_HEIGHT)
                ),
                output = output.takeIf { hasOutput },
                rescanModes = intent.getBooleanExtra(EXTRA_RESCAN_MODES, false),
                dumpQualification = intent.getBooleanExtra(EXTRA_DUMP_QUALIFICATION, false),
                dumpCatalog = intent.getBooleanExtra(EXTRA_DUMP_CATALOG, false),
                dumpCapabilities = intent.getBooleanExtra(EXTRA_DUMP_CAPABILITIES, false),
                testOrientation = quarterTurn(EXTRA_TEST_ORIENTATION),
                run = RunOptions.from(intent),
                zoomRatio = intent.getFloatExtra(EXTRA_ZOOM_RATIO, 0f).takeIf { it > 0f },
                rawProbe = rawProbe(intent),
                fromAutomation = intent.extras?.isEmpty == false,
                encoder = EncoderSettings.from(intent),
                capturePreset = CapturePreset.parse(intent.getStringExtra(CapturePreset.EXTRA)),
                isp = IspControls.parse(
                    exposureNs = longOrInt(IspControls.EXTRA_EXPOSURE_NS),
                    iso = if (intent.hasExtra(IspControls.EXTRA_ISO)) {
                        intent.getIntExtra(IspControls.EXTRA_ISO, 0)
                    } else {
                        null
                    },
                    focusDiopters = if (intent.hasExtra(IspControls.EXTRA_FOCUS_DIOPTERS)) {
                        intent.getFloatExtra(IspControls.EXTRA_FOCUS_DIOPTERS, Float.NaN)
                            .takeIf { !it.isNaN() }
                            ?: intent.getIntExtra(IspControls.EXTRA_FOCUS_DIOPTERS, -1).toFloat()
                    } else {
                        null
                    },
                    toneCurve = intent.getStringExtra(IspControls.EXTRA_TONE_CURVE)
                ),
                takeLabels = TakeLabels.parse(intent.getStringExtra(TakeLabels.EXTRA))
            )
        }
    }
}
