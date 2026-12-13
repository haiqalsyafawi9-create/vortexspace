package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val VortexDarkColorScheme = darkColorScheme(
    primary = CyberCyan,
    onPrimary = OnCyberCyan,
    primaryContainer = CyberCyanContainer,
    onPrimaryContainer = OnCyberCyanContainer,
    secondary = AmberLab,
    onSecondary = Color(0xFF281800),
    secondaryContainer = AmberContainer,
    onSecondaryContainer = OnAmberContainer,
    tertiary = MatrixEmerald,
    onTertiary = Color(0xFF00210E),
    tertiaryContainer = EmeraldContainer,
    onTertiaryContainer = OnEmeraldContainer,
    error = SignalRed,
    onError = Color(0xFF330005),
    errorContainer = SignalRedContainer,
    onErrorContainer = OnSignalRedContainer,
    background = ObsidianBg,
    onBackground = TextPrimaryDark,
    surface = ObsidianSurface,
    onSurface = TextPrimaryDark,
    surfaceVariant = ObsidianCard,
    onSurfaceVariant = TextSecondaryDark,
    surfaceContainerLow = ObsidianSurface,
    surfaceContainer = ObsidianCard,
    surfaceContainerHigh = ObsidianCardHigh,
    outline = ObsidianOutline
)

private val VortexLightColorScheme = lightColorScheme(
    primary = LightCyanPrimary,
    onPrimary = Color.White,
    primaryContainer = LightCyanContainer,
    onPrimaryContainer = Color(0xFF001F25),
    secondary = Color(0xFF8C5000),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFDCBE),
    onSecondaryContainer = Color(0xFF2D1600),
    tertiary = Color(0xFF006D3B),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFF97F7B5),
    onTertiaryContainer = Color(0xFF00210E),
    background = LightBg,
    onBackground = Color(0xFF121820),
    surface = LightSurface,
    onSurface = Color(0xFF121820),
    surfaceVariant = LightCard,
    onSurfaceVariant = Color(0xFF475464),
    outline = LightOutline
)

@Composable
fun VortexSpaceTheme(
    darkTheme: Boolean = isSystemInDarkTheme() || true,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) VortexDarkColorScheme else VortexLightColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}
