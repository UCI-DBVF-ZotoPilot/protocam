package com.sam6fa50.protocam

import android.content.Intent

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
    /** Any extra at all: an automated run that should show over the lock screen. */
    val fromAutomation: Boolean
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

        private val QUARTER_TURNS = setOf(0, 90, 180, 270)

        fun from(intent: Intent): LaunchRequest {
            fun positive(name: String) = intent.getIntExtra(name, 0).takeIf { it > 0 }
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
                fromAutomation = intent.extras?.isEmpty == false
            )
        }
    }
}
