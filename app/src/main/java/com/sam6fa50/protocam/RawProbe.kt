package com.sam6fa50.protocam

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.HardwareBuffer
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/** What `--ez raw_probe true` asks for; see [LaunchRequest]. */
internal data class RawProbeRequest(
    val cameraId: String,
    val seconds: Int,
    /** `ImageFormat.RAW_SENSOR` (16-bit, statistics) or `RAW10` (packed, cadence only). */
    val format: Int,
    /** Session type for `SessionConfiguration`: 0 regular, 1 high speed, >= 0x8000 vendor. */
    val sessionType: Int,
    val exposureNs: Long?,
    val iso: Int?,
    /** Lab-only typed vendor parameters, e.g. `EnableIdealRAW=1;RawCbSourceType=1`. */
    val vendorSpec: String?,
    val saveDng: Boolean,
    /** Only ask the service/HAL to configure the streams (lab); nothing streams. */
    val configureOnly: Boolean = false,
    /** Adds a PRIVATE (SurfaceTexture) output of this size, as high-speed sessions need. */
    val privateSize: CaptureResolution? = null,
    /** Leaves the RAW output out (a control for configure-only tests). */
    val omitRaw: Boolean = false,
    /**
     * Lab: stream RAW in a constrained high-speed session. A normal session
     * is opened with the PRIVATE output, the device is reconfigured with RAW
     * added (the service and HAL accept it; only the app-side check refuses),
     * and RAW is added to the framework-generated burst.
     */
    val forceHighSpeed: Boolean = false,
    /** Adds a real AVC encoder input surface (output discarded), like the capture controller's. */
    val privateEncoder: Boolean = false,
    /**
     * Usage of the PRIVATE ImageReader output: `video` (encoder-like),
     * `preview` (GPU texture + composer, like a SurfaceTexture), or `none`.
     */
    val privateUsage: String = "video",
    /** Fixed high-speed rate; null = the private size's fastest advertised fixed range. */
    val fps: Int? = null
)

/** Lab-only framework access for the RAW probe (objective P1). Null in Play. */
internal interface LabCameraHooks {
    /** Configure streams through the service without the app-side checks; outcome text. */
    fun configure(
        device: CameraDevice,
        outputs: List<OutputConfiguration>,
        operatingMode: Int,
        sessionParameters: CaptureRequest
    ): String

    /** Adds [surface] as a target of already-built requests. */
    fun addTarget(requests: List<CaptureRequest>, surface: Surface)

    /**
     * Configures [outputs] in constrained high-speed mode, then wraps the
     * configured device in the framework's own high-speed session class, as
     * `createCaptureSession` does after a successful configure. [callback]
     * receives `onConfigured`. Returns null on success, else the reason.
     */
    fun createHighSpeedSession(
        device: CameraDevice,
        outputs: List<OutputConfiguration>,
        sessionParameters: CaptureRequest,
        executor: Executor,
        callback: CameraCaptureSession.StateCallback
    ): String?
}

/** A vendor key and the typed value to set in session parameters and requests. */
internal typealias VendorSetting = Pair<CaptureRequest.Key<Any>, Any>

/**
 * Objective P1: what RAW this phone delivers, and how fast. Opens its own
 * session (the normal capture controller stays closed), streams RAW for a
 * few seconds, and logs `RAW` lines: cadence, exposure, black/white level,
 * per-channel statistics, any vendor RAW-callback results, and one DNG in
 * the app's private files for later offline use (P3). Nothing leaves the
 * phone unless pulled deliberately.
 */
internal class RawProbe(
    private val manager: CameraManager,
    private val request: RawProbeRequest,
    private val vendorSettings: List<VendorSetting>,
    private val outputDir: File,
    private val labHooks: LabCameraHooks?,
    private val onFinished: (String) -> Unit
) {
    private companion object {
        const val TAG = "ProtoCam"
        const val STATS_SAMPLES = 3
        val VENDOR_RESULT_KEYS = listOf(
            "com.qti.chi.rawcbinfo.IdealRaw",
            "com.qti.chi.rawcbinfo.RawSize",
            "com.oplus.isShortRaw"
        )
    }

    private val thread = HandlerThread("ProtoCam-RawProbe").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val characteristics = manager.getCameraCharacteristics(request.cameraId)
    private val layout = RawStats.cfaLayout(
        characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
    )
    private val results = ConcurrentHashMap<Long, TotalCaptureResult>()

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var privateReader: ImageReader? = null
    private var privateCodec: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var privateImages = 0

    /** Non-RAW outputs: the PRIVATE reader and/or the encoder. */
    private val privateSurfaces: List<Surface>
        get() = listOfNotNull(privateReader?.surface, encoderSurface)
    private var startNs = 0L
    private var firstTimestamp = -1L
    private var lastTimestamp = -1L
    private var frames = 0
    private var images = 0
    private var minDelta = Long.MAX_VALUE
    private var maxDelta = 0L
    private var failures = 0
    private var bufferLost = 0
    private var encodedFrames = 0
    private var firstImageTs = -1L
    private var lastImageTs = -1L
    private var minImageDelta = Long.MAX_VALUE
    private var maxImageDelta = 0L
    private var statsTaken = 0
    private var lastStats: RawStats? = null
    private var dngPath: String? = null
    private var firstResultLine: String? = null
    private var finished = false

    private fun formatName(format: Int) = when (format) {
        ImageFormat.RAW_SENSOR -> "RAW_SENSOR"
        ImageFormat.RAW10 -> "RAW10"
        ImageFormat.RAW12 -> "RAW12"
        else -> "0x${Integer.toHexString(format)}"
    }

    @SuppressLint("MissingPermission") // The activity only starts the probe with permission.
    fun start() {
        handler.post {
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val size = map?.getOutputSizes(request.format)?.maxByOrNull { it.width.toLong() * it.height }
            if (size == null) {
                finish("camera ${request.cameraId} offers no ${formatName(request.format)} output")
                return@post
            }
            val minDuration = map.getOutputMinFrameDuration(request.format, size)
            Log.i(
                TAG,
                "> RAW kind=start camera=${request.cameraId} format=${formatName(request.format)} " +
                        "size=${size.width}x${size.height} minFrameDurationNs=$minDuration " +
                        "sessionType=0x${Integer.toHexString(request.sessionType)} " +
                        "vendor=[${vendorSettings.joinToString(",") { "${it.first.name}=${describe(it.second)}" }}] " +
                        "manual=${request.exposureNs != null} configureOnly=${request.configureOnly} " +
                        "privateSize=${request.privateSize?.tag ?: "none"} omitRaw=${request.omitRaw} " +
                        "privateEncoder=${request.privateEncoder} privateUsage=${request.privateUsage}"
            )
            reader = ImageReader.newInstance(size.width, size.height, request.format, 4).apply {
                setOnImageAvailableListener({ onImage(it) }, handler)
            }
            request.privateSize?.let { private ->
                val usage = when (request.privateUsage) {
                    "preview" -> HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_COMPOSER_OVERLAY
                    "none" -> null
                    else -> HardwareBuffer.USAGE_VIDEO_ENCODE or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE
                }
                // Released at once: an unconsumed output would starve the camera of
                // buffers. High-speed configurations need a preview or video consumer.
                if (usage != null) {
                    privateReader = ImageReader.newInstance(
                        private.width,
                        private.height,
                        ImageFormat.PRIVATE,
                        4,
                        usage
                    ).apply {
                        setOnImageAvailableListener({ source ->
                            source.acquireLatestImage()?.use { privateImages++ }
                        }, handler)
                    }
                }
                if (request.privateEncoder) {
                    privateCodec = createEncoder(private).also { codec ->
                        encoderSurface = codec.createInputSurface()
                        codec.start()
                    }
                }
            }
            manager.openCamera(request.cameraId, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camera = device
                    configure(device, minDuration)
                }

                override fun onDisconnected(device: CameraDevice) = finish("camera disconnected")
                override fun onError(device: CameraDevice, error: Int) = finish("camera error $error")
            })
        }
    }

    private fun buildRequest(device: CameraDevice, minDuration: Long): CaptureRequest.Builder =
        device.createCaptureRequest(
            if (request.sessionType == SessionConfiguration.SESSION_HIGH_SPEED) {
                CameraDevice.TEMPLATE_RECORD
            } else {
                CameraDevice.TEMPLATE_PREVIEW
            }
        ).apply {
            val exposure = request.exposureNs
            if (exposure != null) {
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
                set(CaptureRequest.SENSOR_SENSITIVITY, request.iso ?: 100)
                set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(minDuration, exposure))
            } else {
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetRange(minDuration))
            }
            vendorSettings.forEach { (key, value) -> set(key, value) }
        }

    /** High-speed sessions need the private size's fastest fixed range; otherwise RAW's own rate. */
    private fun targetRange(minDuration: Long): Range<Int> {
        val private = request.privateSize
        request.fps?.let { return Range(it, it) }
        if (request.sessionType == SessionConfiguration.SESSION_HIGH_SPEED && private != null) {
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            runCatching { map?.getHighSpeedVideoFpsRangesFor(private.toSize()) }.getOrNull()
                ?.filter { it.lower == it.upper }?.maxByOrNull { it.upper }?.let { return it }
        }
        val fastest = (1_000_000_000L / minDuration).toInt()
        return Range(fastest, fastest)
    }

    private fun outputSurfaces(): List<Surface> = buildList {
        if (!request.omitRaw) add(requireNotNull(reader).surface)
        addAll(privateSurfaces)
    }

    private fun configure(device: CameraDevice, minDuration: Long) {
        val outputs = outputSurfaces().map(::OutputConfiguration)
        if (request.configureOnly) {
            val params = buildRequest(device, minDuration).build()
            val outcome = labHooks?.configure(device, outputs, request.sessionType, params)
                ?: "configure-only needs the lab build"
            Log.i(
                TAG,
                "> RAW kind=configure camera=${request.cameraId} " +
                        "sessionType=0x${Integer.toHexString(request.sessionType)} " +
                        "raw=${!request.omitRaw} privateSize=${request.privateSize?.tag ?: "none"} " +
                        "aeRange=${params.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)} outcome{$outcome}"
            )
            finish(null, "RAW configure: $outcome")
            return
        }
        if (request.forceHighSpeed) {
            configureForcedHighSpeed(device, minDuration)
            return
        }
        val configuration = try {
            SessionConfiguration(
                request.sessionType,
                outputs,
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(configured: CameraCaptureSession) {
                        session = configured
                        startStreaming(device, configured, minDuration)
                    }

                    override fun onConfigureFailed(failed: CameraCaptureSession) =
                        finish("session configuration failed (sessionType=0x${Integer.toHexString(request.sessionType)})")
                }
            ).apply { setSessionParameters(buildRequest(device, minDuration).build()) }
        } catch (error: RuntimeException) {
            finish("session rejected: ${error.javaClass.simpleName}: ${error.message}")
            return
        }
        try {
            device.createCaptureSession(configuration)
        } catch (error: RuntimeException) {
            // High-speed sessions reject RAW client-side; this records exactly how.
            finish("createCaptureSession threw ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private fun configureForcedHighSpeed(device: CameraDevice, minDuration: Long) {
        val hooks = labHooks ?: return finish("forced high speed needs the lab build")
        val private = privateSurfaces.takeIf { it.isNotEmpty() }
            ?: return finish("forced high speed needs raw_private_size")
        if (request.sessionType != SessionConfiguration.SESSION_HIGH_SPEED) {
            return finish("forced high speed needs raw_session_type 1")
        }
        val params = buildRequest(device, minDuration).build()
        val failure = hooks.createHighSpeedSession(
            device,
            outputSurfaces().map(::OutputConfiguration),
            params,
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    // A failed setup has already finished and closed the camera.
                    if (finished) return
                    session = configured
                    val highSpeed = configured as? CameraConstrainedHighSpeedCaptureSession
                        ?: return finish("wrapped session is not high speed: ${configured.javaClass.name}")
                    val base = buildRequest(device, minDuration).apply { private.forEach(::addTarget) }.build()
                    val burst = highSpeed.createHighSpeedRequestList(base)
                    if (!request.omitRaw) hooks.addTarget(burst, requireNotNull(reader).surface)
                    Log.i(
                        TAG,
                        "> RAW kind=burst size=${burst.size} " +
                                "aeRange=${params.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)} " +
                                "rawInRequests=${!request.omitRaw}"
                    )
                    startNs = System.nanoTime()
                    try {
                        highSpeed.setRepeatingBurst(burst, captureCallback, handler)
                    } catch (error: RuntimeException) {
                        return finish("setRepeatingBurst threw ${error.javaClass.simpleName}: ${error.message}")
                    }
                    handler.postDelayed({ finish(null) }, request.seconds * 1000L)
                }

                override fun onConfigureFailed(failed: CameraCaptureSession) =
                    finish("wrapped high-speed session reported configure failure")
            }
        )
        Log.i(TAG, "> RAW kind=forced-session outputs=${outputSurfaces().size} outcome{${failure ?: "created"}}")
        if (failure != null) finish(failure)
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                // Cadence from sensor timestamps: images may be skipped while statistics run.
                if (firstTimestamp < 0) firstTimestamp = timestamp
                if (lastTimestamp >= 0) {
                    val delta = timestamp - lastTimestamp
                    minDelta = minOf(minDelta, delta)
                    maxDelta = maxOf(maxDelta, delta)
                }
                lastTimestamp = timestamp
                frames++
                results[timestamp] = result
                results.keys.removeIf { it < timestamp - 1_000_000_000L }
                if (firstResultLine == null) firstResultLine = describeResult(result)
            }

            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                failures++
            }

            override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, target: Surface, frame: Long) {
                bufferLost++
            }
        }

    private fun startStreaming(device: CameraDevice, configured: CameraCaptureSession, minDuration: Long) {
        val builder = buildRequest(device, minDuration).apply { outputSurfaces().forEach(::addTarget) }
        startNs = System.nanoTime()
        if (configured is CameraConstrainedHighSpeedCaptureSession) {
            // The public high-speed path, for comparison with the forced one.
            val burst = configured.createHighSpeedRequestList(builder.build())
            Log.i(
                TAG,
                "> RAW kind=burst path=public size=${burst.size} " +
                        "aeRange=${builder.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)}"
            )
            configured.setRepeatingBurst(burst, captureCallback, handler)
        } else {
            configured.setRepeatingRequest(builder.build(), captureCallback, handler)
        }
        handler.postDelayed({ finish(null) }, request.seconds * 1000L)
    }

    private fun describeResult(result: TotalCaptureResult): String {
        val vendor = VENDOR_RESULT_KEYS.mapNotNull { name ->
            runCatching { result.get(CaptureResult.Key(name, ByteArray::class.java)) }
                .getOrNull()?.let { "$name=${it.contentToString()}" }
        }
        return "exposureNs=${result.get(CaptureResult.SENSOR_EXPOSURE_TIME)}, " +
                "iso=${result.get(CaptureResult.SENSOR_SENSITIVITY)}, " +
                "frameDurationNs=${result.get(CaptureResult.SENSOR_FRAME_DURATION)}, " +
                "blackLevel=${result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.contentToString()}, " +
                "whiteLevel=${result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)}, " +
                "rawBinning=${result.get(CaptureResult.SENSOR_RAW_BINNING_FACTOR_USED)}, " +
                "vendorResults=[${vendor.joinToString(",")}]"
    }

    private fun onImage(source: ImageReader) {
        val image = source.acquireLatestImage() ?: return
        image.use { frame ->
            if (finished) return
            images++
            val ts = frame.timestamp
            if (firstImageTs < 0) firstImageTs = ts
            if (lastImageTs >= 0) {
                minImageDelta = minOf(minImageDelta, ts - lastImageTs)
                maxImageDelta = maxOf(maxImageDelta, ts - lastImageTs)
            }
            lastImageTs = ts
            val elapsedS = (System.nanoTime() - startNs) / 1e9
            val due = statsTaken < STATS_SAMPLES &&
                    elapsedS >= (statsTaken + 1) * request.seconds / (STATS_SAMPLES + 1.0)
            if (due && frame.format == ImageFormat.RAW_SENSOR && layout != null) {
                statsTaken++
                lastStats = statsOf(frame).also { stats ->
                    Log.i(TAG, "> RAW kind=stats sample=$statsTaken t=${"%.2f".format(elapsedS)}s ${stats.compact()}")
                }
                if (request.saveDng && dngPath == null) saveDng(frame)
            }
        }
    }

    private fun statsOf(frame: Image): RawStats {
        val plane = frame.planes[0]
        val shorts = plane.buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val white = characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
        return RawStats.compute(
            shorts,
            frame.width,
            frame.height,
            plane.rowStride / plane.pixelStride,
            requireNotNull(layout),
            white
        )
    }

    private fun saveDng(frame: Image) {
        val result = results[frame.timestamp] ?: return
        runCatching {
            outputDir.mkdirs()
            val file = File(outputDir, "raw_cam${request.cameraId}_${frame.timestamp}.dng")
            DngCreator(characteristics, result).use { creator ->
                file.outputStream().use { out -> creator.writeImage(out, frame) }
            }
            dngPath = "${file.path} (${file.length()} bytes)"
        }.onFailure { error -> Log.w(TAG, "> RAW DNG write failed: ${error.message}") }
    }

    private fun finish(error: String?, summary: String? = null) {
        if (finished) return
        finished = true
        val elapsedS = if (startNs > 0) (System.nanoTime() - startNs) / 1e9 else 0.0
        val spanS = if (frames > 1) (lastTimestamp - firstTimestamp) / 1e9 else 0.0
        val fps = if (spanS > 0) (frames - 1) / spanS else 0.0
        val line = if (error != null) {
            "> RAW kind=failed camera=${request.cameraId} format=${formatName(request.format)} reason=$error"
        } else {
            "> RAW kind=result camera=${request.cameraId} format=${formatName(request.format)} " +
                    "frames=$frames images=$images elapsedS=${"%.2f".format(elapsedS)} fps=${"%.3f".format(fps)} " +
                    "deltaNs=[${if (frames > 1) minDelta else 0},$maxDelta] failures=$failures " +
                    "bufferLost=$bufferLost encodedFrames=$encodedFrames privateImages=$privateImages imageFps=${"%.3f".format(imageFps())} " +
                    "imageDeltaNs=[${if (images > 1) minImageDelta else 0},$maxImageDelta] " +
                    "firstResult{${firstResultLine ?: "none"}} " +
                    "stats{${lastStats?.compact() ?: "none"}} dng=${dngPath ?: "none"}"
        }
        if (summary == null) {
            if (error != null) Log.e(TAG, line) else Log.i(TAG, line)
        }
        runCatching { session?.close() }
        runCatching { camera?.close() }
        runCatching { reader?.close() }
        runCatching { privateReader?.close() }
        runCatching { privateCodec?.stop() }
        runCatching { privateCodec?.release() }
        runCatching { encoderSurface?.release() }
        thread.quitSafely()
        onFinished(
            summary ?: if (error != null) "RAW probe failed: $error" else "RAW probe: ${"%.1f".format(fps)} FPS"
        )
    }

    /** AVC encoder configured like [VideoRecorder]; encoded output is discarded. */
    private fun createEncoder(size: CaptureResolution): MediaCodec {
        val fps = targetRange(1L).upper.coerceAtLeast(30)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 20_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, maxOf(fps, 120))
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit
                override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    encodedFrames++
                    codec.releaseOutputBuffer(index, false)
                }
                override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) {
                    Log.w(TAG, "> RAW probe encoder error: ${error.diagnosticInfo}")
                }
                override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit
            }, handler)
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
    }

    private fun imageFps(): Double {
        val span = (lastImageTs - firstImageTs) / 1e9
        return if (images > 1 && span > 0) (images - 1) / span else 0.0
    }

    private fun describe(value: Any): String = when (value) {
        is ByteArray -> value.contentToString()
        is IntArray -> value.contentToString()
        is LongArray -> value.contentToString()
        is FloatArray -> value.contentToString()
        else -> value.toString()
    }
}
