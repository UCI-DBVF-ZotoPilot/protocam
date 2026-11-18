package com.sam6fa50.protocam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Renders the GPU test pattern in software through [OutputTransforms] and
 * checks that the probe recovers the applied rotation, mirroring, and a
 * round disc. This ties the transform math to the on-device probe.
 */
class GeometryProbeTest {
    private val yellow = 0xFFFFFF00.toInt()
    private val red = 0xFFFF0000.toInt()
    private val blue = 0xFF0000FF.toInt()
    private val gray = 0xFF202020.toInt()
    private val black = 0xFF000000.toInt()

    /** Mirrors the fragment shader's pattern, in source-pixel space. */
    private fun pattern(px: Double, py: Double, width: Int, height: Int): Int {
        val dx = px - width / 2.0
        val dy = py - height / 2.0
        val h = height.toDouble()
        var color = gray
        if (dx * dx + dy * dy < (0.20 * h) * (0.20 * h)) color = yellow
        if (kotlin.math.abs(dx) < 0.02 * h && dy < 0.0 && dy > -0.18 * h) color = red
        if (kotlin.math.abs(dy) < 0.02 * h && dx > 0.0 && dx < 0.18 * h) color = blue
        return color
    }

    private fun render(
        sourceWidth: Int,
        sourceHeight: Int,
        outputWidth: Int,
        outputHeight: Int,
        spec: OutputTransformSpec
    ): IntArray {
        val map = OutputTransforms.imageFromTarget(
            sourceWidth, sourceHeight, outputWidth, outputHeight, spec
        )
        return IntArray(outputWidth * outputHeight) { index ->
            val x = (index % outputWidth + 0.5) / outputWidth
            val y = (index / outputWidth + 0.5) / outputHeight
            val u = map.mapX(x, y)
            val v = map.mapY(x, y)
            if (u < 0.0 || u > 1.0 || v < 0.0 || v > 1.0) {
                black
            } else {
                pattern(u * sourceWidth, v * sourceHeight, sourceWidth, sourceHeight)
            }
        }
    }

    @Test
    fun recoversEveryRotationWithARoundDisc() {
        for (rotation in listOf(0, 90, 180, 270)) {
            val portrait = rotation % 180 == 90
            val width = if (portrait) 270 else 480
            val height = if (portrait) 480 else 270
            val result = requireNotNull(
                GeometryProbe.analyze(
                    render(480, 270, width, height, OutputTransformSpec(rotation)),
                    width,
                    height
                )
            )
            assertEquals("rotation", rotation, result.rotationDegrees)
            assertFalse(result.mirrored)
            assertTrue("disc round for $rotation: ${result.compact()}", result.isRound())
        }
    }

    @Test
    fun detectsMirroring() {
        val result = requireNotNull(
            GeometryProbe.analyze(
                render(480, 270, 480, 270, OutputTransformSpec(0, mirror = true)),
                480,
                270
            )
        )
        assertEquals(0, result.rotationDegrees)
        assertTrue(result.mirrored)
    }

    @Test
    fun cropAndFitToOtherAspectsKeepTheDiscRound() {
        val cases = listOf(
            Triple(320 to 240, OutputTransformSpec(0), "4:3 crop"),
            Triple(300 to 300, OutputTransformSpec(0, scaleMode = ScaleMode.FIT), "square fit"),
            Triple(320 to 200, OutputTransformSpec(180), "16:10 crop"),
            Triple(480 to 270, OutputTransformSpec(90), "rotated into landscape")
        )
        for ((size, spec, name) in cases) {
            val result = requireNotNull(
                GeometryProbe.analyze(render(480, 270, size.first, size.second, spec), size.first, size.second)
            )
            assertTrue("$name: ${result.compact()}", result.isRound(0.04))
            assertEquals(name, spec.rotationDegrees, result.rotationDegrees)
        }
    }

    @Test
    fun stretchedImageIsReportedAsNotRound() {
        // A deliberately non-uniform resample of the pattern (what the
        // pipeline must never do).
        val width = 480
        val height = 480
        val stretched = IntArray(width * height) { index ->
            pattern(
                (index % width + 0.5) / width * 480,
                (index / width + 0.5) / height * 270,
                480,
                270
            )
        }
        val result = requireNotNull(GeometryProbe.analyze(stretched, width, height))
        assertFalse(result.isRound())
    }

    @Test
    fun imageWithoutPatternYieldsNull() {
        assertNull(GeometryProbe.analyze(IntArray(64 * 64) { gray }, 64, 64))
    }
}
