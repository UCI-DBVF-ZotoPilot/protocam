package com.sam6fa50.protocam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModeSelectionTest {
    private val hd = CaptureResolution(1280, 720)
    private val fullHd = CaptureResolution(1920, 1080)
    private val uhd = CaptureResolution(3840, 2160)

    private fun mode(
        camera: String,
        fps: Int,
        resolution: CaptureResolution,
        qualification: CaptureQualification = CaptureQualification.ADVERTISED,
        defaultRate: Boolean = false,
        backend: String = "public_camera2"
    ) = DetectedCaptureMode(
        identity = CaptureModeIdentity(backend, 1, camera, resolution, fps),
        cadence = CadenceDescription(fps, fps.toDouble(), CadenceGuarantee.PUBLICLY_ADVERTISED),
        isBackendDefaultRate = defaultRate,
        qualification = qualification
    )

    private fun catalog(
        modes: List<DetectedCaptureMode>,
        preferredCamera: String? = null
    ) = ModeCatalog(modes, emptyMap(), preferredCamera)

    @Test
    fun emptyCatalogYieldsNoChoice() {
        assertNull(ModeSelection.initial(catalog(emptyList())))
    }

    @Test
    fun defaultPrefersBackendCameraDefaultRateAndHd() {
        val catalog = catalog(
            listOf(
                mode("0", 120, hd, defaultRate = true),
                mode("0", 120, fullHd, defaultRate = true),
                mode("2", 120, hd, defaultRate = true),
                mode("2", 240, hd),
                mode("2", 120, uhd, defaultRate = true)
            ),
            preferredCamera = "2"
        )
        val choice = requireNotNull(ModeSelection.initial(catalog))
        assertEquals("2", choice.cameraId)
        assertEquals(120, choice.fps)
        assertEquals(hd, choice.resolution)
        assertFalse(choice.explicit)
    }

    @Test
    fun selectionDoesNotDependOnCameraIdOrdering() {
        val forward = catalog(
            listOf(mode("0", 120, hd, defaultRate = true), mode("7", 120, hd, defaultRate = true)),
            preferredCamera = "7"
        )
        val reversed = catalog(
            listOf(mode("7", 120, hd, defaultRate = true), mode("0", 120, hd, defaultRate = true)),
            preferredCamera = "7"
        )
        assertEquals("7", requireNotNull(ModeSelection.initial(forward)).cameraId)
        assertEquals("7", requireNotNull(ModeSelection.initial(reversed)).cameraId)
    }

    @Test
    fun failedAdvertisedModeIsNotTrustedAgain() {
        // Logical camera 0 advertised 720p120 but produced no frames.
        val catalog = catalog(
            listOf(
                mode("0", 120, hd, CaptureQualification.FAILED_TRANSIENT, defaultRate = true),
                mode("0", 120, fullHd, defaultRate = true),
                mode("2", 120, hd, defaultRate = true)
            ),
            preferredCamera = "0"
        )
        val choice = requireNotNull(ModeSelection.initial(catalog))
        // The untested mode on a camera with no failures wins over another
        // untested mode on the camera that already failed.
        assertEquals("2", choice.cameraId)
        assertEquals(hd, choice.resolution)
    }

    private fun facts(camera: String, physical: List<String> = emptyList()) =
        CameraFacts(camera, 90, frontFacing = false, facingLabel = "back", physicalCameraIds = physical)

    @Test
    fun untestedLogicalMultiCameraRanksBelowPhysicalCamera() {
        val modes = listOf(
            mode("0", 120, hd, defaultRate = true),
            mode("0", 120, fullHd, defaultRate = true),
            mode("2", 120, hd, defaultRate = true)
        )
        val cameras = mapOf("0" to facts("0", listOf("2", "3", "4")), "2" to facts("2"))
        // The backend hint names the logical camera (it advertises the most
        // modes), but with no observations a physical camera is tried first.
        val fresh = ModeCatalog(modes, cameras, "0")
        assertTrue(fresh.isLogicalMultiCamera("0"))
        assertFalse(fresh.isLogicalMultiCamera("2"))
        assertEquals("2", requireNotNull(ModeSelection.initial(fresh)).cameraId)

        // Once the logical camera has worked locally it is trusted like any other.
        val observed = ModeCatalog(
            listOf(
                mode("0", 120, hd, CaptureQualification.SMOKE_WORKING, defaultRate = true),
                mode("2", 120, hd, defaultRate = true)
            ),
            cameras,
            "0"
        )
        assertEquals("0", requireNotNull(ModeSelection.initial(observed)).cameraId)

        // An explicit request for the logical camera is still honoured.
        val explicit = requireNotNull(ModeSelection.initial(fresh, ModeRequest(cameraId = "0")))
        assertEquals("0", explicit.cameraId)
    }

    @Test
    fun locallyWorkingModeOutranksUntestedPreferredCamera() {
        val catalog = catalog(
            listOf(
                mode("0", 120, hd, defaultRate = true),
                mode("2", 120, fullHd, CaptureQualification.SMOKE_WORKING, defaultRate = true)
            ),
            preferredCamera = "0"
        )
        assertEquals("2", requireNotNull(ModeSelection.initial(catalog)).cameraId)
    }

    @Test
    fun longQualificationRunsDoNotMoveTheDefault() {
        val catalog = catalog(
            listOf(
                mode("2", 100, hd, CaptureQualification.SMOKE_WORKING, defaultRate = true),
                mode("2", 100, uhd, CaptureQualification.TEMPORALLY_QUALIFIED, defaultRate = true)
            ),
            preferredCamera = "2"
        )
        assertEquals(hd, requireNotNull(ModeSelection.initial(catalog)).resolution)
    }

    @Test
    fun explicitOverridesWinAndAreMarkedExplicit() {
        val catalog = catalog(
            listOf(
                mode("0", 120, hd, CaptureQualification.FAILED_REPRODUCIBLE, defaultRate = true),
                mode("2", 120, hd, CaptureQualification.SMOKE_WORKING, defaultRate = true),
                mode("2", 240, hd)
            ),
            preferredCamera = "2"
        )
        // A failed mode may still be requested explicitly (manual retest).
        val choice = requireNotNull(
            ModeSelection.initial(catalog, ModeRequest("0", 120, 1280, 720))
        )
        assertEquals("0", choice.cameraId)
        assertTrue(choice.explicit)
        assertTrue(choice.notes.isEmpty())
    }

    @Test
    fun illegalOverridesFallBackToLegalModesWithNotes() {
        val catalog = catalog(
            listOf(mode("2", 120, hd, defaultRate = true), mode("2", 240, hd)),
            preferredCamera = "2"
        )
        val choice = requireNotNull(
            ModeSelection.initial(catalog, ModeRequest("9", 100, 4000, 3000))
        )
        assertEquals("2", choice.cameraId)
        assertEquals(120, choice.fps)
        assertEquals(hd, choice.resolution)
        assertEquals(3, choice.notes.size)
        // The play backend can therefore never silently run an unadvertised cadence.
        assertNotNull(catalog.mode(choice.cameraId, choice.fps, choice.resolution))
    }

    @Test
    fun excludedModesAreSkippedForFallback() {
        val first = mode("0", 120, hd, defaultRate = true)
        val catalog = catalog(
            listOf(first, mode("2", 120, hd, defaultRate = true)),
            preferredCamera = "0"
        )
        val choice = requireNotNull(
            ModeSelection.initial(catalog, excluding = setOf(first.identity))
        )
        assertEquals("2", choice.cameraId)
    }

    @Test
    fun selectorChangesStayInsideTheCatalog() {
        val catalog = catalog(
            listOf(
                mode("0", 120, hd, defaultRate = true),
                mode("0", 120, fullHd, defaultRate = true),
                mode("2", 240, hd),
                mode("2", 120, uhd, defaultRate = true)
            ),
            preferredCamera = "0"
        )
        val start = ModeChoice("0", 120, fullHd, explicit = false)
        // Camera 2 has no 1080p at 120, so the resolution is re-derived.
        val afterCamera = requireNotNull(ModeSelection.afterCameraChange(catalog, start, "2"))
        assertEquals(120, afterCamera.fps)
        assertEquals(uhd, afterCamera.resolution)

        val afterRate = requireNotNull(ModeSelection.afterFrameRateChange(catalog, afterCamera, 240))
        assertEquals(hd, afterRate.resolution)

        assertNull(ModeSelection.afterFrameRateChange(catalog, afterCamera, 100))
        assertNull(ModeSelection.afterResolutionChange(catalog, afterRate, fullHd))
        assertNull(ModeSelection.afterCameraChange(catalog, start, "5"))
    }

    @Test
    fun catalogListsAreDerivedFromModes() {
        val catalog = catalog(
            listOf(
                mode("2", 120, hd),
                mode("2", 120, uhd),
                mode("2", 240, hd, CaptureQualification.FAILED_TRANSIENT),
                mode("0", 120, hd)
            )
        )
        assertEquals(listOf("2", "0"), catalog.cameraIds())
        assertEquals(listOf(120, 240), catalog.frameRates("2"))
        assertEquals(listOf(uhd, hd), catalog.resolutions("2", 120))
        assertEquals(3, catalog.usableModes.size)
    }
}
