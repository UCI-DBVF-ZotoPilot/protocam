package com.sam6fa50.protocam.gpu

import android.opengl.GLES20
import android.opengl.GLES30
import com.sam6fa50.protocam.MinMaxMean

/**
 * A ring of `GL_TIME_ELAPSED_EXT` queries. Results are collected a few frames
 * later, only once available, so timing never stalls the render thread; a
 * frame is simply not timed when its slot is still busy. Results spanning a
 * GPU disjoint event (clock change, context loss) are discarded.
 */
internal class GpuTimer(private val slots: Int = 8) {
    companion object {
        const val EXTENSION = "GL_EXT_disjoint_timer_query"
        private const val GL_TIME_ELAPSED_EXT = 0x88BF
        private const val GL_GPU_DISJOINT_EXT = 0x8FBB
    }

    val elapsedNs = MinMaxMean()
    private val ids = IntArray(slots).also { GLES30.glGenQueries(slots, it, 0) }
    private val pending = BooleanArray(slots)
    private var next = 0
    private val scratch = IntArray(1)

    fun begin(): Boolean {
        if (pending[next]) return false
        GLES30.glBeginQuery(GL_TIME_ELAPSED_EXT, ids[next])
        return true
    }

    fun end() {
        GLES30.glEndQuery(GL_TIME_ELAPSED_EXT)
        pending[next] = true
        next = (next + 1) % slots
    }

    fun collect() {
        GLES20.glGetIntegerv(GL_GPU_DISJOINT_EXT, scratch, 0)
        val disjoint = scratch[0] != 0
        for (slot in 0 until slots) {
            if (!pending[slot]) continue
            GLES30.glGetQueryObjectuiv(ids[slot], GLES30.GL_QUERY_RESULT_AVAILABLE, scratch, 0)
            if (scratch[0] == 0) continue
            GLES30.glGetQueryObjectuiv(ids[slot], GLES30.GL_QUERY_RESULT, scratch, 0)
            pending[slot] = false
            // Unsigned 32-bit nanoseconds: fine for passes far below 4 s.
            if (!disjoint) elapsedNs.add(scratch[0].toLong() and 0xFFFFFFFFL)
        }
    }

    fun release() = GLES30.glDeleteQueries(slots, ids, 0)
}

/** Times [block] on the GPU when a timer exists and a query slot is free. */
internal inline fun GpuTimer?.timed(block: () -> Unit) {
    val started = this?.begin() == true
    block()
    if (started) this?.end()
}
