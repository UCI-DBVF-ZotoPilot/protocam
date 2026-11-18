package com.sam6fa50.protocam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class Raw10Test {
    @Test
    fun unpacksTheAndroidLayout() {
        // Pixels 0..3 = 0x3FF, 0x000, 0x155, 0x2AA:
        // bytes 0..3 hold bits 9..2, byte 4 holds bits 1..0 (pixel 0 lowest).
        val bytes = byteArrayOf(0xFF.toByte(), 0x00, 0x55, 0xAA.toByte(), 0b10_01_00_11.toByte())
        val buffer = ByteBuffer.wrap(bytes)
        assertEquals(0x3FF, Raw10.sample(buffer, 5, 0, 0))
        assertEquals(0x000, Raw10.sample(buffer, 5, 1, 0))
        assertEquals(0x155, Raw10.sample(buffer, 5, 2, 0))
        assertEquals(0x2AA, Raw10.sample(buffer, 5, 3, 0))
    }

    @Test
    fun packRoundTripsWithRowPadding() {
        val width = 8
        val height = 3
        val stride = 12 // 10 bytes of pixels + 2 padding
        val values = IntArray(width * height) { (it * 37) % 1024 }
        val buffer = ByteBuffer.wrap(Raw10.pack(values, width, height, stride))
        val back = IntArray(width * height) { i -> Raw10.sample(buffer, stride, i % width, i / width) }
        assertArrayEquals(values, back)
    }

    @Test
    fun raw10StatisticsMatchSixteenBitStatistics() {
        val width = 16
        val height = 8
        val values = IntArray(width * height) { i -> 64 + (i % 4) * 100 + (i / width) }
        val stride = width / 4 * 5
        val raw10 = RawStats.computeRaw10(
            ByteBuffer.wrap(Raw10.pack(values, width, height, stride)),
            width, height, stride, requireNotNull(RawStats.cfaLayout(0)), 1023, roiSize = 8, frameStep = 1
        )
        val raw16 = RawStats.compute(
            java.nio.ShortBuffer.wrap(ShortArray(values.size) { values[it].toShort() }),
            width, height, width, requireNotNull(RawStats.cfaLayout(0)), 1023, roiSize = 8, frameStep = 1
        )
        assertEquals(raw16, raw10)
    }
}
