package com.cth2216.voiscribe.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

object VoiscribeColors {
    val Teal = Color(0xFF0E7C72)
    val SignalMint = Color(0xFF35D0BA)
    val Ink = Color(0xFF0F172A)
    val CoolPaper = Color(0xFFF4F6F9)
    val RecordAmber = Color(0xFFF59E0B)
    val White = Color(0xFFFFFFFF)
    val ErrorLight = Color(0xFFDC2626)
    val ErrorDark = Color(0xFFF87171)
}

private val LightColors = lightColorScheme(
    primary = VoiscribeColors.Teal,
    onPrimary = VoiscribeColors.White,
    primaryContainer = Color(0xFFD6F2EE),
    onPrimaryContainer = VoiscribeColors.Ink,
    secondary = VoiscribeColors.SignalMint,
    onSecondary = VoiscribeColors.Ink,
    error = VoiscribeColors.ErrorLight,
    onError = VoiscribeColors.White,
    background = VoiscribeColors.CoolPaper,
    onBackground = VoiscribeColors.Ink,
    surface = VoiscribeColors.White,
    onSurface = VoiscribeColors.Ink,
    surfaceVariant = Color(0xFFEEF2F6),
    onSurfaceVariant = Color(0xFF475569),
    outline = Color(0xFFCBD5E1),
)

private val DarkColors = darkColorScheme(
    primary = VoiscribeColors.Teal,
    onPrimary = VoiscribeColors.White,
    primaryContainer = Color(0xFF134E4A),
    onPrimaryContainer = VoiscribeColors.White,
    secondary = VoiscribeColors.SignalMint,
    onSecondary = VoiscribeColors.Ink,
    error = VoiscribeColors.ErrorDark,
    onError = VoiscribeColors.Ink,
    background = VoiscribeColors.Ink,
    onBackground = Color(0xFFF8FAFC),
    surface = Color(0xFF1E293B),
    onSurface = Color(0xFFF8FAFC),
    surfaceVariant = Color(0xFF334155),
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF334155),
)

@Composable
fun VoiscribeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !darkTheme
            insetsController.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
