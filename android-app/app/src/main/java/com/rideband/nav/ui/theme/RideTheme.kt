package com.rideband.nav.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * MAXAPACITY V4 "Race-Team x Tron Neo-Chrome" Design System
 * Authentic brand tokens from maxapacitybikes.com.
 */
object MaxapacityColors {
    // Graphite Obsidian & Race-Team Surfaces
    val GraphiteBg = Color(0xFF131316)
    val CockpitDeep = Color(0xFF0B0B0E)
    val GraphiteCard = Color(0xFF1B1B1E)
    val GraphiteGlass = Color(0xEB1B1B1E) // 92% elevated cockpit glass
    val GraphiteElevated = Color(0xFF232328)
    val ConsoleDeep = Color(0xFF09090C)
    val GraphiteBorder = Color(0xFF303036)
    val GraphiteBorderStrong = Color(0xFF45454E)

    // Primary Brand Anchor — Voltage Yellow (leads)
    val VoltageYellow = Color(0xFFFFEA19)
    val VoltageYellowMuted = Color(0x2EFFEA19)
    val DarkInk = Color(0xFF0B0B14)

    // Secondary Energy Accent — Tron Cyan (trails)
    val TronCyan = Color(0xFF1FE0FA)
    val TronCyanMuted = Color(0x291FE0FA)

    // Neo-Chrome & Ink Hierarchy
    val ChromeSilver = Color(0xFFE0E8EC)
    val WarmInk = Color(0xFFF8F6F2)
    val MutedGraphite = Color(0xFFA8A49E)
    val DimGraphite = Color(0xFF6E6B66)
    val PureBlack = Color(0xFF000000)

    // Telemetry Status Colors
    val OkEmerald = Color(0xFF25D366)
    val OkEmeraldMuted = Color(0x2925D366)
    val WarnAmber = Color(0xFFF5A623)
    val WarnAmberMuted = Color(0x29F5A623)
    val ErrorRed = Color(0xFFFF3D3D)
    val ErrorRedMuted = Color(0x2EFF3D3D)

    // Band 11 Metallic Bezel Stops
    val BezelOuter = Color(0xFF565B64)
    val BezelChrome = Color(0xFFE0E8EC)
    val BezelMid = Color(0xFF222228)
    val BezelInner = Color(0xFF0B0B0E)

    // Signature "Yellow Leads, Cyan Trails" Energy Gradients
    val VoltageGradient: Brush = Brush.horizontalGradient(
        colors = listOf(VoltageYellow, TronCyan)
    )
    val VoltageVerticalGradient: Brush = Brush.verticalGradient(
        colors = listOf(VoltageYellow, TronCyan)
    )
    val AlertGradient: Brush = Brush.horizontalGradient(
        colors = listOf(ErrorRed, Color(0xFFCC1F1F))
    )
}

/**
 * Compatibility aliases pointing directly to [MaxapacityColors].
 */
object RideColors {
    val Obsidian = MaxapacityColors.CockpitDeep
    val CockpitGlass = MaxapacityColors.GraphiteCard
    val CockpitGlassTranslucent = MaxapacityColors.GraphiteGlass
    val CockpitElevated = MaxapacityColors.GraphiteElevated
    val ConsoleSurface = MaxapacityColors.ConsoleDeep
    val SubtleBorder = MaxapacityColors.GraphiteBorder
    val HighlightBorder = MaxapacityColors.GraphiteBorderStrong

    val VoltageYellow = MaxapacityColors.VoltageYellow
    val VoltageYellowMuted = MaxapacityColors.VoltageYellowMuted
    val DarkInk = MaxapacityColors.DarkInk
    val ElectricCyan = MaxapacityColors.TronCyan
    val CyanMuted = MaxapacityColors.TronCyanMuted
    val ChromeSilver = MaxapacityColors.ChromeSilver

    val Emerald = MaxapacityColors.OkEmerald
    val EmeraldMuted = MaxapacityColors.OkEmeraldMuted
    val Amber = MaxapacityColors.WarnAmber
    val AmberMuted = MaxapacityColors.WarnAmberMuted
    val DangerCoral = MaxapacityColors.ErrorRed
    val CoralMuted = MaxapacityColors.ErrorRedMuted

    val CrispWhite = MaxapacityColors.WarmInk
    val MutedSteel = MaxapacityColors.MutedGraphite
    val DimSteel = MaxapacityColors.DimGraphite
    val PureBlack = MaxapacityColors.PureBlack

    val BezelOuter = MaxapacityColors.BezelOuter
    val BezelMid = MaxapacityColors.BezelMid
    val BezelInner = MaxapacityColors.BezelInner
}

object RideTextStyles {
    val BrandWordmark = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Black,
        fontSize = 11.sp,
        lineHeight = 13.sp,
        letterSpacing = 2.0.sp,
        color = MaxapacityColors.VoltageYellow
    )

    val SectionHeader = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 10.5.sp,
        lineHeight = 13.sp,
        letterSpacing = 1.6.sp,
        color = MaxapacityColors.ChromeSilver
    )

    val SpeedHero = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Black,
        fontSize = 38.sp,
        lineHeight = 40.sp,
        letterSpacing = (-1.2).sp,
        fontFeatureSettings = "tnum",
        color = MaxapacityColors.WarmInk
    )

    val SpeedUnit = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 10.5.sp,
        lineHeight = 12.sp,
        letterSpacing = 1.2.sp,
        color = MaxapacityColors.MutedGraphite
    )

    val MetricTabular = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 14.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.4.sp,
        fontFeatureSettings = "tnum",
        color = MaxapacityColors.WarmInk
    )

    val MetricCaption = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 10.sp,
        lineHeight = 12.sp,
        letterSpacing = 1.4.sp,
        fontFeatureSettings = "tnum",
        color = MaxapacityColors.MutedGraphite
    )

    val PillSpeed = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Black,
        fontSize = 16.sp,
        lineHeight = 17.sp,
        fontFeatureSettings = "tnum",
        color = MaxapacityColors.VoltageYellow
    )

    val MonoConsole = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        fontFeatureSettings = "tnum",
        color = MaxapacityColors.WarmInk
    )
}

private val MaxapacityDarkColorScheme = darkColorScheme(
    primary = MaxapacityColors.VoltageYellow,
    onPrimary = MaxapacityColors.DarkInk,
    primaryContainer = MaxapacityColors.VoltageYellowMuted,
    onPrimaryContainer = MaxapacityColors.VoltageYellow,
    secondary = MaxapacityColors.TronCyan,
    onSecondary = MaxapacityColors.DarkInk,
    secondaryContainer = MaxapacityColors.TronCyanMuted,
    onSecondaryContainer = MaxapacityColors.TronCyan,
    tertiary = MaxapacityColors.OkEmerald,
    onTertiary = MaxapacityColors.DarkInk,
    error = MaxapacityColors.ErrorRed,
    onError = MaxapacityColors.WarmInk,
    background = MaxapacityColors.GraphiteBg,
    onBackground = MaxapacityColors.WarmInk,
    surface = MaxapacityColors.GraphiteCard,
    onSurface = MaxapacityColors.WarmInk,
    surfaceVariant = MaxapacityColors.GraphiteElevated,
    onSurfaceVariant = MaxapacityColors.MutedGraphite,
    outline = MaxapacityColors.GraphiteBorder,
    outlineVariant = MaxapacityColors.GraphiteBorderStrong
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
        fontWeight = FontWeight.Black,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = 0.6.sp,
        fontFeatureSettings = "tnum"
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.4.sp
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 1.2.sp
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
        fontWeight = FontWeight.Black,
        fontSize = 14.sp,
        lineHeight = 18.sp,
        letterSpacing = 1.5.sp,
        fontFeatureSettings = "tnum"
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 1.4.sp,
        fontFeatureSettings = "tnum"
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 10.sp,
        lineHeight = 12.sp,
        letterSpacing = 1.4.sp,
        fontFeatureSettings = "tnum"
    )
)

@Composable
fun RideTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = MaxapacityDarkColorScheme,
        typography = RideTypography,
        content = content
    )
}
