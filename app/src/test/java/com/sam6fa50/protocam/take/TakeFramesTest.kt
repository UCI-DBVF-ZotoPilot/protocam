package com.sam6fa50.protocam.take

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TakeFramesTest {
    private val period = 10_000_000L
    private val t0 = 591_434_440_177_557L

    /** Sensor timestamps for slots, with the codec's µs truncation. */
    private fun samples(slots: List<Int>) = slots.mapIndexed { index, slot ->
        val ts = t0 + slot * period
        EncodedSample(index, ts / 1000, (ts - t0) / 1000, 1000, index == 0)
    }

    private fun results(slots: List<Int>) = slots.map { slot ->
        FrameResult(t0 + slot * period, 100L + slot, 8_000_000L, 6400, 0.15f, t0 + slot * period + 40_000_000L)
    }

    @Test
    fun everySampleMatchesItsResult() {
        val slots = (0 until 50).toList()
        val joined = TakeFrames.join(samples(slots), results(slots), period, resultsCoverTake = true)
        assertEquals(50, joined.matchedResults)
        assertEquals(0, joined.unmatchedResults)
        assertTrue(joined.drops.isEmpty())
        assertEquals(t0 + 7 * period, joined.rows[7].result?.sensorTimestampNs)
    }

    @Test
    fun sensorSkipWhenNoResultArrivedInTheGap() {
        // Slot 5 never delivered: no sample and no result; frame numbers stay consecutive (the HAL pattern).
        val slots = (0 until 10).filter { it != 5 }
        val camera = results(slots).map { if (it.sensorTimestampNs > t0 + 5 * period) it.copy(frameNumber = it.frameNumber - 1) else it }
        val joined = TakeFrames.join(samples(slots), camera, period, resultsCoverTake = true)
        val drop = joined.drops.single()
        assertEquals(TakeFrames.PROVENANCE_SENSOR, drop.provenance)
        assertEquals(1, drop.missingSlots)
        assertEquals(4, drop.afterSampleIndex)
        assertEquals(0, drop.resultsInGap)
        assertEquals(1L, drop.frameNumberDelta)
    }

    @Test
    fun pipelineDropWhenTheCameraDeliveredButNothingWasEncoded() {
        val all = (0 until 10).toList()
        val encoded = all.filter { it != 3 && it != 4 }
        val joined = TakeFrames.join(samples(encoded), results(all), period, resultsCoverTake = true)
        val drop = joined.drops.single()
        assertEquals(TakeFrames.PROVENANCE_PIPELINE, drop.provenance)
        assertEquals(2, drop.missingSlots)
        assertEquals(2, drop.resultsInGap)
        assertEquals(3L, drop.frameNumberDelta)
        assertEquals(1, joined.missingSlots.coerceAtMost(1).let { joined.drops.size })
    }

    @Test
    fun unknownWithoutResultsAndUnmatchedResultsCounted() {
        val slots = listOf(0, 1, 2, 4, 5)
        val joined = TakeFrames.join(samples(slots), emptyList(), period, resultsCoverTake = false)
        assertEquals(TakeFrames.PROVENANCE_UNKNOWN, joined.drops.single().provenance)
        assertNull(joined.rows[0].result)
        assertNull(joined.drops.single().frameNumberDelta)
        // Results before the first keyframe match no sample.
        val early = TakeFrames.join(samples(listOf(3, 4)), results(listOf(0, 1, 2, 3, 4)), period, true)
        assertEquals(3, early.unmatchedResults)
    }

    @Test
    fun csvRowsHaveOneFieldPerHeaderColumn() {
        val joined = TakeFrames.join(samples(listOf(0, 2)), results(listOf(0)), period, true)
        val columns = TakeFrames.FRAMES_HEADER.split(',').size
        joined.rows.forEach { assertEquals(columns, TakeFrames.frameCsv(it).split(',').size) }
        assertEquals("0,0,${t0 / 1000},1,1000,$t0,100,8000000,6400,0.15,${t0 + 40_000_000L}", TakeFrames.frameCsv(joined.rows[0]))
        assertEquals(TakeFrames.DROPS_HEADER.split(',').size, TakeFrames.dropCsv(joined.drops.single()).split(',').size)
    }

    @Test
    fun labelsParseCleanAndMerge() {
        val labels = TakeLabels.parse("beacon=on; mode = mseq63 ;distance_m=9;bad;=x;notes=a=b")
        assertEquals("on", labels[TakeLabels.BEACON])
        assertEquals("mseq63", labels[TakeLabels.MODE])
        assertEquals("9", labels[TakeLabels.DISTANCE_M])
        assertEquals("a:b", labels[TakeLabels.NOTES])
        assertEquals(4, labels.values.size)
        val merged = labels.plus(TakeLabels.parse("beacon=off")).with(TakeLabels.MODE, " ")
        assertEquals("off", merged[TakeLabels.BEACON])
        assertNull(merged[TakeLabels.MODE])
        assertEquals(merged, TakeLabels.parse(merged.format()))
        assertTrue(TakeLabels.parse(null).isEmpty)
        assertEquals("x,y", TakeLabels().with("notes", "x;y")[TakeLabels.NOTES])
    }
}
