package com.sam6fa50.protocam.raw

import android.graphics.ImageFormat
import com.sam6fa50.protocam.CaptureResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RawBurstTest {
    @Test
    fun requestMatchesTheProvenAdbRecipe() {
        // BASE --es raw_format raw10 --ei raw_seconds 11 --ei raw_record_frames 1000
        val request = RawBurstSettings(seconds = 10).request("2")
        assertEquals("2", request.cameraId)
        assertEquals(ImageFormat.RAW10, request.format)
        assertEquals(1, request.sessionType)
        assertTrue(request.forceHighSpeed)
        assertTrue(request.privateEncoder)
        assertEquals(CaptureResolution(1280, 720), request.privateSize)
        assertEquals(100, request.fps)
        assertEquals(11, request.seconds)
        assertEquals(1000, request.recordFrames)
        assertNull(request.exposureNs)
        assertNull(request.iso)
    }

    @Test
    fun lengthIsClampedAndSizedFromTheFullSensorFrame() {
        assertEquals(100, RawBurstSettings(seconds = 0).frames)
        assertEquals(1000, RawBurstSettings(seconds = 99).frames)
        val five = RawBurstSettings(seconds = 5)
        assertEquals(500, five.frames)
        // 4096x3072 RAW10: 5120-byte rows plus 64 bytes of stride slack.
        assertEquals((5120L + 64) * 3072, RawBurstSettings.FRAME_BYTES)
        assertEquals(500 * RawBurstSettings.FRAME_BYTES, five.estimatedBytes)
    }

    @Test
    fun manualExposureDefaultsIso() {
        val request = RawBurstSettings(seconds = 2, exposureNs = 100_000).request("2")
        assertEquals(100_000L, request.exposureNs)
        assertEquals(RawBurstSettings.DEFAULT_ISO, request.iso)
        assertEquals(800, RawBurstSettings(exposureNs = 50_000, iso = 800).request("2").iso)
    }

    @Test
    fun progressFlagsALostSlot() {
        val clean = RawProgress(frames = 500, written = 500, dropped = 0, maxDeltaNs = 10_000_052, expectedFrameNs = 10_000_000, recordTarget = 500)
        assertFalse(clean.gapSeen)
        assertEquals("RAW10 500/500 written, 0 dropped, max gap 10.0 ms, 12.3 GB free", clean.describe(12_300_000_000))
        assertTrue(clean.copy(maxDeltaNs = 20_000_000).gapSeen)
    }
}
