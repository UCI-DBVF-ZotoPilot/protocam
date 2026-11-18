package com.sam6fa50.protocam

/**
 * What is written to the encoder, independent of the physical source mode.
 *
 * When [resolution] equals the source size and no rotation, mirror, effect,
 * or test pattern is requested, the camera feeds the codec directly (lowest
 * overhead). Anything else routes through the GPU transform stage.
 */
internal data class OutputSpec(
    val resolution: CaptureResolution,
    val rotationDegrees: Int = 0,
    val mirror: Boolean = false,
    val scaleMode: ScaleMode = ScaleMode.CROP,
    val effect: FrameEffect = FrameEffect.NONE,
    val testPattern: Boolean = false,
    val forceGpu: Boolean = false
) {
    fun requiresGpu(source: CaptureResolution): Boolean =
        forceGpu || testPattern || resolution != source || rotationDegrees != 0 || mirror ||
                effect != FrameEffect.NONE

    val transformSpec: OutputTransformSpec
        get() = OutputTransformSpec(rotationDegrees, mirror, scaleMode)

    companion object {
        fun direct(source: CaptureResolution) = OutputSpec(resolution = source)
    }
}

/** Public-Camera2 experiment switches driven by launch extras. */
internal data class ExperimentOptions(
    val privateReader: Boolean = false,
    val nativeReader: Boolean = false,
    val keepResultCallback: Boolean = false,
    val aeLock: Boolean = false,
    val antibandingOff: Boolean = false,
    val manualAe: Boolean = false,
    val requestBatchSize: Int = 0,
    val minimalRealtimeControls: Boolean = false,
    /** Seconds of continuous measurement before a QUAL_RESULT line; 0 = off. */
    val qualifySeconds: Int = 0,
    /** Start a take automatically once ready and stop it after this long; 0 = off. */
    val autoRecordSeconds: Int = 0,
    /** Take a photo this many seconds after capture is ready; 0 = off. */
    val autoPhotoAtSeconds: Int = 0,
    /**
     * Experiment: low-priority spinning threads that keep the SoC out of
     * deep idle while capturing. Used to test whether CPU idle-exit latency
     * causes sensor frame skips; costs power, so it is never a default.
     */
    val cpuKeepAliveThreads: Int = 0,
    /** Experiment: CONTROL_AE_EXPOSURE_COMPENSATION in device steps; null = untouched. */
    val aeCompensationSteps: Int? = null
) {
    companion object {
        const val EXTRA_PRIVATE_READER = "private_reader"
        const val EXTRA_NATIVE_READER = "native_reader"
        const val EXTRA_KEEP_RESULT_CALLBACK = "keep_result_callback"
        const val EXTRA_AE_LOCK = "ae_lock"
        const val EXTRA_ANTIBANDING_OFF = "antibanding_off"
        const val EXTRA_MANUAL_AE = "manual_ae"
        const val EXTRA_REQUEST_BATCH_SIZE = "request_batch_size"
        const val EXTRA_MINIMAL_REALTIME_CONTROLS = "minimal_realtime_controls"
        const val EXTRA_QUALIFY_SECONDS = "qualify_seconds"
        const val EXTRA_AUTO_RECORD_SECONDS = "auto_record_seconds"
        const val EXTRA_AUTO_PHOTO_AT_SECONDS = "auto_photo_at_seconds"
        const val EXTRA_CPU_KEEPALIVE_THREADS = "cpu_keepalive_threads"
        const val EXTRA_AE_COMPENSATION = "ae_compensation"

        fun from(extras: ExperimentExtras) = ExperimentOptions(
            privateReader = extras.boolean(EXTRA_PRIVATE_READER, false),
            nativeReader = extras.boolean(EXTRA_NATIVE_READER, false),
            keepResultCallback = extras.boolean(EXTRA_KEEP_RESULT_CALLBACK, false),
            aeLock = extras.boolean(EXTRA_AE_LOCK, false),
            antibandingOff = extras.boolean(EXTRA_ANTIBANDING_OFF, false),
            manualAe = extras.boolean(EXTRA_MANUAL_AE, false),
            requestBatchSize = extras.int(EXTRA_REQUEST_BATCH_SIZE, 0),
            minimalRealtimeControls = extras.boolean(EXTRA_MINIMAL_REALTIME_CONTROLS, false),
            qualifySeconds = extras.int(EXTRA_QUALIFY_SECONDS, 0).coerceAtLeast(0),
            autoRecordSeconds = extras.int(EXTRA_AUTO_RECORD_SECONDS, 0).coerceAtLeast(0),
            autoPhotoAtSeconds = extras.int(EXTRA_AUTO_PHOTO_AT_SECONDS, 0).coerceAtLeast(0),
            cpuKeepAliveThreads = extras.int(EXTRA_CPU_KEEPALIVE_THREADS, 0).coerceIn(0, 8),
            aeCompensationSteps = if (extras.has(EXTRA_AE_COMPENSATION)) {
                extras.int(EXTRA_AE_COMPENSATION, 0)
            } else {
                null
            }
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
    val options: ExperimentOptions,
    val extras: ExperimentExtras,
    /** True when the mode came from explicit overrides; disables auto-fallback. */
    val explicitMode: Boolean = false
) {
    val usesGpu: Boolean
        get() = !options.privateReader && !options.nativeReader &&
                output.requiresGpu(sourceResolution)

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
                "requested=$requestedFps, effective=${"%.3f".format(cadence.effectiveFps)}, " +
                "measured=${measuredFps?.let { "%.3f".format(it) } ?: "n/a"}, " +
                "guarantee=${cadence.guarantee}"

    /** ASCII tag for file names: source and output are always named separately. */
    fun fileTag(): String =
        "src${sourceResolution.tag}_out${output.resolution.tag}_${requestedFps}fps"
}
