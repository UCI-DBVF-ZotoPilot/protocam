package com.sam6fa50.protocam.take

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.sam6fa50.protocam.CaptureConfig
import com.sam6fa50.protocam.EncodedTakeStats
import com.sam6fa50.protocam.FrameEffect
import com.sam6fa50.protocam.emulation.Param
import org.json.JSONArray
import org.json.JSONObject

/**
 * Builders for the take sidecar JSON (`<take>.json`); the format is
 * documented in `docs/take-format.md`. Bump [FORMAT_VERSION] when a field changes
 * meaning or is removed; adding fields does not need a bump.
 */
internal object TakeSidecar {
    const val FORMAT = "protocam-take"
    const val FORMAT_VERSION = 1

    fun device(): JSONObject = JSONObject()
        .put("manufacturer", Build.MANUFACTURER)
        .put("model", Build.MODEL)
        .put("device", Build.DEVICE)
        .put("osRelease", Build.VERSION.RELEASE)
        .put("sdk", Build.VERSION.SDK_INT)
        .put("buildId", Build.DISPLAY)
        .put("fingerprint", Build.FINGERPRINT)

    fun app(context: Context): JSONObject {
        val version = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()
        return JSONObject()
            .put("packageName", context.packageName)
            .put("flavor", if (context.packageName.endsWith(".lab")) "lab" else "play")
            .put("versionName", version ?: JSONObject.NULL)
    }

    /** Power, thermal and radio state; read without permissions. */
    fun deviceState(context: Context): JSONObject {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = when (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) {
            0 -> "battery"
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"
            BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            else -> "other"
        }
        val temperature = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }
        val power = context.getSystemService(PowerManager::class.java)
        fun global(name: String): Any =
            runCatching { Settings.Global.getInt(context.contentResolver, name) == 1 }.getOrNull() ?: JSONObject.NULL
        return JSONObject()
            .put("airplaneMode", global(Settings.Global.AIRPLANE_MODE_ON))
            .put("wifiOn", global(Settings.Global.WIFI_ON))
            .put("bluetoothOn", global(Settings.Global.BLUETOOTH_ON))
            .put("power", plugged)
            .put("batteryPct", if (scale > 0 && level >= 0) level * 100 / scale else JSONObject.NULL)
            .put("batteryTempC", temperature?.let { it / 10.0 } ?: JSONObject.NULL)
            .put("thermalStatus", runCatching { power?.currentThermalStatus }.getOrNull() ?: JSONObject.NULL)
            .put("powerSave", runCatching { power?.isPowerSaveMode }.getOrNull() ?: JSONObject.NULL)
    }

    fun capture(config: CaptureConfig, planDetail: String): JSONObject {
        val output = config.output
        val profile = output.profile
        return JSONObject()
            .put("backend", config.backend.id)
            .put("backendVersion", config.backend.version)
            .put("cameraId", config.cameraId)
            .put("sourceSize", config.sourceResolution.tag)
            .put("outputSize", output.resolution.tag)
            .put("pipeline", config.pipelineLabel)
            .put("rotationDegrees", output.rotationDegrees)
            .put("mirror", output.mirror)
            .put("scaleMode", output.scaleMode.name.lowercase())
            .put("mono", output.effect == FrameEffect.MONOCHROME || profile != null)
            .put("testPattern", output.testPattern)
            .put("profile", profile?.compact() ?: JSONObject.NULL)
            .put("cropOffsetRows", profile?.get(Param.CROP_OFFSET_ROWS) ?: JSONObject.NULL)
            .put("requestedFps", config.requestedFps)
            .put("effectiveFps", config.cadence.effectiveFps)
            .put("guarantee", config.cadence.guarantee.name)
            .put("zoomRatio", config.zoomRatio ?: JSONObject.NULL)
            .put("preset", config.capture.preset.label)
            .put("ispRequested", config.capture.isp.tag())
            .put("plan", planDetail)
    }

    fun encoder(config: CaptureConfig, take: EncodedTakeStats.Summary, fps: Int): JSONObject {
        val settings = config.encoder
        val keyFrames = JSONArray()
        take.frames.filter { it.keyFrame }.forEach { keyFrames.put(it.index) }
        return JSONObject()
            .put("mime", settings.mime)
            .put("profile", settings.profile?.label ?: if (settings.codec == null) "baseline" else JSONObject.NULL)
            .put("rateMode", settings.rateMode?.label ?: "cbr")
            .put("gopFrames", settings.gopFrames ?: JSONObject.NULL)
            .put("keyFrameIntervalS", settings.keyFrameIntervalSeconds(fps).toDouble())
            .put("qpMax", settings.qpMax ?: JSONObject.NULL)
            .put("requestedBitrate", take.requestedBitRate)
            .put("negotiatedBitrate", take.negotiatedBitRate ?: JSONObject.NULL)
            .put("measuredBitrate", take.measuredBitRate)
            .put("samples", take.samples)
            .put("bytes", take.bytes)
            .put("durationUs", take.durationUs)
            .put("keyFrameIndices", keyFrames)
    }

    fun clocks(characteristics: CameraCharacteristics?, startBoottimeNs: Long, startMonotonicNs: Long, startWallMs: Long): JSONObject {
        val source = characteristics?.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
        return JSONObject()
            .put(
                "cameraTimestampSource",
                when (source) {
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "realtime"
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "unknown"
                    else -> JSONObject.NULL
                }
            )
            .put("imuClock", "boottime")
            .put("resultArrivalClock", "boottime")
            .put("startBoottimeNs", startBoottimeNs)
            .put("startMonotonicNs", startMonotonicNs)
            .put("startWallClockMs", startWallMs)
    }

    fun labels(labels: TakeLabels): JSONObject =
        JSONObject().apply { labels.values.forEach { (key, value) -> put(key, value) } }

    fun cadence(joined: JoinedTake, resultsCoverTake: Boolean, resultsSeen: Int): JSONObject {
        val byProvenance = JSONObject()
        joined.drops.groupBy { it.provenance }.forEach { (provenance, drops) ->
            byProvenance.put(provenance, drops.sumOf { it.missingSlots })
        }
        return JSONObject()
            .put("missingSlots", joined.missingSlots)
            .put("gapEvents", joined.drops.size)
            .put("missingByProvenance", byProvenance)
            .put("resultsCoverTake", resultsCoverTake)
            .put("resultsSeen", resultsSeen)
            .put("resultsMatched", joined.matchedResults)
            .put("resultsUnmatched", joined.unmatchedResults)
    }

    fun imu(result: ImuLogger.Result?): JSONObject {
        if (result == null) return JSONObject().put("logged", false)
        val sensors = JSONArray()
        result.sensors.forEach { sensor ->
            sensors.put(
                JSONObject()
                    .put("label", sensor.label)
                    .put("name", sensor.name)
                    .put("vendor", sensor.vendor)
                    .put("minDelayUs", sensor.minDelayUs)
                    .put("samples", sensor.samples)
            )
        }
        return JSONObject()
            .put("logged", true)
            .put("samples", result.samples)
            .put("firstTimestampNs", result.firstNs ?: JSONObject.NULL)
            .put("lastTimestampNs", result.lastNs ?: JSONObject.NULL)
            .put("sensors", sensors)
    }
}
