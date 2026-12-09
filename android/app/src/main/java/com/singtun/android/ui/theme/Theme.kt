package com.singtun.android.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object SingTunColors {
    val Background = Color(0xFF0F172A)
    val Card = Color(0xFF192134)
    val Muted = Color(0xFF10192E)
    val Primary = Color(0xFF1E3A5F)
    val Secondary = Color(0xFF334155)
    val Accent = Color(0xFF22C55E)
    val Warning = Color(0xFFF59E0B)
    val Destructive = Color(0xFFDC2626)
    val Foreground = Color(0xFFFFFFFF)
    val MutedForeground = Color(0xFF94A3B8)
    val Border = Color(0x14FFFFFF)
}

private val SingTunColorScheme = darkColorScheme(
    primary = SingTunColors.Primary,
    onPrimary = SingTunColors.Foreground,
    secondary = SingTunColors.Secondary,
    onSecondary = SingTunColors.Foreground,
    tertiary = SingTunColors.Accent,
    onTertiary = SingTunColors.Background,
    background = SingTunColors.Background,
    onBackground = SingTunColors.Foreground,
    surface = SingTunColors.Card,
    onSurface = SingTunColors.Foreground,
    surfaceVariant = SingTunColors.Muted,
    onSurfaceVariant = SingTunColors.MutedForeground,
    error = SingTunColors.Destructive,
    onError = SingTunColors.Foreground,
    outline = SingTunColors.Border
)

val MonoTabularStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontFeatureSettings = "tnum"
)

private val SingTunTypography = Typography(
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp
    )
)

@Composable
fun SingTunTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = SingTunColorScheme,
        typography = SingTunTypography,
        content = content
    )
}
