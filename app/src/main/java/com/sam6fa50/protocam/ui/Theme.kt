package com.sam6fa50.protocam.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Status colours for the cadence HUD; never rely on colour alone (text says it too). */
internal object HudColors {
    val Clean = Color(0xFFE6E8EB)
    val Loss = Color(0xFFFFB74D)
    val Failure = Color(0xFFFF6E6E)
}

internal val RecordRed = Color(0xFFE53935)
internal val Scrim = Color(0x99101317)

private val ProtoCamColors = darkColorScheme(
    primary = Color(0xFFE6E8EB),
    onPrimary = Color(0xFF101317),
    secondary = Color(0xFF9FB4C7),
    surface = Color(0xFF15181C),
    onSurface = Color(0xFFE6E8EB),
    surfaceVariant = Color(0xFF22262B),
    onSurfaceVariant = Color(0xFFB8BEC6),
    background = Color.Black,
    onBackground = Color(0xFFE6E8EB)
)

/** Dark only: a viewfinder app. */
@Composable
internal fun ProtoCamTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = ProtoCamColors, content = content)
}
