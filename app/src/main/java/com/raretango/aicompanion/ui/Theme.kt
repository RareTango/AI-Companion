package com.raretango.aicompanion.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import java.util.Locale

val Teal = Color(0xFF35C6D8)
val Pink = Color(0xFFFF7FA8)
val Night = Color(0xFF141A2E)
val Dusk = Color(0xFF2A2350)

val BackgroundBrush = Brush.verticalGradient(listOf(Color(0xFF1B2347), Color(0xFF2B2156), Color(0xFF151A2C)))

private val Colors = darkColorScheme(
    primary = Teal,
    onPrimary = Color(0xFF00363D),
    secondary = Pink,
    background = Night,
    surface = Color(0xFF1E2440),
    surfaceVariant = Color(0xFF2A3154),
    onSurface = Color(0xFFEAF0FF),
    onSurfaceVariant = Color(0xFFC3CBE6),
)

@Composable
fun CompanionTheme(content: @Composable () -> Unit) {
    // Always dark: the avatar is drawn for a night-sky backdrop.
    @Suppress("UNUSED_VARIABLE") val dark = isSystemInDarkTheme()
    MaterialTheme(colorScheme = Colors, content = content)
}

fun fmtTokens(n: Long): String = when {
    n >= 1_000_000 -> String.format(Locale.US, "%.2fM", n / 1_000_000.0)
    n >= 10_000 -> String.format(Locale.US, "%.0fk", n / 1_000.0)
    n >= 1_000 -> String.format(Locale.US, "%.1fk", n / 1_000.0)
    else -> n.toString()
}

fun fmtUsd(v: Double): String = when {
    v == 0.0 -> "$0"
    v < 0.01 -> String.format(Locale.US, "$%.4f", v)
    else -> String.format(Locale.US, "$%.2f", v)
}
