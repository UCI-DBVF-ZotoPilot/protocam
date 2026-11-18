package com.sam6fa50.protocam

import android.hardware.camera2.CaptureRequest
import android.util.Log
import android.util.Range
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * The one hidden-API mutation in the project ([VendorKeyCatalog] only reads).
 * The framework validates and marks the generated constrained-high-speed
 * requests; only afterwards is the AE range rewritten to an unadvertised
 * exact target. Do not replace this with JNI reflection: non-SDK enforcement
 * applies to JNI as well.
 */
internal object ExactRangeMutation {
    private const val TAG = "ProtoCam"

    fun rewrite(requests: List<CaptureRequest>, exactRange: Range<Int>) {
        requests.distinct().forEach { request ->
            overwrite(request, exactRange)
            check(request.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE) == exactRange) {
                "Exact FPS range mutation did not persist"
            }
        }
        Log.d(TAG, "> Rewrote validated high-speed request list to exact range $exactRange")
    }

    private fun overwrite(request: CaptureRequest, exactRange: Range<Int>) {
        val settingsField = HiddenApiBypass
            .getInstanceFields(CaptureRequest::class.java)
            .first { field -> field.name == "mLogicalCameraSettings" }
            .apply { isAccessible = true }
        val nativeSettings = settingsField.get(request)
        val setMethod = HiddenApiBypass.getDeclaredMethod(
            nativeSettings.javaClass,
            "set",
            CaptureRequest.Key::class.java,
            Any::class.java
        ).apply { isAccessible = true }
        setMethod.invoke(nativeSettings, CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, exactRange)
    }
}
