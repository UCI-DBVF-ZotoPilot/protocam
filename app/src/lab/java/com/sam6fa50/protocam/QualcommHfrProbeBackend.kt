package com.sam6fa50.protocam

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.util.Range

/** One `(width, height, minFps, maxFps, batch)` row of the vendor HFR table. */
internal data class HfrConfiguration(
    val width: Int,
    val height: Int,
    val minFps: Int,
    val maxFps: Int,
    val batch: Int
)

internal object HfrConfigTable {
    const val KEY_NAME = "org.quic.camera2.customhfrfps.info.CustomHFRConfigurations"

    /** Rows of five ints; a trailing partial row is ignored. */
    fun parse(values: IntArray): List<HfrConfiguration> =
        values.toList().chunked(5).filter { it.size == 5 }.map { (w, h, min, max, batch) ->
            HfrConfiguration(w, h, min, max, batch)
        }

    /** Fixed rates the vendor table lists but the public table does not. */
    fun vendorOnlyRates(rows: List<HfrConfiguration>, publicRates: Collection<Int>): List<Int> =
        rows.filter { it.minFps == it.maxFps && it.maxFps !in publicRates }
            .map { it.maxFps }.distinct().sorted()

    fun sizesFor(rows: List<HfrConfiguration>, fps: Int): List<CaptureResolution> =
        rows.filter { it.minFps == fps && it.maxFps == fps }
            .map { CaptureResolution(it.width, it.height) }.distinct()
}

/**
 * Lab probe for objective P5 (`qualcomm_hfr_probe`, `qualcomm_hfr_probe_fsm`):
 * rates such as 480 FPS that only the vendor HFR table lists. Explicit
 * selection only; nothing here is qualified.
 *
 * Mechanism: the session parameters carry `[fps,fps]` (the framework does
 * not validate session parameters for high-speed sessions; the HAL picks
 * its sensor mode and HFR use case from them). The request burst is
 * generated from the size's highest advertised fixed range, then every
 * request is rewritten to `[fps,fps]` ([ExactRangeMutation]). At 480 this
 * gives groups of 4 frames exactly 1/480 s apart, 30 groups' worth of
 * frames per second ("burst at 480", roadmap P5).
 *
 * Variants that repeated the burst or set a 1/fps frame duration (vendor or
 * public key) all measured negative and were removed (CODE_REVIEW P2-A1);
 * their results stay in the roadmap's P5 table.
 */
internal class QualcommHfrProbeBackend(
    override val id: String,
    /** `ForceSensorMode` session parameter (sensor-mode table position), or null. */
    private val forceSensorMode: Int? = null
) : CaptureBackend {
    private data class ProbeState(val exactRange: Range<Int>)

    private companion object {
        const val FORCE_SENSOR_MODE_KEY_NAME = "org.codeaurora.qcamera3.sessionParameters.ForceSensorMode"
    }

    override val version = 1

    private fun table(characteristics: CameraCharacteristics): List<HfrConfiguration> =
        runCatching {
            characteristics.get(
                CameraCharacteristics.Key(HfrConfigTable.KEY_NAME, IntArray::class.java)
            )
        }.getOrNull()?.let(HfrConfigTable::parse).orEmpty()

    private fun publicRates(characteristics: CameraCharacteristics): List<Int> =
        characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.highSpeedVideoFpsRanges?.map { it.upper }.orEmpty()

    override fun isAvailable(manager: CameraManager): Boolean =
        preferredCameraId(manager) != null

    override fun isDefaultForThisDevice(manager: CameraManager): Boolean = false

    override fun preferredCameraId(manager: CameraManager): String? =
        manager.cameraIdList.firstOrNull { cameraId ->
            runCatching {
                selectableFrameRates(cameraId, manager.getCameraCharacteristics(cameraId))
                    .isNotEmpty()
            }.getOrDefault(false)
        }

    override fun selectableFrameRates(
        cameraId: String,
        characteristics: CameraCharacteristics
    ): List<Int> = HfrConfigTable.vendorOnlyRates(table(characteristics), publicRates(characteristics))

    override fun defaultFrameRate(cameraId: String, characteristics: CameraCharacteristics): Int? =
        selectableFrameRates(cameraId, characteristics).maxOrNull()

    /** Vendor-listed sizes that are also public high-speed sizes, so the session itself is legal. */
    override fun selectableResolutions(
        cameraId: String,
        characteristics: CameraCharacteristics,
        fps: Int
    ): List<CaptureResolution> {
        val publicSizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.highSpeedVideoSizes?.map(CaptureResolution::from).orEmpty().toSet()
        return HfrConfigTable.sizesFor(table(characteristics), fps)
            .filter { it in publicSizes }
            .sortedWith(CaptureResolution.LARGEST_FIRST)
    }

    override fun cadenceFor(cameraId: String, characteristics: CameraCharacteristics, fps: Int) =
        CadenceDescription(fps, fps.toDouble(), CadenceGuarantee.EXPERIMENTAL_UNQUALIFIED)

    override fun createHighSpeedPlan(
        cameraId: String,
        characteristics: CameraCharacteristics,
        resolution: CaptureResolution,
        fps: Int
    ): HighSpeedCapturePlan {
        val map = requireNotNull(
            characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        ) { "Camera $cameraId has no stream configuration map" }
        val advertised = map.getHighSpeedVideoFpsRangesFor(resolution.toSize())
            .filter { it.lower == it.upper }
            .maxByOrNull { it.upper }
            ?: error("Camera $cameraId advertises no fixed high-speed range for ${resolution.label}")
        val exact = Range(fps, fps)
        return HighSpeedCapturePlan(
            requestFpsRange = advertised,
            sessionFpsRange = exact,
            effectiveFps = fps.toDouble(),
            detail = "probe=vendor-hfr, generatedFrom=$advertised, forceSensorMode=${forceSensorMode ?: "off"}",
            backendState = ProbeState(exact)
        )
    }

    override fun applyRequestSettings(
        builder: CaptureRequest.Builder,
        characteristics: CameraCharacteristics,
        plan: HighSpeedCapturePlan
    ) {
        val mode = forceSensorMode ?: return
        builder.set(CaptureRequest.Key(FORCE_SENSOR_MODE_KEY_NAME, ByteArray::class.java), byteArrayOf(mode.toByte()))
    }

    override fun finalizeGeneratedRequests(
        session: CameraConstrainedHighSpeedCaptureSession,
        requests: List<CaptureRequest>,
        plan: HighSpeedCapturePlan
    ): List<CaptureRequest> {
        val state = plan.backendState as? ProbeState ?: return requests
        ExactRangeMutation.rewrite(requests, state.exactRange)
        return requests
    }

    /** Sensor mode and target-FPS results show which mode the HAL actually chose. */
    override fun captureResultState(result: TotalCaptureResult): String =
        QualcommCaptureBackend.captureResultState(result)
}
