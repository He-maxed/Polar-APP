package com.example.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

// Clinical workstation palette
val ClinicalBg = Color(0xFFF4F4F5)
val ClinicalSurface = Color(0xFFFFFFFF)
val ClinicalCardBg = Color(0xFFFAFAFA)
val ClinicalBorder = Color(0xFFE6E6E9)
val ClinicalTextPrimary = Color(0xFF141416)
val ClinicalTextSecondary = Color(0xFF74747C)

// Medical Action & Status Colors
val MedicalTeal = Color(0xFFFF5A1F)
val MedicalCyan = Color(0xFFFF7A45)
val MedicalBlue = Color(0xFF1976D2)
val MedicalNavy = Color(0xFF1A1A1C)
val MedicalRed = Color(0xFFD32F2F)
val MedicalGreen = Color(0xFF2E7D32)
val MedicalOrange = Color(0xFFE65100)

// Ectopic Beat Color Chips (matches Screenshot 1, 2, 3)
val SvebBlueBg = Color(0xFFE8F1FB)
val SvebBlueText = Color(0xFF1E88E5)
val VebPinkBg = Color(0xFFFFECEE)
val VebPinkText = Color(0xFFE53935)
val TotalGrayBg = Color(0xFFEAECEF)
val TotalGrayText = Color(0xFF2E3842)

// Oscilloscope dark theme
val OscDarkBg = Color(0xFF0E0E10)
val OscGridMajor = Color(0xFF34343A)
val OscGridMinor = Color(0xFF222226)
val OscPhosphorGreen = Color(0xFFFF6A33)
val OscPhosphorAmber = Color(0xFFFFB347)
val OscCaliperCyan = Color(0xFF00E5FF)

// Holter Paper Grid (matches Screenshot 2 & HTML viewer)
val PaperEcgBg = Color(0xFFFBF9F6)
val PaperGridMinor = Color(0xFFF3D4DC)
val PaperGridMajor = Color(0xFFE599AA)
val PaperTrace = Color(0xFF1B2228)

/**
 * Complete light/dark UI palette. Light values match the original clinical
 * high-contrast workstation view so it remains the untouched default.
 */
data class ClinicalPalette(
    val bg: Color,
    val surface: Color,
    val cardBg: Color,
    val subtleBg: Color,
    val border: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val strongText: Color,
    val strongSurface: Color,
    val paperBg: Color,
    val paperGridMinor: Color,
    val paperGridMajor: Color,
    val paperTrace: Color,
    val svebBlueBg: Color,
    val svebBlueText: Color,
    val vebPinkBg: Color,
    val vebPinkText: Color,
    val totalGrayBg: Color,
    val totalGrayText: Color,
    val isDark: Boolean = false
)

val LightClinicalPalette = ClinicalPalette(
    bg = ClinicalBg,
    surface = ClinicalSurface,
    cardBg = ClinicalCardBg,
    subtleBg = Color(0xFFE5E9EE),
    border = ClinicalBorder,
    textPrimary = ClinicalTextPrimary,
    textSecondary = ClinicalTextSecondary,
    strongText = MedicalNavy,
    strongSurface = MedicalNavy,
    paperBg = PaperEcgBg,
    paperGridMinor = PaperGridMinor,
    paperGridMajor = PaperGridMajor,
    paperTrace = PaperTrace,
    svebBlueBg = SvebBlueBg,
    svebBlueText = SvebBlueText,
    vebPinkBg = VebPinkBg,
    vebPinkText = VebPinkText,
    totalGrayBg = TotalGrayBg,
    totalGrayText = TotalGrayText,
    isDark = false
)

val DarkClinicalPalette = ClinicalPalette(
    bg = OscDarkBg,
    surface = Color(0xFF19191C),
    cardBg = Color(0xFF202024),
    subtleBg = Color(0xFF2A2A2F),
    border = Color(0xFF2C2C31),
    textPrimary = Color(0xFFF5F5F6),
    textSecondary = Color(0xFF9B9BA3),
    strongText = Color(0xFFF5F5F6),
    strongSurface = Color(0xFF2C2C31),
    paperBg = Color(0xFF151517),
    paperGridMinor = OscGridMinor,
    paperGridMajor = OscGridMajor,
    paperTrace = OscPhosphorGreen,
    svebBlueBg = Color(0xFF16324A),
    svebBlueText = Color(0xFF64B5F6),
    vebPinkBg = Color(0xFF3E1D26),
    vebPinkText = Color(0xFFFF8A80),
    totalGrayBg = Color(0xFF2A2A2F),
    totalGrayText = Color(0xFFF5F5F6),
    isDark = true
)

val LocalClinicalPalette = staticCompositionLocalOf { LightClinicalPalette }

@Composable
fun clinicalColors(): ClinicalPalette = LocalClinicalPalette.current
