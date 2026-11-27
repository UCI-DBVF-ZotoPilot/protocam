package com.sam6fa50.protocam

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.createBitmap
import com.sam6fa50.protocam.emulation.EmulationProfile
import com.sam6fa50.protocam.emulation.EmulationProfiles
import com.sam6fa50.protocam.emulation.Param
import com.sam6fa50.protocam.gpu.GlTransformPipeline
import com.sam6fa50.protocam.ui.CameraActions
import com.sam6fa50.protocam.ui.CameraScreen
import com.sam6fa50.protocam.ui.CameraUiState
import com.sam6fa50.protocam.ui.ChoiceItem
import com.sam6fa50.protocam.ui.ControlId
import com.sam6fa50.protocam.ui.HudFormatter
import com.sam6fa50.protocam.ui.ProtoCamTheme
import com.sam6fa50.protocam.ui.QuickControl
import java.io.File
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import androidx.core.content.edit
import com.sam6fa50.protocam.cv.CapturePreset
import com.sam6fa50.protocam.cv.CapturePresets
import com.sam6fa50.protocam.cv.IspControls
import com.sam6fa50.protocam.raw.RawBurstSettings
import com.sam6fa50.protocam.take.TakeLabels

/**
 * Hosts the camera screen and glues it to the camera stack.
 *
 * The UI is the stateless [CameraScreen], driven by one immutable
 * [CameraUiState] held here. Mode discovery is [CameraModeDetector] /
 * [ModeCatalog], selection policy is [ModeSelection], camera and session
 * lifecycle is [CameraSessionController], geometry is [PreviewGeometry] /
 * [OutputTransforms], and device mechanics are behind [CaptureBackend].
 * Launch extras are parsed by [LaunchRequest].
 */
class MainActivity : ComponentActivity() {

    companion object {
        private const val SETTINGS_PREFS = "protocam_settings"
        private const val PREF_CV_PRESET = "cv_preset"
        private const val PREF_TAKE_LABELS = "take_labels"
        private const val PREF_RAW_BURST_MODE = "raw_burst_mode"
        private const val PREF_RAW_BURST_SECONDS = "raw_burst_seconds"
        private const val PREF_EXPOSURE_NS = "manual_exposure_ns"
        private const val PREF_ISO = "manual_iso"
        private const val CAMERA_CLOSE_WAIT_MS = 3_000L
        private const val SETTINGS_APPLY_DELAY_MS = 800L
        private const val TAG = "ProtoCam"
        private const val MAX_AUTOMATIC_FALLBACKS = 2
        private const val PROFILE_DIR = "profiles"

        /** Curated encoder output sizes offered by the output control. */
        private val CURATED_OUTPUTS = listOf(
            CaptureResolution(1280, 800),
            CaptureResolution(1280, 720),
            CaptureResolution(1920, 1080),
            CaptureResolution(640, 480),
            CaptureResolution(1080, 1920),
            CaptureResolution(720, 1280),
            CaptureResolution(1080, 1080)
        )
    }

    /** One entry of the output control; a null [spec] feeds the encoder directly. */
    private data class OutputOption(
        val label: String,
        val detail: String,
        val value: String,
        val spec: OutputSpec?
    )

    private lateinit var manager: CameraManager
    private lateinit var imageThread: HandlerThread
    private lateinit var imageHandler: Handler
    private lateinit var encoderThread: HandlerThread
    private lateinit var encoderHandler: Handler
    private val detectionExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ProtoCam-Detect")
    }

    private lateinit var previewView: TextureView
    private lateinit var photoSaver: PhotoSaver
    private lateinit var qualificationStore: CaptureQualificationStore
    private lateinit var controller: CameraSessionController
    private lateinit var launch: LaunchRequest

    private var ui by mutableStateOf(CameraUiState())

    private var backend: CaptureBackend? = null
    private var catalog: ModeCatalog? = null
    private var choice: ModeChoice? = null
    private var explicitOutput: OutputSpec? = null
    private var selectedOutput: OutputSpec? = null
    private var activeConfig: CaptureConfig? = null

    // Choices currently offered by the quick controls, by index.
    private var cameraIds = emptyList<String>()
    private var rates = emptyList<Int>()
    private var resolutions = emptyList<CaptureResolution>()
    private var outputOptions = emptyList<OutputOption>()

    private var selectorsEnabled = false
    /** Settings switch: CV capture preset; a `capture_preset` extra overrides it. */
    private var cvPresetSetting = false
    /** Operator labels for take sidecars; read by the encoder thread at take end. */
    @Volatile private var takeLabels = TakeLabels()

    // RAW10 burst mode (lab) and manual exposure, from the settings sheet.
    private val uiHandler by lazy { Handler(mainLooper) }
    private val settingsApplyToken = Any()
    private var rawBurstMode = false
    private var rawBurstSeconds = RawBurstSettings.DEFAULT_SECONDS
    private var rawBurstBackend: CaptureBackend? = null
    private var rawBurstRunning = false
    private var burstProbe: RawProbe? = null
    private var manualExposureNs: Long? = null
    private var manualIso: Int? = null
    private var recordingRequestedByUser = false
    private var recordingSinceMs: Long? = null
    private var finalizingRecording = false
    private var photoBusy = false
    private var captureReady = false
    private var headline = ""
    private var measuredFps: Double? = null
    private var lostSlots = 0L
    private var modeFailed = false

    /** Null until first read, so the first reading is always logged. */
    private var airplaneModeOn: Boolean? = null

    private val airplaneModeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshAirplaneMode()
        }
    }
    private var automaticFallbacks = 0
    private val failedThisLaunch = HashSet<CaptureModeIdentity>()
    private var autoRecordDone = false
    private var autoPhotoDone = false
    private var destroyed = false
    /** The running RAW probe; it owns the camera until it finishes (UI thread). */
    private var rawProbe: RawProbe? = null
    private var detectionGeneration = 0
    private var detectionFinished = false

    private val stMatrix = FloatArray(16)
    private val appliedStMatrix = FloatArray(16)
    private var lastTextureOrientation: TextureOrientation? = null
    private var lastTransformLog = ""
    private var appliedViewWidth = 0
    private var appliedViewHeight = 0
    private var appliedDisplayRotation = -1
    private var appliedForGpu = false

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Log.d(TAG, "> Camera permission granted: $granted")
        if (granted) {
            controller.openIfWanted()
        } else {
            setHeadline("Camera permission is required")
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            Log.d(
                TAG,
                "> Display changed: rotation=${displayRotationDegrees()}, " +
                        "view=${previewView.width}x${previewView.height}"
            )
            // A 180-degree turn changes neither configuration nor view size.
            previewView.post {
                applyPreviewGeometry(force = false)
                refreshUi()
            }
        }
    }

    // --------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE)
        cvPresetSetting = prefs.getBoolean(PREF_CV_PRESET, false)
        takeLabels = TakeLabels.parse(prefs.getString(PREF_TAKE_LABELS, null))
        rawBurstMode = prefs.getBoolean(PREF_RAW_BURST_MODE, false)
        rawBurstSeconds = prefs.getInt(PREF_RAW_BURST_SECONDS, RawBurstSettings.DEFAULT_SECONDS)
            .coerceIn(RawBurstSettings.MIN_SECONDS, RawBurstSettings.MAX_SECONDS)
        manualExposureNs = prefs.getLong(PREF_EXPOSURE_NS, 0L).takeIf { it > 0L }
        manualIso = prefs.getInt(PREF_ISO, 0).takeIf { it > 0 }
        manager = getSystemService(CameraManager::class.java)
        launch = if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) {
            // Reopened from recents: Android redelivers the last launch
            // intent, which would rerun its automation (an unplanned 60 s
            // take on 2026-11-19). Start as a plain launch instead.
            Log.i(TAG, "> Launched from recents; ignoring the previous launch extras")
            LaunchRequest.from(Intent())
        } else {
            LaunchRequest.from(intent)
        }
        applyLaunchLabels()
        qualificationStore = CaptureQualificationStore.create(this)
        if (launch.rescanModes) {
            qualificationStore.clear()
            CameraModeDetector.invalidateCache()
        }
        if (launch.dumpQualification) {
            qualificationStore.dump().forEach { line -> Log.i(TAG, "> QSTORE $line") }
        }

        if (launch.fromAutomation) {
            // Keep an ADB-driven run visible without bypassing or changing
            // the user's lock-screen credentials. Launcher starts are unaffected.
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyTestOrientation()

        imageThread = HandlerThread("ProtoCam-Images").apply { start() }
        imageHandler = Handler(imageThread.looper)
        encoderThread = HandlerThread(
            "ProtoCam-Encoder",
            Process.THREAD_PRIORITY_URGENT_AUDIO
        ).apply { start() }
        encoderHandler = Handler(encoderThread.looper)

        previewView = TextureView(this).apply {
            contentDescription = getString(R.string.camera_preview)
            surfaceTextureListener = previewSurfaceTextureListener
        }
        photoSaver = PhotoSaver(this)
        controller = CameraSessionController(
            context = this,
            manager = manager,
            imageHandler = imageHandler,
            encoderHandler = encoderHandler,
            qualificationStore = qualificationStore,
            listener = controllerListener
        )
        getSystemService(DisplayManager::class.java)
            .registerDisplayListener(displayListener, Handler(mainLooper))

        val actions = CameraActions(
            onSelect = ::onSelect,
            onPhoto = ::capturePhoto,
            onRecord = ::toggleRecording,
            onRescan = ::rescanModes,
            onCvPresetChange = ::setCvPreset,
            onTakeLabelChange = ::setTakeLabel,
            onRawBurstModeChange = ::setRawBurstMode,
            onRawBurstSecondsChange = ::setRawBurstSeconds,
            onExposureChange = ::setManualExposure,
            onIsoChange = ::setManualIso,
            onBannerShown = { ui = ui.copy(banner = null) }
        )
        enableEdgeToEdge()
        setContent {
            ProtoCamTheme {
                CameraScreen(ui, actions) {
                    AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
                }
            }
        }

        setHeadline(getString(R.string.detecting_modes))
        Log.d(
            TAG,
            "> Activity created: requestedBackend=${launch.backendId}, " +
                    "options=${launch.run}, permission=${hasCameraPermission()}"
        )
        startDetection()

        if (!hasCameraPermission()) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    /**
     * A second `am start` with new extras re-selects camera, rate, source
     * and output at runtime through the same path as the on-screen
     * controls, so explicit ADB overrides and switching can be automated.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (recordingRequestedByUser) {
            // Same rule as the controls: locked while a take is recording.
            Log.w(TAG, "> Ignoring new launch extras while recording")
            return
        }
        setIntent(intent)
        launch = LaunchRequest.from(intent)
        applyLaunchLabels()
        autoRecordDone = false
        autoPhotoDone = false
        applyTestOrientation()
        val selectedBackend = backend
        val requestedBackendId = launch.backendId
        if (selectedBackend == null || catalog == null ||
            (requestedBackendId != null && requestedBackendId != selectedBackend.id)
        ) {
            selectorsEnabled = false
            setHeadline(getString(R.string.detecting_modes))
            startDetection()
            return
        }
        Log.d(TAG, "> Runtime re-selection from new launch extras")
        failedThisLaunch.clear()
        automaticFallbacks = 0
        refreshCatalog(selectedBackend)
        onCatalogReady(selectedBackend, requireNotNull(catalog))
    }

    private fun applyTestOrientation() {
        // The product never forces an orientation. This extra exists only so
        // automated validation can visit all four display rotations without
        // touching any global rotation setting.
        when (launch.testOrientation) {
            0 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            90 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            180 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            270 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            else -> null
        }?.let { orientation -> requestedOrientation = orientation }
    }

    override fun onStart() {
        super.onStart()
        Log.d(TAG, "> Activity started: previewAvailable=${previewView.isAvailable}")
        registerReceiver(
            airplaneModeReceiver,
            IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED),
            RECEIVER_NOT_EXPORTED
        )
        refreshAirplaneMode()
        // A running RAW burst owns the camera; the video session resumes after it.
        if (!rawBurstRunning) controller.setWanted(true)
    }

    private fun refreshAirplaneMode() {
        val on = DeviceStateProbe.airplaneModeOn(this)
        if (on != airplaneModeOn) Log.d(TAG, "> Airplane mode ${if (on) "on" else "off"}")
        airplaneModeOn = on
        refreshUi()
    }

    override fun onStop() {
        unregisterReceiver(airplaneModeReceiver)
        controller.stopRecording()
        controller.setWanted(false)
        // A burst ends with the activity; the recording keeps what it has.
        if (rawBurstRunning) rawProbe?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        destroyed = true
        // A probe outliving the activity would hold the camera until its timer fires.
        rawProbe?.cancel()
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        controller.release()
        detectionExecutor.shutdownNow()
        imageThread.quitSafely()
        encoderThread.quitSafely()
        super.onDestroy()
    }

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    // --------------------------------------------------------------- detection

    /** Backend selection, metadata enumeration, and codec probing off the UI thread. */
    private fun startDetection() {
        val requestedBackendId = launch.backendId
        val generation = ++detectionGeneration
        // CameraManager queries block while the camera service is stuck.
        // They run off the UI thread; this only keeps the user informed.
        previewView.postDelayed({
            if (!destroyed && generation == detectionGeneration && !detectionFinished) {
                Log.e(TAG, "> Mode detection has not completed after 5000 ms")
                setHeadline("Camera service is not responding…")
            }
        }, 5_000L)
        detectionFinished = false
        if (launch.dumpCapabilities) {
            // Own thread so the dump never delays detection.
            thread(name = "ProtoCamCaps", isDaemon = true) {
                runCatching {
                    CapabilityProbe.dump(
                        manager,
                        File(filesDir, CapabilityProbe.FILE_NAME),
                        CaptureBackendRegistry::vendorCharacteristicKeys,
                        CaptureBackendRegistry::vendorKeyType
                    )
                }
                    .onFailure { error -> Log.e(TAG, "> Capability dump failed", error) }
            }
        }
        launch.rawProbe?.let { probe ->
            // The RAW probe owns the camera; no mode detection or high-speed capture.
            detectionFinished = true
            startRawProbe(probe)
            return
        }
        detectionExecutor.execute {
            val outcome = runCatching {
                when (val selection = CaptureBackendRegistry.select(manager, requestedBackendId)) {
                    is BackendSelection.Unavailable -> selection.reason to null
                    is BackendSelection.Selected -> null to Pair(
                        selection.backend,
                        CameraModeDetector(manager, selection.backend).detect(qualificationStore)
                    )
                }
            }.getOrElse { error ->
                Log.e(TAG, "> Mode detection failed", error)
                "Mode detection failed: ${error.message}" to null
            }
            runOnUiThread {
                if (destroyed || generation != detectionGeneration) return@runOnUiThread
                detectionFinished = true
                val detected = outcome.second
                if (detected == null) {
                    Log.e(TAG, "> No usable backend: ${outcome.first}")
                    setHeadline(outcome.first ?: "No capture backend available")
                } else {
                    onCatalogReady(detected.first, detected.second)
                }
            }
        }
    }

    private fun startRawProbe(
        request: RawProbeRequest,
        backendOverride: CaptureBackend? = null,
        headerExtras: Map<String, String> = emptyMap(),
        onDone: () -> Unit = {}
    ) {
        if (!hasCameraPermission()) {
            setHeadline("RAW probe needs the camera permission")
            return
        }
        if (rawProbe != null) {
            // A second probe would open the camera while the first holds it.
            Log.w(TAG, "> RAW probe already running; new request ignored")
            return
        }
        setHeadline("RAW probe running…")
        val (settings, problems) = CaptureBackendRegistry.rawVendorSettings(request.vendorSpec)
        problems.forEach { problem -> Log.w(TAG, "> RAW vendor: $problem") }
        // `--es capture_backend qualcomm_hidden` drives the forced high-speed plan.
        val probeBackend = backendOverride ?: launch.backendId?.let { id ->
            when (val selection = CaptureBackendRegistry.select(manager, id)) {
                is BackendSelection.Selected -> selection.backend
                is BackendSelection.Unavailable -> {
                    Log.w(TAG, "> RAW backend: ${selection.reason}")
                    null
                }
            }
        }
        val probe = RawProbe(
            manager,
            request,
            settings,
            File(filesDir, "raw"),
            CaptureBackendRegistry.labCameraHooks(),
            probeBackend,
            deviceState = { DeviceStateProbe.snapshot(this) },
            headerExtras = headerExtras
        ) { summary ->
            runOnUiThread {
                rawProbe = null
                if (!destroyed) setHeadline(summary)
                onDone()
            }
        }
        rawProbe = probe
        probe.start()
    }

    private fun onCatalogReady(selectedBackend: CaptureBackend, detectedCatalog: ModeCatalog) {
        backend = selectedBackend
        catalog = detectedCatalog
        // RAW10 at 100 FPS needs the lab hook and the qualified vendor plan.
        rawBurstBackend = CaptureBackendRegistry.labCameraHooks()?.let { CaptureBackendRegistry.rawBurstBackend(manager) }
        Log.d(
            TAG,
            "> Mode catalog ready: backend=${selectedBackend.id} v${selectedBackend.version}, " +
                    "modes=${detectedCatalog.modes.size}, " +
                    "usable=${detectedCatalog.usableModes.size}, " +
                    "cameras=${detectedCatalog.cameraIds()}, " +
                    "backendPreferredCamera=${detectedCatalog.backendPreferredCameraId}"
        )
        ui = ui.copy(buildInfo = buildInfo(selectedBackend))

        if (launch.dumpCatalog) dumpCatalog(detectedCatalog)

        val initial = ModeSelection.initial(detectedCatalog, launch.mode)
        if (initial == null) {
            setHeadline("No legal high-speed mode for backend ${selectedBackend.id}")
            return
        }
        initial.notes.forEach { note -> Log.w(TAG, "> Mode request adjusted: $note") }
        choice = initial
        explicitOutput = launch.output?.let { request -> resolveOutput(request, initial) }
        selectedOutput = explicitOutput
        selectorsEnabled = true
        rebuildSelectors()
        applyCaptureConfig()
    }

    private fun buildInfo(selectedBackend: CaptureBackend): List<String> {
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "?"
        return listOf(
            "$packageName $version",
            "backend ${selectedBackend.id} v${selectedBackend.version}"
        )
    }

    /** Machine-readable export of the legal-mode catalog for cross-device comparison. */
    private fun dumpCatalog(modes: ModeCatalog) {
        modes.cameras.values.forEach { facts ->
            Log.i(
                TAG,
                "> CATALOG camera=${facts.cameraId}, facing=${facts.facingLabel}, " +
                        "sensorOrientation=${facts.sensorOrientation}, " +
                        "physicalIds=${facts.physicalCameraIds}"
            )
            modes.frameRates(facts.cameraId).forEach { fps ->
                val cadence = modes.cadence(facts.cameraId, fps)
                Log.i(
                    TAG,
                    "> CATALOG camera=${facts.cameraId}, fps=$fps, " +
                            "effective=${cadence?.effectiveFps}, " +
                            "guarantee=${cadence?.guarantee}, sources=" +
                            modes.resolutions(facts.cameraId, fps).joinToString(" ") { size ->
                                size.tag + (modes.mode(facts.cameraId, fps, size)
                                    ?.qualification?.name?.let { ":$it" } ?: "")
                            }
                )
            }
        }
        Log.i(TAG, "> CATALOG encoders: ${EncoderCapabilities.describe()}")
    }

    /** Manual rescan: forget local observations and re-enumerate. */
    private fun setCvPreset(enabled: Boolean) {
        if (recordingRequestedByUser || enabled == cvPresetSetting) return
        cvPresetSetting = enabled
        getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE).edit { putBoolean(PREF_CV_PRESET, enabled) }
        Log.i(TAG, "> CV capture preset ${if (enabled) "on" else "off"} (settings)")
        if (launch.capturePreset == null) applyCaptureConfig()
        refreshUi()
    }

    /** `take_labels` from a launch replaces the matching labels and is kept. */
    private fun applyLaunchLabels() {
        if (launch.takeLabels.isEmpty) return
        saveTakeLabels(takeLabels.plus(launch.takeLabels))
        Log.i(TAG, "> Take labels from launch: ${takeLabels.format()}")
    }

    private fun setTakeLabel(key: String, value: String) {
        if (recordingRequestedByUser && key != TakeLabels.NOTES) return
        saveTakeLabels(takeLabels.with(key, value))
        refreshUi()
    }

    private fun saveTakeLabels(labels: TakeLabels) {
        takeLabels = labels
        getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE).edit { putString(PREF_TAKE_LABELS, labels.format()) }
    }

    // ----------------------------------------------------------- RAW10 burst

    private val rawBurstAvailable: Boolean
        get() = rawBurstBackend != null

    private val rawBurstArmed: Boolean
        get() = rawBurstMode && rawBurstAvailable

    private fun rawBurstSettings() = RawBurstSettings(rawBurstSeconds, manualExposureNs, manualIso)

    private fun setRawBurstMode(enabled: Boolean) {
        if (recordingRequestedByUser || rawBurstRunning) return
        rawBurstMode = enabled
        getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE).edit { putBoolean(PREF_RAW_BURST_MODE, enabled) }
        if (rawBurstArmed) setHeadline(rawBurstArmedText()) else setHeadline(getString(R.string.camera_ready))
        refreshUi()
    }

    private fun setRawBurstSeconds(text: String) {
        val seconds = text.trim().toIntOrNull() ?: return
        rawBurstSeconds = seconds.coerceIn(RawBurstSettings.MIN_SECONDS, RawBurstSettings.MAX_SECONDS)
        getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE).edit { putInt(PREF_RAW_BURST_SECONDS, rawBurstSeconds) }
        if (rawBurstArmed) setHeadline(rawBurstArmedText())
        refreshUi()
    }

    private fun rawBurstArmedText(): String {
        val settings = rawBurstSettings()
        return "RAW10 burst ready: ${settings.seconds} s, ${settings.frames} frames, " +
                "about ${"%.1f".format(settings.estimatedBytes / 1e9)} GB; replaces the previous sequence"
    }

    /** Closes the video session, runs the proven 100 FPS RAW10 recording, then reopens video. */
    private fun startRawBurst() {
        val burstBackend = rawBurstBackend ?: return
        if (rawBurstRunning || recordingRequestedByUser || rawProbe != null) return
        val cameraId = burstBackend.preferredCameraId(manager) ?: choice?.cameraId ?: return
        val settings = rawBurstSettings()
        rawBurstRunning = true
        setHeadline("RAW10 burst: closing the video session…")
        refreshUi()
        controller.setWanted(false)
        val deadline = SystemClock.elapsedRealtime() + CAMERA_CLOSE_WAIT_MS
        fun startWhenClosed() {
            if (destroyed || !rawBurstRunning) return
            if (!controller.isCameraClosed && SystemClock.elapsedRealtime() < deadline) {
                uiHandler.postDelayed(::startWhenClosed, 100)
                return
            }
            Log.i(TAG, "> RAW10 burst from UI: camera=$cameraId, seconds=${settings.seconds}, frames=${settings.frames}, " +
                    "exposureNs=${settings.exposureNs ?: "auto"}, iso=${settings.iso ?: "auto"}, labels={${takeLabels.format()}}")
            startRawProbe(
                settings.request(cameraId),
                backendOverride = burstBackend,
                headerExtras = mapOf(
                    "trigger" to "ui-raw10-burst",
                    "burstSeconds" to settings.seconds.toString(),
                    "labels" to takeLabels.format(),
                    "deviceState" to DeviceStateProbe.snapshot(this)
                ),
                onDone = {
                    val final = burstProbe?.progress()
                    burstProbe = null
                    final?.let { showBanner(it.describe(null)) }
                    rawBurstRunning = false
                    uiHandler.removeCallbacksAndMessages(null)
                    if (!destroyed) controller.setWanted(true)
                    refreshUi()
                }
            )
            burstProbe = rawProbe
            pollRawProgress()
        }
        startWhenClosed()
    }

    private fun pollRawProgress() {
        val probe = rawProbe ?: return
        if (!rawBurstRunning) return
        val free = runCatching { android.os.StatFs(filesDir.path).availableBytes }.getOrNull()
        setHeadline(probe.progress().describe(free))
        uiHandler.postDelayed(::pollRawProgress, 250)
    }

    // ------------------------------------------------------- manual exposure

    private fun setManualExposure(text: String) {
        val ms = text.trim().replace(',', '.').toDoubleOrNull()
        manualExposureNs = ms?.takeIf { it > 0.0 }?.let { (it * 1_000_000).toLong().coerceIn(1_000L, 1_000_000_000L) }
        getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE).edit { putLong(PREF_EXPOSURE_NS, manualExposureNs ?: 0L) }
        scheduleSettingsApply()
    }

    private fun setManualIso(text: String) {
        manualIso = text.trim().toIntOrNull()?.takeIf { it > 0 }?.coerceAtMost(1_000_000)
        getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE).edit { putInt(PREF_ISO, manualIso ?: 0) }
        scheduleSettingsApply()
    }

    /** Restart the video session once typing pauses, not on every keystroke. */
    private fun scheduleSettingsApply() {
        uiHandler.removeCallbacksAndMessages(settingsApplyToken)
        uiHandler.postAtTime({
            if (!recordingRequestedByUser && !rawBurstRunning && !destroyed) applyCaptureConfig()
        }, settingsApplyToken, SystemClock.uptimeMillis() + SETTINGS_APPLY_DELAY_MS)
        refreshUi()
    }

    /** Settings-sheet exposure and ISO; launch extras win field by field. */
    private fun settingsIsp(): IspControls =
        IspControls.parse(exposureNs = manualExposureNs, iso = manualIso, focusDiopters = null, toneCurve = null)

    /** The launch extra wins over the settings switch. */
    private fun capturePreset(): CapturePreset =
        launch.capturePreset ?: if (cvPresetSetting) CapturePreset.CV else CapturePreset.STANDARD

    private fun rescanModes() {
        if (recordingRequestedByUser) return
        qualificationStore.clear()
        CameraModeDetector.invalidateCache()
        failedThisLaunch.clear()
        automaticFallbacks = 0
        showBanner(getString(R.string.observations_cleared))
        selectorsEnabled = false
        setHeadline(getString(R.string.detecting_modes))
        startDetection()
    }

    // ------------------------------------------------------------- configuration

    private fun cameraFacts(cameraId: String): CameraFacts =
        catalog?.cameras?.get(cameraId) ?: run {
            val characteristics = manager.getCameraCharacteristics(cameraId)
            CameraFacts(
                cameraId = cameraId,
                sensorOrientation =
                    characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
                frontFacing = characteristics.get(CameraCharacteristics.LENS_FACING) ==
                        CameraCharacteristics.LENS_FACING_FRONT,
                facingLabel = "unknown",
                physicalCameraIds = emptyList()
            )
        }

    /** Applies encoder limits and the upright default to an explicit output request. */
    private fun resolveOutput(request: OutputRequest, mode: ModeChoice): OutputSpec {
        val width = request.width
        val height = request.height
        val profile = request.profileId?.let { id -> resolveProfile(id, request.profileParams) }
        // A profile brings its own output size (1280x720 for the OV9281) unless one is given.
        var resolution = when {
            width != null && height != null -> CaptureResolution(width, height)
            profile != null -> CaptureResolution(
                profile[Param.OUTPUT_WIDTH].toInt(),
                profile[Param.OUTPUT_HEIGHT].toInt()
            )
            else -> mode.resolution
        }
        EncoderCapabilities.rejectionReason(resolution, mode.fps)?.let { reason ->
            val aligned = EncoderCapabilities.align(resolution)
            if (aligned != resolution && EncoderCapabilities.supports(aligned, mode.fps)) {
                Log.w(
                    TAG,
                    "> Output ${resolution.label} rejected ($reason); using aligned " +
                            aligned.label
                )
                resolution = aligned
            } else {
                Log.e(
                    TAG,
                    "> Output ${resolution.label} rejected ($reason); using source size"
                )
                resolution = mode.resolution
            }
        }
        return OutputSpec(
            resolution = resolution,
            rotationDegrees = request.rotationDegrees
                ?: defaultOutputRotation(mode.cameraId, resolution),
            mirror = request.mirror,
            scaleMode = request.scaleMode,
            effect = request.effect,
            testPattern = request.testPattern,
            forceGpu = request.forceGpu,
            profile = profile
        )
    }

    /**
     * Built-in profile, then `files/profiles/<id>.properties` in the app's
     * external files directory (calibration data, pushed over ADB), then
     * the `profile_params` extra. Problems are logged and never fatal.
     */
    private fun resolveProfile(id: String, params: String?): EmulationProfile? {
        val canonical = EmulationProfiles.byId(id)?.id ?: id
        val file = getExternalFilesDir(PROFILE_DIR)?.let { dir -> File(dir, "$canonical.properties") }
        val fileText = file?.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
        val resolution = EmulationProfiles.resolve(id, fileText, params)
        resolution.problems.forEach { problem -> Log.w(TAG, "> Emulation profile: $problem") }
        resolution.profile?.let { profile ->
            Log.i(
                TAG,
                "> Emulation profile: ${profile.compact()}, file=${if (fileText != null) file?.path else "none"}"
            )
        }
        return resolution.profile
    }

    /** Portrait outputs are rotated upright for the device's natural orientation. */
    private fun defaultOutputRotation(cameraId: String, output: CaptureResolution): Int {
        if (output.height <= output.width) return 0
        val facts = cameraFacts(cameraId)
        return PreviewGeometry.uprightRotation(facts.sensorOrientation, 0, facts.frontFacing)
    }

    private fun buildOutputOptions(mode: ModeChoice): List<OutputOption> = buildList {
        add(OutputOption("Source size", "direct", "Source", null))
        explicitOutput?.let { spec ->
            add(OutputOption("${spec.resolution.label}*", "GPU · launch", spec.resolution.label, spec))
        }
        CURATED_OUTPUTS
            .filter { output -> output != mode.resolution }
            .filter { output -> EncoderCapabilities.supports(output, mode.fps) }
            .forEach { output ->
                add(
                    OutputOption(
                        output.label,
                        "GPU",
                        output.label,
                        OutputSpec(
                            resolution = output,
                            rotationDegrees = defaultOutputRotation(mode.cameraId, output)
                        )
                    )
                )
            }
    }

    private fun applyCaptureConfig() {
        val selectedBackend = backend ?: return
        val modes = catalog ?: return
        val mode = choice ?: return
        val config = CaptureConfig(
            backend = selectedBackend,
            cameraId = mode.cameraId,
            requestedFps = mode.fps,
            sourceResolution = mode.resolution,
            output = selectedOutput ?: OutputSpec.direct(mode.resolution),
            cadence = modes.cadence(mode.cameraId, mode.fps) ?: return,
            options = launch.run,
            explicitMode = mode.explicit,
            zoomRatio = launch.zoomRatio,
            capture = CapturePresets.resolve(capturePreset(), launch.encoder, launch.isp.overlaidOn(settingsIsp()))
        )
        activeConfig = config
        captureReady = false
        measuredFps = null
        lostSlots = 0L
        modeFailed = false
        setHeadline("Starting…")
        prepareSurfaceForConfig(config)
        controller.applyConfig(config)
    }

    private fun prepareSurfaceForConfig(config: CaptureConfig) {
        val texture = previewView.surfaceTexture ?: return
        if (config.usesGpu) {
            // The GPU stage renders view-sized frames straight into the view.
            texture.setDefaultBufferSize(previewView.width, previewView.height)
            previewView.setTransform(null)
        } else {
            texture.setDefaultBufferSize(
                config.sourceResolution.width,
                config.sourceResolution.height
            )
        }
    }

    // ---------------------------------------------------------- quick controls

    /** Recomputes the legal choices for the current mode from the one catalog. */
    private fun rebuildSelectors() {
        val modes = catalog ?: return
        val mode = choice ?: return

        cameraIds = modes.cameraIds()
        rates = modes.frameRates(mode.cameraId)
        resolutions = modes.resolutions(mode.cameraId, mode.fps)
        // An output choice survives a source change only while still encodable.
        selectedOutput = selectedOutput?.takeIf { spec ->
            EncoderCapabilities.supports(spec.resolution, mode.fps)
        }
        outputOptions = buildOutputOptions(mode)
        val outputIndex = outputOptions.indexOfFirst { it.spec == selectedOutput }
            .coerceAtLeast(0)
        selectedOutput = outputOptions[outputIndex].spec

        val sourceLabel = { resolution: CaptureResolution ->
            val state = modes.mode(mode.cameraId, mode.fps, resolution)?.qualification
            "${resolution.label}${state?.marker.orEmpty()}"
        }
        ui = ui.copy(
            controls = listOf(
                QuickControl(
                    ControlId.CAMERA,
                    "Cam ${mode.cameraId}",
                    cameraIds.map { cameraId ->
                        val facts = modes.cameras[cameraId]
                        val logical = if (modes.isLogicalMultiCamera(cameraId)) " · logical" else ""
                        ChoiceItem("Cam $cameraId", "${facts?.facingLabel.orEmpty()}$logical")
                    },
                    cameraIds.indexOf(mode.cameraId)
                ),
                QuickControl(
                    ControlId.FPS,
                    "${mode.fps}",
                    rates.map { fps ->
                        val cadence = modes.cadence(mode.cameraId, fps)
                        val detail = if (cadence != null && !cadence.isExactRequestedRate) {
                            "→ ${"%.3f".format(cadence.effectiveFps)}"
                        } else {
                            null
                        }
                        ChoiceItem("$fps", detail)
                    },
                    rates.indexOf(mode.fps)
                ),
                QuickControl(
                    ControlId.SOURCE,
                    sourceLabel(mode.resolution),
                    resolutions.map { ChoiceItem(sourceLabel(it)) },
                    resolutions.indexOf(mode.resolution)
                ),
                QuickControl(
                    ControlId.OUTPUT,
                    outputOptions[outputIndex].value,
                    outputOptions.map { ChoiceItem(it.label, it.detail) },
                    outputIndex
                )
            )
        )
        refreshUi()
    }

    private fun onSelect(id: ControlId, index: Int) {
        if (recordingRequestedByUser) return
        if (id == ControlId.OUTPUT) {
            val option = outputOptions.getOrNull(index) ?: return
            if (option.spec == selectedOutput) return
            selectedOutput = option.spec
        } else {
            val modes = catalog ?: return
            val current = choice ?: return
            val next = when (id) {
                ControlId.CAMERA -> cameraIds.getOrNull(index)?.let {
                    ModeSelection.afterCameraChange(modes, current, it)
                }
                ControlId.FPS -> rates.getOrNull(index)?.let {
                    ModeSelection.afterFrameRateChange(modes, current, it)
                }
                ControlId.SOURCE -> resolutions.getOrNull(index)?.let {
                    ModeSelection.afterResolutionChange(modes, current, it)
                }
                ControlId.OUTPUT -> null
            } ?: return
            if (next.sameMode(current.cameraId, current.fps, current.resolution)) return
            choice = next
        }
        rebuildSelectors()
        applyCaptureConfig()
    }

    // -------------------------------------------------------------------- status

    private fun setHeadline(text: String) {
        headline = text
        refreshUi()
    }

    private fun showBanner(message: String) {
        ui = ui.copy(banner = message)
    }

    /** Re-derives everything in [ui] that follows from the activity's fields. */
    private fun refreshUi() {
        val recorderReady = captureReady && controller.isRecorderAvailable
        ui = ui.copy(
            headline = headline,
            hud = activeConfig?.let { config ->
                HudFormatter.hud(
                    config,
                    headline,
                    measuredFps,
                    lostSlots,
                    modeFailed,
                    airplaneModeOn == true
                )
            },
            controlsEnabled = selectorsEnabled && catalog != null && choice != null &&
                    !recordingRequestedByUser,
            photoEnabled = recorderReady && !photoBusy,
            recordEnabled = if (rawBurstArmed) !rawBurstRunning else recorderReady && !finalizingRecording,
            recording = recordingRequestedByUser || rawBurstRunning,
            recordingSinceMs = recordingSinceMs,
            cvPreset = capturePreset() == CapturePreset.CV,
            cvPresetFromLaunch = launch.capturePreset != null,
            takeLabels = takeLabels.values,
            rawBurstAvailable = rawBurstAvailable,
            rawBurstMode = rawBurstMode,
            rawBurstSeconds = rawBurstSeconds,
            rawBurstEstimate = "%.1f GB".format(rawBurstSettings().estimatedBytes / 1e9),
            manualExposureMs = manualExposureNs?.let { "%.3f".format(it / 1e6).trimEnd('0').trimEnd('.') }.orEmpty(),
            manualIso = manualIso?.toString().orEmpty(),
            railOnStart = displayRotationDegrees() == 270
        )
    }

    // ------------------------------------------------------------ controller glue

    private val controllerListener = object : CameraSessionController.Listener {
        override fun previewTexture(): SurfaceTexture? =
            previewView.surfaceTexture?.takeIf { previewView.isAvailable }

        override fun hasCameraPermission(): Boolean = this@MainActivity.hasCameraPermission()

        override fun onPipelineChanged(pipeline: GlTransformPipeline?) {
            if (pipeline == null) return
            // The controller is mid-setup and does not expose the pipeline
            // yet, so attach the preview target directly here.
            val texture = previewView.surfaceTexture ?: return
            val config = activeConfig ?: return
            val width = previewView.width
            val height = previewView.height
            texture.setDefaultBufferSize(width, height)
            previewView.setTransform(null)
            pipeline.setPreviewTarget(texture, width, height, gpuPreviewMapping())
            pipeline.requestPreviewProbe(uprightRotation(config.cameraId))
            rememberApplied(width, height, displayRotationDegrees(), gpu = true)
        }

        override fun onCameraStatus(message: String) = setHeadline(message)

        override fun onCaptureReady(config: CaptureConfig) {
            captureReady = true
            if (!recordingRequestedByUser) setHeadline(getString(R.string.camera_ready))
            refreshUi()
            applyPreviewGeometry(force = true)
            runAutomation(config)
        }

        override fun onCaptureStopped() {
            captureReady = false
            refreshUi()
        }

        override fun onMeasuredCadence(fps: Double, missingSlots: Long) {
            measuredFps = fps
            lostSlots = missingSlots
            refreshUi()
        }

        override fun onModeFailed(
            config: CaptureConfig,
            reason: String,
            state: CaptureQualification
        ) {
            modeFailed = true
            setHeadline("Mode failed: $reason")
            handleModeFailure(config)
        }

        override fun onRecordingStarted() {
            recordingSinceMs = SystemClock.elapsedRealtime()
            setHeadline("Recording")
        }

        override fun onRecordingFinished(uri: Uri?) {
            endRecordingUi()
            val message = if (uri != null) "Saved to Movies/ProtoCam" else "Recording discarded"
            setHeadline(message)
            showBanner(message)
        }

        override fun onRecorderError(message: String) {
            endRecordingUi()
            setHeadline(message)
            showBanner(message)
        }

        override fun takeLabels(): TakeLabels = this@MainActivity.takeLabels
    }

    /**
     * A failed mode is now a stored observation. Unless the mode was chosen
     * explicitly, move to the next-best legal mode a bounded number of times;
     * the failed mode is never retried automatically.
     */
    private fun handleModeFailure(config: CaptureConfig) {
        val selectedBackend = backend ?: return
        failedThisLaunch += config.identity
        refreshCatalog(selectedBackend)
        if (config.explicitMode || config.usesGpu ||
            automaticFallbacks >= MAX_AUTOMATIC_FALLBACKS
        ) {
            rebuildSelectors()
            return
        }
        val modes = catalog ?: return
        val next = ModeSelection.initial(modes, excluding = failedThisLaunch)
        val failed = config.identity
        if (next == null || next.sameMode(failed.cameraId, failed.fps, failed.resolution)) {
            rebuildSelectors()
            return
        }
        automaticFallbacks++
        Log.w(
            TAG,
            "> Falling back ($automaticFallbacks/$MAX_AUTOMATIC_FALLBACKS) to camera " +
                    "${next.cameraId}, ${next.fps} FPS, ${next.resolution.label}"
        )
        choice = next
        selectedOutput = null
        rebuildSelectors()
        applyCaptureConfig()
    }

    /** Re-joins the cached scan with current observations (no re-enumeration). */
    private fun refreshCatalog(selectedBackend: CaptureBackend) {
        catalog = CameraModeDetector(manager, selectedBackend).detect(qualificationStore)
    }

    // ----------------------------------------------------------------- recording

    private fun toggleRecording() {
        if (rawBurstArmed) {
            startRawBurst()
            return
        }
        if (!controller.isRecorderAvailable) return
        if (recordingRequestedByUser) {
            finalizingRecording = true
            setHeadline("Finalizing…")
            controller.stopRecording()
        } else {
            val config = activeConfig ?: return
            recordingRequestedByUser = true
            setHeadline("Preparing recording…")
            if (!controller.startRecording(recordingOrientationHint(config))) endRecordingUi()
        }
    }

    private fun endRecordingUi() {
        recordingRequestedByUser = false
        recordingSinceMs = null
        finalizingRecording = false
        refreshUi()
    }

    /** Rotation metadata that makes the take play upright as currently held. */
    private fun recordingOrientationHint(config: CaptureConfig): Int =
        if (config.usesGpu) outputDisplayRotation(config) else uprightRotation(config.cameraId)

    /** Rotation that shows the GPU output image upright on the current display. */
    private fun outputDisplayRotation(config: CaptureConfig): Int =
        (uprightRotation(config.cameraId) - config.output.rotationDegrees + 360) % 360

    private fun runAutomation(config: CaptureConfig) {
        val run = launch.run
        if (run.autoRecordSeconds > 0 && !autoRecordDone) {
            autoRecordDone = true
            previewView.postDelayed({
                if (!destroyed && !recordingRequestedByUser) {
                    Log.d(TAG, "> Automation: starting ${run.autoRecordSeconds}s take")
                    toggleRecording()
                    previewView.postDelayed({
                        if (!destroyed && recordingRequestedByUser) toggleRecording()
                    }, run.autoRecordSeconds * 1_000L)
                }
            }, 1_500L)
        }
        if (run.autoPhotoAtSeconds > 0 && !autoPhotoDone) {
            autoPhotoDone = true
            previewView.postDelayed({
                if (!destroyed) {
                    Log.d(TAG, "> Automation: photo, ${config.modeTag()}")
                    capturePhoto()
                }
            }, run.autoPhotoAtSeconds * 1_000L)
        }
    }

    // --------------------------------------------------------------------- photo

    /**
     * Saves an interruption-free snapshot. On the GPU path this is the exact
     * output frame (asynchronous readback); on the direct path it is the full
     * camera source frame read from the preview texture. Neither is a RAW or
     * full-sensor still capture.
     */
    private fun capturePhoto() {
        val config = activeConfig ?: return
        if (!previewView.isAvailable || photoBusy || !ui.photoEnabled) return
        photoBusy = true
        refreshUi()
        val upright = uprightRotation(config.cameraId)
        val evidence = photoEvidence(config)
        val pipeline = controller.gpuPipeline
        if (config.usesGpu && pipeline != null) {
            val rotation = outputDisplayRotation(config)
            pipeline.requestSnapshot { bitmap ->
                if (bitmap == null) {
                    runOnUiThread { photoFinished("Unable to capture photo") }
                } else {
                    imageHandler.post { savePhoto(bitmap, rotation, config, evidence) }
                }
            }
            return
        }

        // TextureView.getBitmap applies the buffer's own transform (rotation
        // and crop) but not the view matrix, so size the bitmap to that
        // texture-oriented frame and finish the rotation ourselves.
        val orientation = lastTextureOrientation ?: TextureOrientation.IDENTITY
        val quarterTurn = orientation.rotationDegrees % 180 == 90
        val source = config.sourceResolution
        val bitmap = createBitmap(
            if (quarterTurn) source.height else source.width,
            if (quarterTurn) source.width else source.height
        )
        previewView.getBitmap(bitmap)
        val rotation = (upright - orientation.rotationDegrees + 360) % 360
        imageHandler.post { savePhoto(bitmap, rotation, config, evidence) }
    }

    /** UI-thread snapshot of preview geometry for the photo evidence line. */
    private fun photoEvidence(config: CaptureConfig): String =
        "display=${displayRotationDegrees()}, " +
                "view=${previewView.width}x${previewView.height}, " +
                "appliedGeometry=${appliedViewWidth}x$appliedViewHeight@" +
                "$appliedDisplayRotation, " +
                "previewTransform{${if (config.usesGpu) "gl-fit" else lastTransformLog}}, " +
                "measured=${measuredFps ?: "n/a"}"

    private fun savePhoto(
        bitmap: Bitmap,
        rotationDegrees: Int,
        config: CaptureConfig,
        evidence: String
    ) {
        try {
            val saved = photoSaver.save(bitmap, rotationDegrees, config.fileTag())
            Log.i(
                TAG,
                "> Photo saved: ${saved.uri}, name=${saved.name}, $evidence, " +
                        "size=${saved.width}x${saved.height}, appliedRotation=$rotationDegrees, " +
                        config.modeTag()
            )
            runOnUiThread { photoFinished("Saved to Pictures/ProtoCam") }
        } catch (error: Exception) {
            Log.e(TAG, "> Unable to save photo", error)
            runOnUiThread { photoFinished("Unable to save photo") }
        }
    }

    private fun photoFinished(message: String) {
        if (destroyed) return
        photoBusy = false
        if (!recordingRequestedByUser) setHeadline(message)
        showBanner(message)
        refreshUi()
    }

    // ------------------------------------------------------------------ geometry

    private fun displayRotationDegrees(): Int =
        when (previewView.display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

    private fun uprightRotation(cameraId: String): Int {
        val facts = cameraFacts(cameraId)
        return PreviewGeometry.uprightRotation(
            facts.sensorOrientation,
            displayRotationDegrees(),
            facts.frontFacing
        )
    }

    /** View-to-output mapping for the GPU preview pass: upright, uniform fit. */
    private fun gpuPreviewMapping(): Affine2 {
        val config = activeConfig ?: return Affine2.IDENTITY
        val width = previewView.width
        val height = previewView.height
        if (width <= 0 || height <= 0) return Affine2.IDENTITY
        return OutputTransforms.imageFromTarget(
            sourceWidth = config.output.resolution.width,
            sourceHeight = config.output.resolution.height,
            targetWidth = width,
            targetHeight = height,
            spec = OutputTransformSpec(outputDisplayRotation(config), scaleMode = ScaleMode.FIT)
        )
    }

    /**
     * Keeps the preview upright and undistorted. Called on every preview
     * frame as well as from size/display callbacks, and re-derives the
     * transform whenever the view size, the display rotation, or the
     * measured (never assumed) texture transform differs from what was last
     * applied. It therefore self-heals even if a rotation callback is not
     * delivered.
     */
    private fun applyPreviewGeometry(force: Boolean) {
        val config = activeConfig ?: return
        val texture = previewView.surfaceTexture ?: return
        val viewWidth = previewView.width
        val viewHeight = previewView.height
        if (viewWidth <= 0 || viewHeight <= 0) return
        val display = displayRotationDegrees()
        val sizeChanged = viewWidth != appliedViewWidth || viewHeight != appliedViewHeight
        val displayChanged = display != appliedDisplayRotation
        val pipelineChanged = config.usesGpu != appliedForGpu

        if (config.usesGpu) {
            if (!force && !sizeChanged && !displayChanged && !pipelineChanged) return
            val pipeline = controller.gpuPipeline ?: return
            previewView.setTransform(null)
            if (sizeChanged || pipelineChanged || force) {
                // The GPU stage renders view-sized frames; a resized view
                // needs a resized EGL window surface.
                texture.setDefaultBufferSize(viewWidth, viewHeight)
                pipeline.setPreviewTarget(texture, viewWidth, viewHeight, gpuPreviewMapping())
            } else {
                pipeline.setPreviewTransform(gpuPreviewMapping())
            }
            pipeline.requestPreviewProbe(uprightRotation(config.cameraId))
            rememberApplied(viewWidth, viewHeight, display, gpu = true)
            Log.d(
                TAG,
                "> GPU preview mapping: view=${viewWidth}x$viewHeight, display=$display, " +
                        "upright=${uprightRotation(config.cameraId)}, " +
                        "outputRotation=${config.output.rotationDegrees}"
            )
            return
        }
        texture.getTransformMatrix(stMatrix)
        val matrixChanged = !stMatrix.contentEquals(appliedStMatrix)
        if (!force && !sizeChanged && !displayChanged && !pipelineChanged && !matrixChanged) {
            return
        }
        stMatrix.copyInto(appliedStMatrix)
        // Before the first camera frame the matrix is a placeholder, not a
        // measurement: keep the last measured orientation, or start from the
        // conventional "texture rotates by the sensor orientation" guess.
        val orientation = if (texture.timestamp != 0L) {
            SurfaceTextureMatrix.decode(stMatrix)
        } else {
            lastTextureOrientation ?: TextureOrientation.IDENTITY.copy(
                rotationDegrees = cameraFacts(config.cameraId).sensorOrientation
            )
        }
        lastTextureOrientation = orientation
        val upright = uprightRotation(config.cameraId)
        val source = config.sourceResolution
        val transform = PreviewGeometry.textureViewTransform(
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            bufferWidth = source.width,
            bufferHeight = source.height,
            textureRotation = orientation.rotationDegrees,
            textureMirrored = orientation.mirrored,
            uprightRotation = upright,
            scaleMode = ScaleMode.CROP
        )
        previewView.setTransform(
            Matrix().apply {
                setScale(transform.scaleX, transform.scaleY, viewWidth / 2f, viewHeight / 2f)
                postRotate(transform.rotationDegrees, viewWidth / 2f, viewHeight / 2f)
            }
        )
        rememberApplied(viewWidth, viewHeight, display, gpu = false)
        val description = "view=${viewWidth}x$viewHeight, source=${source.tag}, " +
                "display=$display, " +
                "sensor=${cameraFacts(config.cameraId).sensorOrientation}, " +
                "textureRotation=${orientation.rotationDegrees}, " +
                "textureMirrored=${orientation.mirrored}, upright=$upright, " +
                "viewScale=(${transform.scaleX},${transform.scaleY}), " +
                "viewRotation=${transform.rotationDegrees}"
        if (description != lastTransformLog) {
            lastTransformLog = description
            Log.d(
                TAG,
                "> Preview transform: $description, " +
                        "stMatrix=${stMatrix.joinToString(",") { "%.4f".format(it) }}"
            )
        }
    }

    private fun rememberApplied(width: Int, height: Int, display: Int, gpu: Boolean) {
        appliedViewWidth = width
        appliedViewHeight = height
        appliedDisplayRotation = display
        appliedForGpu = gpu
    }

    private val previewSurfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(
            surface: SurfaceTexture,
            width: Int,
            height: Int
        ) {
            Log.d(TAG, "> Preview SurfaceTexture available: ${width}x$height")
            activeConfig?.let(::prepareSurfaceForConfig)
            applyPreviewGeometry(force = true)
            controller.onPreviewAvailable()
        }

        override fun onSurfaceTextureSizeChanged(
            surface: SurfaceTexture,
            width: Int,
            height: Int
        ) {
            Log.d(
                TAG,
                "> Preview size changed: ${width}x$height, display=${displayRotationDegrees()}"
            )
            applyPreviewGeometry(force = false)
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            // The controller releases the texture once nothing produces into it.
            controller.onPreviewDestroyed(surface)
            return false
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
            // Cheap matrix comparison; re-derives the transform only when the
            // texture's own orientation/crop actually changes.
            applyPreviewGeometry(force = false)
        }
    }
}
