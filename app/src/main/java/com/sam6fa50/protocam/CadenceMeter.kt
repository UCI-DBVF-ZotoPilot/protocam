package com.sam6fa50.protocam

import kotlin.math.roundToLong

/**
 * Source-timestamp cadence accounting shared by the sensor-result, encoder,
 * and GPU-input measurement points.
 *
 * A missing slot is inferred when a timestamp delta rounds to more than one
 * expected period. Callback arrival time is never used.
 */
internal class CadenceMeter(
    private val expectedPeriodNs: Double,
    private val windowIntervals: Int,
    private val maxRecordedGaps: Int = 64,
    private val onGap: ((Gap) -> Unit)? = null
) {
    data class Window(
        val fps: Double,
        val minDeltaNs: Long,
        val maxDeltaNs: Long,
        val intervals: Int
    )

    data class Gap(
        val sampleIndex: Long,
        val deltaNs: Long,
        val missingSlots: Long,
        val timestampNs: Long,
        val sinceFirstNs: Long
    )

    data class Summary(
        val samples: Long,
        val intervals: Long,
        val missingSlots: Long,
        val gapEvents: Long,
        val nonMonotonic: Long,
        val minDeltaNs: Long,
        val maxDeltaNs: Long,
        val meanFps: Double,
        val spanNs: Long,
        val gaps: List<Gap>
    ) {
        /** FPS over the slots that were delivered or inferred missing. */
        val slotFps: Double
            get() = if (spanNs > 0L) (intervals + missingSlots) * 1e9 / spanNs else 0.0

        fun compact(): String =
            "samples=$samples, intervals=$intervals, missing=$missingSlots, " +
                    "gapEvents=$gapEvents, nonMonotonic=$nonMonotonic, " +
                    "meanFps=${"%.4f".format(meanFps)}, slotFps=${"%.4f".format(slotFps)}, " +
                    "delta=[${if (intervals > 0) minDeltaNs else 0},${if (intervals > 0) maxDeltaNs else 0}]ns"
    }

    init {
        require(expectedPeriodNs > 0.0) { "Expected period must be positive" }
        require(windowIntervals > 0) { "Window must be positive" }
    }

    private var firstTimestampNs = -1L
    private var previousTimestampNs = -1L
    private var samples = 0L
    private var intervals = 0L
    private var missingSlots = 0L
    private var gapEvents = 0L
    private var nonMonotonic = 0L
    private var minDeltaNs = Long.MAX_VALUE
    private var maxDeltaNs = Long.MIN_VALUE
    private var sumDeltaNs = 0L
    private val gaps = ArrayList<Gap>()

    private var windowSumNs = 0L
    private var windowCount = 0
    private var windowMinNs = Long.MAX_VALUE
    private var windowMaxNs = Long.MIN_VALUE

    /** Adds one source timestamp; returns a report when a window completes. */
    @Synchronized
    fun add(timestampNs: Long): Window? {
        samples++
        if (firstTimestampNs < 0L) firstTimestampNs = timestampNs
        val previous = previousTimestampNs
        previousTimestampNs = timestampNs
        if (previous < 0L) return null

        val deltaNs = timestampNs - previous
        if (deltaNs <= 0L) {
            nonMonotonic++
            return null
        }
        intervals++
        sumDeltaNs += deltaNs
        if (deltaNs < minDeltaNs) minDeltaNs = deltaNs
        if (deltaNs > maxDeltaNs) maxDeltaNs = deltaNs
        val elapsedSlots = (deltaNs / expectedPeriodNs).roundToLong()
        if (elapsedSlots > 1L) {
            val missing = elapsedSlots - 1L
            missingSlots += missing
            gapEvents++
            val gap = Gap(samples, deltaNs, missing, timestampNs, timestampNs - firstTimestampNs)
            if (gaps.size < maxRecordedGaps) gaps += gap
            onGap?.invoke(gap)
        }

        windowSumNs += deltaNs
        windowCount++
        if (deltaNs < windowMinNs) windowMinNs = deltaNs
        if (deltaNs > windowMaxNs) windowMaxNs = deltaNs
        if (windowCount < windowIntervals) return null
        val window = Window(
            fps = windowCount * 1e9 / windowSumNs,
            minDeltaNs = windowMinNs,
            maxDeltaNs = windowMaxNs,
            intervals = windowCount
        )
        windowSumNs = 0L
        windowCount = 0
        windowMinNs = Long.MAX_VALUE
        windowMaxNs = Long.MIN_VALUE
        return window
    }

    @Synchronized
    fun summary(): Summary = Summary(
        samples = samples,
        intervals = intervals,
        missingSlots = missingSlots,
        gapEvents = gapEvents,
        nonMonotonic = nonMonotonic,
        minDeltaNs = minDeltaNs,
        maxDeltaNs = maxDeltaNs,
        meanFps = if (sumDeltaNs > 0L) intervals * 1e9 / sumDeltaNs else 0.0,
        spanNs = if (previousTimestampNs >= 0L) previousTimestampNs - firstTimestampNs else 0L,
        gaps = gaps.toList()
    )
}
