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
import android.util.Size
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import com.sam6fa50.protocam.raw.RawProgress

/** What `--ez raw_probe true` asks for; see [LaunchRequest]. */
internal data class RawProbeRequest(
    val cameraId: String,
    val seconds: Int,
    /** `RAW_SENSOR` (16-bit), `RAW10`, `RAW12` (packed) or `RAW_PRIVATE` (opaque); see [RawFormats]. */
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
    /**
     * Adds a PRIVATE output of this size, as high-speed sessions need: an
     * ImageReader with preview usage (GPU texture + composer, like a
     * SurfaceTexture), released at once.
     */
    val privateSize: CaptureResolution? = null,
    /**
     * Lab: stream RAW in a constrained high-speed session. A normal session
     * is opened with the PRIVATE output, the device is reconfigured with RAW
     * added (the service and HAL accept it; only the app-side check refuses),
     * and RAW is added to the framework-generated burst.
     */
    val forceHighSpeed: Boolean = false,
    /** Adds a real AVC encoder input surface (output discarded), like the capture controller's. */
    val privateEncoder: Boolean = false,
    /** Fixed high-speed rate; null = the private size's fastest advertised fixed range. */
    val fps: Int? = null,
    /**
     * Records RAW frames (0 = off) to `files/raw/seq_<time>/`; see
     * [RawSequenceRecorder]. Stream mode: the first N arrivals. Ring mode:
     * the last N frames before the probe ends. Only the newest sequence is
     * kept, and N is cut to the free space (minus a reserve) on the phone.
     */
    val recordFrames: Int = 0,
    /** Stream mode: copy buffers between the camera and the disk writer. */
    val recordBuffers: Int = 16,
    val recordRing: Boolean = false,
    /**
     * RAW size to configure instead of the largest advertised one. With the
     * lab hooks (forced or configure-only) it may be unadvertised, e.g. the
     * vendor-listed 8192x6144, or RAW12 at the binned size.
     */
    val forcedSize: CaptureResolution? = null,
    /**
     * Asks for the lens shading map in results and saves the first one as
     * `lens_shading.csv` (with the sequence when recording): RAW carries the
     * phone's uncorrected vignetting, which offline emulation divides out.
     */
    val shadingMap: Boolean = false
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
    /**
     * Optional capture backend whose high-speed plan drives the forced path
     * (e.g. `qualcomm_hidden` for exact 100 FPS): its ranges, vendor request
     * settings, and post-validation request rewrite. Null = fixed ranges.
     */
    private val backend: CaptureBackend? = null,
    /** Device state (thermal, battery, radios) appended to the evidence line. */
    private val deviceState: () -> String = { "" },
    /** Extra `key=value` lines for a recording's `header.txt` (trigger, labels, device state). */
    private val headerExtras: Map<String, String> = emptyMap(),
    private val onFinished: (String) -> Unit
) {
    /** Live counters for the UI; updated on every capture result. */
    @Volatile private var liveProgress = RawProgress()

    fun progress(): RawProgress = liveProgress.copy(
        written = recorder?.writtenFrames ?: 0,
        dropped = recorder?.droppedFrames ?: 0,
        recordTarget = recorder?.limit ?: 0
    )

    private companion object {
        const val TAG = "ProtoCam"
        const val STATS_SAMPLES = 3
        const val RECORD_DRAIN_MS = 300L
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
    private var plan: HighSpeedCapturePlan? = null
    // Statistics and DNG writing run here on a copy, so the camera thread
    // releases RAW images at once (synchronous statistics cost frames).
    private val statsExecutor = Executors.newSingleThreadExecutor { Thread(it, "ProtoCam-RawStats") }
    private var recorder: RawSequenceRecorder? = null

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
    private var exposureMin = Long.MAX_VALUE
    private var exposureMax = 0L
    private var isoMin = Int.MAX_VALUE
    private var isoMax = 0
    private var failures = 0
    private var bufferLost = 0
    private var encodedFrames = 0
    private var firstImageTs = -1L
    private var lastImageTs = -1L
    private var minImageDelta = Long.MAX_VALUE
    private var maxImageDelta = 0L
    private var statsTaken = 0
    @Volatile private var lastStats: RawStats? = null
    @Volatile private var dngPath: String? = null
    private var firstResultLine: String? = null
    private var finished = false

    private fun formatName(format: Int) = RawFormats.name(format)

    /** Planned frame time: the backend plan's rate, else the requested one. */
    private val expectedFrameNs: Long?
        get() = (plan?.effectiveFps ?: request.fps?.toDouble())?.takeIf { it > 0 }?.let { (1e9 / it).toLong() }

    private var rawSize: Size? = null

    @SuppressLint("MissingPermission") // The activity only starts the probe with permission.
    fun start() {
        handler.post {
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val advertised = runCatching { map?.getOutputSizes(request.format) }.getOrNull().orEmpty()
            val forced = request.forcedSize?.let { Size(it.width, it.height) }
            val labPath = labHooks != null && (request.forceHighSpeed || request.configureOnly)
            val size = when {
                forced != null && (forced in advertised || labPath) -> forced
                forced != null -> {
                    finish("${formatName(request.format)} ${forced.width}x${forced.height} is not advertised; " +
                            "unadvertised sizes need the lab forced or configure-only path")
                    return@post
                }
                else -> advertised.maxByOrNull { it.width.toLong() * it.height }
            }
            if (size == null) {
                finish(
                    "camera ${request.cameraId} offers no ${formatName(request.format)} output " +
                            "(raw_size WxH tries an unadvertised one on the lab forced path)"
                )
                return@post
            }
            rawSize = size
            // Unadvertised format/size pairs have no published minimum; assume 30 FPS.
            val minDuration = runCatching { map?.getOutputMinFrameDuration(request.format, size) }
                .getOrNull()?.takeIf { it > 0 } ?: 33_333_333L
            Log.i(
                TAG,
                "> RAW kind=start camera=${request.cameraId} format=${formatName(request.format)} " +
                        "size=${size.width}x${size.height} minFrameDurationNs=$minDuration " +
                        "sessionType=0x${Integer.toHexString(request.sessionType)} " +
                        "vendor=[${vendorSettings.joinToString(",") { "${it.first.name}=${CameraValues.describe(it.second)}" }}] " +
                        "manual=${request.exposureNs != null} configureOnly=${request.configureOnly} " +
                        "privateSize=${request.privateSize?.tag ?: "none"} " +
                        "privateEncoder=${request.privateEncoder} " +
                        "advertised=${size in advertised} record=${request.recordFrames}" +
                        (if (request.recordFrames > 0) "/${if (request.recordRing) "ring" else "stream"}" else "")
            )
            val activeBackend = backend
            val private = request.privateSize
            if (activeBackend != null && private != null &&
                request.sessionType == SessionConfiguration.SESSION_HIGH_SPEED
            ) {
                val fps = request.fps ?: activeBackend.defaultFrameRate(request.cameraId, characteristics)
                if (fps == null) {
                    finish("backend ${activeBackend.id} has no default rate for camera ${request.cameraId}")
                    return@post
                }
                plan = try {
                    activeBackend.createHighSpeedPlan(request.cameraId, characteristics, private, fps)
                } catch (error: RuntimeException) {
                    finish("backend ${activeBackend.id} plan failed: ${error.message}")
                    return@post
                }
                Log.i(
                    TAG,
                    "> RAW kind=plan backend=${activeBackend.id} fps=$fps " +
                            "requestRange=${plan?.requestFpsRange} sessionRange=${plan?.sessionFpsRange} " +
                            "effectiveFps=${plan?.effectiveFps} ${plan?.detail}"
                )
            }
            if (request.recordFrames > 0) {
                recorder = RawSequenceRecorder(
                    outputDir,
                    request.recordFrames,
                    RawSequenceHeader.describe(characteristics, request, size, backend?.id, plan) +
                            headerExtras.entries.joinToString("") { (key, value) -> "$key=$value\n" },
                    RawFormats.frameBytesBound(request.format, size.width, size.height),
                    request.recordBuffers,
                    request.recordRing,
                    expectedFrameNs
                ).also { active ->
                    Log.i(
                        TAG,
                        "> RAW kind=record-start dir=${active.dir.path} limit=${active.limit} " +
                                "buffers=${active.buffers} requested=${request.recordFrames}"
                    )
                }
            }
            // The recorder copies and releases at once; statistics use a copy too.
            val maxImages = 8
            reader = ImageReader.newInstance(size.width, size.height, request.format, maxImages).apply {
                setOnImageAvailableListener({ onImage(it) }, handler)
            }
            request.privateSize?.let { private ->
                // Released at once: an unconsumed output would starve the camera of
                // buffers. High-speed configurations need a preview or video consumer.
                privateReader = ImageReader.newInstance(
                    private.width,
                    private.height,
                    ImageFormat.PRIVATE,
                    4,
                    HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_COMPOSER_OVERLAY
                ).apply {
                    setOnImageAvailableListener({ source ->
                        source.acquireLatestImage()?.use { privateImages++ }
                    }, handler)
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
                    // Cancelled while the open was pending: hand the camera straight back.
                    if (finished) return device.close()
                    camera = device
                    configure(device, minDuration)
                }

                override fun onDisconnected(device: CameraDevice) = finish("camera disconnected")
                override fun onError(device: CameraDevice, error: Int) = finish("camera error $error")
            })
        }
    }

    private fun buildRequest(
        device: CameraDevice,
        minDuration: Long,
        forSession: Boolean = false
    ): CaptureRequest.Builder =
        device.createCaptureRequest(
            if (request.sessionType == SessionConfiguration.SESSION_HIGH_SPEED) {
                CameraDevice.TEMPLATE_RECORD
            } else {
                CameraDevice.TEMPLATE_PREVIEW
            }
        ).apply {
            val exposure = request.exposureNs
            val highSpeed = request.sessionType == SessionConfiguration.SESSION_HIGH_SPEED
            val planned = plan?.let { if (forSession) it.sessionFpsRange else it.requestFpsRange }
            if (exposure != null) {
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
                set(CaptureRequest.SENSOR_SENSITIVITY, request.iso ?: 100)
                // The planned frame time, not RAW's advertised 30 FPS minimum.
                set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(expectedFrameNs ?: minDuration, exposure))
            }
            // High-speed request lists need the range even with AE off.
            if (exposure == null || highSpeed) {
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, planned ?: targetRange(minDuration))
            }
            plan?.let { backend?.applyRequestSettings(this, characteristics, it) }
            if (request.shadingMap) {
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            }
            vendorSettings.forEach { (key, value) -> set(key, value) }
        }

    /** High-speed sessions need the private size's fastest fixed range; otherwise RAW's own rate. */
    private fun targetRange(minDuration: Long): Range<Int> {
        val private = request.privateSize
        plan?.let { return Range(it.effectiveFps.toInt(), it.effectiveFps.toInt()) }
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
        add(requireNotNull(reader).surface)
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
                        "privateSize=${request.privateSize?.tag ?: "none"} " +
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
        val params = buildRequest(device, minDuration, forSession = true).build()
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
                    val generated = highSpeed.createHighSpeedRequestList(base)
                    // The backend's own last step (the exact-range rewrite for qualcomm_hidden).
                    val burst = plan?.let { active ->
                        backend?.finalizeGeneratedRequests(highSpeed, generated, active)
                    } ?: generated
                    hooks.addTarget(burst, requireNotNull(reader).surface)
                    Log.i(
                        TAG,
                        "> RAW kind=burst size=${burst.size} " +
                                "sessionRange=${params.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)} " +
                                "requestRange=${burst.firstOrNull()?.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)} " +
                                "backend=${backend?.id ?: "none"}"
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
                result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let {
                    exposureMin = minOf(exposureMin, it)
                    exposureMax = maxOf(exposureMax, it)
                }
                result.get(CaptureResult.SENSOR_SENSITIVITY)?.let {
                    isoMin = minOf(isoMin, it)
                    isoMax = maxOf(isoMax, it)
                }
                recorder?.onResult(timestamp, frameMetadata(result))
                liveProgress = RawProgress(
                    frames = frames,
                    maxDeltaNs = maxDelta,
                    expectedFrameNs = expectedFrameNs
                )
                if (request.shadingMap && shadingPath == null) saveShadingMap(result)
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

    private var shadingPath: String? = null

    /** `row,column,r,geven,godd,b` gains of the first result's lens shading map. */
    private fun saveShadingMap(result: TotalCaptureResult) {
        val map = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP) ?: return
        runCatching {
            val file = File(recorder?.dir ?: outputDir.apply { mkdirs() }, "lens_shading.csv")
            file.printWriter().use { out ->
                out.println("row,column,r,geven,godd,b")
                for (row in 0 until map.rowCount) {
                    for (column in 0 until map.columnCount) {
                        val gains = (0..3).joinToString(",") { channel ->
                            "%.5f".format(map.getGainFactor(channel, column, row))
                        }
                        out.println("$row,$column,$gains")
                    }
                }
            }
            shadingPath = "${file.path} (${map.columnCount}x${map.rowCount})"
            Log.i(TAG, "> RAW kind=shading saved=$shadingPath")
        }.onFailure { error -> Log.w(TAG, "> RAW shading map write failed: ${error.message}") }
    }

    private fun frameMetadata(result: TotalCaptureResult): RawFrameMetadata {
        val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        return RawFrameMetadata(
            exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
            frameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION),
            rollingShutterSkewNs = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
            dynamicBlackLevel = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL),
            wbGains = gains?.let { floatArrayOf(it.red, it.greenEven, it.greenOdd, it.blue) },
            focusDistanceDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
        )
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
                "rollingShutterSkewNs=${result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)}, " +
                "vendorResults=[${vendor.joinToString(",")}]"
    }

    private fun onImage(source: ImageReader) {
        recorder?.let { active ->
            // Every frame, in order: copied into the recorder's pool and released.
            while (true) {
                val image = try {
                    source.acquireNextImage()
                } catch (error: IllegalStateException) {
                    active.acquireFailures++
                    null
                } ?: return
                image.use { frame ->
                    if (finished) return
                    countImage(frame.timestamp)
                    active.offer(frame)
                }
            }
        }
        val image = source.acquireLatestImage() ?: return
        image.use { frame ->
            if (finished) return
            val ts = frame.timestamp
            countImage(ts)
            val elapsedS = (System.nanoTime() - startNs) / 1e9
            val due = statsTaken < STATS_SAMPLES &&
                    elapsedS >= (statsTaken + 1) * request.seconds / (STATS_SAMPLES + 1.0)
            // RAW_PRIVATE whose plane is exactly packed-RAW10 sized is decoded as RAW10
            // (labelled asRaw10): a check of the guess without copying footage off the phone.
            val privateAsRaw10 = frame.format == ImageFormat.RAW_PRIVATE && frame.planes.isNotEmpty() &&
                    frame.planes[0].buffer.remaining().toLong() == frame.width.toLong() * frame.height * 10 / 8
            if (due && layout != null && frame.planes.isNotEmpty() &&
                (RawFormats.bitsPerPixel(frame.format) > 0 || privateAsRaw10)
            ) {
                statsTaken++
                val sample = statsTaken
                val plane = frame.planes[0]
                val copy = ByteBuffer.allocateDirect(plane.buffer.remaining()).order(ByteOrder.LITTLE_ENDIAN)
                copy.put(plane.buffer.duplicate()).flip()
                val shape = if (privateAsRaw10) {
                    FrameShape(ImageFormat.RAW10, frame.width, frame.height, frame.width * 10 / 8, 0, ts)
                } else {
                    FrameShape(frame.format, frame.width, frame.height, plane.rowStride, plane.pixelStride, ts)
                }
                statsExecutor.execute {
                    val stats = statsOf(copy, shape)
                    lastStats = stats
                    Log.i(
                        TAG,
                        "> RAW kind=stats sample=$sample t=${"%.2f".format(elapsedS)}s " +
                                (if (privateAsRaw10) "asRaw10 " else "") + stats.compact()
                    )
                    if (request.saveDng && dngPath == null && shape.format == ImageFormat.RAW_SENSOR) {
                        saveDng(copy, shape)
                    }
                }
            }
        }
    }

    /** What the off-thread statistics and DNG writer need from an image. */
    private class FrameShape(
        val format: Int,
        val width: Int,
        val height: Int,
        val rowStride: Int,
        val pixelStride: Int,
        val timestamp: Long
    )

    private fun countImage(ts: Long) {
        images++
        if (firstImageTs < 0) firstImageTs = ts
        if (lastImageTs >= 0) {
            minImageDelta = minOf(minImageDelta, ts - lastImageTs)
            maxImageDelta = maxOf(maxImageDelta, ts - lastImageTs)
        }
        lastImageTs = ts
    }

    private fun statsOf(data: ByteBuffer, shape: FrameShape): RawStats {
        val white = characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
        if (shape.format == ImageFormat.RAW10) {
            return RawStats.computeRaw10(data, shape.width, shape.height, shape.rowStride, requireNotNull(layout), white)
        }
        if (shape.format == ImageFormat.RAW12) {
            return RawStats.computeRaw12(data, shape.width, shape.height, shape.rowStride, requireNotNull(layout), white)
        }
        return RawStats.compute(
            data.asShortBuffer(),
            shape.width,
            shape.height,
            shape.rowStride / shape.pixelStride,
            requireNotNull(layout),
            white
        )
    }

    /** DNG from a 16-bit copy; needs unpadded rows (true for this sensor) and the frame's result. */
    private fun saveDng(data: ByteBuffer, shape: FrameShape) {
        val result = results[shape.timestamp] ?: return
        if (shape.rowStride != shape.width * 2) return
        runCatching {
            outputDir.mkdirs()
            val file = File(outputDir, "raw_cam${request.cameraId}_${shape.timestamp}.dng")
            DngCreator(characteristics, result).use { creator ->
                file.outputStream().use { out ->
                    creator.writeByteBuffer(out, Size(shape.width, shape.height), data.duplicate().rewind() as ByteBuffer, 0)
                }
            }
            dngPath = "${file.path} (${file.length()} bytes)"
        }.onFailure { error -> Log.w(TAG, "> RAW DNG write failed: ${error.message}") }
    }

    private var draining = false

    /**
     * Ends the probe now: the camera closes, and a recording still writes
     * what it has (CSVs, summary). Safe after it has finished.
     */
    fun cancel() {
        handler.post { finish("cancelled: activity destroyed") }
    }

    /**
     * Ends the probe. A recording run first stops the repeating burst and
     * waits [RECORD_DRAIN_MS] so in-flight frames and their results (the
     * last frames' metadata) arrive before the camera closes.
     */
    private fun finish(error: String?, summary: String? = null) {
        if (finished) return
        val clean = error == null && summary == null
        if (clean && recorder != null && session != null && !draining) {
            draining = true
            runCatching { session?.stopRepeating() }
            handler.postDelayed({ completeFinish(null, null) }, RECORD_DRAIN_MS)
            return
        }
        if (draining && clean) return
        completeFinish(error, summary)
    }

    private fun completeFinish(error: String?, summary: String?) {
        if (finished) return
        finished = true
        statsExecutor.shutdown()
        statsExecutor.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS)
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
                    "exposureNsRange=[${if (frames > 0) exposureMin else 0},$exposureMax] " +
                    "isoRange=[${if (frames > 0) isoMin else 0},$isoMax] " +
                    "firstResult{${firstResultLine ?: "none"}} " +
                    "stats{${lastStats?.compact() ?: "none"}} dng=${dngPath ?: "none"} " +
                    "shading=${if (request.shadingMap) shadingPath ?: "not-delivered" else "off"}"
        }
        if (summary == null) {
            if (error != null) Log.e(TAG, line) else Log.i(TAG, line)
        }
        // Stop the camera first: a ring recording writes for a few seconds.
        runCatching { session?.close() }
        runCatching { camera?.close() }
        val recordSummary = recorder?.finish()?.also { Log.i(TAG, "> RAW kind=record $it") }
        if (summary == null) logEvidence(error, fps, recordSummary)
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

    /**
     * One `QUAL kind=raw` line per run, like the video modes' evidence:
     * the mode, the measured cadence against the plan, losses, the
     * recording's outcome, and the device state. Verdict `clean` needs no
     * failures, no lost buffers, no sensor interval over 1.5x the planned
     * frame time, and (when recording) no dropped frames.
     */
    private fun logEvidence(error: String?, fps: Double, recordSummary: String?) {
        val size = rawSize
        val expected = expectedFrameNs
        val dropped = recorder?.droppedFrames ?: 0
        val cadenceClean = expected == null || frames < 2 || maxDelta * 2 <= expected * 3
        val verdict = when {
            error != null -> "failed"
            frames == 0 -> "no-frames"
            failures == 0 && bufferLost == 0 && dropped == 0 && cadenceClean -> "clean"
            else -> "lossy"
        }
        Log.i(
            TAG,
            "> QUAL kind=raw, mode=${formatName(request.format)} ${size?.width}x${size?.height}" +
                    "@${request.fps ?: "auto"} cam=${request.cameraId} " +
                    "path=${if (request.forceHighSpeed) "forced-hs" else "session-0x${Integer.toHexString(request.sessionType)}"} " +
                    "backend=${backend?.id ?: "none"}, fps=${"%.3f".format(fps)}, expectedFrameNs=${expected ?: "n/a"}, " +
                    "deltaNs=[${if (frames > 1) minDelta else 0},$maxDelta], frames=$frames, images=$images, " +
                    "failures=$failures, bufferLost=$bufferLost, recordDropped=$dropped, " +
                    "record{${recordSummary ?: "off"}}, verdict=$verdict${error?.let { ", reason=$it" } ?: ""}" +
                    deviceState().let { if (it.isEmpty()) "" else ", $it" }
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
}
