package com.sam6fa50.protocam.emulation

import com.sam6fa50.protocam.FrameEffect

/**
 * Uniform values for the GPU photometric pass, derived from the output's
 * effect and emulation profile. Pure so the mapping is unit-tested.
 *
 * Implemented so far (3b): mono conversion. With a profile, the profile's
 * weights are used, normalized to sum to 1 so mid-grey stays mid-grey. They
 * are applied to gamma-encoded values until 3d adds linearization.
 */
internal data class PhotometricSettings(
    /** Red, green, blue weights for mono output, or null for colour. */
    val monoWeights: Triple<Float, Float, Float>?
) {
    companion object {
        /** Rec. 709 luma, the plain monochrome effect. */
        val REC709 = Triple(0.2126f, 0.7152f, 0.0722f)

        fun from(effect: FrameEffect, profile: EmulationProfile?): PhotometricSettings {
            if (profile != null) {
                val r = profile[Param.MONO_WEIGHT_R]
                val g = profile[Param.MONO_WEIGHT_G]
                val b = profile[Param.MONO_WEIGHT_B]
                val sum = r + g + b
                val weights = if (sum > 0.0) {
                    Triple((r / sum).toFloat(), (g / sum).toFloat(), (b / sum).toFloat())
                } else {
                    REC709
                }
                return PhotometricSettings(weights)
            }
            return PhotometricSettings(if (effect == FrameEffect.MONOCHROME) REC709 else null)
        }
    }
}
