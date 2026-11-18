package com.sam6fa50.protocam

import android.graphics.ImageFormat
import java.nio.ByteBuffer

/**
 * `ImageFormat.RAW12` unpacking: each pair of pixels is 3 bytes. Bytes 0 and
 * 1 hold bits 11..4 of pixels 0 and 1; byte 2 holds bits 3..0 of pixel 0 in
 * its low nibble and of pixel 1 in its high nibble. Rows are [rowStride]
 * bytes apart.
 */
internal object Raw12 {
    fun sample(data: ByteBuffer, rowStride: Int, x: Int, y: Int): Int {
        val group = y * rowStride + (x ushr 1) * 3
        val lane = x and 1
        val high = data.get(group + lane).toInt() and 0xFF
        val low = (data.get(group + 2).toInt() ushr (lane * 4)) and 0xF
        return (high shl 4) or low
    }

    /** Packs pixel values (0..4095) into RAW12 bytes; the inverse, for tests and tools. */
    fun pack(values: IntArray, width: Int, height: Int, rowStride: Int): ByteArray {
        require(width % 2 == 0 && rowStride >= width / 2 * 3)
        val out = ByteArray(rowStride * height)
        for (y in 0 until height) {
            for (g in 0 until width / 2) {
                val base = y * rowStride + g * 3
                val v0 = values[y * width + g * 2]
                val v1 = values[y * width + g * 2 + 1]
                out[base] = (v0 ushr 4).toByte()
                out[base + 1] = (v1 ushr 4).toByte()
                out[base + 2] = ((v0 and 0xF) or ((v1 and 0xF) shl 4)).toByte()
            }
        }
        return out
    }
}

/**
 * The RAW formats a RAW probe can ask for. "XY" in RAWXY is the number of
 * bits stored per pixel: RAW10 packs 10-bit samples (4 pixels in 5 bytes),
 * RAW12 packs 12-bit samples (2 pixels in 3 bytes), and RAW_SENSOR (a.k.a.
 * RAW16) keeps each sample in a 16-bit word. RAW_PRIVATE is the vendor's own
 * opaque layout. The sensor's ADC depth shows up as `SENSOR_INFO_WHITE_LEVEL`
 * (1023 here: 10 bits), whatever container carries it.
 */
internal object RawFormats {
    fun parse(name: String?): Int? = when (name?.trim()?.lowercase()) {
        null, "", "raw16", "raw_sensor", "sensor" -> ImageFormat.RAW_SENSOR
        "raw10" -> ImageFormat.RAW10
        "raw12" -> ImageFormat.RAW12
        "raw_private", "private" -> ImageFormat.RAW_PRIVATE
        else -> null
    }

    fun name(format: Int): String = when (format) {
        ImageFormat.RAW_SENSOR -> "RAW_SENSOR"
        ImageFormat.RAW10 -> "RAW10"
        ImageFormat.RAW12 -> "RAW12"
        ImageFormat.RAW_PRIVATE -> "RAW_PRIVATE"
        else -> "0x${Integer.toHexString(format)}"
    }

    /** Bits per pixel in the container; 0 when the layout is opaque. */
    fun bitsPerPixel(format: Int): Int = when (format) {
        ImageFormat.RAW_SENSOR -> 16
        ImageFormat.RAW10 -> 10
        ImageFormat.RAW12 -> 12
        else -> 0
    }

    /**
     * Upper bound for one frame's plane-0 bytes: the packed row rounded up,
     * plus [rowSlack] bytes of stride padding per row. Opaque layouts get
     * 16 bits per pixel.
     */
    fun frameBytesBound(format: Int, width: Int, height: Int, rowSlack: Int = 64): Long {
        val bits = bitsPerPixel(format).takeIf { it > 0 } ?: 16
        val row = (width.toLong() * bits + 7) / 8 + rowSlack
        return row * height
    }
}
