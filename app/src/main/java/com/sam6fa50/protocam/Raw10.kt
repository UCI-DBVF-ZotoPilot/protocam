package com.sam6fa50.protocam

import java.nio.ByteBuffer

/**
 * `ImageFormat.RAW10` unpacking: each group of 4 pixels is 5 bytes, the
 * first 4 holding bits 9..2 of pixels 0..3 and the fifth holding their bits
 * 1..0 (pixel 0 in the lowest two bits). Rows are [rowStride] bytes apart.
 */
internal object Raw10 {
    fun sample(data: ByteBuffer, rowStride: Int, x: Int, y: Int): Int {
        val group = y * rowStride + (x ushr 2) * 5
        val lane = x and 3
        val high = data.get(group + lane).toInt() and 0xFF
        val low = (data.get(group + 4).toInt() ushr (lane * 2)) and 0x3
        return (high shl 2) or low
    }

    /** Packs pixel values (0..1023) into RAW10 bytes; the inverse, for tests and tools. */
    fun pack(values: IntArray, width: Int, height: Int, rowStride: Int): ByteArray {
        require(width % 4 == 0 && rowStride >= width / 4 * 5)
        val out = ByteArray(rowStride * height)
        for (y in 0 until height) {
            for (g in 0 until width / 4) {
                val base = y * rowStride + g * 5
                var low = 0
                for (lane in 0..3) {
                    val v = values[y * width + g * 4 + lane]
                    out[base + lane] = (v ushr 2).toByte()
                    low = low or ((v and 3) shl (lane * 2))
                }
                out[base + 4] = low.toByte()
            }
        }
        return out
    }
}
