package com.sam6fa50.protocam

/**
 * Release order for everything a capture session owns *after* the capture
 * session and camera device have closed. The order is part of the contract:
 * producers stop before the consumers they feed are torn down.
 */
internal enum class ReleaseStage {
    /** GPU transform: stops consuming camera buffers and producing encoder frames. */
    GPU_PIPELINE,

    /** Encoder and muxer; finalizes any active take. */
    RECORDER,

    /** Camera-facing preview Surface wrapper. */
    PREVIEW_SURFACE,

    /** ImageReader / native reader timing sinks and diagnostics. */
    READERS
}

/**
 * Collects per-session resources and releases them in [ReleaseStage] order,
 * exactly once, isolating failures so one bad release cannot leak the rest.
 */
internal class SessionResources(private val log: (String) -> Unit = {}) {
    private val entries = ArrayList<Entry>()

    private class Entry(val stage: ReleaseStage, val name: String, val release: () -> Unit)

    @Synchronized
    fun register(stage: ReleaseStage, name: String, release: () -> Unit) {
        entries += Entry(stage, name, release)
    }

    /** Releases everything; returns the names in the order they were released. */
    fun releaseAll(): List<String> {
        val pending = synchronized(this) {
            // Stable sort: registration order is kept within a stage.
            val sorted = entries.sortedBy { it.stage }
            entries.clear()
            sorted
        }
        val released = ArrayList<String>(pending.size)
        for (entry in pending) {
            try {
                entry.release()
                released += entry.name
            } catch (error: Exception) {
                released += "${entry.name}(failed: ${error.javaClass.simpleName})"
            }
        }
        if (released.isNotEmpty()) log("> Release order: ${released.joinToString(" -> ")}")
        return released
    }
}
