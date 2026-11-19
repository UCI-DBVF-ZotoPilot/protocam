package com.sam6fa50.protocam

import com.sam6fa50.protocam.take.EncodedSample

/**
 * Per-take encoder output statistics: samples, bytes and keyframe positions
 * as written to the MP4, so a take reports its achieved bitrate and where its
 * keyframes are. Keyframes inject a broadband pulse into pixel time series,
 * so their positions matter to temporal analysis. Thread-confined to the
 * recorder's state lock.
 */
internal class EncodedTakeStats {
    data class Summary(
        val samples: Long,
        val bytes: Long,
        val durationUs: Long,
        val requestedBitRate: Int,
        val negotiatedBitRate: Int?,
        val keyFrameCount: Int,
        /** The first [MAX_LISTED_KEYFRAMES] keyframe sample indices. */
        val keyFrameIndices: List<Long>,
        /** Every written sample, for the take's per-frame CSV. */
        val frames: List<EncodedSample> = emptyList(),
        /** The MP4's display name; null when nothing was saved. */
        val fileName: String? = null
    ) {
        /** Bytes x 8 over the take's duration; 0 for an empty take. */
        val measuredBitRate: Long
            get() = if (durationUs > 0) bytes * 8L * 1_000_000L / durationUs else 0L

        /** Measured over negotiated (or requested) bitrate; 0 when unknown. */
        val bitRateRatio: Double
            get() = (negotiatedBitRate ?: requestedBitRate).takeIf { it > 0 }
                ?.let { measuredBitRate.toDouble() / it } ?: 0.0

        fun describe(): String =
            "samples=$samples, bytes=$bytes, durationUs=$durationUs, " +
                    "measuredBitrate=$measuredBitRate, requestedBitrate=$requestedBitRate, " +
                    "negotiatedBitrate=$negotiatedBitRate, ratio=${"%.3f".format(bitRateRatio)}, " +
                    "keyFrames=$keyFrameCount at ${keyFrameIndices.joinToString(",", "[", "]")}" +
                    if (keyFrameCount > keyFrameIndices.size) ",…" else ""
    }

    private var samples = 0L
    private var bytes = 0L
    private var keyFrameCount = 0
    private val keyFrameIndices = ArrayList<Long>()
    private val frames = ArrayList<EncodedSample>()

    fun reset() {
        samples = 0L
        bytes = 0L
        keyFrameCount = 0
        keyFrameIndices.clear()
        frames.clear()
    }

    fun add(sizeBytes: Int, keyFrame: Boolean, sourcePtsUs: Long = -1L, containerPtsUs: Long = -1L) {
        frames += EncodedSample(samples.toInt(), sourcePtsUs, containerPtsUs, sizeBytes, keyFrame)
        if (keyFrame) {
            keyFrameCount++
            if (keyFrameIndices.size < MAX_LISTED_KEYFRAMES) keyFrameIndices += samples
        }
        samples++
        bytes += sizeBytes
    }

    fun summary(durationUs: Long, requestedBitRate: Int, negotiatedBitRate: Int?, fileName: String? = null) = Summary(
        samples = samples,
        bytes = bytes,
        durationUs = durationUs,
        requestedBitRate = requestedBitRate,
        negotiatedBitRate = negotiatedBitRate,
        keyFrameCount = keyFrameCount,
        keyFrameIndices = keyFrameIndices.toList(),
        frames = frames.toList(),
        fileName = fileName
    )

    companion object {
        const val MAX_LISTED_KEYFRAMES = 64
    }
}
