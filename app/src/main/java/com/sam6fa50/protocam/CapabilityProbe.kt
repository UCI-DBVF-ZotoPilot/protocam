package com.sam6fa50.protocam

import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log
import java.io.File
import java.io.PrintWriter

/**
 * Read-only capability dump (`--ez dump_capabilities true`) feeding the parked
 * objectives: RAW at high rates (P1), NIR (P2), 480 FPS (P5). Reads camera
 * metadata only and writes `CAPS` lines to [FILE_NAME] in the app's private
 * files (read back with `run-as`): logd drops whole blocks while the camera
 * HAL floods it during open and truncates lines near 4 KB.
 */
internal typealias VendorKeys = (CameraCharacteristics) -> List<CameraCharacteristics.Key<*>>

internal object CapabilityProbe {
    private const val TAG = "ProtoCam"
    const val FILE_NAME = "capabilities.txt"

    /** Key names worth seeing in full; vendor tags included, whatever their namespace. */
    private val INTERESTING_KEY = Regex(
        "(?i)(raw|hfr|high.?speed|fps|frame.?rate|frame.?duration|sensor.?mode|binning|" +
                "batch|slow.?mo|infrared|ir.?cut|(^|[._])n?ir([._]|$)|filter|exposure)"
    )

    /**
     * @param vendorKeys every vendor characteristic key the HAL declares for a
     *   camera; the public key list omits vendor tags the HAL does not
     *   advertise, so the lab flavor enumerates them (empty in Play).
     */
    fun dump(
        manager: CameraManager,
        file: File,
        vendorKeys: VendorKeys,
        typeOf: (CameraCharacteristics.Key<*>) -> String?
    ) {
        file.printWriter().use { writer -> writer.dumpAll(manager, vendorKeys, typeOf) }
        Log.i(TAG, "> CAPS written: ${file.absolutePath} (${file.length()} bytes)")
    }

    private fun PrintWriter.dumpAll(
        manager: CameraManager,
        vendorKeys: VendorKeys,
        typeOf: (CameraCharacteristics.Key<*>) -> String?
    ) {
        val ids = LinkedHashSet<String>()
        manager.cameraIdList.forEach { id ->
            ids += id
            runCatching { manager.getCameraCharacteristics(id).physicalCameraIds }
                .getOrDefault(emptySet()).sorted().forEach(ids::add)
        }
        println("> CAPS cameras=${ids.joinToString(",")}, listed=${manager.cameraIdList.joinToString(",")}")
        ids.forEach { id ->
            runCatching { dumpCamera(id, manager.getCameraCharacteristics(id), vendorKeys) }
                .onFailure { error -> println("> CAPS camera=$id unreadable: ${error.message}") }
        }
        // Every declared vendor tag, present or not, with its value type, for
        // the request-side routes (session parameters are set by name and type).
        ids.firstOrNull()?.let { id ->
            val declared = vendorKeys(manager.getCameraCharacteristics(id)).sortedBy { it.name }
            println(
                "> CAPS vendorDeclared count=${declared.size} " +
                        declared.joinToString(",") { key -> "${key.name}:${typeOf(key) ?: "?"}" }
            )
        }
        println("> CAPS done")
    }

    private fun PrintWriter.dumpCamera(
        id: String,
        c: CameraCharacteristics,
        vendorKeys: VendorKeys
    ) {
        val capabilities = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.joinToString(",") { capabilityName(it) }
        println("> CAPS camera=$id facing=${c.get(CameraCharacteristics.LENS_FACING)} " +
                "level=${c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)} " +
                "physicalIds=${c.physicalCameraIds.sorted()} capabilities=[$capabilities]"
        )
        val optics = CameraOptics.from(c)
        val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (optics != null && active != null) {
            val full = FieldOfView.of(optics, active, active.width(), active.height())
            println("> CAPS camera=$id optics f=${optics.focalLengthMm}mm " +
                    "sensor=${optics.physicalWidthMm}x${optics.physicalHeightMm}mm " +
                    "pixelArray=${optics.pixelArrayWidth}x${optics.pixelArrayHeight} " +
                    "active=${active.width()}x${active.height()} fullFov=${full.compact()} " +
                    "colorFilter=${c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)}"
            )
        }
        println("> CAPS camera=$id aeFpsRanges=" +
                c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.joinToString(" ")
        )
        println(
            "> CAPS camera=$id zoomRatioRange=${c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)} " +
                    "maxDigitalZoom=${c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)} " +
                    "focalLengths=${c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.contentToString()}"
        )
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        map.outputFormats.sorted().forEach { format ->
            val sizes = (map.getOutputSizes(format)?.toList().orEmpty() +
                    map.getHighResolutionOutputSizes(format)?.toList().orEmpty()).distinct()
            println("> CAPS camera=$id format=${formatName(format)} " +
                    sizes.joinToString(" ") { size ->
                        val duration = runCatching {
                            map.getOutputMinFrameDuration(format, size)
                        }.getOrDefault(0L)
                        val fps = if (duration > 0) "%.1f".format(1e9 / duration) else "?"
                        "${size.width}x${size.height}@$fps"
                    }
            )
        }
        val highSpeed = runCatching { map.highSpeedVideoSizes }.getOrNull().orEmpty()
        highSpeed.forEach { size ->
            println("> CAPS camera=$id highSpeed ${size.width}x${size.height} ranges=" +
                    map.getHighSpeedVideoFpsRangesFor(size).joinToString(" ")
            )
        }
        println("> CAPS camera=$id highSpeedRanges=" +
                runCatching { map.highSpeedVideoFpsRanges.joinToString(" ") }.getOrDefault("none")
        )
        println("> CAPS camera=$id sessionKeys=" +
                c.availableSessionKeys.orEmpty().joinToString(",") { it.name }
        )
        val requestKeys = c.availableCaptureRequestKeys.orEmpty().map { it.name }
        val resultKeys = c.availableCaptureResultKeys.orEmpty().map { it.name }
        requestKeys.filter { INTERESTING_KEY.containsMatchIn(it) }
            .forEach { name -> println("> CAPS camera=$id requestKey $name") }
        resultKeys.filter { INTERESTING_KEY.containsMatchIn(it) }
            .forEach { name -> println("> CAPS camera=$id resultKey $name") }
        println("> CAPS camera=$id vendorRequestKeys=" + requestKeys.filter(::isVendor).joinToString(","))
        println("> CAPS camera=$id vendorResultKeys=" + resultKeys.filter(::isVendor).joinToString(","))
        c.keys.filter { INTERESTING_KEY.containsMatchIn(it.name) }.forEach { key ->
            val value = runCatching { describe(c.get(key)) }.getOrElse { "unreadable" }
            println("> CAPS camera=$id characteristic ${key.name}=$value")
        }
        // Vendor characteristics in full: hidden HFR/sensor-mode tables live here.
        val declared = vendorKeys(c)
        var present = 0
        declared.sortedBy { it.name }.forEach { key ->
            val value = runCatching { c.get(key) }.getOrNull() ?: return@forEach
            present++
            println("> CAPS camera=$id vendor ${key.name}=${runCatching { describe(value) }.getOrElse { "unreadable" }}")
        }
        println("> CAPS camera=$id vendorCharacteristics present=$present of ${declared.size}")
    }

    private fun isVendor(name: String) = !name.startsWith("android.")

    private fun describe(value: Any?): String {
        val text = when (value) {
            null -> "null"
            is IntArray -> value.contentToString()
            is LongArray -> value.contentToString()
            is FloatArray -> value.contentToString()
            is DoubleArray -> value.contentToString()
            is ByteArray -> value.contentToString()
            is BooleanArray -> value.contentToString()
            is Array<*> -> value.contentDeepToString()
            else -> value.toString()
        }
        return if (text.length > 4000) text.take(4000) + "…(${text.length} chars)" else text
    }

    private fun formatName(format: Int): String = when (format) {
        ImageFormat.RAW_SENSOR -> "RAW_SENSOR"
        ImageFormat.RAW_PRIVATE -> "RAW_PRIVATE"
        ImageFormat.RAW10 -> "RAW10"
        ImageFormat.RAW12 -> "RAW12"
        ImageFormat.YUV_420_888 -> "YUV_420_888"
        ImageFormat.PRIVATE -> "PRIVATE"
        ImageFormat.JPEG -> "JPEG"
        ImageFormat.JPEG_R -> "JPEG_R"
        ImageFormat.HEIC -> "HEIC"
        ImageFormat.Y8 -> "Y8"
        ImageFormat.YCBCR_P010 -> "P010"
        ImageFormat.DEPTH16 -> "DEPTH16"
        ImageFormat.DEPTH_POINT_CLOUD -> "DEPTH_POINT_CLOUD"
        ImageFormat.NV21 -> "NV21"
        PixelFormat.RGBA_8888 -> "RGBA_8888"
        else -> "0x${Integer.toHexString(format)}"
    }

    private fun capabilityName(capability: Int): String = when (capability) {
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "BACKWARD_COMPATIBLE"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "MANUAL_SENSOR"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "MANUAL_POST_PROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "PRIVATE_REPROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> "READ_SENSOR_SETTINGS"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "BURST_CAPTURE"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "YUV_REPROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "DEPTH_OUTPUT"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "CONSTRAINED_HIGH_SPEED_VIDEO"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING -> "MOTION_TRACKING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI_CAMERA"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME -> "MONOCHROME"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA -> "SECURE_IMAGE_DATA"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_SYSTEM_CAMERA -> "SYSTEM_CAMERA"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_OFFLINE_PROCESSING -> "OFFLINE_PROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR -> "ULTRA_HIGH_RESOLUTION_SENSOR"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_REMOSAIC_REPROCESSING -> "REMOSAIC_REPROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT -> "DYNAMIC_RANGE_TEN_BIT"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE -> "STREAM_USE_CASE"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_COLOR_SPACE_PROFILES -> "COLOR_SPACE_PROFILES"
        else -> capability.toString()
    }
}
