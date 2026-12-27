package com.paperlens.scanner.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val Blue = Color(0xFF1747C4)
val BlueLight = Color(0xFFB9C8F2)
val Amber = Color(0xFFFFB300)
val Teal = Color(0xFF00897B)

private val LightColors = lightColorScheme(
    primary = Blue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE4FF),
    onPrimaryContainer = Color(0xFF00195C),
    secondary = Teal,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCDEFEA),
    onSecondaryContainer = Color(0xFF00201C),
    tertiary = Color(0xFF8A5A00),
    tertiaryContainer = Color(0xFFFFE0A8),
    background = Color(0xFFF7F8FA),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFE8EBF2),
    onSurfaceVariant = Color(0xFF44495A),
    outline = Color(0xFF747A8C),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFB4C5FF),
    onPrimary = Color(0xFF002A78),
    primaryContainer = Color(0xFF0F3BA8),
    onPrimaryContainer = Color(0xFFDCE4FF),
    secondary = Color(0xFF7FD6C9),
    secondaryContainer = Color(0xFF005047),
    tertiary = Color(0xFFFFBA3A),
    background = Color(0xFF111318),
    surface = Color(0xFF181B21),
    surfaceVariant = Color(0xFF2B303B),
)

private val AppTypography = Typography(
    titleLarge = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
)

@Composable
fun PaperLensTheme(darkOverride: Boolean? = null, content: @Composable () -> Unit) {
    val dark = darkOverride ?: isSystemInDarkTheme()
    MaterialTheme(
        colorScheme = if (dark) DarkColors else LightColors,
        typography = AppTypography,
        content = content,
    )
}
