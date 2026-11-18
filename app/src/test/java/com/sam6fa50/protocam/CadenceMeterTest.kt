package com.sam6fa50.protocam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CadenceMeterTest {
    @Test
    fun cleanStreamHasNoGapsAndReportsWindows() {
        val meter = CadenceMeter(expectedPeriodNs = 10_000_000.0, windowIntervals = 100)
        var windows = 0
        // Alternate the device clock's adjacent quantized values.
        var timestamp = 0L
        repeat(1_001) { index ->
            if (meter.add(timestamp) != null) windows++
            timestamp += if (index % 2 == 0) 9_999_948L else 10_000_052L
        }
        val summary = meter.summary()
        assertEquals(1_001L, summary.samples)
        assertEquals(1_000L, summary.intervals)
        assertEquals(0L, summary.missingSlots)
        assertEquals(0L, summary.gapEvents)
        assertEquals(10, windows)
        assertEquals(100.0, summary.meanFps, 0.001)
        assertEquals(9_999_948L, summary.minDeltaNs)
        assertEquals(10_000_052L, summary.maxDeltaNs)
    }

    @Test
    fun doubledIntervalIsOneMissingSlot() {
        val gaps = ArrayList<CadenceMeter.Gap>()
        val meter = CadenceMeter(10_000_000.0, 1_000, onGap = { gaps += it })
        meter.add(0L)
        meter.add(10_000_000L)
        meter.add(30_000_000L)
        meter.add(40_000_000L)
        meter.add(80_000_000L)
        val summary = meter.summary()
        assertEquals(4L, summary.missingSlots)
        assertEquals(2L, summary.gapEvents)
        assertEquals(2, gaps.size)
        assertEquals(1L, gaps[0].missingSlots)
        assertEquals(3L, gaps[1].missingSlots)
        assertEquals(30_000_000L, gaps[0].sinceFirstNs)
        // Delivered plus missing slots still describe a 100 Hz slot clock.
        assertEquals(100.0, summary.slotFps, 0.001)
    }

    @Test
    fun lineQuantizedCadenceIsNotMistakenForGaps() {
        // 192,000 lines/s divided by 2,133 lines = 90.014 FPS.
        val periodNs = 1e9 * 2_133 / 192_000
        val meter = CadenceMeter(periodNs, 90)
        var window: CadenceMeter.Window? = null
        for (index in 0..90) {
            window = meter.add((index * periodNs).toLong()) ?: window
        }
        assertNotNull(window)
        assertEquals(90.014, requireNotNull(window).fps, 0.001)
        assertEquals(0L, meter.summary().missingSlots)
    }

    @Test
    fun nonMonotonicTimestampsAreCountedNotMeasured() {
        val meter = CadenceMeter(10_000_000.0, 10)
        meter.add(50_000_000L)
        assertNull(meter.add(50_000_000L))
        assertNull(meter.add(40_000_000L))
        val summary = meter.summary()
        assertEquals(2L, summary.nonMonotonic)
        assertEquals(0L, summary.intervals)
    }
}
