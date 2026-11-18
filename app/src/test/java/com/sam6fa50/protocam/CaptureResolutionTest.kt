package com.sam6fa50.protocam

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureResolutionTest {
    @Test
    fun exposesStableLabelAndArea() {
        val resolution = CaptureResolution(1280, 720)
        assertEquals("1280×720", resolution.label)
        assertEquals(921_600L, resolution.area)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonPositiveDimensions() {
        CaptureResolution(0, 720)
    }
}
