package com.sam6fa50.protocam

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.util.Log
import android.util.Range
import org.lsposed.hiddenapibypass.HiddenApiBypass

internal enum class QualcommExactRangeStrategy {
    GENERATED_REQUEST_HIDDEN,
    SESSION_PARAMETER,
    VENDOR_CONTROLS_ONLY
}

/**
 * Qualified OnePlus/Qualcomm backend retained in the lab artifact.
 *
 * `qualcomm_hidden` is the proven baseline: an advertised containing range
 * in the framework-generated constrained-high-speed request list, the exact
 * `[target,target]` range post-written into each generated request, plus the
 * three Qualcomm controls. P1 (`qualcomm_session_exact`) and P2
 * (`qualcomm_vendor_only`) are measured failures kept for regression.
 *
 * All experiment switches (launch extras) for these controls are owned here.
 */
internal class QualcommCaptureBackend(
    private val exactRangeStrategy: QualcommExactRangeStrategy
) : CaptureBackend {
    companion object {
        private const val TAG = "ProtoCam"
        private const val QUALIFIED_CAMERA_ID = "2"
        const val DYNAMIC_FPS_KEY_NAME =
            "org.codeaurora.qcamera3.sessionParameters.dynamicFPSConfig"
        private const val DISABLE_FPS_LIMITS_KEY_NAME =
            "org.quic.camera.manualExposure.disableFPSLimits"
        private const val OVERRIDE_SENSOR_FRAME_DURATION_KEY_NAME =
            "org.quic.camera.manualExposure.overrideSensorFrameDuration"
        private const val FORCE_SENSOR_MODE_KEY_NAME =
            "org.codeaurora.qcamera3.sessionParameters.ForceSensorMode"
        private const val CURRENT_MODE_KEY_NAME =
            "org.codeaurora.qcamera3.sensor_meta_data.current_mode"
        const val TARGET_FPS_KEY_NAME =
            "org.codeaurora.qcamera3.sensor_meta_data.targetFPS"
        const val SENSOR_DYNAMIC_FPS_KEY_NAME =
            "org.codeaurora.qcamera3.sensor_meta_data.sensorDynamicFPS"
        private const val DYNAMIC_MODE_SWITCH_KEY_NAME =
            "org.codeaurora.qcamera3.sensor_meta_data.dynamicSensorModeSwitch"

        // Lab experiment extras. Defaults reproduce the qualified sequence.
        private const val EXTRA_DYNAMIC_FPS_FLAG = "dynamic_fps_flag"
        private const val EXTRA_VENDOR_FRAME_OVERRIDE = "vendor_frame_override"
        private const val EXTRA_VENDOR_FRAME_DURATION_NS = "vendor_frame_duration_ns"
        private const val EXTRA_FORCE_SENSOR_MODE = "force_sensor_mode"
        private const val EXTRA_EXACT_FPS_RANGE = "exact_fps_range"

        private val curatedFrameRates = listOf(64, 75, 80, 90, 96, 100, 110, 120)

        /** Pure policy: only the proven strategy, only on the calibrated phone. */
        fun mayBeAutomaticDefault(
            strategy: QualcommExactRangeStrategy,
            deviceCodename: String?
        ): Boolean = strategy == QualcommExactRangeStrategy.GENERATED_REQUEST_HIDDEN &&
                deviceCodename == FrameRateCalibrations.QUALIFIED_DEVICE_CODENAME
    }

    /** Vendor request state resolved once per plan; opaque to common code. */
    private data class VendorState(
        val dynamicFpsFlag: Float,
        val useFrameDurationOverride: Boolean,
        val vendorFrameDurationNs: Long,
        val forcedSensorMode: Int,
        val generatedRequestExactRange: Range<Int>?
    )

    override val id: String = when (exactRangeStrategy) {
        QualcommExactRangeStrategy.GENERATED_REQUEST_HIDDEN -> "qualcomm_hidden"
        QualcommExactRangeStrategy.SESSION_PARAMETER -> "qualcomm_session_exact"
        QualcommExactRangeStrategy.VENDOR_CONTROLS_ONLY -> "qualcomm_vendor_only"
    }

    override val version = 2

    /** The hardware exposes the required session key (explicit selection allowed). */
    override fun isAvailable(manager: CameraManager): Boolean {
        if (QUALIFIED_CAMERA_ID !in manager.cameraIdList) return false
        return runCatching {
            val characteristics = manager.getCameraCharacteristics(QUALIFIED_CAMERA_ID)
            FrameRateCalibrations.forTarget(QUALIFIED_CAMERA_ID, 100) != null &&
                    characteristics.availableSessionKeys.orEmpty()
                        .any { key -> key.name == DYNAMIC_FPS_KEY_NAME }
        }.getOrDefault(false)
    }

    /**
     * Automatic selection only on the phone the calibration was measured on,
     * and only for the proven strategy. Any other device, including other
     * Qualcomm phones and the Pixel 8, falls back to the public backend.
     */
    override fun isDefaultForThisDevice(manager: CameraManager): Boolean =
        mayBeAutomaticDefault(exactRangeStrategy, Build.DEVICE) && isAvailable(manager)

    override fun preferredCameraId(manager: CameraManager): String? =
        QUALIFIED_CAMERA_ID.takeIf { isAvailable(manager) }

    override fun selectableFrameRates(
        cameraId: String,
        characteristics: CameraCharacteristics
    ): List<Int> {
        val publicRates = PublicCamera2Backend.selectableFrameRates(cameraId, characteristics)
        return (curatedFrameRates + publicRates)
            .filter { fps -> supportsTarget(cameraId, characteristics, fps) }
            .distinct()
            .sorted()
    }

    override fun defaultFrameRate(
        cameraId: String,
        characteristics: CameraCharacteristics
    ): Int? = 100.takeIf { supportsTarget(cameraId, characteristics, it) }
        ?: PublicCamera2Backend.defaultFrameRate(cameraId, characteristics)

    private fun supportsTarget(
        cameraId: String,
        characteristics: CameraCharacteristics,
        fps: Int
    ): Boolean = PublicCamera2Backend.supportsTarget(characteristics, fps) ||
            FrameRateCalibrations.forTarget(cameraId, fps) != null

    override fun selectableResolutions(
        cameraId: String,
        characteristics: CameraCharacteristics,
        fps: Int
    ): List<CaptureResolution> = if (
        PublicCamera2Backend.supportsTarget(characteristics, fps)
    ) {
        PublicCamera2Backend.selectableResolutions(cameraId, characteristics, fps)
    } else {
        // Calibrated unadvertised cadence: legal only inside an advertised
        // containing range for that size.
        resolutionsWithContainingRange(characteristics, fps)
    }

    /** Advertised high-speed sizes having any advertised range that contains [fps]. */
    private fun resolutionsWithContainingRange(
        characteristics: CameraCharacteristics,
        fps: Int
    ): List<CaptureResolution> {
        val map = characteristics.get(
            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
        ) ?: return emptyList()
        return map.highSpeedVideoSizes
            .filter { size ->
                map.getHighSpeedVideoFpsRangesFor(size).any { range ->
                    range.lower <= fps && range.upper >= fps
                }
            }
            .map(CaptureResolution::from)
            .distinct()
            .sortedWith(CaptureResolution.LARGEST_FIRST)
    }

    override fun cadenceFor(
        cameraId: String,
        characteristics: CameraCharacteristics,
        fps: Int
    ): CadenceDescription {
        if (PublicCamera2Backend.supportsTarget(characteristics, fps)) {
            return PublicCamera2Backend.cadenceFor(cameraId, characteristics, fps)
        }
        val calibration = requireNotNull(FrameRateCalibrations.forTarget(cameraId, fps)) {
            "Camera $cameraId has no qualified $fps FPS calibration"
        }
        return CadenceDescription(
            requestedFps = fps,
            effectiveFps = calibration.effectiveFps(fps),
            guarantee = if (calibration.isMathematicallyExact(fps)) {
                CadenceGuarantee.QUALIFIED_SENSOR_EXACT
            } else {
                CadenceGuarantee.QUALIFIED_LINE_QUANTIZED
            }
        )
    }

    override fun createHighSpeedPlan(
        cameraId: String,
        characteristics: CameraCharacteristics,
        resolution: CaptureResolution,
        fps: Int,
        extras: ExperimentExtras
    ): HighSpeedCapturePlan {
        if (PublicCamera2Backend.supportsTarget(characteristics, fps)) {
            val publicPlan = runCatching {
                PublicCamera2Backend.createHighSpeedPlan(
                    cameraId,
                    characteristics,
                    resolution,
                    fps,
                    extras
                )
            }.getOrNull()
            if (publicPlan != null) return publicPlan
        }

        val calibration = requireNotNull(FrameRateCalibrations.forTarget(cameraId, fps)) {
            "Camera $cameraId has no qualified $fps FPS calibration"
        }
        val map = requireNotNull(
            characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        ) { "Camera $cameraId has no stream configuration map" }
        val targetSize = resolution.toSize()
        require(targetSize in map.highSpeedVideoSizes) {
            "Camera $cameraId does not advertise $targetSize for high speed"
        }
        val containingRange = map.getHighSpeedVideoFpsRangesFor(targetSize)
            .filter { range -> range.lower <= fps && range.upper >= fps }
            .minWithOrNull(
                compareBy<Range<Int>> { range -> range.upper - range.lower }
                    .thenByDescending { range -> range.lower }
            )
            ?: error("Camera $cameraId has no high-speed range containing $fps FPS")

        // Qualified defaults: dynamic-FPS stepping off (flag 0), calibrated
        // frame-duration override on. Extras exist only for lab experiments.
        val dynamicFpsFlag = extras.float(EXTRA_DYNAMIC_FPS_FLAG, 0.0f)
        val useFrameDurationOverride = extras.boolean(EXTRA_VENDOR_FRAME_OVERRIDE, true)
        // The calibrated value is the default; an explicit extra replaces it
        // for lab sweeps of the override itself.
        val vendorFrameDurationNs = extras.long(
            EXTRA_VENDOR_FRAME_DURATION_NS,
            calibration.vendorFrameDurationNs(fps)
        )
        val generatedExactFps = extras.int(EXTRA_EXACT_FPS_RANGE, 0).takeIf { it > 0 } ?: fps
        val exactRange = Range(fps, fps)
        val state = VendorState(
            dynamicFpsFlag = dynamicFpsFlag,
            useFrameDurationOverride = useFrameDurationOverride,
            vendorFrameDurationNs = vendorFrameDurationNs,
            forcedSensorMode = extras.int(EXTRA_FORCE_SENSOR_MODE, -1),
            generatedRequestExactRange = when (exactRangeStrategy) {
                QualcommExactRangeStrategy.GENERATED_REQUEST_HIDDEN ->
                    Range(generatedExactFps, generatedExactFps)
                else -> null
            }
        )
        return HighSpeedCapturePlan(
            requestFpsRange = containingRange,
            sessionFpsRange = when (exactRangeStrategy) {
                QualcommExactRangeStrategy.SESSION_PARAMETER -> exactRange
                else -> containingRange
            },
            effectiveFps = calibration.effectiveFps(fps),
            nominalFrameDurationNs = vendorFrameDurationNs,
            detail = "sensorLines=${calibration.sensorLineCount(fps)}, " +
                    "dynamicFlag=$dynamicFpsFlag, " +
                    "vendorFrameOverride=$useFrameDurationOverride, " +
                    "vendorFrameDurationNs=$vendorFrameDurationNs, " +
                    "forcedSensorMode=${state.forcedSensorMode}, " +
                    "generatedExactRange=${state.generatedRequestExactRange}",
            backendState = state
        )
    }

    override fun applyRequestSettings(
        builder: CaptureRequest.Builder,
        characteristics: CameraCharacteristics,
        plan: HighSpeedCapturePlan
    ) {
        val state = plan.backendState as? VendorState ?: return

        @Suppress("UNCHECKED_CAST")
        val dynamicFpsKey = requireNotNull(
            characteristics.availableSessionKeys.orEmpty()
                .firstOrNull { key -> key.name == DYNAMIC_FPS_KEY_NAME }
                    as? CaptureRequest.Key<FloatArray>
        ) { "Camera does not expose the dynamic-FPS session key" }
        builder.set(dynamicFpsKey, floatArrayOf(state.dynamicFpsFlag))

        if (state.useFrameDurationOverride) {
            val disableFpsLimitsKey = CaptureRequest.Key(
                DISABLE_FPS_LIMITS_KEY_NAME,
                ByteArray::class.java
            )
            val overrideSensorFrameDurationKey = CaptureRequest.Key(
                OVERRIDE_SENSOR_FRAME_DURATION_KEY_NAME,
                LongArray::class.java
            )
            builder.set(disableFpsLimitsKey, byteArrayOf(1))
            builder.set(
                overrideSensorFrameDurationKey,
                longArrayOf(state.vendorFrameDurationNs)
            )
        }
        if (state.forcedSensorMode >= 0) {
            builder.set(
                CaptureRequest.Key(FORCE_SENSOR_MODE_KEY_NAME, ByteArray::class.java),
                byteArrayOf(state.forcedSensorMode.toByte())
            )
        }
    }

    override fun finalizeGeneratedRequests(
        session: CameraConstrainedHighSpeedCaptureSession,
        requests: List<CaptureRequest>,
        plan: HighSpeedCapturePlan
    ) {
        val exactRange = (plan.backendState as? VendorState)?.generatedRequestExactRange
            ?: return
        requests.forEach { request ->
            overwriteCaptureRequestFpsRange(request, exactRange)
            check(request.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE) == exactRange) {
                "Exact FPS range mutation did not persist"
            }
        }
        Log.d(TAG, "> Rewrote validated high-speed request list to exact range $exactRange")
    }

    override fun captureResultState(result: TotalCaptureResult): String {
        val currentModeKey = CaptureResult.Key(CURRENT_MODE_KEY_NAME, IntArray::class.java)
        val targetFpsKey = CaptureResult.Key(TARGET_FPS_KEY_NAME, IntArray::class.java)
        val dynamicFpsKey = CaptureResult.Key(
            SENSOR_DYNAMIC_FPS_KEY_NAME,
            FloatArray::class.java
        )
        val modeSwitchKey = CaptureResult.Key(DYNAMIC_MODE_SWITCH_KEY_NAME, IntArray::class.java)
        return "sensorMode=${result.get(currentModeKey)?.contentToString()}, " +
                "targetFps=${result.get(targetFpsKey)?.contentToString()}, " +
                "sensorDynamicFps=${result.get(dynamicFpsKey)?.contentToString()}, " +
                "dynamicModeSwitch=${result.get(modeSwitchKey)?.contentToString()}"
    }

    /**
     * The one hidden-API access in the project. The framework validates and
     * marks the generated constrained-high-speed requests; only afterwards is
     * the AE range rewritten to the unadvertised exact target. Do not replace
     * this with JNI reflection: non-SDK enforcement applies to JNI as well.
     */
    private fun overwriteCaptureRequestFpsRange(
        request: CaptureRequest,
        exactRange: Range<Int>
    ) {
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
        setMethod.invoke(
            nativeSettings,
            CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
            exactRange
        )
    }
}
