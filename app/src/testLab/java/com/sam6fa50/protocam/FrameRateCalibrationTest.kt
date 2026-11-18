package com.sam6fa50.protocam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FrameRateCalibrationTest {
    @Test
    fun computesRoundedDurationsWithMeasuredCorrection() {
        val calibration = FrameRateCalibrations.forTarget("2", 100)
        assertNotNull(calibration)
        requireNotNull(calibration)

        assertEquals(10_005_157L, calibration.vendorFrameDurationNs(100))
        assertEquals(11_114_532L, calibration.vendorFrameDurationNs(90))
        assertEquals(9_093_698L, calibration.vendorFrameDurationNs(110))
        assertEquals(90.0140646976, calibration.effectiveFps(90), 0.0000001)
        assertEquals(110.0286532951, calibration.effectiveFps(110), 0.0000001)
        assertEquals(true, calibration.isMathematicallyExact(96))
        assertEquals(true, calibration.isMathematicallyExact(100))
        assertEquals(false, calibration.isMathematicallyExact(90))
    }

    @Test
    fun hiddenBackendIsAutomaticOnlyOnTheCalibratedPhone() {
        val hidden = QualcommExactRangeStrategy.GENERATED_REQUEST_HIDDEN
        assertEquals(true, QualcommCaptureBackend.mayBeAutomaticDefault(hidden, "OP611FL1"))
        // Pixel 8 ("shiba"), another Qualcomm phone, and an unknown device
        // must all fall back to the public backend.
        assertEquals(false, QualcommCaptureBackend.mayBeAutomaticDefault(hidden, "shiba"))
        assertEquals(false, QualcommCaptureBackend.mayBeAutomaticDefault(hidden, "OP5913L1"))
        assertEquals(false, QualcommCaptureBackend.mayBeAutomaticDefault(hidden, null))
        // The measured-failure strategies are never automatic, even on the OnePlus.
        assertEquals(
            false,
            QualcommCaptureBackend.mayBeAutomaticDefault(
                QualcommExactRangeStrategy.SESSION_PARAMETER,
                "OP611FL1"
            )
        )
        assertEquals(
            false,
            QualcommCaptureBackend.mayBeAutomaticDefault(
                QualcommExactRangeStrategy.VENDOR_CONTROLS_ONLY,
                "OP611FL1"
            )
        )
    }

    @Test
    fun frameDurationOverrideSitsInsideTheTargetLineCount() {
        // floor(requested / line time) must equal the planned line count.
        val calibration = requireNotNull(FrameRateCalibrations.forTarget("2", 100))
        for (fps in listOf(64, 75, 80, 90, 96, 100, 110)) {
            val lineNs = 1e9 / calibration.sensorLineRateHz
            val lines = Math.floor(calibration.vendorFrameDurationNs(fps) / lineNs).toInt()
            assertEquals("fps $fps", calibration.sensorLineCount(fps), lines)
        }
    }

    @Test
    fun profileIsBoundedToQualifiedCameraAndSensorMode() {
        assertNotNull(FrameRateCalibrations.forTarget("2", 61))
        assertNotNull(FrameRateCalibrations.forTarget("2", 119))
        assertNull(FrameRateCalibrations.forTarget("2", 60))
        assertNull(FrameRateCalibrations.forTarget("2", 120))
        assertNull(FrameRateCalibrations.forTarget("0", 100))
    }
}
