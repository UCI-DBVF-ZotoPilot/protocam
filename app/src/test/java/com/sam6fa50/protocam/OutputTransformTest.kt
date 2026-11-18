package com.sam6fa50.protocam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutputTransformTest {
    private val delta = 1e-9

    private fun assertMaps(map: Affine2, x: Double, y: Double, u: Double, v: Double) {
        assertEquals("u for ($x,$y)", u, map.mapX(x, y), delta)
        assertEquals("v for ($x,$y)", v, map.mapY(x, y), delta)
    }

    private fun assertUniform(
        map: Affine2,
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidth: Int,
        targetHeight: Int
    ) {
        val (alongX, alongY) = OutputTransforms.sourcePixelsPerTargetPixel(
            map,
            sourceWidth,
            sourceHeight,
            targetWidth,
            targetHeight
        )
        assertEquals("non-uniform scale", alongX, alongY, 1e-9)
    }

    @Test
    fun sameAspectIdentity() {
        val map = OutputTransforms.imageFromTarget(1920, 1080, 1280, 720, OutputTransformSpec(0))
        assertMaps(map, 0.0, 0.0, 0.0, 0.0)
        assertMaps(map, 1.0, 1.0, 1.0, 1.0)
        assertUniform(map, 1920, 1080, 1280, 720)
    }

    @Test
    fun rotate90MovesSourceTopLeftToOutputTopRight() {
        val map = OutputTransforms.imageFromTarget(1920, 1080, 1080, 1920, OutputTransformSpec(90))
        // Output top-right samples source top-left; output top-left samples source bottom-left.
        assertMaps(map, 1.0, 0.0, 0.0, 0.0)
        assertMaps(map, 0.0, 0.0, 0.0, 1.0)
        assertMaps(map, 1.0, 1.0, 1.0, 0.0)
        assertUniform(map, 1920, 1080, 1080, 1920)
    }

    @Test
    fun rotate180And270() {
        val half = OutputTransforms.imageFromTarget(1280, 720, 1280, 720, OutputTransformSpec(180))
        assertMaps(half, 0.0, 0.0, 1.0, 1.0)
        val threeQuarter =
            OutputTransforms.imageFromTarget(1280, 720, 720, 1280, OutputTransformSpec(270))
        // Source top-left lands at output bottom-left.
        assertMaps(threeQuarter, 0.0, 1.0, 0.0, 0.0)
        assertMaps(threeQuarter, 0.0, 0.0, 1.0, 0.0)
        assertUniform(threeQuarter, 1280, 720, 720, 1280)
    }

    @Test
    fun cropKeepsCentreAndStaysInsideSource() {
        // 16:9 source to a 4:3 output: full height, centred 75% of the width.
        val map = OutputTransforms.imageFromTarget(1920, 1080, 640, 480, OutputTransformSpec(0))
        assertMaps(map, 0.5, 0.5, 0.5, 0.5)
        assertMaps(map, 0.0, 0.0, 0.125, 0.0)
        assertMaps(map, 1.0, 1.0, 0.875, 1.0)
        assertUniform(map, 1920, 1080, 640, 480)
    }

    @Test
    fun fitLetterboxesInsteadOfCropping() {
        // 16:9 source fitted into a 4:3 output: bars above and below.
        val map = OutputTransforms.imageFromTarget(
            1920, 1080, 640, 480, OutputTransformSpec(0, scaleMode = ScaleMode.FIT)
        )
        assertMaps(map, 0.0, 0.5, 0.0, 0.5)
        assertTrue(map.mapY(0.0, 0.0) < 0.0)
        assertTrue(map.mapY(0.0, 1.0) > 1.0)
        assertUniform(map, 1920, 1080, 640, 480)
    }

    @Test
    fun ultrawideAndOv9281SizesAreUniformInEveryRotation() {
        val cases = listOf(
            Triple(2580 to 1080, 1280 to 800, ScaleMode.CROP),
            Triple(3840 to 1608, 1920 to 1080, ScaleMode.CROP),
            Triple(640 to 480, 1080 to 1080, ScaleMode.FIT),
            Triple(1280 to 720, 1080 to 1920, ScaleMode.CROP)
        )
        for ((source, target, mode) in cases) {
            for (rotation in listOf(0, 90, 180, 270)) {
                for (mirror in listOf(false, true)) {
                    val map = OutputTransforms.imageFromTarget(
                        source.first, source.second, target.first, target.second,
                        OutputTransformSpec(rotation, mirror, mode)
                    )
                    assertUniform(map, source.first, source.second, target.first, target.second)
                    assertMaps(map, 0.5, 0.5, 0.5, 0.5)
                }
            }
        }
    }

    @Test
    fun mirrorFlipsOutputHorizontally() {
        val map = OutputTransforms.imageFromTarget(
            1280, 720, 1280, 720, OutputTransformSpec(0, mirror = true)
        )
        assertMaps(map, 0.0, 0.0, 1.0, 0.0)
        assertMaps(map, 1.0, 1.0, 0.0, 1.0)
    }

    @Test
    fun compositionAppliesFirstThenSecond() {
        val scale = Affine2(2.0, 0.0, 0.0, 2.0, 0.0, 0.0)
        val shift = Affine2(1.0, 0.0, 0.0, 1.0, 1.0, 0.0)
        val composed = shift.after(scale)
        assertEquals(3.0, composed.mapX(1.0, 0.0), delta)
    }

    // --- SurfaceTexture matrix decoding (column-major 4x4) ---

    private fun matrix(
        m0: Float, m1: Float, m4: Float, m5: Float, m12: Float, m13: Float
    ) = FloatArray(16).also {
        it[0] = m0; it[1] = m1; it[4] = m4; it[5] = m5; it[10] = 1f
        it[12] = m12; it[13] = m13; it[15] = 1f
    }

    @Test
    fun decodesUnrotatedCameraMatrix() {
        // Plain vertical flip: the usual "no rotation" camera matrix.
        val orientation = SurfaceTextureMatrix.decode(matrix(1f, 0f, 0f, -1f, 0f, 1f))
        assertEquals(0, orientation.rotationDegrees)
        assertFalse(orientation.mirrored)
        assertEquals(1.0, orientation.cropWidth, 1e-6)
        assertEquals(1.0, orientation.cropHeight, 1e-6)
    }

    @Test
    fun decodesQuarterTurnsAndMirror() {
        // Moving right on screen moves up in the image: shown rotated 90 cw.
        val rot90 = SurfaceTextureMatrix.decode(matrix(0f, -1f, -1f, 0f, 1f, 1f))
        assertEquals(90, rot90.rotationDegrees)
        assertFalse(rot90.mirrored)

        val rot270 = SurfaceTextureMatrix.decode(matrix(0f, 1f, 1f, 0f, 0f, 0f))
        assertEquals(270, rot270.rotationDegrees)
        assertFalse(rot270.mirrored)

        val rot180 = SurfaceTextureMatrix.decode(matrix(-1f, 0f, 0f, 1f, 1f, 0f))
        assertEquals(180, rot180.rotationDegrees)
        assertFalse(rot180.mirrored)

        val mirrored = SurfaceTextureMatrix.decode(matrix(-1f, 0f, 0f, -1f, 1f, 1f))
        assertEquals(0, mirrored.rotationDegrees)
        assertTrue(mirrored.mirrored)
    }

    @Test
    fun decodesCropRectangle() {
        // 1920x1088 buffer holding a 1920x1080 image.
        val scaleV = 1080f / 1088f
        val orientation = SurfaceTextureMatrix.decode(matrix(1f, 0f, 0f, -scaleV, 0f, scaleV))
        assertEquals(0.0, orientation.cropTop, 1e-6)
        assertEquals(scaleV.toDouble(), orientation.cropHeight, 1e-6)
    }

    // --- TextureView preview correction ---

    @Test
    fun portraitPreviewOfTextureRotatedBuffer() {
        // Classic behaviour: the texture already shows the buffer rotated by
        // the sensor orientation, so portrait needs no extra rotation.
        val transform = PreviewGeometry.textureViewTransform(
            viewWidth = 1080, viewHeight = 1920,
            bufferWidth = 1920, bufferHeight = 1080,
            textureRotation = 90, textureMirrored = false,
            uprightRotation = 90, scaleMode = ScaleMode.CROP
        )
        assertEquals(0f, transform.rotationDegrees)
        assertEquals(1f, transform.scaleX, 1e-6f)
        assertEquals(1f, transform.scaleY, 1e-6f)
    }

    @Test
    fun landscapePreviewNeedsCounterRotationAndUniformScale() {
        // Display rotated 90: upright rotation 0, texture still rotates by 90.
        val transform = PreviewGeometry.textureViewTransform(
            viewWidth = 1920, viewHeight = 1080,
            bufferWidth = 1920, bufferHeight = 1080,
            textureRotation = 90, textureMirrored = false,
            uprightRotation = 0, scaleMode = ScaleMode.CROP
        )
        assertEquals(270f, transform.rotationDegrees)
        // Content is 1080x1920 stretched over 1920x1080. After the transform
        // it must cover 1920x1080 with one scale: on-screen size is
        // (scaleY * viewHeight) wide by (scaleX * viewWidth) tall.
        assertEquals(1920f, transform.scaleY * 1080f, 1e-3f)
        assertEquals(1080f, transform.scaleX * 1920f, 1e-3f)
    }

    @Test
    fun unrotatedTextureInPortraitIsRotatedAndCropped() {
        val transform = PreviewGeometry.textureViewTransform(
            viewWidth = 1272, viewHeight = 2631,
            bufferWidth = 1280, bufferHeight = 720,
            textureRotation = 0, textureMirrored = false,
            uprightRotation = 90, scaleMode = ScaleMode.CROP
        )
        assertEquals(90f, transform.rotationDegrees)
        // Final image is 720x1280 scaled uniformly to cover the view.
        val uniform = maxOf(1272.0 / 720, 2631.0 / 1280)
        assertEquals((uniform * 1280 / 1272).toFloat(), transform.scaleX, 1e-5f)
        assertEquals((uniform * 720 / 2631).toFloat(), transform.scaleY, 1e-5f)
    }

    @Test
    fun uprightRotationFollowsDisplayAndFacing() {
        assertEquals(90, PreviewGeometry.uprightRotation(90, 0, false))
        assertEquals(0, PreviewGeometry.uprightRotation(90, 90, false))
        assertEquals(270, PreviewGeometry.uprightRotation(90, 180, false))
        assertEquals(180, PreviewGeometry.uprightRotation(90, 270, false))
        assertEquals(270, PreviewGeometry.uprightRotation(270, 0, true))
        assertEquals(0, PreviewGeometry.uprightRotation(270, 90, true))
    }
}
