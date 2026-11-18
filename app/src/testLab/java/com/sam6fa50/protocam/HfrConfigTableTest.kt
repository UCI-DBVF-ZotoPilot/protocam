package com.sam6fa50.protocam

import org.junit.Assert.assertEquals
import org.junit.Test

class HfrConfigTableTest {
    // Excerpt of the main camera's CustomHFRConfigurations from the 3a dump.
    private val rows = HfrConfigTable.parse(
        intArrayOf(
            3840, 2160, 120, 120, 1,
            1920, 1080, 240, 240, 1,
            1920, 1080, 30, 480, 1,
            1920, 1080, 480, 480, 1,
            1280, 720, 480, 480, 1,
            640, 480, 240, 240, 1,
            7, 7 // trailing partial row
        )
    )

    @Test
    fun parsesFiveIntRows() {
        assertEquals(6, rows.size)
        assertEquals(HfrConfiguration(1920, 1080, 30, 480, 1), rows[2])
    }

    @Test
    fun vendorOnlyRatesExcludePublicOnesAndVariableRanges() {
        assertEquals(listOf(480), HfrConfigTable.vendorOnlyRates(rows, listOf(30, 60, 120, 240)))
        assertEquals(emptyList<Int>(), HfrConfigTable.vendorOnlyRates(rows, listOf(120, 240, 480)))
    }

    @Test
    fun sizesForAFixedRate() {
        assertEquals(
            listOf(CaptureResolution(1920, 1080), CaptureResolution(1280, 720)),
            HfrConfigTable.sizesFor(rows, 480)
        )
    }
}
