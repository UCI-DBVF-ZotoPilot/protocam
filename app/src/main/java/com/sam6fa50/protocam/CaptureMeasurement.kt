package com.sam6fa50.protocam

import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Per-session sensor-side evidence gathered from capture results: timestamp
 * cadence, frame-number continuity, reported AE range, frame duration,
 * capture failures, and buffer loss. Callbacks arrive on the image thread;
 * summaries may be read from any thread.
 */
internal class CaptureMeasurement(
    private val config: CaptureConfig,
    private val plan: HighSpeedCapturePlan,
    fps: Int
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
            Log.d(
                TAG,
                "> Received first high-speed capture result: " +
                        "${config.backend.captureResultState(result)}, ${config.modeTag()}"
            )
        }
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
                "resultCallbackDetachedAtMs=$resultCallbackDetachedAtMs"
    }
}
