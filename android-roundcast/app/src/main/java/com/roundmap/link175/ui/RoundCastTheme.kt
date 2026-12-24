package com.roundmap.link175.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.roundmap.link175.AppThemeMode

@Immutable
data class RoundCastPalette(
    val isDark: Boolean,
    val bg: Color,
    val card: Color,
    val cardBorder: Color,
    val segmentTrack: Color,
    val segmentSelected: Color,
    val primary: Color,
    val primarySoft: Color,
    val onPrimary: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val divider: Color,
    val danger: Color,
    val heroStart: Color,
    val heroEnd: Color,
    val navBar: Color
)

val LightRoundPalette = RoundCastPalette(
    isDark = false,
    bg = Color(0xFFF3F6F3),
    card = Color(0xFFFFFFFF),
    cardBorder = Color(0xFFE1E8E2),
    segmentTrack = Color(0xFFEBF0EC),
    segmentSelected = Color(0xFFFFFFFF),
    primary = Color(0xFF1A6B3C),
    primarySoft = Color(0xFFDDF0E4),
    onPrimary = Color(0xFFFFFFFF),
    textPrimary = Color(0xFF15221A),
    textSecondary = Color(0xFF5D6E63),
    divider = Color(0xFFEAEEEA),
    danger = Color(0xFFB8322E),
    heroStart = Color(0xFFE6F1E9),
    heroEnd = Color(0xFFD4E5D9),
    navBar = Color(0xFFFFFFFF)
)

val DarkRoundPalette = RoundCastPalette(
    isDark = true,
    bg = Color(0xFF0E1511),
    card = Color(0xFF16201A),
    cardBorder = Color(0xFF25352B),
    segmentTrack = Color(0xFF1D2A22),
    segmentSelected = Color(0xFF283A2F),
    primary = Color(0xFF4CC37D),
    primarySoft = Color(0xFF1C3A28),
    onPrimary = Color(0xFF082213),
    textPrimary = Color(0xFFECF4EE),
    textSecondary = Color(0xFF96ABA0),
    divider = Color(0xFF223128),
    danger = Color(0xFFEF6C68),
    heroStart = Color(0xFF17281E),
    heroEnd = Color(0xFF1F3829),
    navBar = Color(0xFF131C16)
)

val LocalRoundPalette = staticCompositionLocalOf { LightRoundPalette }

@Composable
fun RoundCastTheme(
    themeMode: AppThemeMode,
    content: @Composable () -> Unit
) {
    val useDark = when (themeMode) {
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK -> true
    }
    val palette = if (useDark) DarkRoundPalette else LightRoundPalette
    val colorScheme = if (useDark) {
        darkColorScheme(
            primary = palette.primary,
            onPrimary = palette.onPrimary,
            background = palette.bg,
            surface = palette.card,
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary
        )
    } else {
        lightColorScheme(
            primary = palette.primary,
            onPrimary = palette.onPrimary,
            background = palette.bg,
            surface = palette.card,
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary
        )
    }
    CompositionLocalProvider(LocalRoundPalette provides palette) {
        MaterialTheme(colorScheme = colorScheme, content = content)
    }
}
