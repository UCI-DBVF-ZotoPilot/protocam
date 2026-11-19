package com.sam6fa50.protocam.cv

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.TonemapCurve
import com.sam6fa50.protocam.HighSpeedCapturePlan
import kotlin.math.roundToLong

/** The plan's frame period in nanoseconds; 0 when the rate is unknown. */
internal fun HighSpeedCapturePlan.frameDurationNs(): Long =
    if (effectiveFps > 0.0) (1e9 / effectiveFps).roundToLong() else 0L

/**
 * Writes [IspControls] into a capture request, only where the camera
 * advertises the mode. Returns one note per requested control (the value set,
 * or why it was skipped) for the log. Public keys only.
 */
internal object IspControlApplier {
    /** State captured when the converged 3A is locked. */
    data class Lock(val focusDistance: Float?)

    fun apply(
        builder: CaptureRequest.Builder,
        characteristics: CameraCharacteristics,
        isp: IspControls,
        frameDurationNs: Long,
        lock: Lock? = null
    ): List<String> {
        if (isp.isDefault) return emptyList()
        val notes = mutableListOf<String>()

        fun available(key: CameraCharacteristics.Key<IntArray>): Set<Int> =
            characteristics.get(key)?.toSet().orEmpty()

        fun setMode(name: String, key: CaptureRequest.Key<Int>, modes: Set<Int>, value: Int, label: String) {
            if (value in modes) {
                builder.set(key, value)
                notes += "$name=$label"
            } else {
                notes += "$name=$label unavailable ${modes.sorted()}"
            }
        }

        if (isp.noiseReductionOff) setMode(
            "nr", CaptureRequest.NOISE_REDUCTION_MODE,
            available(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES),
            CameraMetadata.NOISE_REDUCTION_MODE_OFF, "off"
        )
        if (isp.edgeOff) setMode(
            "edge", CaptureRequest.EDGE_MODE,
            available(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES),
            CameraMetadata.EDGE_MODE_OFF, "off"
        )
        if (isp.hotPixelFast) setMode(
            "hotPixel", CaptureRequest.HOT_PIXEL_MODE,
            available(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES),
            CameraMetadata.HOT_PIXEL_MODE_FAST, "fast"
        )
        if (isp.shadingFast) setMode(
            "shading", CaptureRequest.SHADING_MODE,
            available(CameraCharacteristics.SHADING_AVAILABLE_MODES),
            CameraMetadata.SHADING_MODE_FAST, "fast"
        )
        if (isp.stabilizationOff) {
            setMode(
                "eis", CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                available(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES),
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, "off"
            )
            setMode(
                "ois", CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                available(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION),
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF, "off"
            )
        }
        applyToneCurve(
            builder,
            isp.toneCurve,
            available(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES),
            characteristics.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0,
            notes
        )
        applyExposure(builder, characteristics, isp, frameDurationNs, notes)
        applyFocus(builder, characteristics, isp, lock, notes)
        if (lock != null && isp.lock3aAfterConvergence) {
            if (!isp.manualExposure) {
                if (characteristics.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true) {
                    builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
                    notes += "aeLock=on"
                } else {
                    notes += "aeLock unavailable"
                }
            }
            if (characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true) {
                builder.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                notes += "awbLock=on"
            } else {
                notes += "awbLock unavailable"
            }
        }
        return notes
    }

    private fun applyToneCurve(
        builder: CaptureRequest.Builder,
        curve: ToneCurve,
        modes: Set<Int>,
        maxCurvePoints: Int,
        notes: MutableList<String>
    ) {
        when (curve) {
            ToneCurve.DEVICE -> Unit
            ToneCurve.SRGB -> when {
                CameraMetadata.TONEMAP_MODE_PRESET_CURVE in modes -> {
                    builder.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_PRESET_CURVE)
                    builder.set(CaptureRequest.TONEMAP_PRESET_CURVE, CameraMetadata.TONEMAP_PRESET_CURVE_SRGB)
                    notes += "tone=srgb-preset"
                }
                // The OnePlus camera 2 offers only CONTRAST_CURVE, FAST and
                // HIGH_QUALITY (2026-11-19): the same curve, sampled.
                CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE in modes && maxCurvePoints >= 2 -> {
                    val points = ToneCurves.srgbPoints(minOf(maxCurvePoints, ToneCurves.SRGB_POINTS))
                    builder.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
                    builder.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(points, points, points))
                    notes += "tone=srgb-curve(${points.size / 2} points)"
                }
                else -> notes += "tone=srgb unavailable ${modes.sorted()}"
            }
            ToneCurve.LINEAR -> when {
                CameraMetadata.TONEMAP_MODE_GAMMA_VALUE in modes -> {
                    builder.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_GAMMA_VALUE)
                    builder.set(CaptureRequest.TONEMAP_GAMMA, 1f)
                    notes += "tone=gamma1.0"
                }
                CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE in modes -> {
                    val identity = floatArrayOf(0f, 0f, 1f, 1f)
                    builder.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
                    builder.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(identity, identity, identity))
                    notes += "tone=linear-curve"
                }
                else -> notes += "tone=linear unavailable ${modes.sorted()}"
            }
        }
    }

    private fun applyExposure(
        builder: CaptureRequest.Builder,
        characteristics: CameraCharacteristics,
        isp: IspControls,
        frameDurationNs: Long,
        notes: MutableList<String>
    ) {
        val requested = isp.exposureNs ?: return
        val iso = isp.effectiveIso ?: return
        val exposureRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        var exposure = exposureRange?.clamp(requested) ?: requested
        // Exposure cannot outlast the frame without lowering the frame rate.
        if (frameDurationNs > 0) exposure = minOf(exposure, frameDurationNs)
        val sensitivity = isoRange?.clamp(iso) ?: iso
        builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, sensitivity)
        if (frameDurationNs > 0) builder.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDurationNs)
        notes += "ae=off exposureNs=$exposure" + (if (exposure != requested) "(requested $requested)" else "") +
                " iso=$sensitivity" + (if (sensitivity != iso) "(requested $iso)" else "") +
                " frameDurationNs=$frameDurationNs"
    }

    private fun applyFocus(
        builder: CaptureRequest.Builder,
        characteristics: CameraCharacteristics,
        isp: IspControls,
        lock: Lock?,
        notes: MutableList<String>
    ) {
        val target = isp.focusDiopters
            ?: lock?.focusDistance?.takeIf { isp.lock3aAfterConvergence }
            ?: return
        val minimumFocus = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        if (minimumFocus <= 0f) {
            notes += "focus=fixed-focus lens"
            return
        }
        val afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet().orEmpty()
        if (CameraMetadata.CONTROL_AF_MODE_OFF !in afModes) {
            notes += "focus=manual unavailable ${afModes.sorted()}"
            return
        }
        val diopters = target.coerceIn(0f, minimumFocus)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters)
        notes += "af=off focusD=$diopters" + if (isp.focusDiopters == null) "(locked)" else ""
    }
}
