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
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.sam6fa50.protocam.gpu.GlTransformPipeline
import java.util.concurrent.Executors

/**
 * ProtoCam UI: selectors, status, photo, and record controls.
 *
 * This class owns views only. Mode discovery is [CameraModeDetector] /
 * [ModeCatalog], selection policy is [ModeSelection], camera and session
 * lifecycle is [CameraSessionController], geometry is [PreviewGeometry] /
 * [OutputTransforms], and device mechanics are behind [CaptureBackend].
 *
 * Launch extras (all optional; explicit values always win over detection):
 * `capture_backend`, `camera_id`, `high_speed_fps`,
 * `capture_width`/`capture_height` (camera *source* size),
 * `output_width`/`output_height`/`output_rotation`/`output_mirror`/
 * `output_scale`/`output_effect`/`test_pattern`/`force_gpu` (GPU *output*),
 * `rescan_modes`, `dump_qualification`, plus [ExperimentOptions].
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "ProtoCam"
        private const val EXTRA_CAPTURE_BACKEND = "capture_backend"
        private const val EXTRA_HIGH_SPEED_FPS = "high_speed_fps"
        private const val EXTRA_CAMERA_ID = "camera_id"
        private const val EXTRA_CAPTURE_WIDTH = "capture_width"
        private const val EXTRA_CAPTURE_HEIGHT = "capture_height"
        private const val EXTRA_OUTPUT_WIDTH = "output_width"
        private const val EXTRA_OUTPUT_HEIGHT = "output_height"
        private const val EXTRA_OUTPUT_ROTATION = "output_rotation"
        private const val EXTRA_OUTPUT_MIRROR = "output_mirror"
        private const val EXTRA_OUTPUT_SCALE = "output_scale"
        private const val EXTRA_OUTPUT_EFFECT = "output_effect"
        private const val EXTRA_TEST_PATTERN = "test_pattern"
        private const val EXTRA_FORCE_GPU = "force_gpu"
        private const val EXTRA_RESCAN_MODES = "rescan_modes"
        private const val EXTRA_DUMP_QUALIFICATION = "dump_qualification"
        private const val EXTRA_DUMP_CATALOG = "dump_catalog"

        /** Test-only: pin this activity to a display rotation (0/90/180/270). */
        private const val EXTRA_TEST_ORIENTATION = "test_orientation"
        private const val MAX_AUTOMATIC_FALLBACKS = 2

        /** Curated encoder output sizes offered by the output selector. */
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

    private data class OutputOption(val label: String, val spec: OutputSpec?)

    private lateinit var manager: CameraManager
    private lateinit var imageThread: HandlerThread
    private lateinit var imageHandler: Handler
    private lateinit var encoderThread: HandlerThread
    private lateinit var encoderHandler: Handler
    private val detectionExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ProtoCam-Detect")
    }

    private lateinit var previewView: TextureView
    private lateinit var statusView: TextView
    private lateinit var cameraSelector: Spinner
    private lateinit var fpsSelector: Spinner
    private lateinit var resolutionSelector: Spinner
    private lateinit var outputSelector: Spinner
    private lateinit var photoButton: Button
    private lateinit var recordButton: Button
    private lateinit var photoSaver: PhotoSaver
    private lateinit var qualificationStore: CaptureQualificationStore
    private lateinit var controller: CameraSessionController
    private lateinit var extras: ExperimentExtras
    private lateinit var options: ExperimentOptions

    private var backend: CaptureBackend? = null
    private var catalog: ModeCatalog? = null
    private var choice: ModeChoice? = null
    private var explicitOutput: OutputSpec? = null
    private var selectedOutput: OutputSpec? = null
    private var outputOptions = emptyList<OutputOption>()
    private var activeConfig: CaptureConfig? = null

    private var suppressSelectionEvents = 0
    private var recordingRequestedByUser = false
    private var captureReady = false
    private var headline = ""
    private var measuredFps: Double? = null
    private var lostSlots = 0L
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
            previewView.post { applyPreviewGeometry(force = false) }
        }
    }

    // --------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = getSystemService(CameraManager::class.java)
        extras = IntentExperimentExtras(intent)
        options = ExperimentOptions.from(extras)
        qualificationStore = CaptureQualificationStore.create(this)
        if (extras.boolean(EXTRA_RESCAN_MODES, false)) {
            qualificationStore.clear()
            CameraModeDetector.invalidateCache()
        }
        if (extras.boolean(EXTRA_DUMP_QUALIFICATION, false)) {
            qualificationStore.dump().forEach { line -> Log.i(TAG, "> QSTORE $line") }
        }

        if (intent.extras?.isEmpty == false) {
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

        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        previewView = findViewById(R.id.camera_preview)
        statusView = findViewById(R.id.camera_status)
        cameraSelector = findViewById(R.id.camera_selector)
        fpsSelector = findViewById(R.id.fps_selector)
        resolutionSelector = findViewById(R.id.resolution_selector)
        outputSelector = findViewById(R.id.output_selector)
        photoButton = findViewById(R.id.photo_button)
        recordButton = findViewById(R.id.record_button)
        photoSaver = PhotoSaver(this)
        controller = CameraSessionController(
            context = this,
            manager = manager,
            imageHandler = imageHandler,
            encoderHandler = encoderHandler,
            qualificationStore = qualificationStore,
            listener = controllerListener
        )
        previewView.surfaceTextureListener = previewSurfaceTextureListener
        photoButton.setOnClickListener { capturePhoto() }
        recordButton.setOnClickListener { toggleRecording() }
        findViewById<View>(R.id.status_panel).setOnLongClickListener {
            rescanModes()
            true
        }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        getSystemService(DisplayManager::class.java)
            .registerDisplayListener(displayListener, Handler(mainLooper))

        setSelectorsEnabled(false)
        setHeadline(getString(R.string.detecting_modes))
        Log.d(
            TAG,
            "> Activity created: requestedBackend=${extras.string(EXTRA_CAPTURE_BACKEND)}, " +
                    "options=$options, permission=${hasCameraPermission()}"
        )
        startDetection()

        if (!hasCameraPermission()) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    /**
     * A second `am start` with new extras re-selects camera, rate, source
     * and output at runtime through the same path as the on-screen
     * selectors, so explicit ADB overrides and switching can be automated.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (recordingRequestedByUser) {
            // Same rule as the selectors: locked while a take is recording.
            Log.w(TAG, "> Ignoring new launch extras while recording")
            return
        }
        setIntent(intent)
        extras = IntentExperimentExtras(intent)
        options = ExperimentOptions.from(extras)
        autoRecordDone = false
        autoPhotoDone = false
        applyTestOrientation()
        val selectedBackend = backend
        val requestedBackendId = extras.string(EXTRA_CAPTURE_BACKEND)
        if (selectedBackend == null || catalog == null ||
            (requestedBackendId != null && requestedBackendId != selectedBackend.id)
        ) {
            setSelectorsEnabled(false)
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
        when (extras.int(EXTRA_TEST_ORIENTATION, -1)) {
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
        controller.setWanted(true)
    }

    private fun refreshAirplaneMode() {
        val on = DeviceStateProbe.airplaneModeOn(this)
        if (on != airplaneModeOn) Log.d(TAG, "> Airplane mode ${if (on) "on" else "off"}")
        airplaneModeOn = on
        renderStatus()
    }

    override fun onStop() {
        unregisterReceiver(airplaneModeReceiver)
        controller.stopRecording()
        controller.setWanted(false)
        super.onStop()
    }

    override fun onDestroy() {
        destroyed = true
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
        val requestedBackendId = extras.string(EXTRA_CAPTURE_BACKEND)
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

    private fun onCatalogReady(selectedBackend: CaptureBackend, detectedCatalog: ModeCatalog) {
        backend = selectedBackend
        catalog = detectedCatalog
        val requestedFps = if (extras.has(EXTRA_HIGH_SPEED_FPS)) {
            extras.int(EXTRA_HIGH_SPEED_FPS, 0)
        } else {
            null
        }
        Log.d(
            TAG,
            "> Mode catalog ready: backend=${selectedBackend.id} v${selectedBackend.version}, " +
                    "modes=${detectedCatalog.modes.size}, " +
                    "usable=${detectedCatalog.usableModes.size}, " +
                    "cameras=${detectedCatalog.cameraIds()}, " +
                    "backendPreferredCamera=${detectedCatalog.backendPreferredCameraId}"
        )

        if (extras.boolean(EXTRA_DUMP_CATALOG, false)) dumpCatalog(detectedCatalog)

        val request = ModeRequest(
            cameraId = extras.string(EXTRA_CAMERA_ID),
            fps = requestedFps,
            width = extras.int(EXTRA_CAPTURE_WIDTH, 0).takeIf { it > 0 },
            height = extras.int(EXTRA_CAPTURE_HEIGHT, 0).takeIf { it > 0 }
        )
        val initial = ModeSelection.initial(detectedCatalog, request)
        if (initial == null) {
            setHeadline("No legal high-speed mode for backend ${selectedBackend.id}")
            return
        }
        initial.notes.forEach { note -> Log.w(TAG, "> Mode request adjusted: $note") }
        choice = initial
        explicitOutput = parseExplicitOutput(initial)
        selectedOutput = explicitOutput
        rebuildSelectors()
        applyCaptureConfig()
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
    private fun rescanModes() {
        if (recordingRequestedByUser) return
        qualificationStore.clear()
        CameraModeDetector.invalidateCache()
        failedThisLaunch.clear()
        automaticFallbacks = 0
        Toast.makeText(this, R.string.observations_cleared, Toast.LENGTH_SHORT).show()
        setSelectorsEnabled(false)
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

    private fun parseExplicitOutput(mode: ModeChoice): OutputSpec? {
        val width = extras.int(EXTRA_OUTPUT_WIDTH, 0)
        val height = extras.int(EXTRA_OUTPUT_HEIGHT, 0)
        val testPattern = extras.boolean(EXTRA_TEST_PATTERN, false)
        val forceGpu = extras.boolean(EXTRA_FORCE_GPU, false)
        val mirror = extras.boolean(EXTRA_OUTPUT_MIRROR, false)
        val effect = when (extras.string(EXTRA_OUTPUT_EFFECT)?.lowercase()) {
            "mono", "monochrome" -> FrameEffect.MONOCHROME
            else -> FrameEffect.NONE
        }
        val rotationExtra = extras.int(EXTRA_OUTPUT_ROTATION, -1)
        val hasAny = width > 0 || height > 0 || testPattern || forceGpu || mirror ||
                effect != FrameEffect.NONE || rotationExtra >= 0
        if (!hasAny) return null

        var resolution = if (width > 0 && height > 0) {
            CaptureResolution(width, height)
        } else {
            mode.resolution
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
        val rotation = when (rotationExtra) {
            0, 90, 180, 270 -> rotationExtra
            else -> defaultOutputRotation(mode.cameraId, resolution)
        }
        return OutputSpec(
            resolution = resolution,
            rotationDegrees = rotation,
            mirror = mirror,
            scaleMode = if (extras.string(EXTRA_OUTPUT_SCALE)?.lowercase() == "fit") {
                ScaleMode.FIT
            } else {
                ScaleMode.CROP
            },
            effect = effect,
            testPattern = testPattern,
            forceGpu = forceGpu
        )
    }

    /** Portrait outputs are rotated upright for the device's natural orientation. */
    private fun defaultOutputRotation(cameraId: String, output: CaptureResolution): Int {
        if (output.height <= output.width) return 0
        val facts = cameraFacts(cameraId)
        return PreviewGeometry.uprightRotation(facts.sensorOrientation, 0, facts.frontFacing)
    }

    private fun buildOutputOptions(mode: ModeChoice): List<OutputOption> = buildList {
        add(OutputOption("→ source size", null))
        explicitOutput?.let { spec ->
            add(OutputOption("→ ${spec.resolution.label}*", spec))
        }
        CURATED_OUTPUTS
            .filter { output -> output != mode.resolution }
            .filter { output -> EncoderCapabilities.supports(output, mode.fps) }
            .forEach { output ->
                add(
                    OutputOption(
                        "→ ${output.label}",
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
            options = options,
            extras = extras,
            explicitMode = mode.explicit
        )
        activeConfig = config
        captureReady = false
        measuredFps = null
        lostSlots = 0L
        updateButtons()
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

    // ----------------------------------------------------------------- selectors

    private fun rebuildSelectors() {
        val modes = catalog ?: return
        val mode = choice ?: return
        suppressSelectionEvents++

        val cameraIds = modes.cameraIds()
        bind(
            cameraSelector,
            cameraIds.map { cameraId ->
                val facts = modes.cameras[cameraId]
                "Cam $cameraId ${facts?.facingLabel.orEmpty()}"
            },
            cameraIds.indexOf(mode.cameraId)
        ) { position ->
            ModeSelection.afterCameraChange(modes, currentChoice(), cameraIds[position])
        }

        val rates = modes.frameRates(mode.cameraId)
        bind(
            fpsSelector,
            rates.map { fps ->
                val cadence = modes.cadence(mode.cameraId, fps)
                if (cadence != null && !cadence.isExactRequestedRate) {
                    "$fps → ${"%.3f".format(cadence.effectiveFps)}"
                } else {
                    "$fps FPS"
                }
            },
            rates.indexOf(mode.fps)
        ) { position ->
            ModeSelection.afterFrameRateChange(modes, currentChoice(), rates[position])
        }

        val resolutions = modes.resolutions(mode.cameraId, mode.fps)
        bind(
            resolutionSelector,
            resolutions.map { resolution ->
                val state = modes.mode(mode.cameraId, mode.fps, resolution)?.qualification
                "${resolution.label}${state?.marker.orEmpty()}"
            },
            resolutions.indexOf(mode.resolution)
        ) { position ->
            ModeSelection.afterResolutionChange(modes, currentChoice(), resolutions[position])
        }

        // An output choice survives a source change only while still encodable.
        selectedOutput = selectedOutput?.takeIf { spec ->
            EncoderCapabilities.supports(spec.resolution, mode.fps)
        }
        outputOptions = buildOutputOptions(mode)
        val outputIndex = outputOptions.indexOfFirst { it.spec == selectedOutput }
            .coerceAtLeast(0)
        selectedOutput = outputOptions[outputIndex].spec
        outputSelector.adapter = adapterOf(outputOptions.map(OutputOption::label))
        outputSelector.setSelection(outputIndex, false)
        outputSelector.onItemSelectedListener = selectionListener { position ->
            val spec = outputOptions[position].spec
            if (spec != selectedOutput && !recordingRequestedByUser) {
                selectedOutput = spec
                applyCaptureConfig()
            }
        }

        setSelectorsEnabled(!recordingRequestedByUser)
        cameraSelector.post { suppressSelectionEvents-- }
    }

    private fun currentChoice(): ModeChoice = requireNotNull(choice)

    private fun bind(
        spinner: Spinner,
        labels: List<String>,
        selectedIndex: Int,
        onSelected: (Int) -> ModeChoice?
    ) {
        spinner.adapter = adapterOf(labels)
        spinner.setSelection(selectedIndex.coerceAtLeast(0), false)
        spinner.onItemSelectedListener = selectionListener { position ->
            val next = onSelected(position)
            val current = currentChoice()
            if (next != null && !recordingRequestedByUser &&
                !next.sameMode(current.cameraId, current.fps, current.resolution)
            ) {
                choice = next
                rebuildSelectors()
                applyCaptureConfig()
            }
        }
    }

    private fun adapterOf(labels: List<String>) = ArrayAdapter(
        this,
        R.layout.spinner_item,
        labels
    ).apply {
        setDropDownViewResource(R.layout.spinner_item)
    }

    private fun selectionListener(onSelected: (Int) -> Unit) =
        object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                if (suppressSelectionEvents == 0) onSelected(position)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

    private fun setSelectorsEnabled(enabled: Boolean) {
        val available = enabled && catalog != null && choice != null
        cameraSelector.isEnabled = available
        fpsSelector.isEnabled = available
        resolutionSelector.isEnabled = available
        outputSelector.isEnabled = available
    }

    private fun updateButtons() {
        val recorder = captureReady && controller.isRecorderAvailable
        photoButton.isEnabled = recorder
        recordButton.isEnabled = recorder
        recordButton.text = getString(
            if (recordingRequestedByUser) R.string.stop else R.string.record
        )
    }

    // -------------------------------------------------------------------- status

    private fun setHeadline(text: String) {
        headline = text
        renderStatus()
    }

    /**
     * Every status states backend, camera, source and output resolution,
     * requested/effective/measured cadence, and the guarantee class.
     */
    private fun renderStatus() {
        val config = activeConfig
        if (config == null) {
            statusView.text = headline
            return
        }
        val cadence = config.cadence
        statusView.text = buildString {
            append(headline)
            append('\n')
            append("${config.backend.id} • cam ${config.cameraId}")
            append('\n')
            append(
                "src ${config.sourceResolution.label} → out " +
                        "${config.output.resolution.label} (${config.pipelineLabel})"
            )
            append('\n')
            append(
                "req ${cadence.requestedFps} → ${"%.3f".format(cadence.effectiveFps)} FPS" +
                        " • meas ${measuredFps?.let { "%.3f".format(it) } ?: "…"}"
            )
            // Never let the guarantee label hide observed temporal loss.
            if (lostSlots > 0L) append(" • LOST $lostSlots")
            append('\n')
            append(cadence.guarantee.name)
            RadioAdvisory.hint(cadence.guarantee, airplaneModeOn == true)?.let { hint ->
                append('\n')
                append(hint)
            }
        }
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
            updateButtons()
            applyPreviewGeometry(force = true)
            runAutomation(config)
        }

        override fun onCaptureStopped() {
            captureReady = false
            updateButtons()
        }

        override fun onMeasuredCadence(fps: Double, missingSlots: Long) {
            measuredFps = fps
            lostSlots = missingSlots
            renderStatus()
        }

        override fun onModeFailed(
            config: CaptureConfig,
            reason: String,
            state: CaptureQualification
        ) {
            setHeadline("Mode failed: $reason")
            handleModeFailure(config)
        }

        override fun onRecordingStarted() {
            setHeadline("Recording")
            updateButtons()
        }

        override fun onRecordingFinished(uri: Uri?) {
            endRecordingUi()
            setHeadline(if (uri != null) "Saved to Movies/ProtoCam" else "Recording discarded")
        }

        override fun onRecorderError(message: String) {
            endRecordingUi()
            setHeadline(message)
        }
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
        if (!controller.isRecorderAvailable) return
        if (recordingRequestedByUser) {
            setHeadline("Finalizing…")
            recordButton.isEnabled = false
            controller.stopRecording()
        } else {
            val config = activeConfig ?: return
            recordingRequestedByUser = true
            setSelectorsEnabled(false)
            setHeadline("Preparing recording…")
            updateButtons()
            if (!controller.startRecording(recordingOrientationHint(config))) endRecordingUi()
        }
    }

    private fun endRecordingUi() {
        recordingRequestedByUser = false
        setSelectorsEnabled(true)
        updateButtons()
    }

    /** Rotation metadata that makes the take play upright as currently held. */
    private fun recordingOrientationHint(config: CaptureConfig): Int =
        if (config.usesGpu) outputDisplayRotation(config) else uprightRotation(config.cameraId)

    /** Rotation that shows the GPU output image upright on the current display. */
    private fun outputDisplayRotation(config: CaptureConfig): Int =
        (uprightRotation(config.cameraId) - config.output.rotationDegrees + 360) % 360

    private fun runAutomation(config: CaptureConfig) {
        if (options.autoRecordSeconds > 0 && !autoRecordDone) {
            autoRecordDone = true
            previewView.postDelayed({
                if (!destroyed && !recordingRequestedByUser) {
                    Log.d(TAG, "> Automation: starting ${options.autoRecordSeconds}s take")
                    toggleRecording()
                    previewView.postDelayed({
                        if (!destroyed && recordingRequestedByUser) toggleRecording()
                    }, options.autoRecordSeconds * 1_000L)
                }
            }, 1_500L)
        }
        if (options.autoPhotoAtSeconds > 0 && !autoPhotoDone) {
            autoPhotoDone = true
            previewView.postDelayed({
                if (!destroyed) {
                    Log.d(TAG, "> Automation: photo, ${config.modeTag()}")
                    capturePhoto()
                }
            }, options.autoPhotoAtSeconds * 1_000L)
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
        if (!previewView.isAvailable || !photoButton.isEnabled) return
        photoButton.isEnabled = false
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
        val bitmap = Bitmap.createBitmap(
            if (quarterTurn) source.height else source.width,
            if (quarterTurn) source.width else source.height,
            Bitmap.Config.ARGB_8888
        )
        previewView.getBitmap(bitmap)
        val rotation = (upright - orientation.rotationDegrees + 360) % 360
        imageHandler.post { savePhoto(bitmap, rotation, config, evidence) }
    }

    /** UI-thread snapshot of geometry and layout state for the photo evidence line. */
    private fun photoEvidence(config: CaptureConfig): String =
        "display=${displayRotationDegrees()}, " +
                "view=${previewView.width}x${previewView.height}, " +
                "appliedGeometry=${appliedViewWidth}x$appliedViewHeight@" +
                "$appliedDisplayRotation, " +
                "previewTransform{${if (config.usesGpu) "gl-fit" else lastTransformLog}}, " +
                "ui{${uiLayoutReport()}}, measured=${measuredFps ?: "n/a"}"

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
        if (!recordingRequestedByUser) setHeadline(message)
        updateButtons()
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

    /**
     * Numeric check that the overlays fit the current orientation: both
     * panels inside the inset-padded root, and not overlapping each other.
     * Replaces a visual check so no screen capture is required.
     */
    private fun uiLayoutReport(): String {
        val root = findViewById<View>(R.id.main)
        val status = findViewById<View>(R.id.status_panel)
        val controls = findViewById<View>(R.id.control_panel)
        fun bounds(view: View) = Rect(view.left, view.top, view.right, view.bottom)
        val safe = Rect(
            root.paddingLeft,
            root.paddingTop,
            root.width - root.paddingRight,
            root.height - root.paddingBottom
        )
        val statusBounds = bounds(status)
        val controlBounds = bounds(controls)
        val inBounds = safe.contains(statusBounds) && safe.contains(controlBounds)
        val overlap = Rect.intersects(statusBounds, controlBounds)
        return "root=${root.width}x${root.height}, safe=${safe.toShortString()}, " +
                "status=${statusBounds.toShortString()}, " +
                "controls=${controlBounds.toShortString()}, inBounds=$inBounds, overlap=$overlap"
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
