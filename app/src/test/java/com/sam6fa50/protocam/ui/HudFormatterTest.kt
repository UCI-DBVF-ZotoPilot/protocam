package com.sam6fa50.protocam.ui

import com.sam6fa50.protocam.CadenceDescription
import com.sam6fa50.protocam.CadenceGuarantee
import com.sam6fa50.protocam.CaptureConfig
import com.sam6fa50.protocam.CaptureResolution
import com.sam6fa50.protocam.OutputSpec
import com.sam6fa50.protocam.PublicCamera2Backend
import com.sam6fa50.protocam.RadioAdvisory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HudFormatterTest {
    private fun config(guarantee: CadenceGuarantee, effective: Double = 100.0) = CaptureConfig(
        backend = PublicCamera2Backend,
        cameraId = "2",
        requestedFps = 100,
        sourceResolution = CaptureResolution(1280, 720),
        output = OutputSpec(CaptureResolution(1280, 800)),
        cadence = CadenceDescription(100, effective, guarantee),
        options = com.sam6fa50.protocam.RunOptions()
    )

    @Test
    fun compactLineShowsMeasuredGuaranteeAndLoss() {
        val hud = HudFormatter.hud(
            config(CadenceGuarantee.QUALIFIED_SENSOR_EXACT), "Ready", 99.983, 1, false, true
        )
        assertEquals("99.983 · exact · LOST 1", hud.compact)
        assertEquals(HudTone.LOSS, hud.tone)
    }

    @Test
    fun beforeTheFirstWindowMeasuredIsPending() {
        val hud = HudFormatter.hud(
            config(CadenceGuarantee.PUBLICLY_ADVERTISED), "Starting…", null, 0, false, true
        )
        assertEquals("… · advertised · LOST 0", hud.compact)
        assertEquals(HudTone.CLEAN, hud.tone)
    }

    @Test
    fun failureOutranksLossAndDetailsNameEveryFact() {
        val hud = HudFormatter.hud(
            config(CadenceGuarantee.QUALIFIED_LINE_QUANTIZED, 90.014), "Mode failed: x", 0.0, 3, true, true
        )
        assertEquals(HudTone.FAILURE, hud.tone)
        assertEquals("Mode failed: x", hud.details.first())
        assertTrue(hud.details.contains("src 1280×720 → out 1280×800 (gpu)"))
        assertTrue(hud.details.contains("req 100 → 90.014 FPS"))
        assertTrue(hud.details.contains("QUALIFIED_LINE_QUANTIZED"))
        assertTrue(hud.details.contains("LOST 3"))
    }

    @Test
    fun cellularHintOnlyForCalibratedRatesWithAirplaneModeOff() {
        val calibrated = config(CadenceGuarantee.QUALIFIED_SENSOR_EXACT)
        assertTrue(RadioAdvisory.CELLULAR_HINT in HudFormatter.hud(calibrated, "", 100.0, 0, false, false).details)
        assertFalse(RadioAdvisory.CELLULAR_HINT in HudFormatter.hud(calibrated, "", 100.0, 0, false, true).details)
        val advertised = config(CadenceGuarantee.PUBLICLY_ADVERTISED)
        assertFalse(RadioAdvisory.CELLULAR_HINT in HudFormatter.hud(advertised, "", 100.0, 0, false, false).details)
    }
}
