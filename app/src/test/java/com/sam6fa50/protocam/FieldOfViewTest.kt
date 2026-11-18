package com.sam6fa50.protocam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FieldOfViewTest {
    // A 6.4 x 4.8 mm sensor, 4000x3000 array (1.6 um pixels), 5.0 mm lens.
    private val optics = CameraOptics(5.0, 6.4, 4.8, 4000, 3000)

    private fun deg(halfSpanMm: Double) = Math.toDegrees(2 * Math.atan(halfSpanMm / 5.0))

    @Test
    fun fullArrayAtFourThreeMatchesPinholeFormula() {
        val fov = FieldOfView.of(optics, 4000, 3000, 4000, 3000)
        assertEquals(deg(3.2), fov.horizontal, 1e-9) // about 65.2 deg
        assertEquals(deg(2.4), fov.vertical, 1e-9)
    }

    @Test
    fun sixteenNineOutputCropsTheFourThreeRegionVertically() {
        // 4000 px wide, 4000 / (16/9) = 2250 px tall = 3.6 mm.
        val fov = FieldOfView.of(optics, 4000, 3000, 1280, 720)
        assertEquals(deg(3.2), fov.horizontal, 1e-9)
        assertEquals(deg(1.8), fov.vertical, 1e-9)
    }

    @Test
    fun narrowerOutputCropsHorizontally() {
        // A 1:1 output in a 4:3 crop uses the full height: 3000 px = 4.8 mm wide.
        val fov = FieldOfView.of(optics, 4000, 3000, 1080, 1080)
        assertEquals(deg(2.4), fov.horizontal, 1e-9)
        assertEquals(deg(2.4), fov.vertical, 1e-9)
    }

    @Test
    fun reachabilityAgainstATarget() {
        val full = FieldOfView.of(optics, 4000, 3000, 1280, 720)
        assertFalse(FieldOfView.reaches(full, 70.0)) // 65.2 < 70
        assertTrue(FieldOfView.reaches(full, 60.0))
        val halfCrop = FieldOfView.of(optics, 2000, 1500, 1280, 720)
        assertTrue(halfCrop.horizontal < full.horizontal)
    }

    @Test
    fun focalPixelsForTheTargetBoard() {
        // 70 deg across 1280 px is about 914 px, the OV9281 board's estimate.
        assertEquals(914.0, FieldOfView.focalPixels(70.0, 1280), 0.5)
    }
}
