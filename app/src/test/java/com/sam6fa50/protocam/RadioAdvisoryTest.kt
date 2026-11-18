package com.sam6fa50.protocam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RadioAdvisoryTest {
    @Test
    fun calibratedRatesWarnOnlyWhileCellularIsOn() {
        for (guarantee in listOf(
            CadenceGuarantee.QUALIFIED_SENSOR_EXACT,
            CadenceGuarantee.QUALIFIED_LINE_QUANTIZED
        )) {
            assertEquals(RadioAdvisory.CELLULAR_HINT, RadioAdvisory.hint(guarantee, airplaneModeOn = false))
            assertNull(RadioAdvisory.hint(guarantee, airplaneModeOn = true))
        }
    }

    @Test
    fun advertisedModesNeverWarn() {
        assertNull(RadioAdvisory.hint(CadenceGuarantee.PUBLICLY_ADVERTISED, airplaneModeOn = false))
        assertNull(RadioAdvisory.hint(CadenceGuarantee.PUBLICLY_ADVERTISED, airplaneModeOn = true))
    }
}
