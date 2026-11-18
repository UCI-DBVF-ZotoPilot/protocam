package com.sam6fa50.protocam.emulation

import com.sam6fa50.protocam.FrameEffect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EmulationProfileTest {
    private val ov9281 = EmulationProfiles.OV9281_B0332

    @Test
    fun builtInProfileIsCompleteUncalibratedAndInRange() {
        assertEquals(Param.entries.toSet(), ov9281.specs.keys)
        assertFalse(ov9281.calibrated)
        ov9281.specs.forEach { (param, spec) ->
            assertTrue("${param.key} default outside its range", spec.inRange(spec.value))
        }
        // Spot checks against the report's table.
        assertEquals(70.0, ov9281[Param.HORIZONTAL_FOV], 0.0)
        assertEquals(-0.10, ov9281[Param.K1], 0.0)
        assertEquals(2.2, ov9281[Param.GAMMA], 0.0)
        assertEquals(Basis.PHYS, ov9281.specs.getValue(Param.FULL_WELL).basis)
    }

    @Test
    fun shortAndFullIdsResolve() {
        assertSame(ov9281, EmulationProfiles.byId("ov9281"))
        assertSame(ov9281, EmulationProfiles.byId("OV9281-B0332"))
        assertNull(EmulationProfiles.byId("imx586"))
    }

    @Test
    fun extrasOverrideFileWhichOverridesBuiltIn() {
        val file = """
            # calibration from a bench run
            gamma = 2.4
            k1=-0.12
        """.trimIndent()
        val resolved = EmulationProfiles.resolve("ov9281", file, "gamma=2.6, cropOffsetRows=40")
        val profile = requireNotNull(resolved.profile)
        assertTrue(resolved.problems.isEmpty())
        assertEquals(2.6, profile[Param.GAMMA], 0.0)
        assertEquals(-0.12, profile[Param.K1], 0.0)
        assertEquals(40.0, profile[Param.CROP_OFFSET_ROWS], 0.0)
        assertEquals(0.6, profile[Param.CORNER_ILLUMINATION], 0.0)
        assertTrue(profile.outOfRange.isEmpty())
    }

    @Test
    fun badEntriesAreReportedNotFatal() {
        val resolved = EmulationProfiles.resolve("ov9281", null, "gamma=abc,noSuchKey=1,justtext,k2=0.01")
        val profile = requireNotNull(resolved.profile)
        assertEquals(3, resolved.problems.size)
        assertEquals(0.01, profile[Param.K2], 0.0)
        assertEquals(2.2, profile[Param.GAMMA], 0.0)
    }

    @Test
    fun cropPastTheSensorIsReported() {
        // 800 rows with the default 8-row top crop would need 808 sensor rows.
        val tall = EmulationProfiles.resolve("ov9281", null, "outputHeight=800")
        assertEquals(1, tall.problems.size)
        assertTrue(tall.problems.single().contains("past the sensor"))
        assertTrue(EmulationProfiles.resolve("ov9281", null, "outputHeight=800,cropOffsetRows=0").problems.isEmpty())
        assertTrue(EmulationProfiles.resolve("ov9281", null, null).problems.isEmpty())
    }

    @Test
    fun unknownProfileYieldsNoProfile() {
        val resolved = EmulationProfiles.resolve("nope", null, null)
        assertNull(resolved.profile)
        assertEquals(1, resolved.problems.size)
    }

    @Test
    fun outOfRangeOverridesAreKeptAndFlagged() {
        val profile = requireNotNull(EmulationProfiles.resolve("ov9281", null, "gamma=4").profile)
        assertEquals(4.0, profile[Param.GAMMA], 0.0)
        assertEquals(listOf(Param.GAMMA), profile.outOfRange)
        assertEquals(
            "ov9281-b0332@1 uncalibrated overrides=[gamma=4] outOfRange=[gamma]",
            profile.compact()
        )
        assertEquals("ov9281-b0332@1 uncalibrated overrides=[]", ov9281.compact())
    }

    @Test
    fun photometricMonoWeights() {
        assertNull(PhotometricSettings.from(FrameEffect.NONE, null).monoWeights)
        assertEquals(PhotometricSettings.REC709, PhotometricSettings.from(FrameEffect.MONOCHROME, null).monoWeights)
        // Profile weights 0.33/0.37/0.30 already sum to 1.
        val weights = assertNotNullAndGet(PhotometricSettings.from(FrameEffect.NONE, ov9281).monoWeights)
        assertEquals(0.33f, weights.first, 1e-6f)
        assertEquals(0.37f, weights.second, 1e-6f)
        assertEquals(0.30f, weights.third, 1e-6f)
        // Overridden weights are normalized so mid-grey stays mid-grey.
        val skewed = requireNotNull(EmulationProfiles.resolve("ov9281", null, "monoWeightR=0.4,monoWeightG=0.4,monoWeightB=0.2").profile)
        val normalized = assertNotNullAndGet(PhotometricSettings.from(FrameEffect.NONE, skewed).monoWeights)
        assertEquals(1f, normalized.first + normalized.second + normalized.third, 1e-6f)
    }

    private fun <T> assertNotNullAndGet(value: T?): T {
        assertNotNull(value)
        return value!!
    }
}
