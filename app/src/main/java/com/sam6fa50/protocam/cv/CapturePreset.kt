package com.sam6fa50.protocam.cv

import com.sam6fa50.protocam.EncoderSettings

/**
 * Named capture presets. [STANDARD] is the shipped behaviour. [CV] configures
 * the whole chain for faithful temporal measurement rather than looks: a high
 * bitrate with a capped quantizer, one keyframe per take, ISP denoising,
 * sharpening and stabilization off, a fixed tone curve, and exposure, white
 * balance and focus held constant for the take. Built for the blinking-beacon
 * downstream project (handoff P0-1), where anything temporal the camera does
 * lands in the band the detector listens to.
 */
internal enum class CapturePreset(val label: String) {
    STANDARD("standard"),
    CV("cv");

    companion object {
        const val EXTRA = "capture_preset"

        fun parse(name: String?): CapturePreset? =
            entries.firstOrNull { it.label == name?.trim()?.lowercase() }
    }
}

/** The tone curve the ISP is asked for. [DEVICE] leaves the template's curve. */
internal enum class ToneCurve(val label: String) {
    DEVICE("device"),
    /** Fixed sRGB preset: invertible, and no scene-adaptive tone mapping. */
    SRGB("srgb"),
    /** Gamma 1.0. Loses shadow precision in 8 bits; for linear-light checks. */
    LINEAR("linear");

    companion object {
        fun parse(name: String?): ToneCurve? =
            entries.firstOrNull { it.label == name?.trim()?.lowercase() }
    }
}

/**
 * ISP and 3A controls for capture requests. Every field at its default means
 * "leave the template alone", which reproduces the shipped requests exactly.
 * What the device actually did is read back from each capture result
 * ([IspAudit]); a request here is not evidence.
 */
internal data class IspControls(
    val noiseReductionOff: Boolean = false,
    val edgeOff: Boolean = false,
    /** Hot-pixel correction FAST: static, so it cannot blink. */
    val hotPixelFast: Boolean = false,
    /** Lens shading FAST: a static gain map, kept so brightness is uniform. */
    val shadingFast: Boolean = false,
    val toneCurve: ToneCurve = ToneCurve.DEVICE,
    /** Video (EIS) and optical (OIS) stabilization off where controllable. */
    val stabilizationOff: Boolean = false,
    /** Manual exposure: AE off with this exposure time. */
    val exposureNs: Long? = null,
    /** Manual sensitivity; used with [exposureNs] ([DEFAULT_MANUAL_ISO] if absent). */
    val iso: Int? = null,
    /** Manual focus in diopters (AF off); 0 is infinity. */
    val focusDiopters: Float? = null,
    /**
     * Without manual values, let AE, AWB and AF converge at start, then lock
     * them for the rest of the session so the take has no 3A steps.
     */
    val lock3aAfterConvergence: Boolean = false
) {
    val isDefault: Boolean get() = this == IspControls()

    val manualExposure: Boolean get() = exposureNs != null

    val effectiveIso: Int? get() = if (manualExposure) iso ?: DEFAULT_MANUAL_ISO else null

    /** These explicit values over [base]: only the manual numbers and the curve are explicit. */
    fun overlaidOn(base: IspControls) = base.copy(
        exposureNs = exposureNs ?: base.exposureNs,
        iso = iso ?: base.iso,
        focusDiopters = focusDiopters ?: base.focusDiopters,
        toneCurve = if (toneCurve != ToneCurve.DEVICE) toneCurve else base.toneCurve
    )

    fun tag(): String = listOfNotNull(
        "nr=off".takeIf { noiseReductionOff },
        "edge=off".takeIf { edgeOff },
        "hotPixel=fast".takeIf { hotPixelFast },
        "shading=fast".takeIf { shadingFast },
        "tone=${toneCurve.label}".takeIf { toneCurve != ToneCurve.DEVICE },
        "stab=off".takeIf { stabilizationOff },
        exposureNs?.let { "exposureNs=$it" },
        effectiveIso?.let { "iso=$it" },
        focusDiopters?.let { "focusD=$it" },
        "lock3a".takeIf { lock3aAfterConvergence && !manualExposure }
    ).joinToString(",")

    companion object {
        const val EXTRA_EXPOSURE_NS = "exposure_ns"
        const val EXTRA_ISO = "iso"
        const val EXTRA_FOCUS_DIOPTERS = "focus_diopters"
        const val EXTRA_TONE_CURVE = "tone_curve"

        const val DEFAULT_MANUAL_ISO = 400
        private const val MAX_EXPOSURE_NS = 1_000_000_000L

        /** Explicit controls from launch values; out-of-range numbers are dropped. */
        fun parse(exposureNs: Long?, iso: Int?, focusDiopters: Float?, toneCurve: String?) =
            IspControls(
                exposureNs = exposureNs?.takeIf { it in 1..MAX_EXPOSURE_NS },
                iso = iso?.takeIf { it in 1..1_000_000 },
                focusDiopters = focusDiopters?.takeIf { it >= 0f && !it.isNaN() },
                toneCurve = ToneCurve.parse(toneCurve) ?: ToneCurve.DEVICE
            )
    }
}

/** Encoder and ISP settings for one capture, after the preset and explicit values are merged. */
internal data class CaptureSettings(
    val preset: CapturePreset = CapturePreset.STANDARD,
    val encoder: EncoderSettings = EncoderSettings(),
    val isp: IspControls = IspControls(),
    /** The explicit encoder values alone, for file names. */
    val explicitEncoder: EncoderSettings = EncoderSettings()
) {
    val isDefault: Boolean get() = this == CaptureSettings()

    /** Per-frame capture results are needed for the whole session. */
    val needsResultsThroughout: Boolean get() = preset == CapturePreset.CV || !isp.isDefault

    fun tag(): String = listOfNotNull(
        "preset=${preset.label}".takeIf { preset != CapturePreset.STANDARD },
        encoder.tag().takeIf { it.isNotEmpty() }?.let { "encoder={$it}" },
        isp.tag().takeIf { it.isNotEmpty() }?.let { "isp={$it}" }
    ).joinToString(", ")

    /** ASCII suffix for take file names. */
    fun fileSuffix(): String =
        (if (preset != CapturePreset.STANDARD) "_${preset.label}" else "") + explicitEncoder.fileSuffix()
}

internal object CapturePresets {
    /**
     * 0.6 bits per pixel per frame: about 61 Mbps at 1280x800 and 100 FPS,
     * inside the handoff's 0.4-1.0 target. 50 Mbps kept about 70-75% of a
     * faint LED step where 8 Mbps kept 6-35% (downstream FINDINGS.md).
     */
    const val CV_BITS_PER_PIXEL = 0.6

    /** QP cap so faint detail is not quantized away; the codec may refuse it (logged). */
    const val CV_QP_MAX = 22

    fun encoderFor(preset: CapturePreset): EncoderSettings = when (preset) {
        CapturePreset.STANDARD -> EncoderSettings()
        CapturePreset.CV -> EncoderSettings(
            gopFrames = -1,
            profile = EncoderSettings.AvcProfile.HIGH,
            bitsPerPixelFrame = CV_BITS_PER_PIXEL,
            qpMax = CV_QP_MAX
        )
    }

    fun ispFor(preset: CapturePreset): IspControls = when (preset) {
        CapturePreset.STANDARD -> IspControls()
        CapturePreset.CV -> IspControls(
            noiseReductionOff = true,
            edgeOff = true,
            hotPixelFast = true,
            shadingFast = true,
            toneCurve = ToneCurve.SRGB,
            stabilizationOff = true,
            lock3aAfterConvergence = true
        )
    }

    fun resolve(
        preset: CapturePreset,
        explicitEncoder: EncoderSettings,
        explicitIsp: IspControls
    ) = CaptureSettings(
        preset = preset,
        encoder = explicitEncoder.overlaidOn(encoderFor(preset)),
        isp = explicitIsp.overlaidOn(ispFor(preset)),
        explicitEncoder = explicitEncoder
    )
}

/** Sampled tone curves for `TONEMAP_MODE_CONTRAST_CURVE` (pairs of linear in, encoded out). */
internal object ToneCurves {
    /** Enough points that linear interpolation stays within 0.5 DN of sRGB above the toe. */
    const val SRGB_POINTS = 64

    fun srgbEncode(linear: Double): Double =
        if (linear <= 0.0031308) 12.92 * linear else 1.055 * Math.pow(linear, 1.0 / 2.4) - 0.055

    /**
     * [count] points of the sRGB curve, spaced evenly in encoded value so
     * the steep toe gets as many points as the highlights.
     */
    fun srgbPoints(count: Int): FloatArray {
        require(count >= 2)
        val out = FloatArray(count * 2)
        for (i in 0 until count) {
            val encoded = i.toDouble() / (count - 1)
            val linear = srgbDecode(encoded)
            out[2 * i] = linear.toFloat()
            out[2 * i + 1] = encoded.toFloat()
        }
        return out
    }

    fun srgbDecode(encoded: Double): Double =
        if (encoded <= 0.04045) encoded / 12.92 else Math.pow((encoded + 0.055) / 1.055, 2.4)
}
