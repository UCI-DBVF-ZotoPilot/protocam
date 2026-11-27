package com.sam6fa50.protocam

import android.content.Intent
import com.sam6fa50.protocam.emulation.EmulationProfile
import com.sam6fa50.protocam.cv.CaptureSettings

/**
 * What is written to the encoder, independent of the physical source mode.
 *
 * When [resolution] equals the source size and no rotation, mirror, effect,
 * profile, or test pattern is requested, the camera feeds the codec directly
 * (lowest overhead). Anything else routes through the GPU transform stage.
 */
internal data class OutputSpec(
    val resolution: CaptureResolution,
    val rotationDegrees: Int = 0,
    val mirror: Boolean = false,
    val scaleMode: ScaleMode = ScaleMode.CROP,
    val effect: FrameEffect = FrameEffect.NONE,
    val testPattern: Boolean = false,
    val forceGpu: Boolean = false,
    /** Camera appearance emulation applied by the GPU photometric pass. */
    val profile: EmulationProfile? = null
) {
    fun requiresGpu(source: CaptureResolution): Boolean =
        forceGpu || testPattern || resolution != source || rotationDegrees != 0 || mirror ||
                effect != FrameEffect.NONE || profile != null

    val transformSpec: OutputTransformSpec
        get() = OutputTransformSpec(rotationDegrees, mirror, scaleMode)

    companion object {
        fun direct(source: CaptureResolution) = OutputSpec(resolution = source)
    }
}

/** Automation switches driven by launch extras (used by the scripts in `tools`). */
internal data class RunOptions(
    /** Keep per-frame sensor results and emit a `QUAL kind=result` line after this long; 0 = off. */
    val qualifySeconds: Int = 0,
    /** Start a take automatically once ready and stop it after this long; 0 = off. */
    val autoRecordSeconds: Int = 0,
    /** Take a photo this many seconds after capture is ready; 0 = off. */
    val autoPhotoAtSeconds: Int = 0,
    /** Test only: stall the GPU thread this long every [gpuStressEvery] frames, to provoke drops. */
    val gpuStressMs: Int = 0,
    val gpuStressEvery: Int = 0
) {
    companion object {
        fun from(intent: Intent) = RunOptions(
            qualifySeconds = intent.getIntExtra("qualify_seconds", 0).coerceAtLeast(0),
            autoRecordSeconds = intent.getIntExtra("auto_record_seconds", 0).coerceAtLeast(0),
            autoPhotoAtSeconds = intent.getIntExtra("auto_photo_at_seconds", 0).coerceAtLeast(0),
            gpuStressMs = intent.getIntExtra("gpu_stress_ms", 0).coerceIn(0, 1_000),
            gpuStressEvery = intent.getIntExtra("gpu_stress_every", 0).coerceAtLeast(0)
        )
    }
}

/** Everything the session controller needs for one capture configuration. */
internal data class CaptureConfig(
    val backend: CaptureBackend,
    val cameraId: String,
    val requestedFps: Int,
    val sourceResolution: CaptureResolution,
    val output: OutputSpec,
    val cadence: CadenceDescription,
    val options: RunOptions,
    /** True when the mode came from explicit overrides; disables auto-fallback. */
    val explicitMode: Boolean = false,
    /** `CONTROL_ZOOM_RATIO` for every request; below 1 a logical camera may switch lenses. */
    val zoomRatio: Float? = null,
    /** Preset, encoder and ISP settings; the default reproduces the shipped behaviour. */
    val capture: CaptureSettings = CaptureSettings()
) {
    val encoder: EncoderSettings
        get() = capture.encoder

    val usesGpu: Boolean
        get() = output.requiresGpu(sourceResolution)

    val pipelineLabel: String
        get() = if (usesGpu) "gpu" else "direct"

    val identity: CaptureModeIdentity
        get() = CaptureModeIdentity(
            backend.id,
            backend.version,
            cameraId,
            sourceResolution,
            requestedFps
        )

    /** Stable machine-readable description included in every status and log line. */
    fun modeTag(measuredFps: Double? = null): String =
        "backend=${backend.id}, camera=$cameraId, source=${sourceResolution.tag}, " +
                "output=${output.resolution.tag}, pipeline=$pipelineLabel, " +
                (output.profile?.let { profile -> "profile=${profile.compact()}, " } ?: "") +
                (zoomRatio?.let { "zoom=$it, " } ?: "") +
                (if (capture.isDefault) "" else "${capture.tag()}, ") +
                "requested=$requestedFps, effective=${"%.3f".format(cadence.effectiveFps)}, " +
                "measured=${measuredFps?.let { "%.3f".format(it) } ?: "n/a"}, " +
                "guarantee=${cadence.guarantee}"

    /** ASCII tag for file names: source and output are always named separately. */
    fun fileTag(): String =
        "src${sourceResolution.tag}_out${output.resolution.tag}_${requestedFps}fps${capture.fileSuffix()}"
}
