package dev.skitracker

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import dev.skitracker.core.LiveState as DetectedState

object Palette {
    val bg = Color(0xFF0B1A2A)
    val panel = Color(0xFF13263A)
    val panelHi = Color(0xFF1B3350)
    val warnPanel = Color(0xFF3A2A12)
    val accent = Color(0xFF4FC3F7)
    val muted = Color(0xFF9AA8B6)
    val good = Color(0xFF66BB6A)
    val warn = Color(0xFFFFB74D)
    val danger = Color(0xFFE53935)

    val run = Color(0xFF4FC3F7)
    val lift = Color(0xFFFFB74D)
    val wait = Color(0xFFBA68C8)
    val other = Color(0xFF546E7A)
    val walk = Color(0xFF81C784)
    val stand = Color(0xFF90A4AE)
    val rest = Color(0xFF4DB6AC)
    val climb = Color(0xFFFF8A65)

    fun state(s: DetectedState): Color = when (s) {
        DetectedState.SKIING -> run
        DetectedState.LIFT -> lift
        DetectedState.LIFT_LINE -> wait
        DetectedState.WALKING -> good
        DetectedState.BREAK -> Color(0xFF9575CD)
        DetectedState.STILL, DetectedState.UNKNOWN -> other
    }
}

@Composable
fun SkiTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Palette.accent,
            onPrimary = Color(0xFF00283A),
            secondaryContainer = Palette.panelHi,
            background = Palette.bg,
            surface = Palette.bg,
            surfaceVariant = Palette.panel,
            surfaceContainer = Palette.panel,
            surfaceContainerHigh = Palette.panel,
            surfaceContainerHighest = Palette.panel,
            onSurfaceVariant = Palette.muted,
        ),
        content = content,
    )
}
