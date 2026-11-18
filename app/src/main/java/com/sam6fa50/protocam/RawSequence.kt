package com.sam6fa50.protocam

/**
 * Per-frame capture-result values written next to each recorded RAW frame
 * (`frames.csv`). Everything P3 needs to undo the phone and redo the target:
 * exposure and gain for photometric scaling, the dynamic black level, the
 * white-balance gains the ISP would have used, and the rolling-shutter skew
 * (readout time) for rolling-to-global-shutter work.
 */
internal data class RawFrameMetadata(
    val exposureNs: Long?,
    val iso: Int?,
    val frameDurationNs: Long?,
    val rollingShutterSkewNs: Long?,
    /** Per CFA position (0,0), (1,0), (0,1), (1,1). */
    val dynamicBlackLevel: FloatArray?,
    /** R, Geven, Godd, B gains from `COLOR_CORRECTION_GAINS`. */
    val wbGains: FloatArray?,
    val focusDistanceDiopters: Float?
) {
    fun csv(): String = listOf(
        exposureNs?.toString().orEmpty(),
        iso?.toString().orEmpty(),
        frameDurationNs?.toString().orEmpty(),
        rollingShutterSkewNs?.toString().orEmpty(),
        dynamicBlackLevel?.joinToString(" ") { "%.2f".format(it) }.orEmpty(),
        wbGains?.joinToString(" ") { "%.4f".format(it) }.orEmpty(),
        focusDistanceDiopters?.let { "%.3f".format(it) }.orEmpty()
    ).joinToString(",")

    // Arrays compare by content; only used in tests.
    override fun equals(other: Any?): Boolean = other is RawFrameMetadata && csv() == other.csv()
    override fun hashCode(): Int = csv().hashCode()

    companion object {
        const val CSV_HEADER = "exposureNs,iso,frameDurationNs,rollingShutterSkewNs,blackLevel,wbGains,focusDiopters"
        val EMPTY_CSV: String = RawFrameMetadata(null, null, null, null, null, null, null).csv()
    }
}

/** Cadence of a recorded sequence, from its sensor timestamps. */
internal data class RawSequenceCadence(
    val frames: Int,
    val medianDeltaNs: Long,
    val minDeltaNs: Long,
    val maxDeltaNs: Long,
    /** Intervals longer than 1.5x the expected frame time. */
    val gaps: Int,
    /** Frames the gaps skipped, rounded from their lengths. */
    val missingFrames: Int,
    val fps: Double
) {
    fun compact(): String =
        "frames=$frames fps=${"%.3f".format(fps)} medianDeltaNs=$medianDeltaNs " +
                "deltaNs=[$minDeltaNs,$maxDeltaNs] gaps=$gaps missingFrames=$missingFrames"

    companion object {
        /**
         * [expectedNs] is the planned frame time; null uses the median
         * interval, which is right whenever most intervals are clean.
         */
        fun of(timestamps: List<Long>, expectedNs: Long? = null): RawSequenceCadence {
            val sorted = timestamps.sorted()
            val deltas = sorted.zipWithNext { a, b -> b - a }.filter { it > 0 }
            if (deltas.isEmpty()) return RawSequenceCadence(sorted.size, 0, 0, 0, 0, 0, 0.0)
            val median = deltas.sorted()[deltas.size / 2]
            val expected = expectedNs?.takeIf { it > 0 } ?: median
            val long = deltas.filter { it * 2 > expected * 3 }
            val missing = long.sumOf { Math.round(it.toDouble() / expected).toInt() - 1 }.coerceAtLeast(0)
            val span = (sorted.last() - sorted.first()) / 1e9
            return RawSequenceCadence(
                frames = sorted.size,
                medianDeltaNs = median,
                minDeltaNs = deltas.min(),
                maxDeltaNs = deltas.max(),
                gaps = long.size,
                missingFrames = missing,
                fps = if (span > 0) (sorted.size - 1) / span else 0.0
            )
        }
    }
}

/** How many frames a recording may keep, and how it keeps them. */
internal object RawSequencePlan {
    /** Free space left on the volume after a recording, for the rest of the phone. */
    const val STORAGE_RESERVE_BYTES = 2_000_000_000L

    /** Native memory the ring and copy pool may use. */
    const val POOL_BUDGET_BYTES = 1_200_000_000L

    /** Frames that fit on disk after the reserve; at least 0. */
    fun storageLimit(requested: Int, frameBytes: Long, availableBytes: Long): Int {
        if (frameBytes <= 0) return requested
        val usable = (availableBytes - STORAGE_RESERVE_BYTES).coerceAtLeast(0)
        return minOf(requested.toLong(), usable / frameBytes).toInt()
    }

    /** Copy buffers: as asked, at least 2, within the native-memory budget. */
    fun poolSize(requested: Int, frameBytes: Long): Int {
        val budget = if (frameBytes > 0) (POOL_BUDGET_BYTES / frameBytes).toInt() else requested
        return requested.coerceAtMost(budget).coerceAtLeast(2)
    }
}
