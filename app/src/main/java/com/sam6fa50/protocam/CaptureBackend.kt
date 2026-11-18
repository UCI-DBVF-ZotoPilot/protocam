package com.sam6fa50.protocam

import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.util.Range
import kotlin.math.abs
import kotlin.math.roundToLong

/** How closely the output cadence represents physical sensor exposures. */
internal enum class CadenceGuarantee {
    PUBLICLY_ADVERTISED,
    QUALIFIED_SENSOR_EXACT,
    QUALIFIED_LINE_QUANTIZED
}

/** The cadence a backend promises for one requested rate. */
internal data class CadenceDescription(
    val requestedFps: Int,
    val effectiveFps: Double,
    val guarantee: CadenceGuarantee
) {
    val isExactRequestedRate: Boolean
        get() = abs(effectiveFps - requestedFps) < 1e-9

    val expectedPeriodNs: Double
        get() = 1e9 / effectiveFps
}

/**
 * Read-only view of launch extras. A backend owns the names and meaning of
 * its own experiment switches; common code only forwards this view.
 */
internal interface ExperimentExtras {
    fun has(name: String): Boolean
    fun int(name: String, default: Int): Int
    fun long(name: String, default: Long): Long
    fun float(name: String, default: Float): Float
    fun boolean(name: String, default: Boolean): Boolean
    fun string(name: String): String?
}

internal class IntentExperimentExtras(private val intent: Intent) : ExperimentExtras {
    override fun has(name: String) = intent.hasExtra(name)
    override fun int(name: String, default: Int) = intent.getIntExtra(name, default)
    override fun long(name: String, default: Long) = intent.getLongExtra(name, default)
    override fun float(name: String, default: Float) = intent.getFloatExtra(name, default)
    override fun boolean(name: String, default: Boolean) = intent.getBooleanExtra(name, default)
    override fun string(name: String): String? = intent.getStringExtra(name)
}

/** Backend-independent description of one physical high-speed capture plan. */
internal data class HighSpeedCapturePlan(
    val requestFpsRange: Range<Int>,
    val sessionFpsRange: Range<Int>,
    val effectiveFps: Double,
    /** Nominal sensor frame duration for diagnostics that set it explicitly. */
    val nominalFrameDurationNs: Long,
    /** Loggable backend-specific detail; never interpreted by common code. */
    val detail: String = "",
    /** Opaque backend state carried to the request hooks. */
    val backendState: Any? = null
)

/**
 * Isolates device-specific session/request mechanics from camera lifecycle,
 * recording, storage, and UI code. Common code sees capabilities and cadence
 * guarantees only, never vendor mechanisms.
 */
internal interface CaptureBackend {
    val id: String

    /** Bump when the request sequence changes; scopes stored observations. */
    val version: Int

    /** The hardware exposes what this backend needs (explicit selection allowed). */
    fun isAvailable(manager: CameraManager): Boolean

    /** The backend may be chosen automatically on this exact device. */
    fun isDefaultForThisDevice(manager: CameraManager): Boolean = isAvailable(manager)

    fun preferredCameraId(manager: CameraManager): String?

    fun selectableFrameRates(
        cameraId: String,
        characteristics: CameraCharacteristics
    ): List<Int>

    fun defaultFrameRate(
        cameraId: String,
        characteristics: CameraCharacteristics
    ): Int?

    /** Source sizes this backend can legally drive at [fps]. */
    fun selectableResolutions(
        cameraId: String,
        characteristics: CameraCharacteristics,
        fps: Int
    ): List<CaptureResolution>

    fun cadenceFor(
        cameraId: String,
        characteristics: CameraCharacteristics,
        fps: Int
    ): CadenceDescription

    fun createHighSpeedPlan(
        cameraId: String,
        characteristics: CameraCharacteristics,
        resolution: CaptureResolution,
        fps: Int,
        extras: ExperimentExtras
    ): HighSpeedCapturePlan

    fun applyRequestSettings(
        builder: CaptureRequest.Builder,
        characteristics: CameraCharacteristics,
        plan: HighSpeedCapturePlan
    ) = Unit

    fun finalizeGeneratedRequests(
        session: CameraConstrainedHighSpeedCaptureSession,
        requests: List<CaptureRequest>,
        plan: HighSpeedCapturePlan
    ) = Unit

    fun captureResultState(result: TotalCaptureResult): String = ""
}

/** Outcome of a flavor registry lookup; never throws into the UI. */
internal sealed interface BackendSelection {
    data class Selected(val backend: CaptureBackend) : BackendSelection
    data class Unavailable(val reason: String) : BackendSelection
}

/** Portable backend: only exact fixed ranges explicitly advertised by Camera2. */
internal object PublicCamera2Backend : CaptureBackend {
    override val id = "public_camera2"
    override val version = 1

    override fun isAvailable(manager: CameraManager): Boolean =
        preferredCameraId(manager) != null

    /**
     * A tie-break hint only; local observations outrank it. It is derived
     * from capabilities (back-facing first, then the camera advertising the
     * most fixed-rate high-speed modes), never from camera ID order. The ID
     * is used solely to make equal candidates deterministic.
     */
    override fun preferredCameraId(manager: CameraManager): String? =
        manager.cameraIdList.mapNotNull { cameraId ->
            runCatching {
                val characteristics = manager.getCameraCharacteristics(cameraId)
                val capabilities = characteristics.get(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
                ) ?: intArrayOf()
                val map = characteristics.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
                )
                val highSpeed =
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO in
                            capabilities && map?.highSpeedVideoSizes?.isNotEmpty() == true
                val modeCount = exactAdvertisedFrameRates(characteristics).sumOf { fps ->
                    selectableResolutions(cameraId, characteristics, fps).size
                }
                if (!highSpeed || modeCount == 0) {
                    null
                } else {
                    val backFacing = characteristics.get(CameraCharacteristics.LENS_FACING) ==
                            CameraCharacteristics.LENS_FACING_BACK
                    Triple(cameraId, backFacing, modeCount)
                }
            }.getOrNull()
        }.sortedWith(
            compareByDescending<Triple<String, Boolean, Int>> { it.second }
                .thenByDescending { it.third }
                .thenBy { it.first }
        ).firstOrNull()?.first

    override fun selectableFrameRates(
        cameraId: String,
        characteristics: CameraCharacteristics
    ): List<Int> = exactAdvertisedFrameRates(characteristics)

    override fun defaultFrameRate(
        cameraId: String,
        characteristics: CameraCharacteristics
    ): Int? {
        val rates = selectableFrameRates(cameraId, characteristics)
        return 120.takeIf { it in rates } ?: rates.maxOrNull()
    }

    fun supportsTarget(characteristics: CameraCharacteristics, fps: Int): Boolean =
        fps in exactAdvertisedFrameRates(characteristics)

    override fun selectableResolutions(
        cameraId: String,
        characteristics: CameraCharacteristics,
        fps: Int
    ): List<CaptureResolution> {
        val map = characteristics.get(
            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
        ) ?: return emptyList()
        return runCatching {
            map.getHighSpeedVideoSizesFor(Range(fps, fps))
                .map(CaptureResolution::from)
                .distinct()
                .sortedWith(CaptureResolution.LARGEST_FIRST)
        }.getOrDefault(emptyList())
    }

    override fun cadenceFor(
        cameraId: String,
        characteristics: CameraCharacteristics,
        fps: Int
    ) = CadenceDescription(fps, fps.toDouble(), CadenceGuarantee.PUBLICLY_ADVERTISED)

    override fun createHighSpeedPlan(
        cameraId: String,
        characteristics: CameraCharacteristics,
        resolution: CaptureResolution,
        fps: Int,
        extras: ExperimentExtras
    ): HighSpeedCapturePlan {
        val map = requireNotNull(
            characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        ) { "Camera $cameraId has no stream configuration map" }
        val fixedRange = Range(fps, fps)
        val supportedSizes = runCatching {
            map.getHighSpeedVideoSizesFor(fixedRange).toSet()
        }.getOrDefault(emptySet())
        require(resolution.toSize() in supportedSizes) {
            "Camera $cameraId does not publicly advertise ${resolution.label} at $fps FPS"
        }
        return HighSpeedCapturePlan(
            requestFpsRange = fixedRange,
            sessionFpsRange = fixedRange,
            effectiveFps = fps.toDouble(),
            nominalFrameDurationNs = nominalFrameDurationNs(fps)
        )
    }

    fun nominalFrameDurationNs(fps: Int): Long {
        require(fps > 0) { "FPS must be positive" }
        return (1e9 / fps).roundToLong()
    }

    private fun exactAdvertisedFrameRates(
        characteristics: CameraCharacteristics
    ): List<Int> {
        val map = characteristics.get(
            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
        ) ?: return emptyList()
        return map.highSpeedVideoFpsRanges
            .asSequence()
            .filter { range -> range.lower == range.upper }
            .map { range -> range.upper }
            .distinct()
            .sorted()
            .toList()
    }
}
