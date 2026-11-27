package com.sam6fa50.protocam

import android.content.Intent
import android.media.MediaCodecInfo
import android.media.MediaFormat

/**
 * Encoder overrides for experiments (launch extras); every field null means
 * the recorder's defaults. Added for the LED-detection encoder sweep: the
 * default 1 s keyframe interval coincides with a 1 Hz beacon and the default
 * bitrate floor (8 Mbps at 720p100) erased most of a faint LED.
 * See docs/experiments.md, "Recorder findings from beacon-LED detection".
 *
 * Extras:
 * - `encoder_codec`        avc | hevc
 * - `encoder_bitrate_mbps` float, e.g. 50
 * - `encoder_gop_frames`   keyframe every N frames; 0 = every frame (all-intra);
 *                          -1 = only the first (each take still starts on one)
 * - `encoder_profile`      baseline | main | high (AVC only)
 * - `encoder_rate_mode`    cbr | vbr
 * - `encoder_bpp`          bits per pixel per frame; sets the bitrate from the
 *                          output size and rate when `encoder_bitrate_mbps` is absent
 * - `encoder_qp_max`       cap on the quantizer (I and P frames), 1..51
 *
 * A capture preset (`capture_preset`) supplies its own values; explicit
 * extras win field by field ([overlaidOn]).
 */
internal data class EncoderSettings(
    val codec: VideoCodec? = null,
    val bitRate: Int? = null,
    val gopFrames: Int? = null,
    val profile: AvcProfile? = null,
    val rateMode: RateMode? = null,
    val bitsPerPixelFrame: Double? = null,
    val qpMax: Int? = null
) {
    enum class VideoCodec(val mime: String, val label: String) {
        AVC(MediaFormat.MIMETYPE_VIDEO_AVC, "avc"),
        HEVC(MediaFormat.MIMETYPE_VIDEO_HEVC, "hevc")
    }

    enum class AvcProfile(val value: Int, val label: String) {
        BASELINE(MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline, "baseline"),
        MAIN(MediaCodecInfo.CodecProfileLevel.AVCProfileMain, "main"),
        HIGH(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, "high")
    }

    enum class RateMode(val value: Int, val label: String) {
        CBR(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, "cbr"),
        VBR(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, "vbr")
    }

    val isDefault: Boolean get() = this == EncoderSettings()

    val mime: String get() = (codec ?: VideoCodec.AVC).mime

    /** These explicit values, with [base] filling every field left unset. */
    fun overlaidOn(base: EncoderSettings) = EncoderSettings(
        codec = codec ?: base.codec,
        bitRate = bitRate ?: base.bitRate.takeIf { bitsPerPixelFrame == null },
        gopFrames = gopFrames ?: base.gopFrames,
        profile = profile ?: base.profile,
        rateMode = rateMode ?: base.rateMode,
        bitsPerPixelFrame = bitsPerPixelFrame ?: base.bitsPerPixelFrame.takeIf { bitRate == null },
        qpMax = qpMax ?: base.qpMax
    )

    /** Requested bitrate: explicit, else from bits per pixel, else [fallback]. */
    fun bitRateFor(width: Int, height: Int, fps: Int, fallback: Int): Int = bitRate
        ?: bitsPerPixelFrame?.let { bpp ->
            (width.toDouble() * height * fps * bpp).toLong()
                .coerceIn(MIN_BITRATE.toLong(), MAX_BITRATE.toLong()).toInt()
        }
        ?: fallback

    /** `KEY_I_FRAME_INTERVAL` in seconds (float), defaulting to the recorder's 1 s. */
    fun keyFrameIntervalSeconds(fps: Int): Float = when (val gop = gopFrames) {
        null -> DEFAULT_KEY_FRAME_INTERVAL_S
        0 -> 0f
        else -> if (gop < 0) -1f else gop.toFloat() / fps
    }

    /** Short machine-readable tag for log lines; empty when nothing is overridden. */
    fun tag(): String = listOfNotNull(
        codec?.let { "codec=${it.label}" },
        bitRate?.let { "bitrate=${"%.1f".format(it / 1e6)}M" },
        gopFrames?.let { "gop=$it" },
        profile?.let { "profile=${it.label}" },
        rateMode?.let { "rate=${it.label}" },
        bitsPerPixelFrame?.let { "bpp=$it" },
        qpMax?.let { "qpMax=$it" }
    ).joinToString(",")

    /** ASCII suffix for take file names, so sweep files are self-describing. */
    fun fileSuffix(): String = if (isDefault) "" else "_enc-" + listOfNotNull(
        codec?.label,
        bitRate?.let { "${(it / 1e6).let { m -> if (m % 1.0 == 0.0) m.toInt().toString() else "%.1f".format(m) }}M" },
        gopFrames?.let { if (it < 0) "gopfirst" else "gop$it" },
        profile?.label,
        rateMode?.label,
        bitsPerPixelFrame?.let { "${it}bpp" },
        qpMax?.let { "qp$it" }
    ).joinToString("-")

    companion object {
        const val EXTRA_CODEC = "encoder_codec"
        const val EXTRA_BITRATE_MBPS = "encoder_bitrate_mbps"
        const val EXTRA_GOP_FRAMES = "encoder_gop_frames"
        const val EXTRA_PROFILE = "encoder_profile"
        const val EXTRA_RATE_MODE = "encoder_rate_mode"
        const val EXTRA_BITS_PER_PIXEL = "encoder_bpp"
        const val EXTRA_QP_MAX = "encoder_qp_max"

        const val DEFAULT_KEY_FRAME_INTERVAL_S = 1f

        /** Bounds a typo; the codec may still clamp, and the recorder logs the accepted format. */
        private const val MIN_BITRATE = 1_000_000
        private const val MAX_BITRATE = 400_000_000

        fun parse(
            codec: String?,
            bitrateMbps: Float?,
            gopFrames: Int?,
            profile: String?,
            rateMode: String?,
            bitsPerPixelFrame: Float? = null,
            qpMax: Int? = null
        ) = EncoderSettings(
            codec = VideoCodec.entries.firstOrNull { it.label == codec?.trim()?.lowercase() },
            bitRate = bitrateMbps?.takeIf { it > 0f }
                ?.let { (it * 1e6).toLong().coerceIn(MIN_BITRATE.toLong(), MAX_BITRATE.toLong()).toInt() },
            gopFrames = gopFrames?.takeIf { it >= -1 },
            profile = AvcProfile.entries.firstOrNull { it.label == profile?.trim()?.lowercase() },
            rateMode = RateMode.entries.firstOrNull { it.label == rateMode?.trim()?.lowercase() },
            bitsPerPixelFrame = bitsPerPixelFrame?.takeIf { it > 0f && it <= 8f }?.toDouble(),
            qpMax = qpMax?.takeIf { it in 1..51 }
        )

        /** Accepts `--ef` and `--ei` alike. */
        private fun Intent.numberExtra(name: String): Float? = if (hasExtra(name)) {
            getFloatExtra(name, Float.NaN).takeIf { !it.isNaN() }
                ?: getIntExtra(name, 0).toFloat()
        } else {
            null
        }

        fun from(intent: Intent) = parse(
            codec = intent.getStringExtra(EXTRA_CODEC),
            bitrateMbps = intent.numberExtra(EXTRA_BITRATE_MBPS),
            gopFrames = if (intent.hasExtra(EXTRA_GOP_FRAMES)) intent.getIntExtra(EXTRA_GOP_FRAMES, -2) else null,
            profile = intent.getStringExtra(EXTRA_PROFILE),
            rateMode = intent.getStringExtra(EXTRA_RATE_MODE),
            bitsPerPixelFrame = intent.numberExtra(EXTRA_BITS_PER_PIXEL),
            qpMax = if (intent.hasExtra(EXTRA_QP_MAX)) intent.getIntExtra(EXTRA_QP_MAX, 0) else null
        )
    }
}
