package com.sam6fa50.protocam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureQualificationStoreTest {
    private var now = 1_000_000L
    private val persistence = InMemoryQualificationPersistence()
    private fun store(fingerprint: String = "fp-A") = CaptureQualificationStore(
        persistence = persistence,
        deviceFingerprint = fingerprint,
        osBuild = "16/TEST",
        clock = { now }
    )

    private val mode = CaptureModeIdentity(
        backendId = "public_camera2",
        backendVersion = 1,
        cameraId = "0",
        resolution = CaptureResolution(1280, 720),
        fps = 120
    )

    @Test
    fun unknownModeIsOnlyAdvertised() {
        assertEquals(CaptureQualification.ADVERTISED, store().qualification(mode))
        assertNull(store().record(mode))
    }

    @Test
    fun smokeWorkingIsNotTemporalQualification() {
        val store = store()
        store.markSmokeWorking(mode, durationMs = 1_000, intervals = 120)
        assertEquals(CaptureQualification.SMOKE_WORKING, store.qualification(mode))
        // A clean run that is too short stays smoke-working.
        val state = store.markTemporalObservation(mode, 30_000, 3_600, 0, 0)
        assertEquals(CaptureQualification.SMOKE_WORKING, state)
    }

    @Test
    fun longGapFreeRunQualifiesAndLossDemotes() {
        val store = store()
        val qualified = store.markTemporalObservation(mode, 100_000, 12_000, 0, 0)
        assertEquals(CaptureQualification.TEMPORALLY_QUALIFIED, qualified)
        val record = requireNotNull(store.record(mode))
        assertEquals(12_000L, record.intervals)
        assertEquals(100_000L, record.observationDurationMs)
        assertEquals("16/TEST", record.osBuild)
        assertEquals(1, record.backendVersion)

        // Six missing slots in a later run revoke the temporal claim.
        val demoted = store.markTemporalObservation(mode, 9_400, 938, 6, 0)
        assertEquals(CaptureQualification.SMOKE_WORKING, demoted)
        assertEquals(6L, requireNotNull(store.record(mode)).missingSlots)
        assertEquals(now, requireNotNull(store.record(mode)).lastLossMs)
    }

    @Test
    fun intermittentLossNeedsRepeatedCleanLongRunsToRequalify() {
        val store = store()
        store.markTemporalObservation(mode, 58_000, 5_778, 11, 0)
        // One quiet long run after observed loss is not enough...
        assertEquals(
            CaptureQualification.SMOKE_WORKING,
            store.markTemporalObservation(mode, 105_000, 10_488, 0, 0)
        )
        assertEquals(
            CaptureQualification.SMOKE_WORKING,
            store.markTemporalObservation(mode, 105_000, 10_490, 0, 0)
        )
        // ...a short clean run in between does not count or reset...
        store.markTemporalObservation(mode, 20_000, 2_000, 0, 0)
        // ...the third consecutive clean long run qualifies.
        assertEquals(
            CaptureQualification.TEMPORALLY_QUALIFIED,
            store.markTemporalObservation(mode, 105_000, 10_491, 0, 0)
        )
        assertEquals(3, requireNotNull(store.record(mode)).cleanLongRunsSinceLoss)
    }

    @Test
    fun lossBetweenCleanRunsRestartsTheCount() {
        val store = store()
        store.markTemporalObservation(mode, 58_000, 5_778, 11, 0)
        store.markTemporalObservation(mode, 105_000, 10_488, 0, 0)
        store.markTemporalObservation(mode, 105_000, 10_488, 0, 0)
        store.markTemporalObservation(mode, 58_000, 5_700, 2, 0)
        assertEquals(0, requireNotNull(store.record(mode)).cleanLongRunsSinceLoss)
        assertEquals(
            CaptureQualification.SMOKE_WORKING,
            store.markTemporalObservation(mode, 105_000, 10_488, 0, 0)
        )
    }

    @Test
    fun captureFailuresPreventQualification() {
        val state = store().markTemporalObservation(mode, 100_000, 12_000, 0, 3)
        assertEquals(CaptureQualification.SMOKE_WORKING, state)
    }

    @Test
    fun firstFailureIsTransientAndRepeatIsReproducible() {
        val store = store()
        assertEquals(
            CaptureQualification.FAILED_TRANSIENT,
            store.markFailed(mode, "no capture results within 3000 ms")
        )
        val record = requireNotNull(store.record(mode))
        assertEquals("no capture results within 3000 ms", record.reason)
        assertEquals(1, record.failureCount)
        assertEquals(now, record.timestampMs)

        assertEquals(
            CaptureQualification.FAILED_REPRODUCIBLE,
            store.markFailed(mode, "no capture results within 3000 ms")
        )
        assertEquals(2, requireNotNull(store.record(mode)).failureCount)
    }

    @Test
    fun transientFailureExpiresSoAHalWedgeCannotBlacklistForever() {
        val store = store()
        store.markFailed(mode, "camera service wedged")
        assertEquals(CaptureQualification.FAILED_TRANSIENT, store.qualification(mode))
        now += CaptureQualificationStore.TRANSIENT_FAILURE_EXPIRY_MS + 1
        assertEquals(CaptureQualification.ADVERTISED, store.qualification(mode))
        // The raw record is retained for the audit trail.
        assertNotNull(store.record(mode))
    }

    @Test
    fun reproducibleFailureExpiresMuchLater() {
        val store = store()
        store.markFailed(mode, "x")
        store.markFailed(mode, "x")
        now += CaptureQualificationStore.TRANSIENT_FAILURE_EXPIRY_MS + 1
        assertEquals(CaptureQualification.FAILED_REPRODUCIBLE, store.qualification(mode))
        now += CaptureQualificationStore.REPRODUCIBLE_FAILURE_EXPIRY_MS
        assertEquals(CaptureQualification.ADVERTISED, store.qualification(mode))
    }

    @Test
    fun successAfterFailureClearsTheFailureAndItsCount() {
        val store = store()
        store.markFailed(mode, "transient")
        store.markSmokeWorking(mode, 1_000, 120)
        assertEquals(CaptureQualification.SMOKE_WORKING, store.qualification(mode))
        // A later single failure is transient again, not reproducible.
        assertEquals(CaptureQualification.FAILED_TRANSIENT, store.markFailed(mode, "again"))
    }

    @Test
    fun manualRescanForgetsEverything() {
        val store = store()
        store.markFailed(mode, "x")
        store.markFailed(mode, "x")
        store.clear()
        assertEquals(CaptureQualification.ADVERTISED, store.qualification(mode))
    }

    @Test
    fun observationsAreScopedToBuildBackendVersionAndMode() {
        store("fp-A").markFailed(mode, "x")
        assertEquals(CaptureQualification.ADVERTISED, store("fp-B").qualification(mode))
        assertEquals(
            CaptureQualification.ADVERTISED,
            store("fp-A").qualification(mode.copy(backendVersion = 2))
        )
        assertEquals(
            CaptureQualification.ADVERTISED,
            store("fp-A").qualification(mode.copy(fps = 240))
        )
        assertEquals(
            CaptureQualification.ADVERTISED,
            store("fp-A").qualification(mode.copy(resolution = CaptureResolution(1920, 1080)))
        )
    }

    @Test
    fun recordSurvivesEncodingWithSeparatorsInReason() {
        val record = QualificationRecord(
            state = CaptureQualification.FAILED_TRANSIENT,
            reason = "a|b\nc",
            timestampMs = 5,
            backendVersion = 2,
            osBuild = "16|X",
            observationDurationMs = 7,
            intervals = 8,
            missingSlots = 9,
            failureCount = 1,
            lastLossMs = 1234,
            cleanLongRunsSinceLoss = 2
        )
        val decoded = requireNotNull(QualificationRecord.decode(record.encode()))
        assertEquals("a/b c", decoded.reason)
        assertEquals("16/X", decoded.osBuild)
        assertEquals(9L, decoded.missingSlots)
        assertEquals(1234L, decoded.lastLossMs)
        assertEquals(2, decoded.cleanLongRunsSinceLoss)
        assertNull(QualificationRecord.decode("garbage"))
    }

    @Test
    fun rateCollapseNeedsAFarShortfallOverARealRun() {
        // 240 delivering 30 (this phone) and 120 delivering 60 collapse.
        assertTrue(RateCollapse.detected(30.0, 240.0, 10_000L))
        assertTrue(RateCollapse.detected(60.0, 120.0, 10_000L))
        // Real-world loss (17 of 5,971 slots at 100) and exact rates do not.
        assertFalse(RateCollapse.detected(100.0 * (1 - 17.0 / 5971), 100.0, 60_000L))
        assertFalse(RateCollapse.detected(90.014, 90.014, 10_000L))
        // Too short to judge, or nothing measured.
        assertFalse(RateCollapse.detected(30.0, 240.0, 1_500L))
        assertFalse(RateCollapse.detected(0.0, 240.0, 10_000L))
    }
}
