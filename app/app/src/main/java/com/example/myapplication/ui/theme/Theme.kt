package com.example.myapplication.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val NavDarkScheme = darkColorScheme(
    primary = NavAccent,
    onPrimary = Color.White,
    secondary = NavAmber,
    onSecondary = Color(0xFF1A1600),
    tertiary = NavGreen,
    onTertiary = Color.White,
    background = NavNavy,
    onBackground = NavTextPrimary,
    surface = NavSurface,
    onSurface = NavTextPrimary,
    surfaceVariant = NavSurfaceHigh,
    onSurfaceVariant = NavTextSecondary,
    primaryContainer = NavSurfaceHigh,
    onPrimaryContainer = NavTextPrimary,
    secondaryContainer = NavAmber,
    onSecondaryContainer = Color(0xFF1A1600),
    error = NavRed,
    onError = Color.White
)

private val NavLightScheme = lightColorScheme(
    primary = Color(0xFF2563EB),
    onPrimary = Color.White,
    secondary = Color(0xFFB45309),
    onSecondary = Color.White,
    tertiary = Color(0xFF15803D),
    onTertiary = Color.White,
    background = Color(0xFFF4F7FC),
    onBackground = Color(0xFF0F172A),
    surface = Color.White,
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color.White,
    onSurfaceVariant = Color(0xFF475569),
    primaryContainer = Color(0xFFDBEAFE),
    onPrimaryContainer = Color(0xFF1E3A8A),
    secondaryContainer = Color(0xFFFEF3C7),
    onSecondaryContainer = Color(0xFF78350F),
    error = NavRed,
    onError = Color.White
)

@Composable
fun MyApplicationTheme(
    darkTheme: Boolean = true,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) NavDarkScheme else NavLightScheme,
        typography = Typography,
        content = content
    )
}