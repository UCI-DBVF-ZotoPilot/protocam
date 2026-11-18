package com.sam6fa50.protocam

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log

/** One backend-legal mode joined with what has been observed locally. */
internal data class DetectedCaptureMode(
    val identity: CaptureModeIdentity,
    val cadence: CadenceDescription,
    val isBackendDefaultRate: Boolean,
    val qualification: CaptureQualification = CaptureQualification.ADVERTISED
)

/** Static facts about a camera that the UI and transforms need. */
internal data class CameraFacts(
    val cameraId: String,
    val sensorOrientation: Int,
    val frontFacing: Boolean,
    val facingLabel: String,
    val physicalCameraIds: List<String>
)

/**
 * The single legal-mode catalog. UI choices, default selection, backend
 * planning, and qualification all read this one structure.
 */
internal class ModeCatalog(
    val modes: List<DetectedCaptureMode>,
    val cameras: Map<String, CameraFacts>,
    val backendPreferredCameraId: String?
) {
    /** Modes not currently marked failed; everything if every mode has failed. */
    val usableModes: List<DetectedCaptureMode> =
        modes.filterNot { mode -> mode.qualification.isFailed }.ifEmpty { modes }

    fun cameraIds(): List<String> = modes.map { it.identity.cameraId }.distinct()

    fun frameRates(cameraId: String): List<Int> = modes
        .filter { it.identity.cameraId == cameraId }
        .map { it.identity.fps }
        .distinct()
        .sorted()

    fun resolutions(cameraId: String, fps: Int): List<CaptureResolution> = modes
        .filter { it.identity.cameraId == cameraId && it.identity.fps == fps }
        .map { it.identity.resolution }
        .distinct()
        .sortedWith(CaptureResolution.LARGEST_FIRST)

    fun mode(cameraId: String, fps: Int, resolution: CaptureResolution): DetectedCaptureMode? =
        modes.firstOrNull { mode ->
            mode.identity.cameraId == cameraId && mode.identity.fps == fps &&
                    mode.identity.resolution == resolution
        }

    fun cadence(cameraId: String, fps: Int): CadenceDescription? = modes.firstOrNull { mode ->
        mode.identity.cameraId == cameraId && mode.identity.fps == fps
    }?.cadence

    fun isLogicalMultiCamera(cameraId: String): Boolean =
        cameras[cameraId]?.physicalCameraIds?.isNotEmpty() == true

    /**
     * Best mode under the optional constraints. Local observations outrank
     * metadata; the backend's preferred camera and default rate break ties.
     * No camera ID ordering is assumed.
     */
    fun preferredMode(
        cameraId: String? = null,
        fps: Int? = null,
        excluding: Set<CaptureModeIdentity> = emptySet()
    ): DetectedCaptureMode? {
        val candidates = modes.filter { mode ->
            (cameraId == null || mode.identity.cameraId == cameraId) &&
                    (fps == null || mode.identity.fps == fps) &&
                    mode.identity !in excluding
        }
        val usable = candidates.filterNot { it.qualification.isFailed }.ifEmpty { candidates }
        // A camera that already failed one advertised mode is less trustworthy
        // than one with no failures, so untested modes on it are tried last.
        val camerasWithFailures = modes
            .filter { it.qualification.isFailed }
            .map { it.identity.cameraId }
            .toSet()
        return usable.maxWithOrNull(
            // Smoke-working and temporally-qualified rank together so that
            // long test runs do not move the default away from the backend's
            // preferred mode.
            compareBy<DetectedCaptureMode> { mode -> minOf(mode.qualification.rank, 2) }
                .thenBy { mode ->
                    if (mode.identity.cameraId in camerasWithFailures) 0 else 1
                }
                // Advertised-only modes on a logical multi-camera are low trust:
                // on the OnePlus, logical camera 0 advertises high-speed modes,
                // never delivers a frame, and closing it stalls the camera
                // service for about a minute. Try physical cameras first; a
                // logical camera still wins once it has worked locally.
                .thenBy { mode -> if (isLogicalMultiCamera(mode.identity.cameraId)) 0 else 1 }
                .thenBy { mode ->
                    if (mode.identity.cameraId == backendPreferredCameraId) 1 else 0
                }
                .thenBy { mode -> if (mode.isBackendDefaultRate) 1 else 0 }
                .thenBy { mode -> if (mode.identity.resolution == CaptureResolution.HD) 1 else 0 }
                .thenBy { mode -> mode.identity.resolution.area }
        )
    }
}

/**
 * Enumerates backend-compatible camera/rate/source-size combinations and
 * intersects them with encoder support. Enumeration is metadata plus codec
 * capability queries, so it runs off the main thread and is cached per
 * backend for the life of the process.
 */
internal class CameraModeDetector(
    private val manager: CameraManager,
    private val backend: CaptureBackend
) {
    /** Advertised modes (qualification not yet joined) and facts for cameras that have any. */
    private data class Scan(val modes: List<DetectedCaptureMode>, val cameras: Map<String, CameraFacts>)

    companion object {
        private const val TAG = "ProtoCam"
        private val scanCache = HashMap<String, Scan>()

        fun invalidateCache() = synchronized(scanCache) { scanCache.clear() }
    }

    /** Metadata/codec scan; cached. Do not call on the main thread. */
    private fun advertised(): Scan = synchronized(scanCache) {
        scanCache.getOrPut(backend.id) { scan() }
    }

    private fun scan(): Scan {
        val startNs = System.nanoTime()
        val facts = LinkedHashMap<String, CameraFacts>()
        val modes = manager.cameraIdList.flatMap { cameraId ->
            runCatching {
                val characteristics = manager.getCameraCharacteristics(cameraId)
                val defaultFps = backend.defaultFrameRate(cameraId, characteristics)
                val cameraModes = backend.selectableFrameRates(cameraId, characteristics)
                    .flatMap { fps ->
                        val cadence = backend.cadenceFor(cameraId, characteristics, fps)
                        backend.selectableResolutions(cameraId, characteristics, fps)
                            .filter { resolution ->
                                EncoderCapabilities.supports(resolution, fps)
                            }
                            .map { resolution ->
                                DetectedCaptureMode(
                                    identity = CaptureModeIdentity(
                                        backendId = backend.id,
                                        backendVersion = backend.version,
                                        cameraId = cameraId,
                                        resolution = resolution,
                                        fps = fps
                                    ),
                                    cadence = cadence,
                                    isBackendDefaultRate = fps == defaultFps
                                )
                            }
                    }
                if (cameraModes.isNotEmpty()) facts[cameraId] = cameraFacts(cameraId, characteristics)
                cameraModes
            }.onFailure { error ->
                Log.w(TAG, "> Unable to inspect camera $cameraId for backend ${backend.id}", error)
            }.getOrDefault(emptyList())
        }
        Log.d(
            TAG,
            "> Mode scan: backend=${backend.id}, modes=${modes.size}, " +
                    "cameras=${facts.keys}, elapsedMs=${(System.nanoTime() - startNs) / 1_000_000}"
        )
        return Scan(modes, facts)
    }

    /** Joins the cached advertised scan with current local observations. */
    fun detect(store: CaptureQualificationStore): ModeCatalog {
        val scan = advertised()
        return ModeCatalog(
            modes = scan.modes.map { mode ->
                mode.copy(qualification = store.qualification(mode.identity))
            },
            cameras = scan.cameras,
            backendPreferredCameraId = backend.preferredCameraId(manager)
        )
    }

    private fun cameraFacts(
        cameraId: String,
        characteristics: CameraCharacteristics
    ): CameraFacts {
        val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
        return CameraFacts(
            cameraId = cameraId,
            sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
            frontFacing = facing == CameraCharacteristics.LENS_FACING_FRONT,
            facingLabel = when (facing) {
                CameraCharacteristics.LENS_FACING_FRONT -> "front"
                CameraCharacteristics.LENS_FACING_BACK -> "back"
                CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                else -> "unknown"
            },
            physicalCameraIds = characteristics.physicalCameraIds.sorted()
        )
    }
}
