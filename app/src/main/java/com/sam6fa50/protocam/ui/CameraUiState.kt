package com.sam6fa50.protocam.ui

import com.sam6fa50.protocam.CadenceGuarantee
import com.sam6fa50.protocam.CaptureConfig
import com.sam6fa50.protocam.RadioAdvisory

/** The four quick controls, in display order. */
internal enum class ControlId { CAMERA, FPS, SOURCE, OUTPUT }

internal data class ChoiceItem(val label: String, val detail: String? = null)

/** One quick-control chip and the legal choices its sheet offers. */
internal data class QuickControl(
    val id: ControlId,
    val value: String,
    val items: List<ChoiceItem>,
    val selectedIndex: Int
)

internal enum class HudTone { CLEAN, LOSS, FAILURE }

/** Cadence telemetry: one compact line, plus detail lines when expanded. */
internal data class HudState(
    val compact: String,
    val tone: HudTone,
    val details: List<String>
)

/** Everything the camera screen draws. Immutable; the activity replaces it. */
internal data class CameraUiState(
    /** Latest status message ("Ready", "Recording", "Mode failed: …"). */
    val headline: String = "",
    /** Null until a capture configuration exists; the HUD then shows [headline]. */
    val hud: HudState? = null,
    val controls: List<QuickControl> = emptyList(),
    val controlsEnabled: Boolean = false,
    val photoEnabled: Boolean = false,
    val recordEnabled: Boolean = false,
    val recording: Boolean = false,
    /** `SystemClock.elapsedRealtime()` when the take started, for the timer. */
    val recordingSinceMs: Long? = null,
    /** Short-lived confirmation ("Saved to Movies/ProtoCam"). */
    val banner: String? = null,
    /** Read-only build facts for the settings sheet. */
    val buildInfo: List<String> = emptyList(),
    /** Landscape rail on the start edge (camera cutout on the end edge). */
    val railOnStart: Boolean = false,
    /** CV capture preset in effect (measurement settings, not looks). */
    val cvPreset: Boolean = false,
    /** The preset came from a launch extra; the switch cannot change it. */
    val cvPresetFromLaunch: Boolean = false,
    /** Operator labels written into each take's sidecar. */
    val takeLabels: Map<String, String> = emptyMap(),
    /** Lab: the 100 FPS RAW10 burst can run on this device. */
    val rawBurstAvailable: Boolean = false,
    /** Record starts a RAW10 burst instead of a video take. */
    val rawBurstMode: Boolean = false,
    val rawBurstSeconds: Int = 5,
    /** Storage the burst needs, as text ("7.9 GB"). */
    val rawBurstEstimate: String = "",
    /** Manual exposure in ms and ISO as typed; empty = auto. */
    val manualExposureMs: String = "",
    val manualIso: String = ""
)

internal class CameraActions(
    val onSelect: (ControlId, Int) -> Unit = { _, _ -> },
    val onPhoto: () -> Unit = {},
    val onRecord: () -> Unit = {},
    val onRescan: () -> Unit = {},
    val onCvPresetChange: (Boolean) -> Unit = {},
    val onTakeLabelChange: (String, String) -> Unit = { _, _ -> },
    val onRawBurstModeChange: (Boolean) -> Unit = {},
    val onRawBurstSecondsChange: (String) -> Unit = {},
    val onExposureChange: (String) -> Unit = {},
    val onIsoChange: (String) -> Unit = {},
    val onBannerShown: () -> Unit = {}
)

/** Pure formatting of the cadence HUD, so it is unit-testable. */
internal object HudFormatter {
    fun shortGuarantee(guarantee: CadenceGuarantee): String = when (guarantee) {
        CadenceGuarantee.PUBLICLY_ADVERTISED -> "advertised"
        CadenceGuarantee.QUALIFIED_SENSOR_EXACT -> "exact"
        CadenceGuarantee.QUALIFIED_LINE_QUANTIZED -> "line-quantized"
        CadenceGuarantee.EXPERIMENTAL_UNQUALIFIED -> "experimental"
    }

    fun hud(
        config: CaptureConfig,
        headline: String,
        measuredFps: Double?,
        lostSlots: Long,
        failed: Boolean,
        airplaneModeOn: Boolean
    ): HudState {
        val cadence = config.cadence
        val measured = measuredFps?.let { "%.3f".format(it) } ?: "…"
        val guarantee = shortGuarantee(cadence.guarantee)
        val tone = when {
            failed -> HudTone.FAILURE
            lostSlots > 0L -> HudTone.LOSS
            else -> HudTone.CLEAN
        }
        val details = buildList {
            if (headline.isNotEmpty()) add(headline)
            add("${config.backend.id} · cam ${config.cameraId}")
            add(
                "src ${config.sourceResolution.label} → out " +
                        "${config.output.resolution.label} (${config.pipelineLabel})"
            )
            add("req ${cadence.requestedFps} → ${"%.3f".format(cadence.effectiveFps)} FPS")
            add("measured $measured FPS")
            add(cadence.guarantee.name)
            // Never let the guarantee label hide observed temporal loss.
            add("LOST $lostSlots")
            RadioAdvisory.hint(cadence.guarantee, airplaneModeOn)?.let(::add)
        }
        return HudState("$measured · $guarantee · LOST $lostSlots", tone, details)
    }
}
