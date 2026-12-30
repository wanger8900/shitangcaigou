package com.canteen.purchase.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object CanteenPalette {
    val Ink = Color(0xFF14233D)
    val InkSecondary = Color(0xFF5B6B83)
    val Canvas = Color(0xFFF4F6FA)
    val Surface = Color(0xFFFFFFFF)
    val Line = Color(0xFFE3E8F1)
    val Primary = Color(0xFF2459D3)
    val PrimaryDark = Color(0xFF1745AC)
    val PrimarySoft = Color(0xFFEAF0FF)
    val PrimarySoftStrong = Color(0xFFDCE6FF)
    val SuccessBg = Color(0xFFE1F6EE)
    val Success = Color(0xFF087956)
    val WarningBg = Color(0xFFFFF2D9)
    val Warning = Color(0xFF945209)
    val DangerBg = Color(0xFFFFECE9)
    val Danger = Color(0xFFBA3835)
    val Disabled = Color(0xFF9AA9BE)
}

private val CanteenColors = lightColorScheme(
    primary = CanteenPalette.Primary,
    onPrimary = Color.White,
    primaryContainer = CanteenPalette.PrimarySoft,
    onPrimaryContainer = CanteenPalette.PrimaryDark,
    secondary = CanteenPalette.Primary,
    onSecondary = Color.White,
    secondaryContainer = CanteenPalette.PrimarySoft,
    onSecondaryContainer = CanteenPalette.PrimaryDark,
    tertiary = CanteenPalette.InkSecondary,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFEEF2F7),
    onTertiaryContainer = CanteenPalette.Ink,
    background = CanteenPalette.Canvas,
    onBackground = CanteenPalette.Ink,
    surface = CanteenPalette.Surface,
    onSurface = CanteenPalette.Ink,
    surfaceVariant = CanteenPalette.Canvas,
    onSurfaceVariant = CanteenPalette.InkSecondary,
    surfaceTint = CanteenPalette.Primary,
    surfaceBright = CanteenPalette.Surface,
    surfaceDim = Color(0xFFE7ECF4),
    surfaceContainerLowest = CanteenPalette.Surface,
    surfaceContainerLow = CanteenPalette.Surface,
    surfaceContainer = CanteenPalette.Surface,
    surfaceContainerHigh = CanteenPalette.Surface,
    surfaceContainerHighest = CanteenPalette.Canvas,
    inverseSurface = CanteenPalette.Ink,
    inverseOnSurface = Color.White,
    inversePrimary = Color(0xFFB7C8FF),
    outline = CanteenPalette.Disabled,
    outlineVariant = CanteenPalette.Line,
    error = CanteenPalette.Danger,
    onError = Color.White,
    errorContainer = CanteenPalette.DangerBg,
    onErrorContainer = CanteenPalette.Danger
)

private val CanteenTypography = Typography(
    displaySmall = TextStyle(fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold),
    headlineMedium = TextStyle(fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold),
    headlineSmall = TextStyle(fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold),
    titleLarge = TextStyle(fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
)

@Composable
fun CanteenTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CanteenColors,
        typography = CanteenTypography,
        content = content
    )
}