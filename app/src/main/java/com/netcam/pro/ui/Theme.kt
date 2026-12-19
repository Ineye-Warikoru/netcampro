package com.netcam.pro.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Bg = Color(0xFF0B0F17)
val Surface1 = Color(0xFF131A26)
val Surface2 = Color(0xFF1A2333)
val Accent = Color(0xFF22D3EE)
val AccentDim = Color(0xFF0E7490)
val Good = Color(0xFF34D399)
val Warn = Color(0xFFFBBF24)
val Bad = Color(0xFFF87171)
val TextDim = Color(0xFF94A3B8)

private val scheme = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF00232B),
    secondary = Color(0xFF38BDF8),
    background = Bg,
    onBackground = Color(0xFFE2E8F0),
    surface = Surface1,
    onSurface = Color(0xFFE2E8F0),
    surfaceVariant = Surface2,
    onSurfaceVariant = TextDim,
    error = Bad,
    outline = Color(0xFF334155)
)

@Composable
fun NetCamTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, content = content)
}
