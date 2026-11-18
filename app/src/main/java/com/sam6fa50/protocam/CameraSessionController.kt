package com.sam6fa50.protocam

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.HardwareBuffer
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Surface
import com.sam6fa50.protocam.experimental.nativecapture.NativeTimingReader
import com.sam6fa50.protocam.gpu.GlTransformPipeline
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Camera device and capture-session lifecycle for one [CaptureConfig].
 *
 * Threading: every public method and every Camera2 state callback runs on
 * the main thread. Capture-result callbacks run on [imageHandler]; encoder
 * callbacks run on [encoderHandler]; the GPU stage owns its own thread.
 *
 * Close order: capture session -> camera device -> (after `onClosed`)
 * GPU pipeline -> recorder -> preview surface -> readers. See
 * [SessionResources].
 *
 * Bounded waits: opening, session configuration, first results, and closing
 * each have a watchdog, so a stalled HAL produces a status message and a
 * failed observation instead of a wedged UI or a leaked device.
 *
 * `CameraManager.openCamera`, `CameraCaptureSession.close`, and
 * `CameraDevice.close` are synchronous binder calls that block for as long
 * as the camera service is stuck (measured: about 70 s after logical camera
 * 0 fails to stream on the qualified lab phone). They therefore run on a dedicated
 * control thread, in order, and never on the main thread.
 */
internal class CameraSessionController(
    private val context: Context,
    private val manager: CameraManager,
    private val imageHandler: Handler,
    private val encoderHandler: Handler,
    private val qualificationStore: CaptureQualificationStore,
    private val listener: Listener
) {
    interface Listener {
        fun previewTexture(): SurfaceTexture?
        fun hasCameraPermission(): Boolean

        /** The GPU stage was created (non-null) or destroyed (null). */
        fun onPipelineChanged(pipeline: GlTransformPipeline?)
        fun onCameraStatus(message: String)
        fun onCaptureReady(config: CaptureConfig)
        fun onCaptureStopped()
        /** Latest one-window cadence and the session's total inferred missing slots. */
        fun onMeasuredCadence(fps: Double, missingSlots: Long)
        fun onModeFailed(config: CaptureConfig, reason: String, state: CaptureQualification)
        fun onRecordingStarted()
        fun onRecordingFinished(uri: Uri?)
        fun onRecorderError(message: String)
    }

    companion object {
        private const val TAG = "ProtoCam"
        private const val OPEN_WATCHDOG_MS = 5_000L
        private const val CONFIGURE_WATCHDOG_MS = 5_000L
        private const val RESULT_WATCHDOG_MS = 3_000L
        private const val CLOSE_WATCHDOG_MS = 5_000L
        private const val PROGRESS_INTERVAL_MS = 10_000L
        private const val STARTUP_FAILURE_LIMIT = 30L
        private const val REQUEST_EXPOSURE_NS = 4_000_000L
        private const val REQUEST_ISO = 200
    }

    private enum class CameraState { CLOSED, OPENING, OPEN, CLOSING }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor: Executor = context.mainExecutor
    private val controlThread = HandlerThread("ProtoCam-CameraCtl").apply { start() }
    private val controlHandler = Handler(controlThread.looper)

    /** Devices given up on by the close watchdog; their late callbacks are ignored. */
    private val abandonedDevices = HashSet<CameraDevice>()

    /**
     * Set when an open failed because the camera service was unavailable or
     * still re-enumerating after a restart. The reopen is then driven by the
     * service announcing the camera again: event-driven, so it cannot spin.
     */
    private var awaitingAvailability = false

    private val availabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            if (awaitingAvailability && cameraWanted && state == CameraState.CLOSED &&
                cameraId == config?.cameraId
            ) {
                awaitingAvailability = false
                Log.d(TAG, "> Camera $cameraId is available again; reopening")
                openIfWanted()
            }
        }
    }

    init {
        manager.registerAvailabilityCallback(mainExecutor, availabilityCallback)
    }

    var config: CaptureConfig? = null
        private set

    private var state = CameraState.CLOSED
    private var cameraWanted = false
    private var reopenAfterClose = false
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null

    // Per-session resources. Tokens scope delayed work to one session/open.
    private val resources = SessionResources { message -> Log.d(TAG, message) }
    private var sessionToken = Any()
    private var deviceToken = Any()
    private var sessionGeneration = 0
    private var sessionConfig: CaptureConfig? = null
    private var videoRecorder: VideoRecorder? = null
    private var measurement: CaptureMeasurement? = null
    private var modeFailureReported = false
    private var qualificationEmitted = false
    private var captureReady = false
    private val deferredPreviewTextures = ArrayList<SurfaceTexture>()

    /** The GPU transform stage of the running session, if any. */
    var gpuPipeline: GlTransformPipeline? = null
        private set

    val isRecorderAvailable: Boolean
        get() = videoRecorder != null && captureReady

    // ---------------------------------------------------------------- public

    fun setWanted(wanted: Boolean) {
        cameraWanted = wanted
        if (wanted) {
            openIfWanted()
        } else {
            reopenAfterClose = false
            close()
        }
    }

    /** Applies a new configuration, restarting capture if needed. */
    fun applyConfig(newConfig: CaptureConfig) {
        config = newConfig
        awaitingAvailability = false
        Log.d(TAG, "> Applying capture config: ${newConfig.modeTag()}")
        reopenAfterClose = cameraWanted
        close()
        if (state == CameraState.CLOSED) {
            reopenAfterClose = false
            openIfWanted()
        }
    }

    /** Call when the preview SurfaceTexture becomes available. */
    fun onPreviewAvailable() = openIfWanted()

    /**
     * Call from `onSurfaceTextureDestroyed`, returning false there. The
     * texture is released here only after nothing is producing into it.
     */
    fun onPreviewDestroyed(texture: SurfaceTexture) {
        gpuPipeline?.setPreviewTarget(null, 0, 0, Affine2.IDENTITY)
        if (config != null) close()
        if (state == CameraState.CLOSED) {
            texture.release()
        } else {
            deferredPreviewTextures += texture
        }
    }

    fun startRecording(orientationHintDegrees: Int): Boolean {
        val recorder = videoRecorder ?: return false
        val cfg = sessionConfig ?: return false
        recorder.startRecording(orientationHintDegrees, cfg.fileTag())
        return true
    }

    fun stopRecording() {
        videoRecorder?.stopRecording()
    }

    /** Final teardown for `onDestroy`; safe to call in any state. */
    fun release() {
        cameraWanted = false
        reopenAfterClose = false
        close()
        // The activity is going away: free buffer queues even if the
        // asynchronous onClosed() has not arrived yet.
        if (state != CameraState.CLOSED) {
            Log.w(TAG, "> Releasing session resources before camera close completed")
        }
        releaseSessionResources()
        manager.unregisterAvailabilityCallback(availabilityCallback)
        mainHandler.removeCallbacksAndMessages(null)
        // Let queued close calls finish, then stop the control thread.
        controlThread.quitSafely()
    }

    // -------------------------------------------------------------- open/close

    /** Main thread only. */
    fun openIfWanted() {
        val cfg = config ?: return
        if (!cameraWanted || !listener.hasCameraPermission()) return
        if (listener.previewTexture() == null) return

        when (state) {
            CameraState.OPEN, CameraState.OPENING -> return
            CameraState.CLOSING -> {
                // Android may finish closing after the activity has restarted.
                reopenAfterClose = true
                return
            }
            CameraState.CLOSED -> Unit
        }

        state = CameraState.OPENING
        deviceToken = Any()
        val token = deviceToken
        val cameraId = cfg.cameraId
        controlHandler.post {
            val failure: Pair<String, Exception>? = try {
                manager.openCamera(cameraId, mainExecutor, cameraStateCallback)
                Log.d(TAG, "> Requested camera $cameraId open")
                null
            } catch (e: CameraAccessException) {
                "Camera open failed" to e
            } catch (e: SecurityException) {
                "Camera permission/access rejected" to e
            } catch (e: IllegalArgumentException) {
                "Invalid camera ID" to e
            }
            if (failure != null) {
                mainHandler.post {
                    if (state == CameraState.OPENING && deviceToken === token) {
                        openFailed(failure.first, failure.second)
                    }
                }
            }
        }
        mainHandler.postDelayed({
            if (state == CameraState.OPENING) {
                // openCamera cannot be cancelled. Report it and stay in
                // OPENING: a late callback is still handled (and the device
                // closed if it is no longer wanted).
                Log.e(
                    TAG,
                    "> Camera $cameraId open has not completed after " +
                            "$OPEN_WATCHDOG_MS ms; camera service may be stalled"
                )
                listener.onCameraStatus("Camera $cameraId is not responding")
            }
        }, token, OPEN_WATCHDOG_MS)
    }

    private fun openFailed(message: String, error: Exception) {
        state = CameraState.CLOSED
        mainHandler.removeCallbacksAndMessages(deviceToken)
        Log.e(TAG, "> $message", error)
        if (cameraWanted && error !is SecurityException) {
            // The service is down or has not re-enumerated this camera yet.
            // Wait for it to announce the camera rather than polling.
            awaitingAvailability = true
            listener.onCameraStatus("Camera service unavailable; waiting for it to return")
        } else {
            listener.onCameraStatus(message)
        }
    }

    /** Never call CameraDevice.close on the main thread; it can block. */
    private fun closeDeviceAsync(camera: CameraDevice) {
        controlHandler.post {
            try {
                camera.close()
            } catch (e: Exception) {
                Log.w(TAG, "> Camera ${camera.id} close failed", e)
            }
        }
    }

    private val cameraStateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (state != CameraState.OPENING) {
                Log.w(TAG, "> Unexpected camera-open callback; closing device")
                closeDeviceAsync(camera)
                return
            }
            mainHandler.removeCallbacksAndMessages(deviceToken)
            cameraDevice = camera
            state = CameraState.OPEN
            awaitingAvailability = false

            val cfg = config
            if (!cameraWanted || cfg == null) {
                close()
                return
            }
            if (camera.id != cfg.cameraId) {
                // The selection changed while this open was in flight.
                Log.d(TAG, "> Camera ${camera.id} opened after selection changed; reopening")
                reopenAfterClose = true
                close()
                return
            }

            if (listener.previewTexture() == null) {
                // The preview went away while opening; reopen when it returns.
                close()
                return
            }

            Log.d(TAG, "> Camera ${camera.id}: Opened")

            try {
                configureSession(camera, cfg)
            } catch (e: Exception) {
                // Setup errors (encoder, GPU, illegal size) are not evidence
                // about the camera mode itself.
                Log.e(TAG, "> Unable to configure camera session", e)
                failMode(
                    cfg,
                    "session setup threw ${e.javaClass.simpleName}: ${e.message}",
                    blameMode = false
                )
            }
        }

        override fun onDisconnected(camera: CameraDevice) {
            Log.w(TAG, "> Camera ${camera.id}: Disconnected")
            if (camera in abandonedDevices) return
            listener.onCameraStatus("Camera disconnected")
            handleDeviceFailure(camera)
        }

        override fun onError(camera: CameraDevice, error: Int) {
            Log.e(TAG, "> Camera ${camera.id}: Error $error")
            if (camera in abandonedDevices) return
            listener.onCameraStatus("Camera error $error")
            handleDeviceFailure(camera)
        }

        override fun onClosed(camera: CameraDevice) {
            Log.d(TAG, "> Camera ${camera.id}: Closed")
            if (abandonedDevices.remove(camera)) {
                Log.d(TAG, "> Camera ${camera.id}: late close of an abandoned device")
                return
            }
            if (cameraDevice !== camera) return
            finishClose()
        }
    }

    private fun handleDeviceFailure(camera: CameraDevice) {
        if (cameraDevice != null && cameraDevice !== camera) {
            closeDeviceAsync(camera)
            return
        }
        mainHandler.removeCallbacksAndMessages(deviceToken)
        // onError/onDisconnected can arrive without a preceding onOpened.
        cameraDevice = camera
        if (state != CameraState.CLOSING) {
            state = CameraState.OPEN
        }
        // Never loop on hardware that repeatedly errors.
        reopenAfterClose = false
        close()
    }

    /**
     * Requests shutdown; the transition to CLOSED happens in `onClosed` (or
     * the close watchdog). If still OPENING, the eventual open callback
     * closes the camera when it is no longer wanted.
     */
    fun close() {
        mainHandler.removeCallbacksAndMessages(sessionToken)
        imageHandler.removeCallbacksAndMessages(sessionToken)
        val session = captureSession
        captureSession = null

        when (state) {
            CameraState.OPEN -> {
                val device = cameraDevice
                if (device == null) {
                    closeSessionAsync(session)
                    state = CameraState.CLOSED
                    releaseSessionResources()
                } else {
                    state = CameraState.CLOSING
                    deviceToken = Any()
                    mainHandler.postDelayed({
                        if (state == CameraState.CLOSING && cameraDevice === device) {
                            // The blocked close stays queued on the control
                            // thread; the UI and a later open are not held up
                            // by it beyond the open watchdog's report.
                            Log.e(
                                TAG,
                                "> Camera ${device.id} did not report closed within " +
                                        "$CLOSE_WATCHDOG_MS ms; forcing local cleanup"
                            )
                            listener.onCameraStatus("Camera ${device.id} is not responding")
                            abandonedDevices += device
                            finishClose()
                        }
                    }, deviceToken, CLOSE_WATCHDOG_MS)
                    // Order matters: session first, then device, same thread.
                    controlHandler.post {
                        closeSessionBlocking(session)
                        try {
                            device.close()
                        } catch (e: Exception) {
                            Log.w(TAG, "> Camera ${device.id} close failed", e)
                        }
                    }
                }
            }
            CameraState.OPENING -> closeSessionAsync(session)
            CameraState.CLOSING -> closeSessionAsync(session)
            CameraState.CLOSED -> {
                closeSessionAsync(session)
                releaseSessionResources()
            }
        }
    }

    private fun closeSessionAsync(session: CameraCaptureSession?) {
        if (session != null) controlHandler.post { closeSessionBlocking(session) }
    }

    private fun closeSessionBlocking(session: CameraCaptureSession?) {
        try {
            session?.close()
        } catch (e: Exception) {
            Log.w(TAG, "> Capture session close failed", e)
        }
    }

    private fun finishClose() {
        mainHandler.removeCallbacksAndMessages(deviceToken)
        cameraDevice = null
        captureSession = null
        releaseSessionResources()
        state = CameraState.CLOSED
        val shouldReopen = cameraWanted && reopenAfterClose
        reopenAfterClose = false
        if (shouldReopen) openIfWanted()
    }

    private fun releaseSessionResources() {
        if (measurement != null && !qualificationEmitted) emitQualification("end")
        measurement = null
        sessionConfig = null
        val hadPipeline = gpuPipeline != null
        val hadCapture = captureReady
        resources.releaseAll()
        videoRecorder = null
        gpuPipeline = null
        captureReady = false
        if (hadPipeline) listener.onPipelineChanged(null)
        if (hadCapture) listener.onCaptureStopped()
        deferredPreviewTextures.forEach(SurfaceTexture::release)
        deferredPreviewTextures.clear()
    }

    // ---------------------------------------------------------------- session

    private fun configureSession(camera: CameraDevice, cfg: CaptureConfig) {
        sessionGeneration++
        sessionToken = Any()
        sessionConfig = cfg
        modeFailureReported = false
        qualificationEmitted = false
        captureReady = false
        configureHighSpeedSession(camera, cfg, cfg.requestedFps)
    }

    /**
     * Configures a constrained-high-speed session. The request sequence is
     * the qualified one: session parameters from a TEMPLATE_RECORD request
     * carrying the plan's session range and backend settings, then a
     * framework-generated high-speed request list that the backend may
     * finalize, submitted as a repeating burst.
     */
    private fun configureHighSpeedSession(camera: CameraDevice, cfg: CaptureConfig, fps: Int) {
        val characteristics = manager.getCameraCharacteristics(camera.id)
        val plan = cfg.backend.createHighSpeedPlan(
            camera.id,
            characteristics,
            cfg.sourceResolution,
            fps,
            cfg.extras
        )
        Log.d(
            TAG,
            ("> Frame-rate plan: ${cfg.modeTag()}, effectiveExact=%.6f, " +
                    "nominalDurationNs=%d, requestRange=%s, sessionRange=%s, %s").format(
                plan.effectiveFps,
                plan.nominalFrameDurationNs,
                plan.requestFpsRange,
                plan.sessionFpsRange,
                plan.detail
            )
        )

        val source = cfg.sourceResolution
        val previewTexture = requireNotNull(listener.previewTexture()) {
            "High-speed preview SurfaceTexture is unavailable"
        }
        val options = cfg.options
        val sessionOutputs: List<Surface>
        val requestTargets: List<Surface>
        if (cfg.usesGpu) {
            // camera -> GPU SurfaceTexture -> encoder (output size) + preview
            val recorder = createVideoRecorder(cfg.output.resolution, fps, plan.effectiveFps)
            val pipeline = GlTransformPipeline(
                source = source,
                output = cfg.output,
                encoderSurface = recorder.inputSurface,
                fps = fps,
                effectiveFps = plan.effectiveFps,
                listener = gpuListener
            )
            gpuPipeline = pipeline
            resources.register(ReleaseStage.GPU_PIPELINE, "gpu-pipeline") { pipeline.release() }
            listener.onPipelineChanged(pipeline)
            sessionOutputs = listOf(pipeline.inputSurface)
            requestTargets = sessionOutputs
        } else {
            // camera -> codec directly: the lowest-overhead path.
            previewTexture.setDefaultBufferSize(source.width, source.height)
            val preview = Surface(previewTexture)
            resources.register(ReleaseStage.PREVIEW_SURFACE, "preview-surface") {
                preview.release()
            }
            val sink = when {
                options.nativeReader -> createNativeTimingReader(source, fps)
                options.privateReader -> createPrivateTimingReader(source, fps)
                else -> createVideoRecorder(source, fps, plan.effectiveFps).inputSurface
            }
            val includePreviewTarget = !options.nativeReader && !options.privateReader
            sessionOutputs = buildList {
                if (includePreviewTarget) add(preview)
                add(sink)
            }
            requestTargets = buildList {
                add(sink)
                if (includePreviewTarget) add(preview)
            }
        }

        val generation = sessionGeneration
        val token = sessionToken
        val configuration = SessionConfiguration(
            SessionConfiguration.SESSION_HIGH_SPEED,
            sessionOutputs.map(::OutputConfiguration),
            mainExecutor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (
                        state != CameraState.OPEN ||
                        cameraDevice !== camera ||
                        generation != sessionGeneration ||
                        !cameraWanted
                    ) {
                        session.close()
                        return
                    }
                    mainHandler.removeCallbacksAndMessages(token)

                    val highSpeedSession =
                        session as? CameraConstrainedHighSpeedCaptureSession
                    if (highSpeedSession == null) {
                        Log.e(TAG, "> Framework returned a non-high-speed session")
                        session.close()
                        failMode(cfg, "framework returned a non-high-speed session")
                        return
                    }

                    captureSession = highSpeedSession
                    Log.d(
                        TAG,
                        "> Constrained-high-speed session configured: ${cfg.modeTag()}, " +
                                "requestRange=${plan.requestFpsRange}, " +
                                "sessionRange=${plan.sessionFpsRange}"
                    )
                    try {
                        startHighSpeedCapture(
                            camera,
                            highSpeedSession,
                            requestTargets,
                            fps,
                            characteristics,
                            plan,
                            cfg
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "> High-speed capture setup failed", e)
                        failMode(
                            cfg,
                            "capture setup threw ${e.javaClass.simpleName}: ${e.message}",
                            blameMode = false
                        )
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.e(TAG, "> Constrained-high-speed session configuration failed")
                    session.close()
                    if (cameraDevice === camera && generation == sessionGeneration) {
                        failMode(cfg, "session configuration failed")
                    }
                }
            }
        )

        val startupRequest = camera.createCaptureRequest(
            CameraDevice.TEMPLATE_RECORD
        ).apply {
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, plan.sessionFpsRange)
            if (options.manualAe) applyManualExposure(plan)
            if (options.minimalRealtimeControls) applyMinimalRealtimeControls()
            cfg.backend.applyRequestSettings(this, characteristics, plan)
        }.build()
        configuration.setSessionParameters(startupRequest)
        mainHandler.postDelayed({
            if (generation == sessionGeneration && captureSession == null &&
                cameraDevice === camera
            ) {
                failMode(cfg, "session not configured within $CONFIGURE_WATCHDOG_MS ms")
            }
        }, token, CONFIGURE_WATCHDOG_MS)
        camera.createCaptureSession(configuration)
    }

    private fun startHighSpeedCapture(
        camera: CameraDevice,
        session: CameraConstrainedHighSpeedCaptureSession,
        requestTargets: List<Surface>,
        fps: Int,
        characteristics: CameraCharacteristics,
        plan: HighSpeedCapturePlan,
        cfg: CaptureConfig
    ) {
        val options = cfg.options
        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            requestTargets.forEach(::addTarget)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, plan.requestFpsRange)
            if (options.manualAe) applyManualExposure(plan)
            if (options.minimalRealtimeControls) applyMinimalRealtimeControls()
            if (options.aeLock) {
                set(CaptureRequest.CONTROL_AE_LOCK, true)
            }
            options.aeCompensationSteps?.let { steps ->
                val range = characteristics.get(
                    CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE
                )
                val clamped = range?.clamp(steps) ?: steps
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clamped)
                Log.w(TAG, "> Experiment: AE compensation $clamped steps (range=$range)")
            }
            if (options.antibandingOff) {
                set(
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_OFF
                )
            }
            cfg.backend.applyRequestSettings(this, characteristics, plan)
        }.build()
        if (options.cpuKeepAliveThreads > 0) startCpuKeepAlive(options.cpuKeepAliveThreads)
        val generatedRequestList = session.createHighSpeedRequestList(request)
        cfg.backend.finalizeGeneratedRequests(session, generatedRequestList, plan)
        val requestList = if (options.requestBatchSize > 0) {
            List(options.requestBatchSize) { generatedRequestList[it % generatedRequestList.size] }
        } else {
            generatedRequestList
        }
        val keepCallback = options.keepResultCallback || options.qualifySeconds > 0
        Log.d(
            TAG,
            "> Requested constrained high speed: ${cfg.modeTag()}, " +
                    "requestRange=${plan.requestFpsRange}, sessionRange=${plan.sessionFpsRange}, " +
                    "manualAe=${options.manualAe}, " +
                    "minimalRealtimeControls=${options.minimalRealtimeControls}, " +
                    "generatedBatch=${generatedRequestList.size}, " +
                    "requestBatch=${requestList.size}, keepResultCallback=$keepCallback, " +
                    "targets=${requestTargets.size}, ${plan.detail}"
        )

        val identity = cfg.identity
        val sessionMeasurement = CaptureMeasurement(cfg, plan, fps)
        measurement = sessionMeasurement
        val generation = sessionGeneration
        val token = sessionToken

        val callback = object : CameraCaptureSession.CaptureCallback() {
            private var smokeMarked = false

            override fun onCaptureCompleted(
                captureSession: CameraCaptureSession,
                captureRequest: CaptureRequest,
                result: TotalCaptureResult
            ) {
                val atPlannedCadence = sessionMeasurement.onResult(result)
                if (atPlannedCadence && !smokeMarked && !cfg.usesGpu &&
                    sessionMeasurement.captureFailures.get() == 0L &&
                    sessionMeasurement.bufferLost.get() == 0L
                ) {
                    smokeMarked = true
                    val summary = sessionMeasurement.sensorSummary()
                    qualificationStore.markSmokeWorking(
                        identity,
                        durationMs = sessionMeasurement.elapsedMs,
                        intervals = summary.intervals
                    )
                }
                if (atPlannedCadence && gpuPipeline == null && videoRecorder == null) {
                    // Reader-only diagnostics have no encoder cadence to show.
                    val measured = sessionMeasurement.lastWindowFps
                    val missing = sessionMeasurement.sensorSummary().missingSlots
                    mainHandler.post { listener.onMeasuredCadence(measured, missing) }
                }
            }

            override fun onCaptureFailed(
                captureSession: CameraCaptureSession,
                captureRequest: CaptureRequest,
                failure: CaptureFailure
            ) = sessionMeasurement.onFailure(failure)

            override fun onCaptureBufferLost(
                session: CameraCaptureSession,
                request: CaptureRequest,
                target: Surface,
                frameNumber: Long
            ) = sessionMeasurement.onBufferLost(frameNumber)
        }

        val sequenceId = session.setRepeatingBurst(requestList, callback, imageHandler)
        Log.d(TAG, "> Submitted high-speed repeating burst: sequence=$sequenceId")

        // Watchdog: advertised metadata is not evidence. No results, or a
        // stream of capture failures, makes this a failed observation.
        mainHandler.postDelayed({
            if (generation != sessionGeneration || captureSession !== session) {
                return@postDelayed
            }
            val results = sessionMeasurement.resultCount.get()
            val failures = sessionMeasurement.captureFailures.get() +
                    sessionMeasurement.bufferLost.get()
            when {
                results == 0L -> failMode(
                    cfg,
                    "no capture results within $RESULT_WATCHDOG_MS ms " +
                            "(captureFailures=${sessionMeasurement.captureFailures.get()}, " +
                            "bufferLost=${sessionMeasurement.bufferLost.get()})"
                )
                failures >= STARTUP_FAILURE_LIMIT -> failMode(
                    cfg,
                    "persistent capture failures: results=$results, " +
                            "captureFailures=${sessionMeasurement.captureFailures.get()}, " +
                            "bufferLost=${sessionMeasurement.bufferLost.get()}"
                )
                !sessionMeasurement.smokeWindowSeen -> {
                    // Frames arrive, but not at the cadence the plan promised
                    // (for example a HAL that halves a preview-only stream).
                    // Say so; never let the plan's label stand in for it.
                    val measured = sessionMeasurement.lastWindowFps
                    Log.w(
                        TAG,
                        "> Cadence mismatch: measured=${"%.3f".format(measured)}, " +
                                "planned=${"%.3f".format(plan.effectiveFps)}, ${cfg.modeTag(measured)}"
                    )
                    listener.onCameraStatus(
                        "Cadence mismatch: ${"%.1f".format(measured)} FPS delivered, " +
                                "${"%.1f".format(plan.effectiveFps)} planned"
                    )
                }
            }
        }, token, RESULT_WATCHDOG_MS)

        if (!keepCallback) {
            // The qualified product sequence drops the 100 Hz result callback
            // once startup is verified; the encoder keeps measuring cadence.
            imageHandler.postDelayed({
                if (captureSession === session && cameraDevice === camera && cameraWanted) {
                    try {
                        val encoderOnlySequence = session.setRepeatingBurst(
                            requestList,
                            null,
                            null
                        )
                        sessionMeasurement.resultCallbackDetachedAtMs =
                            sessionMeasurement.elapsedMs
                        Log.d(
                            TAG,
                            "> Continued capture without per-frame result callback: " +
                                    "sequence=$encoderOnlySequence"
                        )
                    } catch (e: CameraAccessException) {
                        Log.e(TAG, "> Unable to detach timing result callback", e)
                    } catch (e: IllegalStateException) {
                        Log.d(TAG, "> Session closed before callback detach: ${e.message}")
                    }
                }
            }, token, RESULT_WATCHDOG_MS)
        }

        scheduleProgress(generation, token)
        if (options.qualifySeconds > 0) {
            mainHandler.postDelayed({
                if (generation == sessionGeneration && measurement === sessionMeasurement) {
                    emitQualification("result")
                }
            }, token, options.qualifySeconds * 1_000L)
        }
    }

    private fun scheduleProgress(generation: Int, token: Any) {
        mainHandler.postDelayed({
            if (generation == sessionGeneration && measurement != null) {
                emitQualification("progress")
                scheduleProgress(generation, token)
            }
        }, token, PROGRESS_INTERVAL_MS)
    }

    /**
     * Emits one machine-readable evidence line and, for final lines, updates
     * the qualification store. "Stream produced frames" (smoke) and "zero
     * temporal loss over a long run" are deliberately different states.
     */
    private fun emitQualification(kind: String) {
        val cfg = sessionConfig ?: return
        val sessionMeasurement = measurement ?: return
        val identity = cfg.identity
        val sensor = sessionMeasurement.sensorSummary()
        val encoder = videoRecorder?.encoderSummary()
        val gpu = gpuPipeline?.stats()
        val failures = sessionMeasurement.captureFailures.get() +
                sessionMeasurement.bufferLost.get() + (videoRecorder?.codecErrorCount ?: 0)
        // The same lost slot is seen at every measurement point, so take the
        // worst point rather than summing them.
        val missing = maxOf(
            sensor.missingSlots,
            encoder?.missingSlots ?: 0L,
            gpu?.input?.missingSlots ?: 0L
        )
        // Frames the sensor delivered but the GPU stage never consumed. Only
        // meaningful while the sensor callback covers the whole run.
        val gpuOnlyDrops = if (gpu != null && sessionMeasurement.resultCallbackDetachedAtMs < 0L) {
            (gpu.input.missingSlots - sensor.missingSlots).coerceAtLeast(0L).toString()
        } else {
            "n/a"
        }
        val callbackKept = sessionMeasurement.resultCallbackDetachedAtMs < 0L
        val measuredFps = encoder?.meanFps?.takeIf { it > 0.0 } ?: sensor.meanFps
        var verdict = "n/a"
        if (kind != "progress") {
            qualificationEmitted = true
            verdict = when {
                sensor.intervals == 0L -> "no-evidence"
                // The GPU path is a different stream topology (one
                // preview-class stream); what it delivers is reported but is
                // never stored as an observation about the camera mode.
                cfg.usesGpu -> if (missing > 0L || failures > 0L) {
                    "gpu-path-loss-not-stored"
                } else {
                    "gpu-path-clean-not-stored"
                }
                missing > 0L || failures > 0L -> {
                    qualificationStore.markTemporalObservation(
                        identity,
                        sessionMeasurement.elapsedMs,
                        maxOf(sensor.intervals, encoder?.intervals ?: 0L),
                        missing,
                        failures
                    )
                    "temporal-loss"
                }
                callbackKept -> qualificationStore.markTemporalObservation(
                    identity,
                    sessionMeasurement.elapsedMs,
                    // Both measured points must cover the run.
                    minOf(sensor.intervals, encoder?.intervals ?: sensor.intervals),
                    0L,
                    0L
                ).name
                else -> "clean-but-sensor-callback-detached"
            }
        }
        Log.i(
            TAG,
            "> QUAL kind=$kind, ${cfg.modeTag(measuredFps)}, " +
                    "elapsedMs=${sessionMeasurement.elapsedMs}, " +
                    "${sessionMeasurement.compact()}, " +
                    "encoder{${encoder?.compact() ?: "none"}}, encoderGapsAtMs=${
                        encoder?.gaps?.take(12)?.map { it.sinceFirstNs / 1_000_000 } ?: "n/a"
                    }, codecErrors=${videoRecorder?.codecErrorCount ?: 0}, " +
                    "gpu{${gpu?.compact() ?: "none"}}, gpuOnlyDrops=$gpuOnlyDrops, " +
                    "worstPointMissing=$missing, " +
                    "totalFailures=$failures, verdict=$verdict, " +
                    DeviceStateProbe.snapshot(context)
        )
    }

    /**
     * Stops capture after a failure, once per session. With [blameMode] the
     * failure is stored as an observation about the camera source mode. The
     * GPU path uses a different stream topology (one preview-class stream),
     * so its failures are reported but never stored against the mode.
     */
    private fun failMode(
        cfg: CaptureConfig,
        reason: String,
        blameMode: Boolean = !cfg.usesGpu
    ) {
        if (modeFailureReported) return
        modeFailureReported = true
        qualificationEmitted = true
        val newState = if (blameMode) {
            qualificationStore.markFailed(cfg.identity, reason)
        } else {
            CaptureQualification.ADVERTISED
        }
        Log.e(
            TAG,
            "> Capture failed (stored=${if (blameMode) newState.name else "no"}): " +
                    "$reason, ${cfg.modeTag()}"
        )
        // Never retry the same mode automatically.
        reopenAfterClose = false
        close()
        listener.onModeFailed(cfg, reason, newState)
    }

    // ---------------------------------------------------------------- outputs

    private fun createVideoRecorder(
        outputResolution: CaptureResolution,
        fps: Int,
        effectiveFps: Double
    ): VideoRecorder {
        val generation = sessionGeneration
        lateinit var recorder: VideoRecorder
        recorder = VideoRecorder(
            context = context,
            outputResolution = outputResolution,
            fps = fps,
            effectiveFps = effectiveFps,
            callbackHandler = encoderHandler,
            listener = object : VideoRecorder.Listener {
                private fun onMainIfCurrent(action: () -> Unit) {
                    mainHandler.post {
                        if (generation == sessionGeneration && videoRecorder === recorder) {
                            action()
                        }
                    }
                }

                override fun onRecorderReady() = onMainIfCurrent {
                    captureReady = true
                    sessionConfig?.let(listener::onCaptureReady)
                }

                override fun onRecordingStarted() {
                    mainHandler.post { listener.onRecordingStarted() }
                }

                override fun onRecordingFinished(uri: Uri?) {
                    val cfg = sessionConfig
                    if (uri != null) {
                        imageHandler.post { verifyRecording(uri, effectiveFps, cfg) }
                    }
                    mainHandler.post { listener.onRecordingFinished(uri) }
                }

                override fun onRecorderError(message: String, error: Throwable?) {
                    mainHandler.post { listener.onRecorderError(message) }
                }

                override fun onEncoderWindow(fps: Double) = onMainIfCurrent {
                    listener.onMeasuredCadence(fps, recorder.encoderSummary().missingSlots)
                }
            }
        )
        videoRecorder = recorder
        resources.register(ReleaseStage.RECORDER, "recorder") { recorder.close() }
        return recorder
    }

    /** Reads the finalized file back; never trusts the encoder callbacks alone. */
    private fun verifyRecording(uri: Uri, effectiveFps: Double, cfg: CaptureConfig?) {
        try {
            val report = Mp4Verifier.verify(context, uri, effectiveFps)
            Log.i(
                TAG,
                "> MP4 verify: uri=$uri, ${report.compact()}, " +
                        "startsAtKeyframeAtZero=${report.startsAtKeyframeAtZero}, " +
                        (cfg?.modeTag() ?: "")
            )
            if (cfg?.output?.testPattern == true) {
                val (frameSize, probe) = Mp4Verifier.probePlaybackGeometry(context, uri)
                Log.i(
                    TAG,
                    "> MP4 playback geometry: frame=$frameSize, " +
                            (probe?.compact() ?: "no test pattern found")
                )
            }
        } catch (error: Exception) {
            Log.e(TAG, "> MP4 verification failed for $uri", error)
        }
    }

    private val gpuListener = object : GlTransformPipeline.Listener {
        override fun onPipelineError(message: String, error: Throwable?) {
            mainHandler.post {
                listener.onCameraStatus(message)
                val cfg = sessionConfig
                if (cfg != null) {
                    failMode(cfg, "GPU pipeline: $message", blameMode = false)
                } else {
                    close()
                }
            }
        }
    }

    /** Experiment only; see [ExperimentOptions.cpuKeepAliveThreads]. */
    private fun startCpuKeepAlive(threadCount: Int) {
        val running = AtomicBoolean(true)
        repeat(threadCount) { index ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_LOWEST)
                while (running.get()) Thread.onSpinWait()
            }, "ProtoCam-KeepAlive-$index").start()
        }
        resources.register(ReleaseStage.READERS, "cpu-keepalive") { running.set(false) }
        Log.w(TAG, "> Experiment: $threadCount CPU keep-alive thread(s) running")
    }

    private fun createPrivateTimingReader(source: CaptureResolution, fps: Int): Surface {
        val reader = ImageReader.Builder(source.width, source.height)
            .setImageFormat(ImageFormat.PRIVATE)
            .setMaxImages(32)
            .setUsage(
                HardwareBuffer.USAGE_VIDEO_ENCODE or
                        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE
            )
            .build()
        val meter = CadenceMeter(1e9 / fps, fps)
        reader.setOnImageAvailableListener({ available ->
            try {
                while (true) {
                    val image = available.acquireNextImage() ?: break
                    image.use {
                        val window = meter.add(image.timestamp)
                        if (window != null) {
                            Log.d(
                                TAG,
                                ("> PRIVATE delivery FPS=%.3f, timestamp delta=[%d,%d] ns")
                                    .format(window.fps, window.minDeltaNs, window.maxDeltaNs)
                            )
                        }
                    }
                }
            } catch (e: IllegalStateException) {
                Log.d(TAG, "> PRIVATE timing reader stopping: ${e.message}")
            }
        }, imageHandler)
        resources.register(ReleaseStage.READERS, "private-reader") {
            reader.setOnImageAvailableListener(null, null)
            reader.close()
        }
        return reader.surface
    }

    private fun createNativeTimingReader(source: CaptureResolution, fps: Int): Surface {
        val surface = requireNotNull(
            NativeTimingReader.create(source.width, source.height, 32, fps)
        ) { "Unable to create native PRIVATE AImageReader" }
        resources.register(ReleaseStage.READERS, "native-reader") {
            surface.release()
            NativeTimingReader.release()
        }
        Log.d(TAG, "> Created JNI PRIVATE timing reader")
        return surface
    }

    private fun CaptureRequest.Builder.applyManualExposure(plan: HighSpeedCapturePlan) {
        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        set(CaptureRequest.SENSOR_EXPOSURE_TIME, REQUEST_EXPOSURE_NS)
        set(CaptureRequest.SENSOR_SENSITIVITY, REQUEST_ISO)
        set(CaptureRequest.SENSOR_FRAME_DURATION, plan.nominalFrameDurationNs)
    }

    /**
     * Strips optional realtime algorithms from an experimental request so AF,
     * stabilization, and statistics work cannot trigger a sensor/ISP cadence
     * correction. Unsupported controls are harmlessly ignored by the HAL.
     */
    private fun CaptureRequest.Builder.applyMinimalRealtimeControls() {
        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        )
        set(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
        )
        set(
            CaptureRequest.STATISTICS_FACE_DETECT_MODE,
            CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
        )
        set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
    }
}
