package com.sam6fa50.protocam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EncodedTakeStatsTest {
    @Test
    fun measuresBitrateAndListsKeyframes() {
        val stats = EncodedTakeStats()
        stats.add(100_000, keyFrame = true)
        repeat(98) { stats.add(10_000, keyFrame = false) }
        stats.add(50_000, keyFrame = true)
        // 100 frames at 100 FPS: one second.
        val summary = stats.summary(durationUs = 1_000_000, requestedBitRate = 10_000_000, negotiatedBitRate = 8_000_000)
        assertEquals(100L, summary.samples)
        assertEquals(1_130_000L, summary.bytes)
        assertEquals(9_040_000L, summary.measuredBitRate)
        assertEquals(1.13, summary.bitRateRatio, 1e-9)
        assertEquals(listOf(0L, 99L), summary.keyFrameIndices)
        assertEquals(2, summary.keyFrameCount)
    }

    @Test
    fun resetAndEmptyTake() {
        val stats = EncodedTakeStats()
        stats.add(5, keyFrame = true)
        stats.reset()
        val summary = stats.summary(0, 1, null)
        assertEquals(0L, summary.samples)
        assertEquals(0L, summary.measuredBitRate)
        assertEquals(0.0, summary.bitRateRatio, 0.0)
    }

    @Test
    fun keyframeListIsCappedButCounted() {
        val stats = EncodedTakeStats()
        repeat(100) { stats.add(1, keyFrame = true) }
        val summary = stats.summary(1_000_000, 1, null)
        assertEquals(100, summary.keyFrameCount)
        assertEquals(EncodedTakeStats.MAX_LISTED_KEYFRAMES, summary.keyFrameIndices.size)
        assertTrue(summary.describe().endsWith(",…"))
    }
}
