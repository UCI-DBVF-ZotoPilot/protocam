package com.sam6fa50.protocam

import kotlin.math.abs

/**
 * Objective geometry check for the GPU test pattern.
 *
 * The pattern is generated in source-pixel space: a yellow disc of diameter
 * 0.4 x source height at the source centre, a red bar pointing to source-up,
 * and a blue bar pointing to source-right. After any transform the disc must
 * still be round, and the bars reveal the applied rotation and mirroring.
 */
internal object GeometryProbe {
    data class Result(
        val discWidthPx: Int,
        val discHeightPx: Int,
        val discCenterX: Double,
        val discCenterY: Double,
        /** Clockwise rotation of source-up as seen in the analysed image; -1 if unknown. */
        val rotationDegrees: Int,
        val mirrored: Boolean
    ) {
        val aspectRatio: Double
            get() = if (discHeightPx > 0) discWidthPx.toDouble() / discHeightPx else 0.0

        /** True when the disc is round within [tolerance] (default 2%). */
        fun isRound(tolerance: Double = 0.02): Boolean =
            discWidthPx > 8 && discHeightPx > 8 && abs(aspectRatio - 1.0) <= tolerance

        fun compact(): String =
            "disc=${discWidthPx}x${discHeightPx}px, aspect=${"%.4f".format(aspectRatio)}, " +
                    "center=(${"%.1f".format(discCenterX)},${"%.1f".format(discCenterY)}), " +
                    "rotation=$rotationDegrees, mirrored=$mirrored, round=${isRound()}"
    }

    /** [argb] holds `width * height` packed ARGB pixels in row-major order. */
    fun analyze(argb: IntArray, width: Int, height: Int): Result? {
        require(argb.size >= width * height)
        var minX = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var minY = Int.MAX_VALUE
        var maxY = Int.MIN_VALUE
        var yellowCount = 0
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                if (isYellow(argb[row + x])) {
                    yellowCount++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (yellowCount < 64) return null
        val centerX = (minX + maxX) / 2.0
        val centerY = (minY + maxY) / 2.0

        var redX = 0.0
        var redY = 0.0
        var redCount = 0
        var blueX = 0.0
        var blueY = 0.0
        var blueCount = 0
        for (y in minY..maxY) {
            val row = y * width
            for (x in minX..maxX) {
                val pixel = argb[row + x]
                if (isRed(pixel)) {
                    redX += x; redY += y; redCount++
                } else if (isBlue(pixel)) {
                    blueX += x; blueY += y; blueCount++
                }
            }
        }
        var rotation = -1
        var mirrored = false
        if (redCount > 8 && blueCount > 8) {
            val upX = redX / redCount - centerX
            val upY = redY / redCount - centerY
            val rightX = blueX / blueCount - centerX
            val rightY = blueY / blueCount - centerY
            rotation = if (abs(upX) >= abs(upY)) {
                if (upX > 0) 90 else 270
            } else {
                if (upY < 0) 0 else 180
            }
            // Unmirrored, source-right is source-up rotated 90 degrees clockwise.
            val expectedRightX = -upY
            val expectedRightY = upX
            mirrored = rightX * expectedRightX + rightY * expectedRightY < 0.0
        }
        return Result(
            discWidthPx = maxX - minX + 1,
            discHeightPx = maxY - minY + 1,
            discCenterX = centerX,
            discCenterY = centerY,
            rotationDegrees = rotation,
            mirrored = mirrored
        )
    }

    private fun isYellow(pixel: Int): Boolean {
        val r = pixel shr 16 and 0xFF
        val g = pixel shr 8 and 0xFF
        val b = pixel and 0xFF
        return r > 150 && g > 150 && b < 100
    }

    private fun isRed(pixel: Int): Boolean {
        val r = pixel shr 16 and 0xFF
        val g = pixel shr 8 and 0xFF
        val b = pixel and 0xFF
        return r > 150 && g < 90 && b < 90
    }

    private fun isBlue(pixel: Int): Boolean {
        val r = pixel shr 16 and 0xFF
        val g = pixel shr 8 and 0xFF
        val b = pixel and 0xFF
        return b > 150 && r < 90 && g < 90
    }
}
