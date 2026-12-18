package com.cth2216.voiscribe.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object VoscribeColors {
    val Teal = Color(0xFF0E7C72)
    val SignalMint = Color(0xFF35D0BA)
    val Ink = Color(0xFF101828)
    val WarmPaper = Color(0xFFF7F5F0)
    val RecordAmber = Color(0xFFF59E0B)
    val White = Color(0xFFFFFFFF)
    val ErrorLight = Color(0xFFDC2626)
    val ErrorDark = Color(0xFFF87171)
}

private val LightColors = lightColorScheme(
    primary = VoscribeColors.Teal,
    onPrimary = VoscribeColors.White,
    primaryContainer = Color(0xFFD6F2EE),
    onPrimaryContainer = VoscribeColors.Ink,
    secondary = VoscribeColors.SignalMint,
    onSecondary = VoscribeColors.Ink,
    error = VoscribeColors.ErrorLight,
    onError = VoscribeColors.White,
    background = VoscribeColors.WarmPaper,
    onBackground = VoscribeColors.Ink,
    surface = VoscribeColors.White,
    onSurface = VoscribeColors.Ink,
    surfaceVariant = Color(0xFFEFECE5),
    onSurfaceVariant = Color(0xFF4B5563),
    outline = Color(0xFFE2DFD7),
)

private val DarkColors = darkColorScheme(
    primary = VoscribeColors.Teal,
    onPrimary = VoscribeColors.White,
    primaryContainer = Color(0xFF134E4A),
    onPrimaryContainer = VoscribeColors.White,
    secondary = VoscribeColors.SignalMint,
    onSecondary = VoscribeColors.Ink,
    error = VoscribeColors.ErrorDark,
    onError = VoscribeColors.Ink,
    background = VoscribeColors.Ink,
    onBackground = Color(0xFFF9FAFB),
    surface = Color(0xFF182235),
    onSurface = Color(0xFFF9FAFB),
    surfaceVariant = Color(0xFF1F2B40),
    onSurfaceVariant = Color(0xFF9CA3AF),
    outline = Color(0xFF263248),
)

@Composable
fun VoiscribeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
