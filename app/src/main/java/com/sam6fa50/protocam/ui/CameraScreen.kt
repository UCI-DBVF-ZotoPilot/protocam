package com.sam6fa50.protocam.ui

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sam6fa50.protocam.R
import com.sam6fa50.protocam.take.TakeLabels
import kotlinx.coroutines.delay

/** Which bottom sheet is open, if any. */
internal sealed interface OpenSheet {
    data class Choice(val id: ControlId) : OpenSheet
    data object Settings : OpenSheet
}

private const val BANNER_MS = 2_500L
private val RailWidth = 112.dp

/**
 * The whole camera screen. Stateless apart from which sheet is open and
 * whether the HUD is expanded; [preview] hosts the camera `TextureView` (or
 * a placeholder in render tests).
 */
@Composable
internal fun CameraScreen(
    state: CameraUiState,
    actions: CameraActions,
    modifier: Modifier = Modifier,
    initialSheet: OpenSheet? = null,
    initiallyExpandedHud: Boolean = false,
    clock: () -> Long = SystemClock::elapsedRealtime,
    preview: @Composable () -> Unit
) {
    var sheet by remember { mutableStateOf(initialSheet) }
    var hudExpanded by rememberSaveable { mutableStateOf(initiallyExpandedHud) }
    BackHandler(enabled = sheet != null) { sheet = null }

    BoxWithConstraints(modifier.fillMaxSize().background(Color.Black)) {
        val landscape = maxWidth > maxHeight
        Box(Modifier.fillMaxSize()) { preview() }

        val hud: @Composable (Modifier) -> Unit = { hudModifier ->
            Hud(state, hudExpanded, { hudExpanded = !hudExpanded }, hudModifier)
        }
        val openSettings = { sheet = OpenSheet.Settings }
        val openChoice = { id: ControlId -> sheet = OpenSheet.Choice(id) }
        if (landscape) {
            LandscapeLayout(state, actions, hud, openSettings, openChoice, clock)
        } else {
            PortraitLayout(state, actions, hud, openSettings, openChoice, clock)
        }

        state.banner?.let { message ->
            Banner(message, actions.onBannerShown, Modifier.align(Alignment.TopCenter))
        }
        when (val open = sheet) {
            null -> Unit
            is OpenSheet.Choice -> state.controls.firstOrNull { it.id == open.id }?.let { control ->
                ChoiceSheet(control, onSelect = { index ->
                    sheet = null
                    actions.onSelect(control.id, index)
                }, onDismiss = { sheet = null })
            }
            OpenSheet.Settings -> SettingsSheet(state, onRescan = {
                sheet = null
                actions.onRescan()
            }, onCvPresetChange = actions.onCvPresetChange,
                onTakeLabelChange = actions.onTakeLabelChange, actions = actions, onDismiss = { sheet = null })
        }
    }
}

@Composable
private fun PortraitLayout(
    state: CameraUiState,
    actions: CameraActions,
    hud: @Composable (Modifier) -> Unit,
    openSettings: () -> Unit,
    openChoice: (ControlId) -> Unit,
    clock: () -> Long
) {
    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(12.dp)
    ) {
        Box(Modifier.fillMaxWidth()) {
            // End padding keeps a long or expanded HUD clear of the settings button.
            hud(Modifier.align(Alignment.TopStart).padding(end = 56.dp))
            SettingsButton(openSettings, Modifier.align(Alignment.TopEnd))
        }
        Spacer(Modifier.weight(1f))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            state.controls.forEach { control ->
                ControlChip(control, state.controlsEnabled, openChoice, Modifier.weight(1f))
            }
        }
        Spacer(Modifier.height(20.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            PhotoButton(state.photoEnabled, actions.onPhoto)
            RecordControl(state, actions.onRecord, clock)
            // Balances the photo button so Record sits in the centre.
            Spacer(Modifier.size(56.dp))
        }
    }
}

@Composable
private fun LandscapeLayout(
    state: CameraUiState,
    actions: CameraActions,
    hud: @Composable (Modifier) -> Unit,
    openSettings: () -> Unit,
    openChoice: (ControlId) -> Unit,
    clock: () -> Long
) {
    Row(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(12.dp)
    ) {
        val chips: @Composable () -> Unit = {
            Column(
                Modifier.fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)
            ) {
                state.controls.forEach { control ->
                    ControlChip(control, state.controlsEnabled, openChoice, Modifier.width(RailWidth))
                }
            }
        }
        // The capture column sits on the outer edge, like a camera's shutter side.
        val capture: @Composable () -> Unit = {
            Column(
                Modifier.fillMaxHeight().padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                SettingsButton(openSettings)
                RecordControl(state, actions.onRecord, clock)
                PhotoButton(state.photoEnabled, actions.onPhoto)
            }
        }
        val rail: @Composable () -> Unit = {
            if (state.railOnStart) {
                capture()
                chips()
            } else {
                chips()
                capture()
            }
        }
        if (state.railOnStart) rail()
        Box(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 8.dp)) {
            hud(Modifier.align(if (state.railOnStart) Alignment.TopEnd else Alignment.TopStart))
        }
        if (!state.railOnStart) rail()
    }
}

@Composable
private fun Hud(
    state: CameraUiState,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val hud = state.hud
    val tone = hud?.tone ?: HudTone.CLEAN
    val color = when (tone) {
        HudTone.CLEAN -> HudColors.Clean
        HudTone.LOSS -> HudColors.Loss
        HudTone.FAILURE -> HudColors.Failure
    }
    val description = stringResource(R.string.cadence_details)
    Surface(
        onClick = onToggle,
        enabled = hud != null,
        shape = RoundedCornerShape(12.dp),
        color = Scrim,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier.semantics { contentDescription = description }
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(color, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = hud?.compact ?: state.headline,
                    color = color,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (expanded && hud != null) {
                Spacer(Modifier.height(6.dp))
                hud.details.forEach { line ->
                    Text(
                        text = line,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(onClick = onClick, shape = CircleShape, color = Scrim, modifier = modifier.size(48.dp)) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                painter = painterResource(R.drawable.ic_settings),
                contentDescription = stringResource(R.string.settings),
                tint = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun controlTitle(id: ControlId): String = stringResource(
    when (id) {
        ControlId.CAMERA -> R.string.control_camera
        ControlId.FPS -> R.string.control_fps
        ControlId.SOURCE -> R.string.control_source
        ControlId.OUTPUT -> R.string.control_output
    }
)

@Composable
private fun ControlChip(
    control: QuickControl,
    enabled: Boolean,
    onOpen: (ControlId) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = { onOpen(control.id) },
        enabled = enabled,
        shape = RoundedCornerShape(14.dp),
        color = Scrim,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier.heightIn(min = 48.dp).alpha(if (enabled) 1f else 0.45f)
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
            Text(
                controlTitle(control.id),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                control.value,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun PhotoButton(enabled: Boolean, onClick: () -> Unit) {
    val description = stringResource(R.string.photo)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(56.dp)
            .alpha(if (enabled) 1f else 0.4f)
            .border(BorderStroke(3.dp, Color.White), CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
    ) {
        Box(Modifier.size(42.dp).background(Color.White, CircleShape))
    }
}

@Composable
private fun RecordControl(state: CameraUiState, onClick: () -> Unit, clock: () -> Long) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        val since = state.recordingSinceMs
        if (state.recording && since != null) {
            val elapsedMs by produceState(clock() - since, since) {
                while (true) {
                    value = clock() - since
                    delay(250L)
                }
            }
            val seconds = (elapsedMs / 1000L).coerceAtLeast(0L)
            Text(
                "%d:%02d".format(seconds / 60, seconds % 60),
                color = RecordRed,
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")
            )
            Spacer(Modifier.height(4.dp))
        }
        val description = stringResource(if (state.recording) R.string.stop else R.string.record)
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(76.dp)
                .alpha(if (state.recordEnabled) 1f else 0.4f)
                .border(BorderStroke(4.dp, Color.White), CircleShape)
                .clickable(enabled = state.recordEnabled, role = Role.Button, onClick = onClick)
                .semantics { contentDescription = description }
        ) {
            if (state.recording) {
                Box(Modifier.size(30.dp).background(RecordRed, RoundedCornerShape(6.dp)))
            } else {
                Box(Modifier.size(60.dp).background(RecordRed, CircleShape))
            }
        }
    }
}

@Composable
private fun Banner(message: String, onShown: () -> Unit, modifier: Modifier = Modifier) {
    LaunchedEffect(message) {
        delay(BANNER_MS)
        onShown()
    }
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(top = 72.dp)
    ) {
        Text(
            message,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
        )
    }
}

/** In-layout bottom sheet: renders in tests and closes on scrim tap or Back. */
@Composable
private fun SheetScaffold(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                // Swallow taps so they do not reach the scrim.
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
        ) {
            Column(
                Modifier
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
                content()
            }
        }
    }
}

@Composable
private fun ChoiceSheet(control: QuickControl, onSelect: (Int) -> Unit, onDismiss: () -> Unit) {
    SheetScaffold(controlTitle(control.id), onDismiss) {
        control.items.forEachIndexed { index, item ->
            val selected = index == control.selectedIndex
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(role = Role.RadioButton) { onSelect(index) }
            ) {
                RadioButton(selected = selected, onClick = null)
                Spacer(Modifier.width(12.dp))
                Text(item.label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                item.detail?.let { detail ->
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsSheet(
    state: CameraUiState,
    onRescan: () -> Unit,
    onCvPresetChange: (Boolean) -> Unit,
    onTakeLabelChange: (String, String) -> Unit,
    actions: CameraActions,
    onDismiss: () -> Unit
) {
    SheetScaffold(stringResource(R.string.settings), onDismiss) {
        val cvEnabled = !state.recording && !state.cvPresetFromLaunch
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(
                    value = state.cvPreset,
                    enabled = cvEnabled,
                    role = Role.Switch,
                    onValueChange = onCvPresetChange
                )
                .alpha(if (cvEnabled) 1f else 0.45f)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.cv_preset), style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(
                        if (state.cvPresetFromLaunch) R.string.cv_preset_launch else R.string.cv_preset_detail
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(checked = state.cvPreset, onCheckedChange = null, enabled = cvEnabled)
        }
        CaptureModeFields(state, actions)
        ExposureFields(state, actions)
        TakeLabelFields(state, onTakeLabelChange)
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(enabled = !state.recording, role = Role.Button, onClick = onRescan)
                .alpha(if (state.recording) 0.45f else 1f)
                .padding(vertical = 8.dp)
        ) {
            Text(stringResource(R.string.rescan_modes), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(R.string.rescan_modes_detail),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(12.dp))
        state.buildInfo.forEach { line ->
            Text(
                line,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Operator labels for the take sidecar; notes stay editable while recording. */
@Composable
private fun TakeLabelFields(state: CameraUiState, onChange: (String, String) -> Unit) {
    Spacer(Modifier.height(12.dp))
    Text(stringResource(R.string.take_labels), style = MaterialTheme.typography.bodyLarge)
    Text(
        stringResource(R.string.take_labels_detail),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    val fields = listOf(
        TakeLabels.BEACON to R.string.label_beacon,
        TakeLabels.MODE to R.string.label_mode,
        TakeLabels.DISTANCE_M to R.string.label_distance,
        TakeLabels.HEIGHT_M to R.string.label_height,
        TakeLabels.NOTES to R.string.label_notes
    )
    fields.forEach { (key, labelRes) ->
        // Local text keeps what is typed (the stored label is trimmed).
        var text by remember(key) { mutableStateOf(state.takeLabels[key].orEmpty()) }
        OutlinedTextField(
            value = text,
            onValueChange = { value ->
                text = value
                onChange(key, value)
            },
            enabled = !state.recording || key == TakeLabels.NOTES,
            label = { Text(stringResource(labelRes)) },
            singleLine = key != TakeLabels.NOTES,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp)
        )
    }
}

/** Lab: video or a RAW10 burst on Record, and the burst length. */
@Composable
private fun CaptureModeFields(state: CameraUiState, actions: CameraActions) {
    if (!state.rawBurstAvailable) return
    val enabled = !state.recording
    Spacer(Modifier.height(12.dp))
    Text(stringResource(R.string.capture_mode), style = MaterialTheme.typography.bodyLarge)
    listOf(false to R.string.capture_mode_video, true to R.string.capture_mode_raw).forEach { (raw, label) ->
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clickable(enabled = enabled, role = Role.RadioButton) { actions.onRawBurstModeChange(raw) }
                .alpha(if (enabled) 1f else 0.45f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(selected = state.rawBurstMode == raw, onClick = null, enabled = enabled)
            Text(stringResource(label), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 8.dp))
        }
    }
    if (state.rawBurstMode) {
        var seconds by remember { mutableStateOf(state.rawBurstSeconds.toString()) }
        OutlinedTextField(
            value = seconds,
            onValueChange = { value ->
                seconds = value
                actions.onRawBurstSecondsChange(value)
            },
            enabled = enabled,
            label = { Text(stringResource(R.string.raw_burst_seconds)) },
            supportingText = { Text(stringResource(R.string.raw_burst_detail, state.rawBurstEstimate)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/** Manual exposure and ISO for video and RAW; empty fields mean auto. */
@Composable
private fun ExposureFields(state: CameraUiState, actions: CameraActions) {
    val enabled = !state.recording
    Spacer(Modifier.height(12.dp))
    Text(stringResource(R.string.exposure), style = MaterialTheme.typography.bodyLarge)
    Text(
        stringResource(R.string.exposure_detail),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    var exposure by remember { mutableStateOf(state.manualExposureMs) }
    var iso by remember { mutableStateOf(state.manualIso) }
    Row(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = exposure,
            onValueChange = { value ->
                exposure = value
                actions.onExposureChange(value)
            },
            enabled = enabled,
            label = { Text(stringResource(R.string.exposure_ms)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier
                .weight(1f)
                .padding(end = 4.dp)
        )
        OutlinedTextField(
            value = iso,
            onValueChange = { value ->
                iso = value
                actions.onIsoChange(value)
            },
            enabled = enabled,
            label = { Text(stringResource(R.string.iso)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier
                .weight(1f)
                .padding(start = 4.dp)
        )
    }
}
