package com.sam6fa50.protocam.take

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.os.SystemClock
import android.util.Log
import com.sam6fa50.protocam.CaptureConfig
import com.sam6fa50.protocam.EncodedTakeStats
import com.sam6fa50.protocam.HighSpeedCapturePlan
import com.sam6fa50.protocam.cv.IspAudit
import com.sam6fa50.protocam.cv.frameDurationNs
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Everything recorded about one take beside the MP4 (handoff P0-4 and P1-3):
 * per-frame capture results, the IMU log, device state and labels at start
 * and stop. When the take ends, [finish] joins the results with the encoded
 * samples and publishes `<take>.json`, `<take>_frames.csv`,
 * `<take>_drops.csv` and `<take>_imu.csv` to Documents/ProtoCam. Results
 * arrive on the camera thread and [finish] on the encoder thread; the
 * joining and writing run on [writer], so neither waits on storage.
 */
internal class TakeSession(
    private val context: Context,
    private val config: CaptureConfig,
    private val characteristics: CameraCharacteristics?,
    private val plan: HighSpeedCapturePlan,
    private val labelsAtStart: TakeLabels,
    /** Labels as they stand when the take ends (edits during a take count). */
    private val labelsNow: () -> TakeLabels,
    /** True while the per-frame result callback has been attached for the whole take. */
    private val resultsCovered: () -> Boolean
) {
    companion object {
        private const val TAG = "ProtoCam"
        private val writer: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "ProtoCam-take-writer")
        }
    }

    private val tempDir = File(context.cacheDir, "take-${System.nanoTime()}").apply { mkdirs() }
    private val imu = ImuLogger(context, File(tempDir, "imu.csv"))
    private val audit = IspAudit()
    private val results = ArrayList<FrameResult>()
    private val startBoottimeNs = SystemClock.elapsedRealtimeNanos()
    private val startMonotonicNs = System.nanoTime()
    private val startWallMs = System.currentTimeMillis()
    private val stateAtStart = TakeSidecar.deviceState(context)
    @Volatile private var finished = false

    fun start() {
        imu.start()
        Log.d(TAG, "> Take session started: labels={${labelsAtStart.format()}}, temp=${tempDir.name}")
    }

    /** Camera result thread. */
    fun onResult(result: CaptureResult) {
        if (finished) return
        val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        audit.record(result)
        val frame = FrameResult(
            sensorTimestampNs = timestamp,
            frameNumber = result.frameNumber,
            exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
            focusDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
            arrivalBoottimeNs = SystemClock.elapsedRealtimeNanos()
        )
        synchronized(results) { results += frame }
    }

    /** Encoder thread, once per take; [take] null means the take was discarded. */
    fun finish(take: EncodedTakeStats.Summary?) {
        if (finished) return
        finished = true
        val covered = resultsCovered()
        val labelsAtStop = labelsNow()
        val stateAtStop = TakeSidecar.deviceState(context)
        writer.execute {
            try {
                val imuResult = imu.stop()
                if (take == null || take.fileName == null || take.frames.isEmpty()) {
                    Log.w(TAG, "> Take session: no saved video; sidecar skipped")
                    return@execute
                }
                publish(take, covered, labelsAtStop, stateAtStop, imuResult)
            } catch (error: Exception) {
                Log.e(TAG, "> Take sidecar failed", error)
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    private fun publish(
        take: EncodedTakeStats.Summary,
        covered: Boolean,
        labelsAtStop: TakeLabels,
        stateAtStop: JSONObject,
        imuResult: ImuLogger.Result
    ) {
        val frames = synchronized(results) { results.toList() }
        val joined = TakeFrames.join(take.frames, frames, plan.frameDurationNs().coerceAtLeast(1L), covered)
        val base = take.fileName!!.removeSuffix(".mp4")
        val names = mapOf(
            "frames" to "${base}_frames.csv",
            "drops" to "${base}_drops.csv",
            "imu" to "${base}_imu.csv"
        )
        val framesFile = File(tempDir, "frames.csv")
        framesFile.bufferedWriter().use { out ->
            out.append(TakeFrames.FRAMES_HEADER).append('\n')
            joined.rows.forEach { out.append(TakeFrames.frameCsv(it)).append('\n') }
        }
        val dropsText = buildString {
            append(TakeFrames.DROPS_HEADER).append('\n')
            joined.drops.forEach { append(TakeFrames.dropCsv(it)).append('\n') }
        }
        val json = JSONObject()
            .put("format", TakeSidecar.FORMAT)
            .put("formatVersion", TakeSidecar.FORMAT_VERSION)
            .put("video", JSONObject().put("fileName", take.fileName).put("relativePath", "Movies/ProtoCam"))
            .put("files", JSONObject().apply { names.forEach { (key, name) -> put(key, name) } })
            .put("device", TakeSidecar.device())
            .put("app", TakeSidecar.app(context))
            .put("capture", TakeSidecar.capture(config, plan.detail))
            .put("cadence", TakeSidecar.cadence(joined, covered, frames.size))
            .put("encoder", TakeSidecar.encoder(config, take, config.requestedFps))
            .put("isp", audit.json())
            .put("clocks", TakeSidecar.clocks(characteristics, startBoottimeNs, startMonotonicNs, startWallMs))
            .put("deviceState", JSONObject().put("start", stateAtStart).put("stop", stateAtStop))
            .put("labels", JSONObject().put("atStart", TakeSidecar.labels(labelsAtStart)).put("atStop", TakeSidecar.labels(labelsAtStop)))
            .put("imu", TakeSidecar.imu(imuResult))
        TakeFiles.publish(context, names.getValue("frames"), "text/csv", source = framesFile)
        TakeFiles.publish(context, names.getValue("drops"), "text/csv", text = dropsText)
        TakeFiles.publish(context, names.getValue("imu"), "text/csv", source = imuResult.file)
        TakeFiles.publish(context, "$base.json", "application/json", text = json.toString(2))
        Log.d(
            TAG,
            "> Take sidecar written: ${TakeFiles.RELATIVE_PATH}/$base.json, samples=${take.frames.size}, " +
                    "resultsMatched=${joined.matchedResults}/${frames.size}, resultsCoverTake=$covered, " +
                    "missing=${joined.missingSlots} " +
                    joined.drops.groupBy { it.provenance }.mapValues { (_, d) -> d.sumOf { it.missingSlots } } +
                    ", imuSamples=${imuResult.samples} " +
                    imuResult.sensors.joinToString(",", "{", "}") { "${it.label}:${it.samples}" } +
                    ", labels={${labelsAtStop.format()}}"
        )
    }
}
