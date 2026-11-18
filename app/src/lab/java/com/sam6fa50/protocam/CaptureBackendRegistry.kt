package com.sam6fa50.protocam

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager

/**
 * Lab artifact registry. The proven hidden backend is the default only on
 * the qualified OnePlus; every other device falls back to public Camera2.
 */
internal object CaptureBackendRegistry {
    // The HFR probes are explicit-only (never a default) objective-P5 experiments.
    private val backends: List<CaptureBackend> = listOf(
        QualcommCaptureBackend,
        PublicCamera2Backend,
        QualcommHfrProbeBackend("qualcomm_hfr_probe", burstCopies = 1),
        QualcommHfrProbeBackend("qualcomm_hfr_probe_x2", burstCopies = 2),
        QualcommHfrProbeBackend("qualcomm_hfr_probe_x4", burstCopies = 4),
        QualcommHfrProbeBackend("qualcomm_hfr_probe_vd", 1, QualcommHfrProbeBackend.DurationControl.VENDOR),
        QualcommHfrProbeBackend("qualcomm_hfr_probe_vd_x4", 4, QualcommHfrProbeBackend.DurationControl.VENDOR),
        QualcommHfrProbeBackend("qualcomm_hfr_probe_fd", 1, QualcommHfrProbeBackend.DurationControl.PUBLIC),
        // Position 23 of the main sensor's mode table is 2048x1152@480 (3a dump).
        QualcommHfrProbeBackend("qualcomm_hfr_probe_fsm", 1, forceSensorMode = 23),
        QualcommHfrProbeBackend(
            "qualcomm_hfr_probe_fd_dyn",
            1,
            QualcommHfrProbeBackend.DurationControl.PUBLIC_DYNAMIC_OFF
        )
    )

    val knownIds: List<String> = backends.map(CaptureBackend::id)

    /** Every vendor characteristic key the HAL declares (read-only hidden API). */
    fun vendorCharacteristicKeys(c: CameraCharacteristics): List<CameraCharacteristics.Key<*>> =
        VendorKeyCatalog.characteristicKeys(c)

    fun vendorKeyType(key: CameraCharacteristics.Key<*>): String? = VendorKeyCatalog.typeName(key)

    /** Typed vendor RAW-route parameters for the RAW probe, and any rejected entries. */
    fun rawVendorSettings(spec: String?): Pair<List<VendorSetting>, List<String>> =
        RawVendorParameters.parse(spec)

    /** Lab-only framework access for the RAW probe. */
    fun labCameraHooks(): LabCameraHooks = LabCameraHooksImpl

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
