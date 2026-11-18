package com.sam6fa50.protocam

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import kotlin.math.atan
import kotlin.math.tan

/** Static optics needed to turn a crop region into a field of view. */
internal data class CameraOptics(
    val focalLengthMm: Double,
    val physicalWidthMm: Double,
    val physicalHeightMm: Double,
    /** `SENSOR_INFO_PIXEL_ARRAY_SIZE`; the physical size spans this array. */
    val pixelArrayWidth: Int,
    val pixelArrayHeight: Int
) {
    companion object {
        fun from(characteristics: CameraCharacteristics): CameraOptics? {
            val focal = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull() ?: return null
            val size = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                ?: return null
            val array = characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                ?: return null
            return CameraOptics(
                focal.toDouble(),
                size.width.toDouble(),
                size.height.toDouble(),
                array.width,
                array.height
            )
        }
    }
}

internal data class FieldOfViewDegrees(val horizontal: Double, val vertical: Double) {
    fun compact(): String = "%.1fx%.1f deg".format(horizontal, vertical)
}

/**
 * Pinhole field of view of an output stream: the crop region (active-array
 * pixels, as reported per result) is first reduced to the output aspect
 * ratio, centred, the way Camera2 fits streams to the crop region.
 * Distortion is ignored, so wide lenses read slightly narrow.
 */
internal object FieldOfView {
    fun of(
        optics: CameraOptics,
        cropWidthPx: Int,
        cropHeightPx: Int,
        outputWidth: Int,
        outputHeight: Int
    ): FieldOfViewDegrees {
        require(cropWidthPx > 0 && cropHeightPx > 0 && outputWidth > 0 && outputHeight > 0)
        val outputAspect = outputWidth.toDouble() / outputHeight
        val cropAspect = cropWidthPx.toDouble() / cropHeightPx
        val (usedWidth, usedHeight) = if (outputAspect >= cropAspect) {
            cropWidthPx.toDouble() to cropWidthPx / outputAspect
        } else {
            cropHeightPx * outputAspect to cropHeightPx.toDouble()
        }
        val mmPerPixelX = optics.physicalWidthMm / optics.pixelArrayWidth
        val mmPerPixelY = optics.physicalHeightMm / optics.pixelArrayHeight
        return FieldOfViewDegrees(
            horizontal = degrees(usedWidth * mmPerPixelX, optics.focalLengthMm),
            vertical = degrees(usedHeight * mmPerPixelY, optics.focalLengthMm)
        )
    }

    fun of(optics: CameraOptics, crop: Rect, outputWidth: Int, outputHeight: Int) =
        of(optics, crop.width(), crop.height(), outputWidth, outputHeight)

    /** Horizontal field of view needed for a target, e.g. 70 deg for the OV9281 board. */
    fun reaches(fov: FieldOfViewDegrees, targetHorizontalDeg: Double): Boolean =
        fov.horizontal + 1e-9 >= targetHorizontalDeg

    /** Focal length in output pixels for a horizontal field of view (pinhole). */
    fun focalPixels(horizontalDeg: Double, widthPx: Int): Double =
        widthPx / 2.0 / tan(Math.toRadians(horizontalDeg) / 2.0)

    private fun degrees(spanMm: Double, focalMm: Double): Double =
        Math.toDegrees(2.0 * atan(spanMm / 2.0 / focalMm))
}
