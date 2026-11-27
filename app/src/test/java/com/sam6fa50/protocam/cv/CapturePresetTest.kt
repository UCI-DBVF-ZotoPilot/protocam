package com.sam6fa50.protocam.cv

import android.content.Intent
import android.hardware.camera2.CaptureResult
import com.sam6fa50.protocam.EncoderSettings
import com.sam6fa50.protocam.LaunchRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CapturePresetTest {
    @Test
    fun standardPresetChangesNothing() {
        val settings = CapturePresets.resolve(CapturePreset.STANDARD, EncoderSettings(), IspControls())
        assertTrue(settings.isDefault)
        assertFalse(settings.needsResultsThroughout)
        assertEquals("", settings.tag())
        assertEquals("", settings.fileSuffix())
    }

    @Test
    fun cvPresetConfiguresTheWholeChain() {
        val settings = CapturePresets.resolve(CapturePreset.CV, EncoderSettings(), IspControls())
        val encoder = settings.encoder
        assertEquals(-1, encoder.gopFrames)
        assertEquals(-1f, encoder.keyFrameIntervalSeconds(100))
        assertEquals(EncoderSettings.AvcProfile.HIGH, encoder.profile)
        assertEquals(CapturePresets.CV_QP_MAX, encoder.qpMax)
        // 0.6 bits per pixel per frame at 1280x800 and 100 FPS: 61.44 Mbps.
        assertEquals(61_440_000, encoder.bitRateFor(1280, 800, 100, fallback = 8_000_000))
        val isp = settings.isp
        assertTrue(isp.noiseReductionOff && isp.edgeOff && isp.stabilizationOff)
        assertTrue(isp.hotPixelFast && isp.shadingFast && isp.lock3aAfterConvergence)
        assertEquals(ToneCurve.SRGB, isp.toneCurve)
        assertFalse(isp.manualExposure)
        assertTrue(settings.needsResultsThroughout)
        assertEquals("_cv", settings.fileSuffix())
    }

    @Test
    fun explicitValuesWinFieldByField() {
        val explicit = EncoderSettings(bitRate = 40_000_000, gopFrames = 137)
        val isp = IspControls.parse(exposureNs = 2_000_000L, iso = 800, focusDiopters = 0.11f, toneCurve = "linear")
        val settings = CapturePresets.resolve(CapturePreset.CV, explicit, isp)
        // An explicit bitrate replaces the preset's bits-per-pixel rule.
        assertEquals(40_000_000, settings.encoder.bitRateFor(1280, 800, 100, 8_000_000))
        assertNull(settings.encoder.bitsPerPixelFrame)
        assertEquals(137, settings.encoder.gopFrames)
        assertEquals(EncoderSettings.AvcProfile.HIGH, settings.encoder.profile)
        assertEquals(2_000_000L, settings.isp.exposureNs)
        assertEquals(800, settings.isp.effectiveIso)
        assertEquals(0.11f, settings.isp.focusDiopters)
        assertEquals(ToneCurve.LINEAR, settings.isp.toneCurve)
        assertTrue(settings.isp.noiseReductionOff)
        // Only explicit encoder values reach the file name.
        assertEquals("_cv_enc-40M-gop137", settings.fileSuffix())
        assertFalse(settings.isp.tag().contains("lock3a"))
    }

    @Test
    fun explicitBitsPerPixelReplacesAPresetBitrate() {
        val merged = EncoderSettings(bitsPerPixelFrame = 1.0).overlaidOn(EncoderSettings(bitRate = 20_000_000))
        assertNull(merged.bitRate)
        assertEquals(102_400_000, merged.bitRateFor(1280, 800, 100, 0))
    }

    @Test
    fun manualExposureOnStandardPresetDefaultsIso() {
        val isp = IspControls.parse(exposureNs = 5_000_000L, iso = null, focusDiopters = null, toneCurve = null)
        val settings = CapturePresets.resolve(CapturePreset.STANDARD, EncoderSettings(), isp)
        assertEquals(IspControls.DEFAULT_MANUAL_ISO, settings.isp.effectiveIso)
        assertTrue(settings.needsResultsThroughout)
        assertEquals("", settings.fileSuffix())
    }

    @Test
    fun badValuesAreDropped() {
        val isp = IspControls.parse(exposureNs = -4L, iso = 0, focusDiopters = -1f, toneCurve = "sepia")
        assertTrue(isp.isDefault)
        assertNull(CapturePreset.parse("fancy"))
        assertEquals(CapturePreset.CV, CapturePreset.parse(" CV "))
        val encoder = EncoderSettings.parse(null, null, null, null, null, bitsPerPixelFrame = 20f, qpMax = 60)
        assertNull(encoder.qpMax)
        assertNull(encoder.bitsPerPixelFrame)
    }

    @Test
    fun launchExtrasParse() {
        val intent = Intent()
            .putExtra("capture_preset", "cv")
            .putExtra("exposure_ns", 4_000_000L)
            .putExtra("iso", 1600)
            .putExtra("focus_diopters", 0.5f)
            .putExtra("tone_curve", "srgb")
            .putExtra("encoder_bpp", 0.8f)
            .putExtra("encoder_qp_max", 18)
        val launch = LaunchRequest.from(intent)
        assertEquals(CapturePreset.CV, launch.capturePreset)
        assertEquals(4_000_000L, launch.isp.exposureNs)
        assertEquals(1600, launch.isp.iso)
        assertEquals(0.5f, launch.isp.focusDiopters)
        assertEquals(ToneCurve.SRGB, launch.isp.toneCurve)
        assertEquals(0.8, launch.encoder.bitsPerPixelFrame!!, 1e-6)
        assertEquals(18, launch.encoder.qpMax)
        // Integer exposure extras (--ei) are accepted too.
        assertEquals(3_000_000L, LaunchRequest.from(Intent().putExtra("exposure_ns", 3_000_000)).isp.exposureNs)
        assertNull(LaunchRequest.from(Intent()).capturePreset)
    }

    @Test
    fun sampledSrgbCurveTracksTheFormula() {
        val points = ToneCurves.srgbPoints(ToneCurves.SRGB_POINTS)
        assertEquals(128, points.size)
        assertEquals(0f, points[0])
        assertEquals(0f, points[1])
        assertEquals(1f, points[126], 1e-6f)
        assertEquals(1f, points[127], 1e-6f)
        for (i in 1 until ToneCurves.SRGB_POINTS) {
            assertTrue(points[2 * i] > points[2 * i - 2])
        }
        // What the ISP does with the curve: linear interpolation between points.
        var worst = 0.0
        var x = 0.002
        while (x <= 1.0) {
            val i = (0 until ToneCurves.SRGB_POINTS - 1).first { points[2 * it + 2] >= x }
            val (x0, y0, x1, y1) = listOf(points[2 * i], points[2 * i + 1], points[2 * i + 2], points[2 * i + 3])
            val interpolated = y0 + (y1 - y0) * (x - x0) / (x1 - x0)
            worst = maxOf(worst, kotlin.math.abs(interpolated - ToneCurves.srgbEncode(x)) * 255)
            x += 0.001
        }
        assertTrue("worst error $worst DN", worst < 0.5)
    }

    @Test
    fun auditCountsModesAndHeldExposure() {
        val audit = IspAudit()
        // Converging: AE on and moving.
        audit.record(IspAudit.Frame(noiseReduction = 0, aeMode = 1, aeLock = false, exposureNs = 7_000_000, iso = 3000))
        audit.record(IspAudit.Frame(noiseReduction = 0, aeMode = 1, aeLock = false, exposureNs = 8_000_000, iso = 3200))
        // Locked: constant.
        repeat(3) {
            audit.record(
                IspAudit.Frame(
                    noiseReduction = 0, aeMode = 1, aeLock = true,
                    exposureNs = 8_000_000, iso = 3200, focusDiopters = 0.2f
                )
            )
        }
        assertEquals(5L, audit.framesWith("nr", 0))
        assertEquals(0L, audit.framesWith("edge", 0))
        assertEquals(5L, audit.framesWith("edge", null))
        assertEquals(3L, audit.framesWith("aeLock", true))
        assertTrue(audit.heldConstant())
        assertEquals(0.2f, audit.lastFocusDiopters())
        assertTrue(audit.summary(), audit.summary().contains("held=3 exposureNs=8000000 iso=3200"))
        // AE locked while AF still runs: focus moving is not counted as held.
        audit.record(IspAudit.Frame(aeLock = true, afMode = 3, exposureNs = 8_000_000, iso = 3200, focusDiopters = 1.66f))
        audit.record(IspAudit.Frame(aeLock = true, afMode = 0, exposureNs = 8_000_000, iso = 3200, focusDiopters = 1.62f))
        audit.record(IspAudit.Frame(aeLock = true, afMode = 0, exposureNs = 8_000_000, iso = 3200, focusDiopters = 1.62f))
        assertTrue(audit.summary(), audit.heldConstant())
        // A manual (AE off) frame with a different ISO breaks constancy.
        audit.record(IspAudit.Frame(aeMode = CaptureResult.CONTROL_AE_MODE_OFF, exposureNs = 8_000_000, iso = 100))
        assertFalse(audit.heldConstant())
    }
}
