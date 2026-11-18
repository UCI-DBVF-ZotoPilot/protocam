package com.sam6fa50.protocam

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.params.ColorSpaceTransform
import android.util.Size

/**
 * `header.txt` of a RAW sequence: `key=value` lines with what offline
 * processing (P3) needs to interpret the frames without the phone: layout,
 * levels, optics (focal length, physical size, intrinsics and distortion in
 * pixel-array coordinates), and the colour calibration (colour transforms,
 * forward matrices, illuminants) for mapping raw RGB to other responses.
 * Arrays are space-separated; missing values are empty.
 */
internal object RawSequenceHeader {
    fun describe(
        characteristics: CameraCharacteristics,
        request: RawProbeRequest,
        size: Size,
        backendId: String?,
        plan: HighSpeedCapturePlan?
    ): String {
        val c = characteristics
        val black = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val lines = linkedMapOf(
            "camera" to request.cameraId,
            "format" to RawFormats.name(request.format),
            "bitsPerPixel" to RawFormats.bitsPerPixel(request.format).toString(),
            "width" to size.width.toString(),
            "height" to size.height.toString(),
            "cfaArrangement" to c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)?.toString(),
            "whiteLevel" to c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)?.toString(),
            "blackLevelPattern" to black?.let { pattern ->
                listOf(0 to 0, 1 to 0, 0 to 1, 1 to 1).joinToString(" ") { (x, y) -> pattern.getOffsetForIndex(x, y).toString() }
            },
            "backend" to (backendId ?: "none"),
            "requestedFps" to (request.fps?.toString() ?: "auto"),
            "plan" to (plan?.detail ?: "none"),
            "sessionType" to "0x${Integer.toHexString(request.sessionType)}",
            "forcedHighSpeed" to request.forceHighSpeed.toString(),
            "exposureNsRequested" to request.exposureNs?.toString(),
            "isoRequested" to request.iso?.toString(),
            "sensorPhysicalSizeMm" to c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.let { "${it.width} ${it.height}" },
            "pixelArray" to c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.let { "${it.width} ${it.height}" },
            "activeArray" to c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.flattenToString(),
            "preCorrectionActiveArray" to
                    c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)?.flattenToString(),
            "focalLengthsMm" to c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString(" "),
            "apertures" to c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.joinToString(" "),
            // fx fy cx cy skew, in pre-correction active array pixels.
            "lensIntrinsics" to c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.joinToString(" "),
            // k1 k2 k3 p1 p2 (Android's model, normalized by the intrinsics).
            "lensDistortion" to c.get(CameraCharacteristics.LENS_DISTORTION)?.joinToString(" "),
            "timestampSource" to c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)?.toString(),
            "exposureRangeNs" to c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { "${it.lower} ${it.upper}" },
            "sensitivityRange" to c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { "${it.lower} ${it.upper}" },
            "maxAnalogSensitivity" to c.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)?.toString(),
            "referenceIlluminant1" to c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)?.toString(),
            "referenceIlluminant2" to c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toString(),
            "colorTransform1" to matrix(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)),
            "colorTransform2" to matrix(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)),
            "forwardMatrix1" to matrix(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)),
            "forwardMatrix2" to matrix(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)),
            "calibrationTransform1" to matrix(c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)),
            "calibrationTransform2" to matrix(c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2))
        )
        return lines.entries.joinToString("") { (key, value) -> "$key=${value.orEmpty()}\n" }
    }

    /** Row-major 3x3, as decimals. */
    private fun matrix(transform: ColorSpaceTransform?): String? = transform?.let { t ->
        (0 until 3).flatMap { row -> (0 until 3).map { column -> t.getElement(column, row).toFloat() } }
            .joinToString(" ") { "%.6f".format(it) }
    }
}
