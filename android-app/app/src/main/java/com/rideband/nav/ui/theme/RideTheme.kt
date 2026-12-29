package com.rideband.nav.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object RideColors {
    val Obsidian = Color(0xFF070A0F)
    val CockpitGlass = Color(0xFF101724)
    val CockpitGlassTranslucent = Color(0xE6101724)
    val CockpitElevated = Color(0xFF162032)
    val ConsoleSurface = Color(0xFF05080D)
    val SubtleBorder = Color(0xFF1F2B3E)
    val HighlightBorder = Color(0xFF2D3F5C)

    val ElectricCyan = Color(0xFF00E5FF)
    val CyanMuted = Color(0x3300E5FF)
    val Emerald = Color(0xFF22C55E)
    val EmeraldMuted = Color(0x3322C55E)
    val Amber = Color(0xFFF59E0B)
    val AmberMuted = Color(0x33F59E0B)
    val DangerCoral = Color(0xFFEF4444)
    val CoralMuted = Color(0x33EF4444)

    val CrispWhite = Color(0xFFF8FAFC)
    val MutedSteel = Color(0xFF94A3B8)
    val DimSteel = Color(0xFF64748B)
    val PureBlack = Color(0xFF000000)

    val BezelOuter = Color(0xFF4B5563)
    val BezelMid = Color(0xFF1F2937)
    val BezelInner = Color(0xFF0B0F17)
}

object RideTextStyles {
    val SpeedHero = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Black,
        fontSize = 34.sp,
        lineHeight = 36.sp,
        letterSpacing = (-1.0).sp,
        fontFeatureSettings = "tnum",
        color = RideColors.CrispWhite
    )

    val SpeedUnit = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 11.sp,
        lineHeight = 13.sp,
        letterSpacing = 0.6.sp,
        color = RideColors.MutedSteel
    )

    val MetricTabular = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 14.sp,
        lineHeight = 18.sp,
        fontFeatureSettings = "tnum",
        color = RideColors.CrispWhite
    )

    val MetricCaption = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 10.sp,
        lineHeight = 12.sp,
        letterSpacing = 0.8.sp,
        fontFeatureSettings = "tnum",
        color = RideColors.MutedSteel
    )

    val PillSpeed = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Black,
        fontSize = 16.sp,
        lineHeight = 17.sp,
        fontFeatureSettings = "tnum",
        color = RideColors.CrispWhite
    )

    val MonoConsole = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        fontFeatureSettings = "tnum",
        color = RideColors.CrispWhite
    )
}

private val RideDarkColorScheme = darkColorScheme(
    primary = RideColors.ElectricCyan,
    onPrimary = RideColors.Obsidian,
    primaryContainer = RideColors.CyanMuted,
    onPrimaryContainer = RideColors.ElectricCyan,
    secondary = RideColors.Emerald,
    onSecondary = RideColors.Obsidian,
    secondaryContainer = RideColors.EmeraldMuted,
    onSecondaryContainer = RideColors.Emerald,
    tertiary = RideColors.Amber,
    onTertiary = RideColors.Obsidian,
    error = RideColors.DangerCoral,
    onError = RideColors.CrispWhite,
    background = RideColors.Obsidian,
    onBackground = RideColors.CrispWhite,
    surface = RideColors.CockpitGlass,
    onSurface = RideColors.CrispWhite,
    surfaceVariant = RideColors.CockpitElevated,
    onSurfaceVariant = RideColors.MutedSteel,
    outline = RideColors.SubtleBorder,
    outlineVariant = RideColors.HighlightBorder
)

val RideTypography = Typography(
    displayLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Black,
        fontSize = 44.sp,
        lineHeight = 48.sp,
        fontFeatureSettings = "tnum"
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontFeatureSettings = "tnum"
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.4.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 14.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.5.sp,
        fontFeatureSettings = "tnum"
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.6.sp,
        fontFeatureSettings = "tnum"
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 10.sp,
        lineHeight = 12.sp,
        letterSpacing = 0.5.sp,
        fontFeatureSettings = "tnum"
    )
)

@Composable
fun RideTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = RideDarkColorScheme,
        typography = RideTypography,
        content = content
    )
}
