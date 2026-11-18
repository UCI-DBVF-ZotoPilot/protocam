package com.sam6fa50.protocam.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import com.sam6fa50.protocam.CadenceDescription
import com.sam6fa50.protocam.CadenceGuarantee
import com.sam6fa50.protocam.CaptureConfig
import com.sam6fa50.protocam.CaptureResolution
import com.sam6fa50.protocam.OutputSpec
import com.sam6fa50.protocam.PublicCamera2Backend
import com.sam6fa50.protocam.RunOptions
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Renders every screen state to `app/build/roborazzi/` on the development
 * computer, so the UI can be reviewed without capturing the phone's screen.
 * Phone-sized: 411x891 dp portrait, 891x411 dp landscape.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xxhdpi")
class CameraScreenRenderTest {
    @get:Rule
    val compose = createComposeRule()

    private val config = CaptureConfig(
        backend = PublicCamera2Backend,
        cameraId = "2",
        requestedFps = 100,
        sourceResolution = CaptureResolution(1280, 720),
        output = OutputSpec.direct(CaptureResolution(1280, 720)),
        cadence = CadenceDescription(100, 100.0, CadenceGuarantee.QUALIFIED_SENSOR_EXACT),
        options = RunOptions()
    )

    private val controls = listOf(
        QuickControl(
            ControlId.CAMERA, "Cam 2",
            listOf(ChoiceItem("Cam 0", "back · logical"), ChoiceItem("Cam 2", "back")), 1
        ),
        QuickControl(
            ControlId.FPS, "100",
            listOf(
                ChoiceItem("64"), ChoiceItem("90", "→ 90.014"), ChoiceItem("100"),
                ChoiceItem("110", "→ 110.029"), ChoiceItem("120"), ChoiceItem("240")
            ),
            2
        ),
        QuickControl(
            ControlId.SOURCE, "1280×720 ✓",
            listOf(
                ChoiceItem("3840×2160"), ChoiceItem("1920×1080 ✓"), ChoiceItem("1280×720 ✓"),
                ChoiceItem("640×480")
            ),
            2
        ),
        QuickControl(
            ControlId.OUTPUT, "Source",
            listOf(ChoiceItem("Source size"), ChoiceItem("1280×800", "GPU"), ChoiceItem("1920×1080", "GPU")),
            0
        )
    )

    private fun state(
        lost: Long = 0,
        failed: Boolean = false,
        recording: Boolean = false,
        headline: String = "Ready",
        banner: String? = null,
        railOnStart: Boolean = false
    ) = CameraUiState(
        headline = headline,
        hud = HudFormatter.hud(config, headline, 100.0, lost, failed, airplaneModeOn = false),
        controls = controls,
        controlsEnabled = !recording,
        photoEnabled = true,
        recordEnabled = true,
        recording = recording,
        recordingSinceMs = if (recording) 0L else null,
        banner = banner,
        buildInfo = listOf("ProtoCam lab 1.0-lab", "backend qualcomm_hidden v2"),
        railOnStart = railOnStart
    )

    private fun render(
        name: String,
        state: CameraUiState,
        sheet: OpenSheet? = null,
        expandedHud: Boolean = false
    ) {
        compose.setContent {
            ProtoCamTheme {
                CameraScreen(
                    state = state,
                    actions = CameraActions(),
                    initialSheet = sheet,
                    initiallyExpandedHud = expandedHud,
                    clock = { 83_000L }
                ) {
                    // Stand-in for the camera preview.
                    Box(
                        Modifier.fillMaxSize().background(
                            Brush.linearGradient(listOf(Color(0xFF3A4A5A), Color(0xFF1B2228)))
                        )
                    )
                }
            }
        }
        compose.onRoot().captureRoboImage("build/roborazzi/$name.png")
    }

    @Test fun portraitIdle() = render("portrait_idle", state())
    @Test fun portraitDetecting() = render("portrait_detecting", CameraUiState(headline = "Detecting camera modes…"))
    @Test fun portraitHudExpandedWithCellularHint() = render("portrait_hud_expanded", state(), expandedHud = true)
    @Test fun portraitLoss() = render("portrait_loss", state(lost = 7))
    @Test fun portraitFailure() = render("portrait_failure", state(failed = true, headline = "Mode failed: no capture results"), expandedHud = true)
    @Test fun portraitRecording() = render("portrait_recording", state(recording = true, headline = "Recording"))
    @Test fun portraitBanner() = render("portrait_banner", state(banner = "Saved to Movies/ProtoCam"))
    @Test fun portraitFpsSheet() = render("portrait_sheet_fps", state(), sheet = OpenSheet.Choice(ControlId.FPS))
    @Test fun portraitSettingsSheet() = render("portrait_sheet_settings", state(), sheet = OpenSheet.Settings)

    @Config(qualifiers = "w891dp-h411dp-xxhdpi")
    @Test fun landscapeIdle() = render("landscape_idle", state())

    @Config(qualifiers = "w891dp-h411dp-xxhdpi")
    @Test fun landscapeReverseRecording() =
        render("landscape_reverse_recording", state(recording = true, railOnStart = true))

    @Config(qualifiers = "w891dp-h411dp-xxhdpi")
    @Test fun landscapeSourceSheet() =
        render("landscape_sheet_source", state(), sheet = OpenSheet.Choice(ControlId.SOURCE))
}
