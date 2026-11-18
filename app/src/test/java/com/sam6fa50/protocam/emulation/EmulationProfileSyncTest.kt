package com.sam6fa50.protocam.emulation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `tools/raw-emulate.py` carries a copy of the OV9281 profile so it runs on
 * a PC without the app. This keeps the copy identical to the built-in one.
 */
class EmulationProfileSyncTest {
    @Test
    fun offlineEmulatorProfileMatchesTheBuiltIn() {
        val script = listOf(File("../tools/raw-emulate.py"), File("tools/raw-emulate.py")).first { it.exists() }
        val block = script.readText()
            .substringAfter("# BEGIN OV9281_B0332")
            .substringBefore("# END OV9281_B0332")
        val entry = Regex("\"(\\w+)\":\\s*(-?[0-9.]+),")
        val copy = entry.findAll(block).associate { it.groupValues[1] to it.groupValues[2].toDouble() }
        val builtIn = EmulationProfiles.OV9281_B0332
        assertEquals(Param.entries.map { it.key }.toSet(), copy.keys)
        Param.entries.forEach { param ->
            assertEquals(param.key, builtIn[param], copy.getValue(param.key), 0.0)
        }
        val version = Regex("PROFILE_VERSION = (\\d+)").find(block)?.groupValues?.get(1)?.toInt()
        assertEquals("bump PROFILE_VERSION with the built-in", builtIn.version, version)
    }
}
