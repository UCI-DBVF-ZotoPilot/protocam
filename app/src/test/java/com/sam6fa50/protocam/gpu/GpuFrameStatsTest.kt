package com.sam6fa50.protocam.gpu

import com.sam6fa50.protocam.gpu.GpuFrameStats.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuFrameStatsTest {
    private fun phases(vararg pairs: Pair<Phase, Long>) = LongArray(Phase.entries.size).also { array ->
        pairs.forEach { (phase, ns) -> array[phase.ordinal] = ns }
    }

    @Test
    fun normalFramesAreNotSpikes() {
        val stats = GpuFrameStats(periodNs = 10_000_000.0)
        repeat(100) {
            val p = phases(Phase.LATCH to 300_000, Phase.RENDER to 400_000, Phase.SWAP to 700_000)
            assertNull(stats.record(it.toLong(), 1_400_000, p, 45_000_000, preview = it % 4 == 0))
        }
        val summary = stats.summary()
        assertEquals(100L, summary.frames)
        assertEquals(0L, summary.spikes)
        assertEquals(0L, summary.overruns)
        assertEquals(25L, summary.previewFrames)
        assertEquals(1.4, summary.meanFrameMs, 1e-9)
        // Optional phases that never ran are not reported.
        assertEquals(0L, summary.phaseNs.getValue(Phase.PREVIEW).count)
        assertEquals(100L, summary.phaseNs.getValue(Phase.SWAP).count)
    }

    @Test
    fun spikesRecordTheirDominantPhase() {
        val stats = GpuFrameStats(periodNs = 10_000_000.0)
        // One period plus a bit: an overrun but not a spike.
        assertNull(stats.record(1, 12_000_000, phases(Phase.SWAP to 11_000_000), 0, false))
        val swapSpike = stats.record(2, 22_000_000, phases(Phase.LATCH to 1_000_000, Phase.SWAP to 20_000_000), 0, false)
        assertNotNull(swapSpike)
        assertEquals(Phase.SWAP, swapSpike!!.dominant)
        stats.record(3, 40_000_000, phases(Phase.STRESS to 35_000_000, Phase.RENDER to 1_000_000), 0, false)
        val summary = stats.summary()
        assertEquals(2L, summary.overruns.coerceAtMost(2).let { summary.spikes })
        assertEquals(3L, summary.overruns)
        assertEquals(mapOf(Phase.SWAP to 1L, Phase.STRESS to 1L), summary.spikeCauses)
        assertEquals(40.0, summary.maxFrameMs, 1e-9)
        assertTrue(summary.compact(), summary.compact().contains("spikes=2{swap:1,stress:1}"))
        assertTrue(swapSpike.describe().contains("dominant=swap"))
        assertTrue(stats.shouldLog(swapSpike))
    }

    @Test
    fun keepsOnlyRecentSpikes() {
        val stats = GpuFrameStats(periodNs = 10_000_000.0, keptSpikes = 3)
        repeat(10) { stats.record(it.toLong(), 30_000_000, phases(Phase.LATCH to 30_000_000), 0, false) }
        val summary = stats.summary()
        assertEquals(10L, summary.spikes)
        assertEquals(listOf(7L, 8L, 9L), summary.recentSpikes.map { it.frameIndex })
    }
}
