package com.sam6fa50.protocam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodecConfigTest {
    private val sps = byteArrayOf(0x67, 0x64, 0x00, 0x29, 0xAC.toByte())
    private val pps = byteArrayOf(0x68, 0xEE.toByte(), 0x3C, 0x80.toByte())
    private val start4 = byteArrayOf(0, 0, 0, 1)
    private val start3 = byteArrayOf(0, 0, 1)

    @Test
    fun splitsSpsAndPpsWithEitherStartCode() {
        val config = start4 + sps + start3 + pps
        val units = CodecConfig.nalUnits(config)
        assertEquals(2, units.size)
        val (csd0, csd1) = CodecConfig.avcCsd(config)!!
        assertArrayEquals(start4 + sps, csd0)
        assertArrayEquals(start4 + pps, csd1)
    }

    @Test
    fun missingPpsGivesNull() {
        assertNull(CodecConfig.avcCsd(start4 + sps))
        assertEquals(0, CodecConfig.nalUnits(byteArrayOf(1, 2, 3)).size)
    }
}
