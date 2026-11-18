package com.sam6fa50.protocam

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager

/** Play artifact registry. Vendor and hidden backends are absent at compile time. */
internal object CaptureBackendRegistry {
    val knownIds: List<String> = listOf(PublicCamera2Backend.id)

    /** Play cannot enumerate undeclared vendor tags; only advertised keys are dumped. */
    @Suppress("UNUSED_PARAMETER")
    fun vendorCharacteristicKeys(c: CameraCharacteristics): List<CameraCharacteristics.Key<*>> =
        emptyList()

    @Suppress("UNUSED_PARAMETER")
    fun vendorKeyType(key: CameraCharacteristics.Key<*>): String? = null

    /** Returns the backend, or a human-readable reason none can be used. */
    fun select(manager: CameraManager, requestedId: String?): BackendSelection = when {
        requestedId != null && requestedId != PublicCamera2Backend.id ->
            BackendSelection.Unavailable(
                "This build only contains ${PublicCamera2Backend.id}; " +
                        "\"$requestedId\" is not available"
            )
        !PublicCamera2Backend.isAvailable(manager) ->
            BackendSelection.Unavailable(
                "This device exposes no public constrained-high-speed camera"
            )
        else -> BackendSelection.Selected(PublicCamera2Backend)
    }
}
