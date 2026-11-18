package com.sam6fa50.protocam

/** Explicit launch overrides (ADB extras). Null fields mean "no override". */
internal data class ModeRequest(
    val cameraId: String? = null,
    val fps: Int? = null,
    val width: Int? = null,
    val height: Int? = null
) {
    val isExplicit: Boolean
        get() = cameraId != null || fps != null || width != null || height != null
}

internal data class ModeChoice(
    val cameraId: String,
    val fps: Int,
    val resolution: CaptureResolution,
    /** True when any part came from an explicit override; disables auto-fallback. */
    val explicit: Boolean,
    val notes: List<String> = emptyList()
) {
    /** Same camera, rate, and source size; ignores how the choice was made. */
    fun sameMode(cameraId: String, fps: Int, resolution: CaptureResolution): Boolean =
        this.cameraId == cameraId && this.fps == fps && this.resolution == resolution
}

/**
 * Pure selection policy over the one [ModeCatalog]. The initial choice and
 * every selector change go through here, so the UI can never offer or pick a
 * mode the catalog does not contain.
 */
internal object ModeSelection {
    fun initial(
        catalog: ModeCatalog,
        request: ModeRequest = ModeRequest(),
        excluding: Set<CaptureModeIdentity> = emptySet()
    ): ModeChoice? {
        if (catalog.modes.isEmpty()) return null
        val notes = ArrayList<String>()
        val overall = catalog.preferredMode(excluding = excluding) ?: return null

        val cameraId = request.cameraId?.takeIf { it in catalog.cameraIds() }
            ?: overall.identity.cameraId
        if (request.cameraId != null && request.cameraId != cameraId) {
            notes += "camera ${request.cameraId} has no legal mode; using $cameraId"
        }

        val cameraRates = catalog.frameRates(cameraId)
        val fps = request.fps?.takeIf { it in cameraRates }
            ?: catalog.preferredMode(cameraId = cameraId, excluding = excluding)?.identity?.fps
            ?: cameraRates.first()
        if (request.fps != null && request.fps != fps) {
            notes += "${request.fps} FPS is not legal on camera $cameraId; using $fps"
        }

        val resolutions = catalog.resolutions(cameraId, fps)
        val requested = if (request.width != null && request.height != null) {
            runCatching { CaptureResolution(request.width, request.height) }.getOrNull()
        } else {
            null
        }
        val resolution = requested?.takeIf { it in resolutions }
            ?: catalog.preferredMode(cameraId, fps, excluding)?.identity?.resolution
            ?: resolutions.first()
        if (requested != null && requested != resolution) {
            notes += "${requested.label} is not legal at $fps FPS; using ${resolution.label}"
        }
        return ModeChoice(cameraId, fps, resolution, request.isExplicit, notes)
    }

    fun afterCameraChange(
        catalog: ModeCatalog,
        current: ModeChoice,
        cameraId: String
    ): ModeChoice? {
        val rates = catalog.frameRates(cameraId)
        if (rates.isEmpty()) return null
        val fps = current.fps.takeIf { it in rates }
            ?: catalog.preferredMode(cameraId = cameraId)?.identity?.fps
            ?: rates.first()
        return ModeChoice(cameraId, fps, resolutionFor(catalog, cameraId, fps, current), false)
    }

    fun afterFrameRateChange(
        catalog: ModeCatalog,
        current: ModeChoice,
        fps: Int
    ): ModeChoice? {
        if (fps !in catalog.frameRates(current.cameraId)) return null
        return ModeChoice(
            current.cameraId,
            fps,
            resolutionFor(catalog, current.cameraId, fps, current),
            false
        )
    }

    fun afterResolutionChange(
        catalog: ModeCatalog,
        current: ModeChoice,
        resolution: CaptureResolution
    ): ModeChoice? {
        if (resolution !in catalog.resolutions(current.cameraId, current.fps)) return null
        return current.copy(resolution = resolution, explicit = false, notes = emptyList())
    }

    private fun resolutionFor(
        catalog: ModeCatalog,
        cameraId: String,
        fps: Int,
        current: ModeChoice
    ): CaptureResolution {
        val resolutions = catalog.resolutions(cameraId, fps)
        return current.resolution.takeIf { it in resolutions }
            ?: catalog.preferredMode(cameraId, fps)?.identity?.resolution
            ?: resolutions.first()
    }
}
