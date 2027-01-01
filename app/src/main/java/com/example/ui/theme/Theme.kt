package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color

private val ClinicalColorScheme = lightColorScheme(
    primary = MedicalTeal,
    onPrimary = Color.White,
    primaryContainer = MedicalCyan.copy(alpha = 0.15f),
    onPrimaryContainer = MedicalTeal,
    secondary = MedicalBlue,
    onSecondary = Color.White,
    background = ClinicalBg,
    onBackground = ClinicalTextPrimary,
    surface = ClinicalSurface,
    onSurface = ClinicalTextPrimary,
    surfaceVariant = ClinicalCardBg,
    onSurfaceVariant = ClinicalTextSecondary,
    outline = ClinicalBorder,
    error = MedicalRed
)

private val ClinicalDarkColorScheme = darkColorScheme(
    primary = OscPhosphorGreen,
    onPrimary = Color.Black,
    primaryContainer = OscPhosphorGreen.copy(alpha = 0.14f),
    onPrimaryContainer = OscPhosphorGreen,
    secondary = OscCaliperCyan,
    onSecondary = Color.Black,
    background = OscDarkBg,
    onBackground = Color(0xFFF5F5F6),
    surface = Color(0xFF19191C),
    onSurface = Color(0xFFF5F5F6),
    surfaceVariant = Color(0xFF202024),
    onSurfaceVariant = Color(0xFF9B9BA3),
    outline = Color(0xFF2C2C31),
    error = Color(0xFFFF6B6B)
)

@Composable
fun MyApplicationTheme(
    darkTheme: Boolean = false, // Default to clinical high-contrast workstation view
    content: @Composable () -> Unit
) {
    val palette = if (darkTheme) DarkClinicalPalette else LightClinicalPalette
    val colorScheme = if (darkTheme) ClinicalDarkColorScheme else ClinicalColorScheme
    CompositionLocalProvider(LocalClinicalPalette provides palette) {
        MaterialTheme(colorScheme = colorScheme, typography = Typography, content = content)
    }
}
