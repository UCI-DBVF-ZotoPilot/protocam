package com.sam6fa50.protocam

import android.content.Intent
import com.sam6fa50.protocam.emulation.EmulationProfiles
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
class LaunchRequestTest {
    @Test
    fun launcherStartHasNoOverrides() {
        val request = LaunchRequest.from(Intent())
        assertNull(request.backendId)
        assertEquals(ModeRequest(), request.mode)
        assertNull(request.output)
        assertNull(request.testOrientation)
        assertEquals(RunOptions(), request.run)
        assertFalse(request.fromAutomation)
        assertFalse(request.dumpCapabilities)
        assertTrue(LaunchRequest.from(Intent().putExtra("dump_capabilities", true)).dumpCapabilities)
    }

    @Test
    fun parsesModeOutputAndAutomationExtras() {
        val intent = Intent()
            .putExtra("capture_backend", "public_camera2")
            .putExtra("camera_id", "2")
            .putExtra("high_speed_fps", 100)
            .putExtra("capture_width", 1920)
            .putExtra("capture_height", 1080)
            .putExtra("output_width", 1280)
            .putExtra("output_height", 800)
            .putExtra("output_rotation", 90)
            .putExtra("output_scale", "FIT")
            .putExtra("output_effect", "mono")
            .putExtra("test_pattern", true)
            .putExtra("qualify_seconds", 25)
            .putExtra("auto_record_seconds", 5)
            .putExtra("test_orientation", 270)
        val request = LaunchRequest.from(intent)
        assertEquals("public_camera2", request.backendId)
        assertEquals(ModeRequest("2", 100, 1920, 1080), request.mode)
        val output = requireNotNull(request.output)
        assertEquals(1280, output.width)
        assertEquals(800, output.height)
        assertEquals(90, output.rotationDegrees)
        assertEquals(ScaleMode.FIT, output.scaleMode)
        assertEquals(FrameEffect.MONOCHROME, output.effect)
        assertTrue(output.testPattern)
        assertEquals(RunOptions(qualifySeconds = 25, autoRecordSeconds = 5), request.run)
        assertEquals(270, request.testOrientation)
        assertTrue(request.fromAutomation)
    }

    @Test
    fun emulationProfileAloneRequestsGpuOutput() {
        val request = LaunchRequest.from(
            Intent()
                .putExtra("emulation_profile", "ov9281")
                .putExtra("profile_params", "gamma=2.4")
        )
        val output = requireNotNull(request.output)
        assertEquals("ov9281", output.profileId)
        assertEquals("gamma=2.4", output.profileParams)
        assertNull(output.width)
        assertNull(LaunchRequest.from(Intent().putExtra("emulation_profile", " ")).output)
    }

    @Test
    fun profileRoutesThroughTheGpu() {
        val source = CaptureResolution(1280, 720)
        assertFalse(OutputSpec.direct(source).requiresGpu(source))
        val emulated = OutputSpec(source, profile = EmulationProfiles.OV9281_B0332)
        assertTrue(emulated.requiresGpu(source))
    }

    @Test
    fun invalidValuesAreIgnored() {
        val intent = Intent()
            .putExtra("output_rotation", 45)
            .putExtra("test_orientation", 30)
            .putExtra("capture_width", -5)
            .putExtra("qualify_seconds", -3)
        val request = LaunchRequest.from(intent)
        // An invalid rotation is not an output override on its own.
        assertNull(request.output)
        assertNull(request.testOrientation)
        assertNull(request.mode.width)
        assertEquals(0, request.run.qualifySeconds)
    }

    @Test
    fun explicitZeroFpsIsStillARequest() {
        // high_speed_fps 0 is no longer a diagnostic; selection reports it as illegal.
        assertEquals(0, LaunchRequest.from(Intent().putExtra("high_speed_fps", 0)).mode.fps)
    }

    @Test
    fun parsesRawProbeExtrasWithClamps() {
        assertNull(LaunchRequest.from(Intent()).rawProbe)
        val probe = requireNotNull(
            LaunchRequest.from(
                Intent()
                    .putExtra("raw_probe", true)
                    .putExtra("raw_camera", "3")
                    .putExtra("raw_format", "raw12")
                    .putExtra("raw_seconds", 500)
                    .putExtra("raw_record_frames", 99_999)
                    .putExtra("raw_record_buffers", 1)
                    .putExtra("raw_record_ring", true)
                    .putExtra("raw_size", "8192x6144")
                    .putExtra("raw_shading_map", true)
                    .putExtra("raw_exposure_ns", 2_000_000L)
                    .putExtra("raw_iso", 800)
                    .putExtra("raw_fps", 100)
                    .putExtra("raw_force_hs", true)
            ).rawProbe
        )
        assertEquals("3", probe.cameraId)
        assertEquals(android.graphics.ImageFormat.RAW12, probe.format)
        assertEquals(120, probe.seconds)
        assertEquals(LaunchRequest.MAX_RAW_RECORD_FRAMES, probe.recordFrames)
        assertEquals(2, probe.recordBuffers)
        assertTrue(probe.recordRing)
        assertEquals(CaptureResolution(8192, 6144), probe.forcedSize)
        assertTrue(probe.shadingMap)
        assertEquals(2_000_000L, probe.exposureNs)
        assertEquals(800, probe.iso)
        assertEquals(100, probe.fps)
        assertTrue(probe.forceHighSpeed)

        // Defaults, and an unknown format name falling back to 16-bit RAW.
        val plain = requireNotNull(
            LaunchRequest.from(Intent().putExtra("raw_probe", true).putExtra("raw_format", "raw14")).rawProbe
        )
        assertEquals("2", plain.cameraId)
        assertEquals(android.graphics.ImageFormat.RAW_SENSOR, plain.format)
        assertEquals(0, plain.recordFrames)
        assertEquals(16, plain.recordBuffers)
        assertFalse(plain.recordRing)
        assertNull(plain.forcedSize)
        assertNull(plain.exposureNs)
        assertNull(plain.fps)
    }
}
