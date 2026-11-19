package com.sam6fa50.protocam.take

import kotlin.math.roundToInt

/** One sample written to the MP4, in write order. */
internal data class EncodedSample(
    /** Index in the MP4 track, from 0. */
    val index: Int,
    /** Codec presentation time before normalization: the sensor timestamp in µs. */
    val sourcePtsUs: Long,
    /** Presentation time in the MP4 (first sample = 0). */
    val containerPtsUs: Long,
    val bytes: Int,
    val keyFrame: Boolean
)

/** One capture result seen while the take was recording. */
internal data class FrameResult(
    val sensorTimestampNs: Long,
    val frameNumber: Long,
    val exposureNs: Long?,
    val iso: Int?,
    val focusDiopters: Float?,
    /** `SystemClock.elapsedRealtimeNanos()` when the result callback ran. */
    val arrivalBoottimeNs: Long
)

/** A sample with the capture result that produced it, if one was seen. */
internal data class FrameRow(val sample: EncodedSample, val result: FrameResult?)

/**
 * Missing frame slots between two written samples, with where they were lost:
 * - `sensor-skip`: results covered the gap and none arrived, so the camera
 *   never delivered the frame (the HAL skipped a slot);
 * - `not-encoded`: the camera delivered results inside the gap, but no
 *   sample was written (lost in the GPU stage or the encoder);
 * - `unknown`: per-frame results were not being collected.
 */
internal data class FrameDrop(
    val afterSampleIndex: Int,
    val afterSourcePtsUs: Long,
    val missingSlots: Int,
    val provenance: String,
    val resultsInGap: Int,
    /** Frame-number step across the gap, from the bracketing results; null if unknown. */
    val frameNumberDelta: Long?
)

internal data class JoinedTake(
    val rows: List<FrameRow>,
    val drops: List<FrameDrop>,
    /** Results that matched no sample (before the first keyframe, or after the last). */
    val unmatchedResults: Int
) {
    val matchedResults: Int get() = rows.count { it.result != null }
    val missingSlots: Int get() = drops.sumOf { it.missingSlots }
}

/**
 * Joins encoded samples with capture results on the sensor clock. The codec
 * timestamp is the sensor timestamp truncated to microseconds on both the
 * direct and the GPU path, so a result matches a sample when
 * `sensorTimestampNs / 1000` is within 1 µs of the sample's source PTS.
 */
internal object TakeFrames {
    const val PROVENANCE_SENSOR = "sensor-skip"
    const val PROVENANCE_PIPELINE = "not-encoded"
    const val PROVENANCE_UNKNOWN = "unknown"

    /**
     * @param periodNs the planned frame period.
     * @param resultsCoverTake true when per-frame results were collected for
     *   the whole take, so an empty gap means the sensor skipped.
     */
    fun join(
        samples: List<EncodedSample>,
        results: List<FrameResult>,
        periodNs: Long,
        resultsCoverTake: Boolean
    ): JoinedTake {
        require(periodNs > 0)
        val sorted = results.sortedBy { it.sensorTimestampNs }
        val byMicros = HashMap<Long, FrameResult>(sorted.size * 2)
        sorted.forEach { byMicros[it.sensorTimestampNs / 1000L] = it }
        fun match(ptsUs: Long): FrameResult? =
            byMicros[ptsUs] ?: byMicros[ptsUs - 1] ?: byMicros[ptsUs + 1]

        val rows = samples.map { sample -> FrameRow(sample, match(sample.sourcePtsUs)) }
        val matched = rows.mapNotNullTo(HashSet()) { it.result?.sensorTimestampNs }

        val drops = ArrayList<FrameDrop>()
        val timestamps = sorted.map { it.sensorTimestampNs }.toLongArray()
        for (i in 1 until rows.size) {
            val previous = rows[i - 1]
            val current = rows[i]
            val deltaNs = (current.sample.sourcePtsUs - previous.sample.sourcePtsUs) * 1000L
            val slots = (deltaNs.toDouble() / periodNs).roundToInt()
            if (slots <= 1) continue
            // Results strictly inside the gap, half a period clear of both ends.
            val low = previous.sample.sourcePtsUs * 1000L + periodNs / 2
            val high = current.sample.sourcePtsUs * 1000L - periodNs / 2
            val inGap = countInRange(timestamps, low, high)
            val provenance = when {
                inGap > 0 -> PROVENANCE_PIPELINE
                resultsCoverTake -> PROVENANCE_SENSOR
                else -> PROVENANCE_UNKNOWN
            }
            val frameDelta = if (previous.result != null && current.result != null) {
                current.result.frameNumber - previous.result.frameNumber
            } else {
                null
            }
            drops += FrameDrop(
                afterSampleIndex = previous.sample.index,
                afterSourcePtsUs = previous.sample.sourcePtsUs,
                missingSlots = slots - 1,
                provenance = provenance,
                resultsInGap = inGap,
                frameNumberDelta = frameDelta
            )
        }
        return JoinedTake(rows, drops, unmatchedResults = sorted.count { it.sensorTimestampNs !in matched })
    }

    /** Count of values in the sorted [values] with low <= v <= high. */
    private fun countInRange(values: LongArray, low: Long, high: Long): Int {
        if (high < low) return 0
        return lowerBound(values, high + 1) - lowerBound(values, low)
    }

    private fun lowerBound(values: LongArray, key: Long): Int {
        var lo = 0
        var hi = values.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (values[mid] < key) lo = mid + 1 else hi = mid
        }
        return lo
    }

    const val FRAMES_HEADER =
        "sample_index,container_pts_us,source_pts_us,key_frame,bytes," +
                "sensor_timestamp_ns,frame_number,exposure_ns,iso,focus_diopters,result_arrival_boottime_ns"

    fun frameCsv(row: FrameRow): String {
        val s = row.sample
        val r = row.result
        return listOf(
            s.index, s.containerPtsUs, s.sourcePtsUs, if (s.keyFrame) 1 else 0, s.bytes,
            r?.sensorTimestampNs, r?.frameNumber, r?.exposureNs, r?.iso, r?.focusDiopters, r?.arrivalBoottimeNs
        ).joinToString(",") { it?.toString() ?: "" }
    }

    const val DROPS_HEADER =
        "after_sample_index,after_source_pts_us,missing_slots,provenance,results_in_gap,frame_number_delta"

    fun dropCsv(drop: FrameDrop): String = listOf(
        drop.afterSampleIndex, drop.afterSourcePtsUs, drop.missingSlots, drop.provenance,
        drop.resultsInGap, drop.frameNumberDelta
    ).joinToString(",") { it?.toString() ?: "" }
}
