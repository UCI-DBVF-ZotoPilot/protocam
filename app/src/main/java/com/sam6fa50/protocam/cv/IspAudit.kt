package com.sam6fa50.protocam.cv

import android.hardware.camera2.CaptureResult
import org.json.JSONObject

/**
 * What the ISP actually did, per frame, from capture results: how many
 * frames reported each noise-reduction, edge, stabilization, tone-map and 3A
 * mode, and the exposure, sensitivity and focus spread over the frames whose
 * exposure was held (AE locked or off). A requested control is not evidence;
 * this is. Writes come from the camera result thread; [summary] may be read
 * from any thread.
 */
internal class IspAudit {
    /** One frame's reported values; null where the result omits the key. */
    data class Frame(
        val noiseReduction: Int? = null,
        val edge: Int? = null,
        val videoStabilization: Int? = null,
        val opticalStabilization: Int? = null,
        val tonemap: Int? = null,
        val aeMode: Int? = null,
        val aeLock: Boolean? = null,
        val awbLock: Boolean? = null,
        val afMode: Int? = null,
        val exposureNs: Long? = null,
        val iso: Int? = null,
        val focusDiopters: Float? = null
    ) {
        /** AE no longer moves: locked, or off (manual). */
        val exposureHeld: Boolean
            get() = aeLock == true || aeMode == CaptureResult.CONTROL_AE_MODE_OFF

        companion object {
            fun from(result: CaptureResult) = Frame(
                noiseReduction = result.get(CaptureResult.NOISE_REDUCTION_MODE),
                edge = result.get(CaptureResult.EDGE_MODE),
                videoStabilization = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE),
                opticalStabilization = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE),
                tonemap = result.get(CaptureResult.TONEMAP_MODE),
                aeMode = result.get(CaptureResult.CONTROL_AE_MODE),
                aeLock = result.get(CaptureResult.CONTROL_AE_LOCK),
                awbLock = result.get(CaptureResult.CONTROL_AWB_LOCK),
                afMode = result.get(CaptureResult.CONTROL_AF_MODE),
                exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                focusDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
            )
        }
    }

    private class Range<T : Comparable<T>> {
        var min: T? = null
        var max: T? = null
        fun add(value: T?) {
            value ?: return
            if (min == null || value < min!!) min = value
            if (max == null || value > max!!) max = value
        }
        val constant: Boolean get() = min != null && min == max
        override fun toString() = if (min == null) "n/a" else if (constant) "$min" else "[$min,$max]"
    }

    private val lock = Any()
    private var frames = 0L
    private var heldFrames = 0L
    private val histograms = LinkedHashMap<String, LinkedHashMap<String, Long>>()
    private val heldExposure = Range<Long>()
    private val heldIso = Range<Int>()
    private val heldFocus = Range<Float>()
    private var lastFocus: Float? = null

    fun record(result: CaptureResult) = record(Frame.from(result))

    fun record(frame: Frame) = synchronized(lock) {
        frames++
        count("nr", frame.noiseReduction)
        count("edge", frame.edge)
        count("eis", frame.videoStabilization)
        count("ois", frame.opticalStabilization)
        count("tonemap", frame.tonemap)
        count("aeMode", frame.aeMode)
        count("aeLock", frame.aeLock)
        count("awbLock", frame.awbLock)
        count("afMode", frame.afMode)
        frame.focusDiopters?.let { lastFocus = it }
        if (frame.exposureHeld) {
            heldFrames++
            heldExposure.add(frame.exposureNs)
            heldIso.add(frame.iso)
            // Manual focus lands a frame after the AE lock; count focus as
            // held only once AF is off.
            if (frame.afMode == CaptureResult.CONTROL_AF_MODE_OFF) heldFocus.add(frame.focusDiopters)
        }
    }

    private fun count(name: String, value: Any?) {
        val bucket = histograms.getOrPut(name) { LinkedHashMap() }
        val key = value?.toString() ?: "absent"
        bucket[key] = (bucket[key] ?: 0L) + 1L
    }

    /** Most recent reported focus distance, for locking AF at the converged value. */
    fun lastFocusDiopters(): Float? = synchronized(lock) { lastFocus }

    /** Frames that reported [name] = [value] (Camera2 constant as text, or "absent"). */
    fun framesWith(name: String, value: Any?): Long = synchronized(lock) {
        histograms[name]?.get(value?.toString() ?: "absent") ?: 0L
    }

    /** True when every exposure-held frame had one exposure, one ISO and one focus. */
    fun heldConstant(): Boolean = synchronized(lock) {
        heldFrames > 0 && heldExposure.constant && heldIso.constant &&
                (heldFocus.min == null || heldFocus.constant)
    }

    /** Mode counts and held ranges for the take sidecar. */
    fun json(): JSONObject = synchronized(lock) {
        val modes = JSONObject()
        histograms.forEach { (name, bucket) ->
            modes.put(name, JSONObject().apply { bucket.forEach { (value, count) -> put(value, count) } })
        }
        fun range(r: Range<*>): JSONObject = JSONObject()
            .put("min", r.min ?: JSONObject.NULL)
            .put("max", r.max ?: JSONObject.NULL)
        JSONObject()
            .put("frames", frames)
            .put("modeCounts", modes)
            .put("heldFrames", heldFrames)
            .put("heldExposureNs", range(heldExposure))
            .put("heldIso", range(heldIso))
            .put("heldFocusDiopters", range(heldFocus))
            .put("heldConstant", heldConstant())
    }

    fun summary(): String = synchronized(lock) {
        val modes = histograms.entries.joinToString(" ") { (name, bucket) ->
            "$name=" + bucket.entries.joinToString(",", "{", "}") { (k, v) -> "$k:$v" }
        }
        "frames=$frames $modes held=$heldFrames exposureNs=$heldExposure iso=$heldIso " +
                "focusD=$heldFocus heldConstant=${heldConstant()}"
    }
}
