package com.sam6fa50.protocam

import kotlin.math.abs
import kotlin.math.hypot

/** How a rotated source is fitted into a target of a different aspect ratio. */
internal enum class ScaleMode { CROP, FIT }

/** Optional per-pixel stage hosted by the GPU transform (emulation insertion point). */
internal enum class FrameEffect { NONE, MONOCHROME }

/**
 * 2D affine map `x' = a*x + b*y + tx`, `y' = c*x + d*y + ty`.
 *
 * All image-space coordinates in this file are normalized to [0,1] with the
 * origin at the top-left and y pointing down.
 */
internal data class Affine2(
    val a: Double,
    val b: Double,
    val c: Double,
    val d: Double,
    val tx: Double,
    val ty: Double
) {
    fun mapX(x: Double, y: Double): Double = a * x + b * y + tx
    fun mapY(x: Double, y: Double): Double = c * x + d * y + ty

    /** Returns `this ∘ first`: [first] is applied to the input, then this map. */
    fun after(first: Affine2): Affine2 = Affine2(
        a = a * first.a + b * first.c,
        b = a * first.b + b * first.d,
        c = c * first.a + d * first.c,
        d = c * first.b + d * first.d,
        tx = a * first.tx + b * first.ty + tx,
        ty = c * first.tx + d * first.ty + ty
    )

    /** Column-major 3x3 for a GLSL `mat3` uniform. */
    fun toMat3(): FloatArray = floatArrayOf(
        a.toFloat(), c.toFloat(), 0f,
        b.toFloat(), d.toFloat(), 0f,
        tx.toFloat(), ty.toFloat(), 1f
    )

    companion object {
        val IDENTITY = Affine2(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
    }
}

/**
 * Geometry applied between a legal camera source and an output surface.
 *
 * [rotationDegrees] is the clockwise rotation applied to the sensor-oriented
 * source image. [mirror] flips the final output horizontally.
 */
internal data class OutputTransformSpec(
    val rotationDegrees: Int,
    val mirror: Boolean = false,
    val scaleMode: ScaleMode = ScaleMode.CROP
) {
    init {
        require(rotationDegrees in setOf(0, 90, 180, 270)) {
            "Rotation must be 0, 90, 180, or 270"
        }
    }
}

internal object OutputTransforms {
    /**
     * Maps a normalized target position to the normalized source-image
     * position it samples. One uniform scale is used, so geometry is never
     * stretched; CROP fills the target and FIT letterboxes it (the caller
     * paints positions outside [0,1] black).
     */
    fun imageFromTarget(
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
        spec: OutputTransformSpec
    ): Affine2 {
        require(sourceWidth > 0 && sourceHeight > 0 && targetWidth > 0 && targetHeight > 0)
        val quarterTurn = spec.rotationDegrees % 180 == 90
        val rotatedAspect = if (quarterTurn) {
            sourceHeight.toDouble() / sourceWidth
        } else {
            sourceWidth.toDouble() / sourceHeight
        }
        val targetAspect = targetWidth.toDouble() / targetHeight
        val targetIsWider = targetAspect >= rotatedAspect
        var fractionX: Double
        var fractionY: Double
        when (spec.scaleMode) {
            ScaleMode.CROP -> if (targetIsWider) {
                fractionX = 1.0
                fractionY = rotatedAspect / targetAspect
            } else {
                fractionX = targetAspect / rotatedAspect
                fractionY = 1.0
            }
            ScaleMode.FIT -> if (targetIsWider) {
                fractionX = targetAspect / rotatedAspect
                fractionY = 1.0
            } else {
                fractionX = 1.0
                fractionY = rotatedAspect / targetAspect
            }
        }
        if (spec.mirror) fractionX = -fractionX

        // Centered target (cx, cy) scaled into the rotated-source frame, then
        // un-rotated into the sensor-oriented source frame.
        val (a, b, c, d) = when (spec.rotationDegrees) {
            0 -> Quad(fractionX, 0.0, 0.0, fractionY)
            90 -> Quad(0.0, fractionY, -fractionX, 0.0)
            180 -> Quad(-fractionX, 0.0, 0.0, -fractionY)
            else -> Quad(0.0, -fractionY, fractionX, 0.0)
        }
        return Affine2(
            a = a,
            b = b,
            c = c,
            d = d,
            tx = 0.5 - 0.5 * (a + b),
            ty = 0.5 - 0.5 * (c + d)
        )
    }

    /**
     * Source pixels covered by one target pixel along the target x and y
     * axes. Equal values prove the mapping is uniform (not stretched).
     */
    fun sourcePixelsPerTargetPixel(
        map: Affine2,
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidth: Int,
        targetHeight: Int
    ): Pair<Double, Double> {
        val alongX = hypot(map.a * sourceWidth, map.c * sourceHeight) / targetWidth
        val alongY = hypot(map.b * sourceWidth, map.d * sourceHeight) / targetHeight
        return alongX to alongY
    }

    private data class Quad(val a: Double, val b: Double, val c: Double, val d: Double)
}

/** What a SurfaceTexture transform matrix does to the buffer when displayed. */
internal data class TextureOrientation(
    /** Clockwise rotation already applied to the buffer image when shown. */
    val rotationDegrees: Int,
    val mirrored: Boolean,
    /** Valid sub-rectangle of the buffer in texture coordinates (v = 0 is the first row). */
    val cropLeft: Double,
    val cropTop: Double,
    val cropWidth: Double,
    val cropHeight: Double
) {
    companion object {
        val IDENTITY = TextureOrientation(0, false, 0.0, 0.0, 1.0, 1.0)
    }
}

internal object SurfaceTextureMatrix {
    /**
     * Decodes a column-major 4x4 `SurfaceTexture.getTransformMatrix` result.
     *
     * A consumer displays view position (x, y-down) by sampling
     * `M * (x, 1 - y, 0, 1)`; texture v = 0 is the image's first (top) row.
     */
    fun decode(m: FloatArray): TextureOrientation {
        require(m.size >= 16) { "Expected a 4x4 matrix" }
        // Image-space direction travelled when moving +x / +y (down) on screen.
        var exU = m[0].toDouble()
        var exV = m[1].toDouble()
        val eyU = -m[4].toDouble()
        val eyV = -m[5].toDouble()
        val determinant = exU * eyV - exV * eyU
        val mirrored = determinant < 0.0
        if (mirrored) {
            exU = -exU
            exV = -exV
        }
        val rotation = if (abs(exU) >= abs(exV)) {
            if (exU >= 0.0) 0 else 180
        } else {
            // Moving right on screen moves up in the image: image-up points
            // right, i.e. the image is shown rotated 90 degrees clockwise.
            if (exV < 0.0) 90 else 270
        }

        var minU = Double.MAX_VALUE
        var maxU = -Double.MAX_VALUE
        var minV = Double.MAX_VALUE
        var maxV = -Double.MAX_VALUE
        for (s in 0..1) for (t in 0..1) {
            val u = m[0] * s + m[4] * t + m[12].toDouble()
            val v = m[1] * s + m[5] * t + m[13].toDouble()
            minU = minOf(minU, u); maxU = maxOf(maxU, u)
            minV = minOf(minV, v); maxV = maxOf(maxV, v)
        }
        return TextureOrientation(
            rotationDegrees = rotation,
            mirrored = mirrored,
            cropLeft = minU,
            cropTop = minV,
            cropWidth = maxU - minU,
            cropHeight = maxV - minV
        )
    }
}

/** View-space correction applied on top of a TextureView's default mapping. */
internal data class ViewTransform(
    val scaleX: Float,
    val scaleY: Float,
    val rotationDegrees: Float
)

internal object PreviewGeometry {
    /**
     * Clockwise rotation that makes a sensor-oriented image upright for the
     * current display rotation (0/90/180/270 from `Display.getRotation`).
     */
    fun uprightRotation(
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        frontFacing: Boolean
    ): Int = if (frontFacing) {
        (sensorOrientation + displayRotationDegrees) % 360
    } else {
        (sensorOrientation - displayRotationDegrees + 360) % 360
    }

    /**
     * A TextureView stretches its (already [textureRotation]-rotated) buffer
     * over the whole view. Undo that stretch, apply one uniform scale, and
     * add the remaining rotation so the image is upright and undistorted.
     */
    fun textureViewTransform(
        viewWidth: Int,
        viewHeight: Int,
        bufferWidth: Int,
        bufferHeight: Int,
        textureRotation: Int,
        textureMirrored: Boolean,
        uprightRotation: Int,
        scaleMode: ScaleMode
    ): ViewTransform {
        require(viewWidth > 0 && viewHeight > 0 && bufferWidth > 0 && bufferHeight > 0)
        val textureQuarterTurn = textureRotation % 180 == 90
        val contentWidth = if (textureQuarterTurn) bufferHeight else bufferWidth
        val contentHeight = if (textureQuarterTurn) bufferWidth else bufferHeight
        val remaining = if (textureMirrored) {
            (textureRotation - uprightRotation + 360) % 360
        } else {
            (uprightRotation - textureRotation + 360) % 360
        }
        val remainingQuarterTurn = remaining % 180 == 90
        val finalWidth = if (remainingQuarterTurn) contentHeight else contentWidth
        val finalHeight = if (remainingQuarterTurn) contentWidth else contentHeight
        val scaleToWidth = viewWidth.toDouble() / finalWidth
        val scaleToHeight = viewHeight.toDouble() / finalHeight
        val uniform = when (scaleMode) {
            ScaleMode.CROP -> maxOf(scaleToWidth, scaleToHeight)
            ScaleMode.FIT -> minOf(scaleToWidth, scaleToHeight)
        }
        return ViewTransform(
            scaleX = (uniform * contentWidth / viewWidth).toFloat(),
            scaleY = (uniform * contentHeight / viewHeight).toFloat(),
            rotationDegrees = remaining.toFloat()
        )
    }
}
