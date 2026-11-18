package com.sam6fa50.protocam

import android.hardware.camera2.CaptureRequest

/**
 * Typed Qualcomm/Oplus RAW-route parameters for the RAW probe (objective P1),
 * from `--es raw_vendor "EnableIdealRAW=1;RawCbSourceType=1"`. Types are the
 * declared tag types from the 3b capability dump; unknown names are skipped.
 */
internal object RawVendorParameters {
    private enum class Kind { BYTES, INTS }

    private val known: Map<String, Pair<String, Kind>> = mapOf(
        "EnableIdealRAW" to ("org.codeaurora.qcamera3.sessionParameters.EnableIdealRAW" to Kind.BYTES),
        "RawCbSourceType" to ("org.codeaurora.qcamera3.sessionParameters.RawCbSourceType" to Kind.INTS),
        "McxRawCallbackInfo" to ("org.codeaurora.qcamera3.sessionParameters.McxRawCallbackInfo" to Kind.BYTES),
        "isShortRaw" to ("com.oplus.isShortRaw" to Kind.BYTES),
        "skiprawstream" to ("com.oplus.skiprawstream.list" to Kind.INTS),
        "ForceSensorMode" to ("org.codeaurora.qcamera3.sessionParameters.ForceSensorMode" to Kind.BYTES)
    )

    /** Returns the settings and the entries that could not be parsed. */
    fun parse(spec: String?): Pair<List<VendorSetting>, List<String>> {
        val settings = mutableListOf<VendorSetting>()
        val problems = mutableListOf<String>()
        spec.orEmpty().split(';', ',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { entry ->
            val name = entry.substringBefore('=').trim()
            val values = entry.substringAfter('=', "").split(' ', '/').mapNotNull { it.trim().toIntOrNull() }
            val (fullName, kind) = known[name] ?: run {
                problems += "unknown vendor parameter \"$name\" (known: ${known.keys})"
                return@forEach
            }
            if (values.isEmpty()) {
                problems += "$name has no integer value"
                return@forEach
            }
            @Suppress("UNCHECKED_CAST")
            settings += when (kind) {
                Kind.BYTES -> (CaptureRequest.Key(fullName, ByteArray::class.java) as CaptureRequest.Key<Any>) to
                        ByteArray(values.size) { values[it].toByte() }
                Kind.INTS -> (CaptureRequest.Key(fullName, IntArray::class.java) as CaptureRequest.Key<Any>) to
                        values.toIntArray()
            }
        }
        return settings to problems
    }
}
