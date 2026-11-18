package com.sam6fa50.protocam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ShortBuffer

class RawStatsTest {
    /** 16x8 frame, row stride 20; value encodes the CFA position so channels are separable. */
    private fun frame(layoutValues: IntArray, stride: Int = 20): ShortBuffer {
        val data = ShortArray(stride * 8)
        for (y in 0 until 8) for (x in 0 until 16) {
            data[y * stride + x] = layoutValues[(x and 1) + 2 * (y and 1)].toShort()
        }
        return ShortBuffer.wrap(data)
    }

    @Test
    fun channelsAreReportedAsRGrGbBForEveryArrangement() {
        // Raw values by 2x2 position: (0,0)=100, (1,0)=200, (0,1)=300, (1,1)=400.
        val positions = intArrayOf(100, 200, 300, 400)
        val rggb = RawStats.compute(frame(positions), 16, 8, 20, requireNotNull(RawStats.cfaLayout(0)), 1023, roiSize = 8)
        assertArrayEquals(doubleArrayOf(100.0, 200.0, 300.0, 400.0), rggb.roiMean, 0.0)
        val bggr = RawStats.compute(frame(positions), 16, 8, 20, requireNotNull(RawStats.cfaLayout(3)), 1023, roiSize = 8)
        assertArrayEquals(doubleArrayOf(400.0, 300.0, 200.0, 100.0), bggr.roiMean, 0.0)
        assertNull(RawStats.cfaLayout(5))
    }

    @Test
    fun brightSpotIsLocatedAndSaturationCounted() {
        val buffer = frame(intArrayOf(64, 64, 64, 64))
        buffer.put(5 * 20 + 9, 1023) // B site in RGGB (odd x, odd y)
        val stats = RawStats.compute(buffer, 16, 8, 20, requireNotNull(RawStats.cfaLayout(0)), 1023, roiSize = 8, frameStep = 1)
        assertEquals(1023, stats.frameMax[3])
        assertEquals(9, stats.frameMaxX[3])
        assertEquals(5, stats.frameMaxY[3])
        assertEquals(64, stats.frameMax[0])
        assertEquals(1.0 / 64, stats.roiSaturated, 1e-12)
    }
}
