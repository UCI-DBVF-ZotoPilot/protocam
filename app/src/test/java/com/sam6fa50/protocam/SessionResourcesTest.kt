package com.sam6fa50.protocam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionResourcesTest {
    @Test
    fun releasesProducersBeforeConsumersRegardlessOfRegistrationOrder() {
        val order = ArrayList<String>()
        val resources = SessionResources()
        resources.register(ReleaseStage.READERS, "reader") { order += "reader" }
        resources.register(ReleaseStage.PREVIEW_SURFACE, "preview") { order += "preview" }
        resources.register(ReleaseStage.RECORDER, "recorder") { order += "recorder" }
        resources.register(ReleaseStage.GPU_PIPELINE, "gpu") { order += "gpu" }

        val released = resources.releaseAll()

        assertEquals(listOf("gpu", "recorder", "preview", "reader"), order)
        assertEquals(order, released)
        assertTrue(resources.releaseAll().isEmpty())
    }

    @Test
    fun eachResourceIsReleasedExactlyOnce() {
        var count = 0
        val resources = SessionResources()
        resources.register(ReleaseStage.RECORDER, "recorder") { count++ }
        resources.releaseAll()
        resources.releaseAll()
        assertEquals(1, count)
    }

    @Test
    fun oneFailingReleaseDoesNotLeakTheOthers() {
        val order = ArrayList<String>()
        val resources = SessionResources()
        resources.register(ReleaseStage.GPU_PIPELINE, "gpu") { error("EGL lost") }
        resources.register(ReleaseStage.RECORDER, "recorder") { order += "recorder" }
        resources.register(ReleaseStage.READERS, "reader") { order += "reader" }

        val released = resources.releaseAll()

        assertEquals(listOf("recorder", "reader"), order)
        assertEquals(3, released.size)
        assertTrue(released.first().startsWith("gpu(failed"))
    }

    @Test
    fun sameStageKeepsRegistrationOrder() {
        val order = ArrayList<String>()
        val resources = SessionResources()
        resources.register(ReleaseStage.READERS, "a") { order += "a" }
        resources.register(ReleaseStage.READERS, "b") { order += "b" }
        resources.releaseAll()
        assertEquals(listOf("a", "b"), order)
    }
}
