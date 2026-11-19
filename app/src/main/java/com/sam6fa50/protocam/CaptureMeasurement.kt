package com.sam6fa50.protocam

import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.TonemapCurve
import android.hardware.camera2.TotalCaptureResult
import android.os.SystemClock
import android.util.Log
import com.sam6fa50.protocam.cv.IspAudit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/** Running min / max / mean of a per-frame metadata value; thread-confined writes. */
internal class MinMaxMean {
    @Volatile var min = Long.MAX_VALUE
        private set
    @Volatile var max = Long.MIN_VALUE
        private set
    @Volatile private var sum = 0.0
    @Volatile var count = 0L
        private set

    fun add(value: Long) {
        if (value < min) min = value
        if (value > max) max = value
        sum += value
        count++
    }

    fun compact(): String =
        if (count == 0L) "n/a" else "[$min,$max] mean=${"%.0f".format(sum / count)}"
}

/**
 * Per-session sensor-side evidence gathered from capture results: timestamp
 * cadence, frame-number continuity, reported AE range, frame duration,
 * exposure, sensitivity, rolling-shutter skew, tone curve, field of view,
 * capture failures, and buffer loss. Callbacks arrive on the image thread;
 * summaries may be read from any thread.
 */
internal class CaptureMeasurement(
    private val config: CaptureConfig,
    private val plan: HighSpeedCapturePlan,
    fps: Int,
    private val optics: CameraOptics? = null
) {
    companion object {
        private const val TAG = "ProtoCam"
    }

    private val startElapsedMs: Long = SystemClock.elapsedRealtime()
    val resultCount = AtomicLong()
    val captureFailures = AtomicLong()
    val flushedFailures = AtomicLong()
    val bufferLost = AtomicLong()
    val frameNumberJumps = AtomicLong()

    @Volatile var lastWindowFps: Double = 0.0
        private set
    @Volatile var smokeWindowSeen = false
        private set
    @Volatile var reportedRange: String = "n/a"
        private set
    @Volatile var minFrameDurationNs = Long.MAX_VALUE
        private set
    @Volatile var maxFrameDurationNs = Long.MIN_VALUE
        private set
    @Volatile var resultCallbackDetachedAtMs = -1L

    // Per-frame metadata the emulation work depends on (Phase 3a).
    val exposureNs = MinMaxMean()
    val sensitivity = MinMaxMean()
    val rollingShutterSkewNs = MinMaxMean()
    @Volatile var tonemap: String = "n/a"
        private set
    @Volatile var fieldOfView: String = "n/a"
        private set

    /** Reported ISP and 3A modes per frame (capture presets, P0-1). */
    val ispAudit = IspAudit()

    private var pendingGap: CadenceMeter.Gap? = null
    private var previousFrameNumber = -1L
    private var firstResult = true

    private val sensorMeter = CadenceMeter(
        expectedPeriodNs = 1e9 / plan.effectiveFps,
        windowIntervals = fps,
        onGap = { gap -> pendingGap = gap }
    )

    fun sensorSummary(): CadenceMeter.Summary = sensorMeter.summary()

    val elapsedMs: Long
        get() = SystemClock.elapsedRealtime() - startElapsedMs

    /** Returns true when this result completed a window at the planned cadence. */
    fun onResult(result: TotalCaptureResult): Boolean {
        val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return false
        if (firstResult) {
            firstResult = false
            fieldOfView = describeFieldOfView(result)
            tonemap = describeTonemap(result)
            Log.d(
                TAG,
                "> Received first high-speed capture result: " +
                        "${config.backend.captureResultState(result)}, fov=$fieldOfView, " +
                        "tonemap=$tonemap, zoomRatio=${result.get(CaptureResult.CONTROL_ZOOM_RATIO)}, " +
                        "activePhysicalId=${result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)}, " +
                        config.modeTag()
            )
        }
        result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let(exposureNs::add)
        result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { sensitivity.add(it.toLong()) }
        result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)?.let(rollingShutterSkewNs::add)
        if (!config.capture.isp.isDefault) ispAudit.record(result)
        resultCount.incrementAndGet()
        val frameNumber = result.frameNumber
        val frameDelta = if (previousFrameNumber >= 0L) frameNumber - previousFrameNumber else 1L
        if (frameDelta != 1L) frameNumberJumps.incrementAndGet()
        result.get(CaptureResult.SENSOR_FRAME_DURATION)?.let { duration ->
            if (duration < minFrameDurationNs) minFrameDurationNs = duration
            if (duration > maxFrameDurationNs) maxFrameDurationNs = duration
        }

        val window = sensorMeter.add(timestamp)
        pendingGap?.let { gap ->
            pendingGap = null
            Log.w(
                TAG,
                "> Sensor timestamp gap: result=${gap.sampleIndex}, " +
                        "previousFrame=$previousFrameNumber, currentFrame=$frameNumber, " +
                        "frameDelta=$frameDelta, delta=${gap.deltaNs} ns, " +
                        "inferredMissing=${gap.missingSlots}, " +
                        "sinceFirstMs=${gap.sinceFirstNs / 1_000_000}, " +
                        // Absolute sensor clock of the frame after the gap, for
                        // exact alignment with system traces.
                        "sensorTsNs=$timestamp, " +
                        "exposureNs=${result.get(CaptureResult.SENSOR_EXPOSURE_TIME)}, " +
                        "iso=${result.get(CaptureResult.SENSOR_SENSITIVITY)}, " +
                        "frameDurationNs=${result.get(CaptureResult.SENSOR_FRAME_DURATION)}, " +
                        "aeState=${result.get(CaptureResult.CONTROL_AE_STATE)}, " +
                        "${config.backend.captureResultState(result)}, ${config.modeTag()}"
            )
        }
        previousFrameNumber = frameNumber
        if (window == null) return false

        lastWindowFps = window.fps
        // Sampled once per window: reading the curve allocates.
        tonemap = describeTonemap(result)
        reportedRange = result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE).toString()
        Log.d(
            TAG,
            ("> High-speed sensor FPS=%.3f, resultDuration=%s ns, exposure=%s ns, ISO=%s, " +
                    "AE=%s, reportedRange=%s, delta=[%d,%d] ns, %s").format(
                window.fps,
                result.get(CaptureResult.SENSOR_FRAME_DURATION),
                result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                result.get(CaptureResult.SENSOR_SENSITIVITY),
                result.get(CaptureResult.CONTROL_AE_MODE),
                reportedRange,
                window.minDeltaNs,
                window.maxDeltaNs,
                config.modeTag(window.fps)
            )
        )
        val relativeError = abs(window.fps - plan.effectiveFps) / plan.effectiveFps
        val atPlannedCadence = relativeError <= 0.01
        if (atPlannedCadence) smokeWindowSeen = true
        return atPlannedCadence
    }

    /**
     * Output-stream field of view from the reported crop region and the
     * lens, and whether the OV9281 board's 70 deg is reachable from it.
     */
    private fun describeFieldOfView(result: TotalCaptureResult): String {
        val lens = optics ?: return "n/a (no optics metadata)"
        val crop = result.get(CaptureResult.SCALER_CROP_REGION) ?: return "n/a (no crop region)"
        val fov = FieldOfView.of(
            lens,
            crop,
            config.sourceResolution.width,
            config.sourceResolution.height
        )
        return "${fov.compact()} crop=${crop.width()}x${crop.height()}@${crop.left},${crop.top} " +
                "reaches70=${FieldOfView.reaches(fov, 70.0)}"
    }

    /** Tone-map mode and whether the HAL reports the curve it actually used. */
    private fun describeTonemap(result: TotalCaptureResult): String {
        val mode = result.get(CaptureResult.TONEMAP_MODE)
        val points = result.get(CaptureResult.TONEMAP_CURVE)
            ?.getPointCount(TonemapCurve.CHANNEL_GREEN)
        return "mode=${mode ?: "n/a"},curvePoints=${points ?: 0}"
    }

    fun onFailure(failure: CaptureFailure) {
        if (failure.reason == CaptureFailure.REASON_FLUSHED) {
            flushedFailures.incrementAndGet()
            return
        }
        val count = captureFailures.incrementAndGet()
        if (count <= 5L || count % 100L == 0L) {
            Log.e(
                TAG,
                "> High-speed capture failed: frame=${failure.frameNumber}, " +
                        "reason=${failure.reason}, total=$count, ${config.modeTag()}"
            )
        }
    }

    fun onBufferLost(frameNumber: Long) {
        val count = bufferLost.incrementAndGet()
        if (count <= 5L || count % 100L == 0L) {
            Log.e(
                TAG,
                "> High-speed capture buffer lost: frame=$frameNumber, total=$count, " +
                        config.modeTag()
            )
        }
    }

    fun compact(): String {
        val sensor = sensorSummary()
        val durations = if (minFrameDurationNs <= maxFrameDurationNs) {
            "[$minFrameDurationNs,$maxFrameDurationNs]"
        } else {
            "n/a"
        }
        return "sensor{${sensor.compact()}}, sensorGapsAtMs=${
            sensor.gaps.take(12).map { it.sinceFirstNs / 1_000_000 }
        }, results=${resultCount.get()}, captureFailures=${captureFailures.get()}, " +
                "flushed=${flushedFailures.get()}, bufferLost=${bufferLost.get()}, " +
                "frameNumberJumps=${frameNumberJumps.get()}, frameDurationNs=$durations, " +
                "reportedRange=$reportedRange, " +
                "exposureNs=${exposureNs.compact()}, iso=${sensitivity.compact()}, " +
                "rsSkewNs=${rollingShutterSkewNs.compact()}, tonemap{$tonemap}, " +
                "fov{$fieldOfView}, " +
                "resultCallbackDetachedAtMs=$resultCallbackDetachedAtMs"
    }
}
