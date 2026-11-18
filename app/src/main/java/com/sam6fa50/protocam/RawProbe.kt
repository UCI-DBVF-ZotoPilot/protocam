package com.sam6fa50.protocam

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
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
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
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
    val saveDng: Boolean
)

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
    private var startNs = 0L
    private var firstTimestamp = -1L
    private var lastTimestamp = -1L
    private var frames = 0
    private var images = 0
    private var minDelta = Long.MAX_VALUE
    private var maxDelta = 0L
    private var failures = 0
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
                        "manual=${request.exposureNs != null}"
            )
            reader = ImageReader.newInstance(size.width, size.height, request.format, 4).apply {
                setOnImageAvailableListener({ onImage(it) }, handler)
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
        device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            val exposure = request.exposureNs
            if (exposure != null) {
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
                set(CaptureRequest.SENSOR_SENSITIVITY, request.iso ?: 100)
                set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(minDuration, exposure))
            } else {
                val fastest = (1_000_000_000L / minDuration).toInt()
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fastest, fastest))
            }
            vendorSettings.forEach { (key, value) -> set(key, value) }
        }

    private fun configure(device: CameraDevice, minDuration: Long) {
        val surface = requireNotNull(reader).surface
        val configuration = try {
            SessionConfiguration(
                request.sessionType,
                listOf(OutputConfiguration(surface)),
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

    private fun startStreaming(device: CameraDevice, configured: CameraCaptureSession, minDuration: Long) {
        val builder = buildRequest(device, minDuration).apply { addTarget(requireNotNull(reader).surface) }
        startNs = System.nanoTime()
        configured.setRepeatingRequest(builder.build(), object : CameraCaptureSession.CaptureCallback() {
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
        }, handler)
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

    private fun finish(error: String?) {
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
                    "firstResult{${firstResultLine ?: "none"}} " +
                    "stats{${lastStats?.compact() ?: "none"}} dng=${dngPath ?: "none"}"
        }
        if (error != null) Log.e(TAG, line) else Log.i(TAG, line)
        runCatching { session?.close() }
        runCatching { camera?.close() }
        runCatching { reader?.close() }
        thread.quitSafely()
        onFinished(if (error != null) "RAW probe failed: $error" else "RAW probe: ${"%.1f".format(fps)} FPS")
    }

    private fun describe(value: Any): String = when (value) {
        is ByteArray -> value.contentToString()
        is IntArray -> value.contentToString()
        is LongArray -> value.contentToString()
        is FloatArray -> value.contentToString()
        else -> value.toString()
    }
}
