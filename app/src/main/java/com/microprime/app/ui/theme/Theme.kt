package com.microprime.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val MicroPrimeColors = darkColorScheme(
    primary = Color(0xFF6E8BF5),
    onPrimary = Color(0xFF0B0E1F),
    primaryContainer = Color(0xFF27325E),
    onPrimaryContainer = Color(0xFFDDE4FF),
    secondary = Color(0xFF9DB8FF),
    onSecondary = Color(0xFF0B0E1F),
    background = Color(0xFF12152B),
    onBackground = Color(0xFFE6E8F5),
    surface = Color(0xFF1B1F3B),
    onSurface = Color(0xFFE6E8F5),
    surfaceVariant = Color(0xFF2A3055),
    onSurfaceVariant = Color(0xFFBFC5E3),
    outline = Color(0xFF4A5180),
    error = Color(0xFFFF6B6B),
    onError = Color(0xFF2A0000),
)

@Composable
fun MicroPrimeTheme(
    @Suppress("UNUSED_PARAMETER") darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = MicroPrimeColors,
        content = content,
    )
}
