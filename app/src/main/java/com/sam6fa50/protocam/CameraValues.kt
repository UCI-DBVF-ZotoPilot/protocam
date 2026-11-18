package com.sam6fa50.protocam

import android.graphics.ImageFormat
import android.graphics.PixelFormat

/** Log text for camera metadata values and image formats, shared by the dumps and probes. */
internal object CameraValues {
    /** Arrays by content; anything longer than [maxChars] is cut with its length noted. */
    fun describe(value: Any?, maxChars: Int = 4000): String {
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
        return if (text.length > maxChars) text.take(maxChars) + "…(${text.length} chars)" else text
    }

    fun formatName(format: Int): String = when (format) {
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
}
