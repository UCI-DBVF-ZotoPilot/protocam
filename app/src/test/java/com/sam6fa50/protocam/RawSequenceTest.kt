package com.sam6fa50.protocam

import android.graphics.ImageFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer

class RawSequenceTest {
    @Test
    fun raw12UnpacksTheAndroidLayout() {
        // Pixels 0xABC and 0x123: bytes 0xAB, 0x12, then low nibbles 0xC | 0x3 << 4.
        val buffer = ByteBuffer.wrap(byteArrayOf(0xAB.toByte(), 0x12, 0x3C))
        assertEquals(0xABC, Raw12.sample(buffer, 3, 0, 0))
        assertEquals(0x123, Raw12.sample(buffer, 3, 1, 0))
    }

    @Test
    fun raw12PackRoundTripsWithRowPadding() {
        val width = 6
        val height = 3
        val stride = 12 // 9 bytes of pixels + 3 padding
        val values = IntArray(width * height) { (it * 517) % 4096 }
        val buffer = ByteBuffer.wrap(Raw12.pack(values, width, height, stride))
        val back = IntArray(width * height) { i -> Raw12.sample(buffer, stride, i % width, i / width) }
        assertArrayEquals(values, back)
    }

    @Test
    fun raw12StatisticsMatchSixteenBitStatistics() {
        val width = 16
        val height = 8
        val values = IntArray(width * height) { i -> 256 + (i % 4) * 900 + (i / width) }
        val stride = width / 2 * 3
        val layout = requireNotNull(RawStats.cfaLayout(3))
        val raw12 = RawStats.computeRaw12(
            ByteBuffer.wrap(Raw12.pack(values, width, height, stride)),
            width, height, stride, layout, 4095, roiSize = 8, frameStep = 1
        )
        val raw16 = RawStats.compute(
            java.nio.ShortBuffer.wrap(ShortArray(values.size) { values[it].toShort() }),
            width, height, width, layout, 4095, roiSize = 8, frameStep = 1
        )
        assertEquals(raw16, raw12)
    }

    @Test
    fun formatNamesParseAndBound() {
        assertEquals(ImageFormat.RAW_SENSOR, RawFormats.parse(null))
        assertEquals(ImageFormat.RAW_SENSOR, RawFormats.parse("RAW16"))
        assertEquals(ImageFormat.RAW10, RawFormats.parse(" raw10 "))
        assertEquals(ImageFormat.RAW12, RawFormats.parse("Raw12"))
        assertEquals(ImageFormat.RAW_PRIVATE, RawFormats.parse("raw_private"))
        assertNull(RawFormats.parse("raw14"))
        assertEquals("RAW12", RawFormats.name(ImageFormat.RAW12))
        // 4096 px RAW10 = 5120 bytes/row (+64 slack) x 3072 rows.
        assertEquals((5120L + 64) * 3072, RawFormats.frameBytesBound(ImageFormat.RAW10, 4096, 3072))
        assertEquals((6144L + 64) * 3072, RawFormats.frameBytesBound(ImageFormat.RAW12, 4096, 3072))
        assertEquals((8192L + 64) * 3072, RawFormats.frameBytesBound(ImageFormat.RAW_PRIVATE, 4096, 3072))
    }

    @Test
    fun cadenceCountsGapsAndMissingFrames() {
        val ns = 10_000_000L
        // 0..9 at 10 ms, then frame 10 and 11 missing, then 12..14.
        val timestamps = (0L..9L).map { it * ns } + (12L..14L).map { it * ns }
        val cadence = RawSequenceCadence.of(timestamps, ns)
        assertEquals(13, cadence.frames)
        assertEquals(ns, cadence.medianDeltaNs)
        assertEquals(1, cadence.gaps)
        assertEquals(2, cadence.missingFrames)
        assertEquals(3 * ns, cadence.maxDeltaNs)
        assertEquals(12 / 0.14, cadence.fps, 1e-6)
    }

    @Test
    fun cadenceWithoutPlanUsesTheMedian() {
        val timestamps = listOf(0L, 8_333_333L, 16_666_666L, 25_000_000L, 41_666_666L)
        val cadence = RawSequenceCadence.of(timestamps)
        assertEquals(1, cadence.gaps)
        assertEquals(1, cadence.missingFrames)
        assertEquals(0, RawSequenceCadence.of(listOf(5L)).gaps)
    }

    @Test
    fun storageAndPoolLimits() {
        val frame = 16_000_000L
        // 10 GB free, 2 GB reserve: 500 frames fit.
        assertEquals(500, RawSequencePlan.storageLimit(3000, frame, 10_000_000_000L))
        assertEquals(300, RawSequencePlan.storageLimit(300, frame, 10_000_000_000L))
        assertEquals(0, RawSequencePlan.storageLimit(300, frame, 1_000_000_000L))
        // 1.2 GB budget: 75 buffers of 16 MB.
        assertEquals(75, RawSequencePlan.poolSize(200, frame))
        assertEquals(16, RawSequencePlan.poolSize(16, frame))
        assertEquals(2, RawSequencePlan.poolSize(1, frame))
    }

    @Test
    fun metadataCsvHasOneFieldPerHeaderColumn() {
        val columns = RawFrameMetadata.CSV_HEADER.split(',').size
        val full = RawFrameMetadata(
            8_000_000L, 100, 10_000_000L, 9_500_000L,
            floatArrayOf(64f, 64f, 64f, 64f), floatArrayOf(2.0f, 1f, 1f, 1.8f), 0.5f
        ).csv()
        assertEquals(columns, full.split(',').size)
        assertEquals(columns, RawFrameMetadata.EMPTY_CSV.split(',').size)
        assertEquals("8000000,100,10000000,9500000,64.00 64.00 64.00 64.00,2.0000 1.0000 1.0000 1.8000,0.500", full)
    }

    @Test
    fun sizeExtrasParse() {
        assertEquals(CaptureResolution(8192, 6144), LaunchRequest.parseSize("8192X6144"))
        assertNull(LaunchRequest.parseSize("8192"))
        assertNull(LaunchRequest.parseSize("0x10"))
        assertNull(LaunchRequest.parseSize(null))
    }
}
