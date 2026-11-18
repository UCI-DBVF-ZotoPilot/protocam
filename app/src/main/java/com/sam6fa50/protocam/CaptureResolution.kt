package com.sam6fa50.protocam

import android.util.Size

/**
 * Immutable pixel dimensions. Used for both the physical camera *source*
 * size and the encoder *output* size; the two are always named separately.
 */
internal data class CaptureResolution(val width: Int, val height: Int) {
    init {
        require(width > 0 && height > 0) { "Capture dimensions must be positive" }
    }

    val area: Long = width.toLong() * height
    val label: String = "$width×$height"

    /** ASCII form for file names and machine-readable logs. */
    val tag: String = "${width}x$height"

    fun toSize(): Size = Size(width, height)

    companion object {
        val HD = CaptureResolution(1280, 720)

        val LARGEST_FIRST: Comparator<CaptureResolution> =
            compareByDescending<CaptureResolution> { it.area }
                .thenByDescending { it.width }
                .thenByDescending { it.height }

        fun from(size: Size): CaptureResolution = CaptureResolution(size.width, size.height)
    }
}
