package com.sam6fa50.protocam

import kotlin.math.roundToLong

/**
 * A device-qualified correction for an otherwise unadvertised exact cadence.
 * Lab-only: sensor-line calibration is vendor/device knowledge and must not
 * leak into the common or Play source sets.
 */
internal data class FrameRateCalibration(
    val cameraId: String,
    val supportedFps: IntRange,
    val frameDurationCorrectionNs: Long,
    val sensorLineRateHz: Int
) {
    fun supports(cameraId: String, fps: Int): Boolean =
        this.cameraId == cameraId && fps in supportedFps

    fun sensorLineCount(fps: Int): Int {
        require(supports(cameraId, fps)) { "FPS $fps is outside $supportedFps" }
        return (sensorLineRateHz.toDouble() / fps).roundToLong().toInt()
    }

    fun effectiveFps(fps: Int): Double =
        sensorLineRateHz.toDouble() / sensorLineCount(fps)

    fun isMathematicallyExact(fps: Int): Boolean = sensorLineRateHz % fps == 0

    fun vendorFrameDurationNs(fps: Int): Long =
        sensorLineCount(fps).toLong() * 1_000_000_000L / sensorLineRateHz +
                frameDurationCorrectionNs
}

internal object FrameRateCalibrations {
    /** `Build.DEVICE` of the only phone this calibration was measured on. */
    const val QUALIFIED_DEVICE_CODENAME = "OP611FL1"

    /**
     * OnePlus CPH2749 physical camera 2, native 120 FPS sensor mode.
     *
     * The Qualcomm manual-duration control subtracts one measured sensor-line
     * quantum. The mode runs at 192,000 sensor lines/second, so only target
     * rates that divide that clock are mathematically exact. Other targets use
     * the nearest whole-line cadence and report their effective rate.
     */
    private val camera2Native120 = FrameRateCalibration(
        cameraId = "2",
        supportedFps = 61..119,
        frameDurationCorrectionNs = 5_157L,
        sensorLineRateHz = 192_000
    )

    fun forTarget(cameraId: String, fps: Int): FrameRateCalibration? =
        camera2Native120.takeIf { it.supports(cameraId, fps) }
}
