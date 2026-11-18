package com.sam6fa50.protocam

import java.nio.ShortBuffer

/**
 * Per-CFA-channel statistics of one 16-bit RAW_SENSOR frame. Channels are
 * always reported as R, Gr, Gb, B whatever the sensor's arrangement, so
 * runs on different cameras compare directly (and an IR source shows up as
 * the channel mix it produces, objective P2).
 */
internal data class RawStats(
    /** Mean of the centre region per channel, in raw DN (black level not subtracted). */
    val roiMean: DoubleArray,
    /** Fraction of centre-region pixels at or above the white level. */
    val roiSaturated: Double,
    /** Brightest value per channel over the sampled frame, and where it was. */
    val frameMax: IntArray,
    val frameMaxX: IntArray,
    val frameMaxY: IntArray
) {
    fun compact(): String {
        val names = CHANNELS
        val means = names.indices.joinToString(",") { "${names[it]}=${"%.1f".format(roiMean[it])}" }
        val maxima = names.indices.joinToString(",") {
            "${names[it]}=${frameMax[it]}@${frameMaxX[it]},${frameMaxY[it]}"
        }
        return "roiMean{$means} roiSaturated=${"%.4f".format(roiSaturated)} frameMax{$maxima}"
    }

    override fun equals(other: Any?): Boolean = other is RawStats &&
            roiMean.contentEquals(other.roiMean) && roiSaturated == other.roiSaturated &&
            frameMax.contentEquals(other.frameMax) && frameMaxX.contentEquals(other.frameMaxX) &&
            frameMaxY.contentEquals(other.frameMaxY)

    override fun hashCode(): Int = roiMean.contentHashCode() * 31 + frameMax.contentHashCode()

    companion object {
        val CHANNELS = listOf("R", "Gr", "Gb", "B")

        /**
         * Channel index (0 R, 1 Gr, 2 Gb, 3 B) of each 2x2 position, by
         * `SENSOR_INFO_COLOR_FILTER_ARRANGEMENT` (0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR),
         * ordered (0,0), (1,0), (0,1), (1,1). Null for mono or RGB sensors.
         */
        fun cfaLayout(arrangement: Int?): IntArray? = when (arrangement) {
            0 -> intArrayOf(0, 1, 2, 3)
            1 -> intArrayOf(1, 0, 3, 2)
            2 -> intArrayOf(2, 3, 0, 1)
            3 -> intArrayOf(3, 2, 1, 0)
            else -> null
        }

        /**
         * [data] holds one sample per pixel, rows [rowStride] samples apart.
         * The centre region is [roiSize] square (even); the frame maximum
         * samples every 2x2 quad in every [frameStep]-th quad row and column.
         */
        fun compute(
            data: ShortBuffer,
            width: Int,
            height: Int,
            rowStride: Int,
            layout: IntArray,
            whiteLevel: Int,
            roiSize: Int = 512,
            frameStep: Int = 2
        ): RawStats = compute(width, height, layout, whiteLevel, roiSize, frameStep) { x, y ->
            data.get(y * rowStride + x).toInt() and 0xFFFF
        }

        /** Packed RAW10 rows [rowStride] bytes apart (see [Raw10]). */
        fun computeRaw10(
            data: java.nio.ByteBuffer,
            width: Int,
            height: Int,
            rowStride: Int,
            layout: IntArray,
            whiteLevel: Int,
            roiSize: Int = 512,
            frameStep: Int = 2
        ): RawStats = compute(width, height, layout, whiteLevel, roiSize, frameStep) { x, y ->
            Raw10.sample(data, rowStride, x, y)
        }

        /** Packed RAW12 rows [rowStride] bytes apart (see [Raw12]). */
        fun computeRaw12(
            data: java.nio.ByteBuffer,
            width: Int,
            height: Int,
            rowStride: Int,
            layout: IntArray,
            whiteLevel: Int,
            roiSize: Int = 512,
            frameStep: Int = 2
        ): RawStats = compute(width, height, layout, whiteLevel, roiSize, frameStep) { x, y ->
            Raw12.sample(data, rowStride, x, y)
        }

        private fun compute(
            width: Int,
            height: Int,
            layout: IntArray,
            whiteLevel: Int,
            roiSize: Int,
            frameStep: Int,
            at: (Int, Int) -> Int
        ): RawStats {
            val channel = { x: Int, y: Int -> layout[(x and 1) + 2 * (y and 1)] }

            val sums = DoubleArray(4)
            val counts = IntArray(4)
            var saturated = 0
            val size = minOf(roiSize, width, height) and 1.inv()
            val x0 = ((width - size) / 2) and 1.inv()
            val y0 = ((height - size) / 2) and 1.inv()
            for (y in y0 until y0 + size) {
                for (x in x0 until x0 + size) {
                    val value = at(x, y)
                    val c = channel(x, y)
                    sums[c] += value
                    counts[c]++
                    if (value >= whiteLevel) saturated++
                }
            }
            val maxima = IntArray(4) { -1 }
            val maxX = IntArray(4)
            val maxY = IntArray(4)
            val step = maxOf(1, frameStep) * 2
            for (qy in 0 until height - 1 step step) {
                for (qx in 0 until width - 1 step step) {
                    for (dy in 0..1) {
                        for (dx in 0..1) {
                            val x = qx + dx
                            val y = qy + dy
                            val value = at(x, y)
                            val c = channel(x, y)
                            if (value > maxima[c]) {
                                maxima[c] = value
                                maxX[c] = x
                                maxY[c] = y
                            }
                        }
                    }
                }
            }
            return RawStats(
                roiMean = DoubleArray(4) { if (counts[it] > 0) sums[it] / counts[it] else 0.0 },
                roiSaturated = if (size > 0) saturated.toDouble() / (size * size) else 0.0,
                frameMax = maxima,
                frameMaxX = maxX,
                frameMaxY = maxY
            )
        }
    }
}
