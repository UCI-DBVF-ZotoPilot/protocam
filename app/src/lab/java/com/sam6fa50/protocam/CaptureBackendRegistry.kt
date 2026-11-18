package com.sam6fa50.protocam

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager

/**
 * Lab artifact registry. The proven hidden backend is the default only on
 * the qualified OnePlus; every other device falls back to public Camera2.
 */
internal object CaptureBackendRegistry {
    private val backends: List<CaptureBackend> = listOf(QualcommCaptureBackend, PublicCamera2Backend)

    val knownIds: List<String> = backends.map(CaptureBackend::id)

    /** Every vendor characteristic key the HAL declares (read-only hidden API). */
    fun vendorCharacteristicKeys(c: CameraCharacteristics): List<CameraCharacteristics.Key<*>> =
        VendorKeyCatalog.characteristicKeys(c)

    /** Returns the backend, or a human-readable reason none can be used. */
    fun select(manager: CameraManager, requestedId: String?): BackendSelection {
        if (requestedId != null) {
            val requested = backends.firstOrNull { backend -> backend.id == requestedId }
                ?: return BackendSelection.Unavailable(
                    "Unknown capture backend \"$requestedId\" (known: $knownIds)"
                )
            return if (requested.isAvailable(manager)) {
                BackendSelection.Selected(requested)
            } else {
                BackendSelection.Unavailable(
                    "Capture backend $requestedId is unavailable on this device"
                )
            }
        }
        val automatic = backends.firstOrNull { backend ->
            backend.isDefaultForThisDevice(manager)
        }
        return if (automatic != null) {
            BackendSelection.Selected(automatic)
        } else {
            BackendSelection.Unavailable(
                "This device exposes no public constrained-high-speed camera"
            )
        }
    }
}
