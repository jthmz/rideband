package com.rideband.nav.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rideband.nav.model.ConnectionStatus
import com.rideband.nav.model.MapAnchor
import com.rideband.nav.model.RideUiState
import com.rideband.nav.ui.theme.RideColors
import com.rideband.nav.ui.theme.RideTextStyles
import java.util.Locale
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private const val BAND_WIDTH_PX = 212f
private const val BAND_HEIGHT_PX = 520f
private const val BAND_ASPECT_RATIO = BAND_WIDTH_PX / BAND_HEIGHT_PX

@Composable
fun BandPillPreview(
    state: RideUiState,
    modifier: Modifier = Modifier,
    pillWidth: Dp = 92.dp
) {
    val previewBitmap = state.frameStats.previewBitmap
    val imageBitmap = remember(previewBitmap) { previewBitmap?.asImageBitmap() }
    val statusColor = remember(state.connectionStatus, state.rideActive) {
        when {
            state.connectionStatus == ConnectionStatus.ERROR -> RideColors.DangerCoral
            state.connectionStatus == ConnectionStatus.CONNECTED && state.rideActive -> RideColors.Emerald
            state.connectionStatus == ConnectionStatus.CONNECTED -> RideColors.ElectricCyan
            state.connectionStatus == ConnectionStatus.CONNECTING ||
                state.connectionStatus == ConnectionStatus.AUTHENTICATING -> RideColors.Amber
            state.rideActive -> RideColors.ElectricCyan
            else -> RideColors.DimSteel
        }
    }

    val pillShape = RoundedCornerShape(percent = 50)
    val bezelBrush = remember {
        Brush.linearGradient(
            colors = listOf(
                RideColors.BezelOuter,
                RideColors.BezelMid,
                Color(0xFF334155),
                RideColors.BezelInner
            )
        )
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Metallic Graphite Xiaomi Smart Band 11 Bezel
        Box(
            modifier = Modifier
                .width(pillWidth)
                .aspectRatio(BAND_ASPECT_RATIO)
                .clip(pillShape)
                .background(RideColors.PureBlack)
                .border(width = 3.dp, brush = bezelBrush, shape = pillShape)
                .padding(3.5.dp)
                .clip(pillShape)
                .background(RideColors.PureBlack)
                .border(width = 0.75.dp, color = Color(0x40FFFFFF), shape = pillShape)
        ) {
            // 1. Live streamed raster bitmap OR sleek dark AMOLED vector grid placeholder
            if (imageBitmap != null) {
                Image(
                    bitmap = imageBitmap,
                    contentDescription = "Xiaomi Smart Band 11 live map frame",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                IdleBandVectorMap(
                    darkStyle = state.darkMapStyle,
                    headingDeg = state.headingDeg,
                    headingUp = state.headingUp,
                    hasRoute = state.optionalRoute != null,
                    modifier = Modifier.fillMaxSize()
                )
            }

            // 2. Projected live rider chevron arrow matching wrist screen projection
            RiderChevronCanvas(
                lat = state.latitude,
                lon = state.longitude,
                headingDeg = state.headingDeg,
                headingUp = state.headingUp,
                rideActive = state.rideActive,
                anchor = state.lastAnchor,
                modifier = Modifier.fillMaxSize()
            )

            // 3. Top speed capsule mirroring wrist HUD
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color(0xD905080D))
                        .border(0.75.dp, RideColors.SubtleBorder, RoundedCornerShape(50))
                        .padding(horizontal = 7.dp, vertical = 2.5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(statusColor)
                    )
                    Text(
                        text = "${state.speedKmh.roundToInt()}",
                        style = RideTextStyles.PillSpeed.copy(fontSize = 13.sp, lineHeight = 14.sp)
                    )
                    Text(
                        text = "km/h",
                        color = RideColors.MutedSteel,
                        fontSize = 7.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                }

                val nextTurn = state.optionalRoute?.nextTurn
                if (nextTurn != null) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Color(0xE0002B36))
                            .border(0.6.dp, RideColors.ElectricCyan, RoundedCornerShape(50))
                            .padding(horizontal = 5.dp, vertical = 1.dp)
                    ) {
                        Text(
                            text = "${turnGlyph(nextTurn.icon)} ${formatShortMeters(nextTurn.distMeters)}",
                            color = RideColors.ElectricCyan,
                            fontSize = 7.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            overflow = TextOverflow.Clip
                        )
                    }
                }
            }

            // 4. Bottom zoom & mode indicator mirroring wrist HUD
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 8.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xD905080D))
                    .border(0.75.dp, RideColors.SubtleBorder, RoundedCornerShape(50))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Z${state.zoom}",
                    style = RideTextStyles.MetricCaption.copy(
                        color = RideColors.CrispWhite,
                        fontSize = 8.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                )
                Text(
                    text = if (state.headingUp) "HU" else "NU",
                    style = RideTextStyles.MetricCaption.copy(
                        color = RideColors.ElectricCyan,
                        fontSize = 8.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                )
                if (state.keepBandScreenOn) {
                    Box(
                        modifier = Modifier
                            .size(4.5.dp)
                            .clip(CircleShape)
                            .background(RideColors.Emerald)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        // Compact stats pill underneath
        val kbText = if (state.frameStats.bytes > 0) {
            String.format(Locale.US, "%.1f KB", state.frameStats.bytes / 1024f)
        } else {
            "READY"
        }
        val chunksText = if (state.frameStats.chunks > 0) {
            "${state.frameStats.chunks}ch"
        } else {
            "212×520"
        }

        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(RideColors.CockpitGlassTranslucent)
                .border(1.dp, RideColors.SubtleBorder, RoundedCornerShape(50))
                .padding(horizontal = 8.dp, vertical = 3.5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(statusColor)
            )
            Text(
                text = "$kbText · $chunksText",
                style = RideTextStyles.MetricCaption.copy(
                    color = RideColors.CrispWhite,
                    fontSize = 9.5.sp
                ),
                maxLines = 1
            )
        }
    }
}

@Composable
private fun IdleBandVectorMap(
    darkStyle: Boolean,
    headingDeg: Float,
    headingUp: Boolean,
    hasRoute: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val bgColor = if (darkStyle) Color(0xFF060B14) else Color(0xFFE2E8F0)
        val gridColor = if (darkStyle) Color(0xFF101D30) else Color(0xFFCBD5E1)
        val roadSecondary = if (darkStyle) Color(0xFF1C3350) else Color(0xFF94A3B8)
        val roadPrimary = if (darkStyle) Color(0xFF284B70) else Color(0xFF64748B)

        drawRect(color = bgColor)

        val mapRotation = if (headingUp) -headingDeg else 0f
        rotate(degrees = mapRotation, pivot = Offset(size.width * 0.5f, size.height * 0.6f)) {
            val step = size.width / 5f
            var x = -size.width
            while (x <= size.width * 2f) {
                drawLine(gridColor, Offset(x, -size.height), Offset(x, size.height * 2f), strokeWidth = 1f)
                x += step
            }
            var y = -size.height
            while (y <= size.height * 2f) {
                drawLine(gridColor, Offset(-size.width, y), Offset(size.width * 2f, y), strokeWidth = 1f)
                y += step
            }

            // Stylized arterial streets
            drawLine(
                color = roadSecondary,
                start = Offset(size.width * 0.15f, -size.height * 0.1f),
                end = Offset(size.width * 0.88f, size.height * 1.1f),
                strokeWidth = 3.5f,
                cap = StrokeCap.Round
            )
            drawLine(
                color = roadSecondary,
                start = Offset(-size.width * 0.1f, size.height * 0.42f),
                end = Offset(size.width * 1.1f, size.height * 0.34f),
                strokeWidth = 3f,
                cap = StrokeCap.Round
            )

            val mainRoad = Path().apply {
                moveTo(size.width * 0.5f, size.height * 1.15f)
                lineTo(size.width * 0.5f, size.height * 0.58f)
                lineTo(size.width * 0.66f, size.height * 0.30f)
                lineTo(size.width * 0.52f, -size.height * 0.1f)
            }
            drawPath(
                path = mainRoad,
                color = if (hasRoute) RideColors.ElectricCyan else roadPrimary,
                style = Stroke(
                    width = if (hasRoute) 4.5f else 5f,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round
                )
            )
        }
    }
}

@Composable
private fun RiderChevronCanvas(
    lat: Double,
    lon: Double,
    headingDeg: Float,
    headingUp: Boolean,
    rideActive: Boolean,
    anchor: MapAnchor?,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val sx = size.width / BAND_WIDTH_PX
        val sy = size.height / BAND_HEIGHT_PX

        val (bandX, bandY, arrowDeg) = computeProjectedRider(
            lat = lat,
            lon = lon,
            headingDeg = headingDeg,
            headingUp = headingUp,
            anchor = anchor
        )

        val cx = bandX * sx
        val cy = bandY * sy
        val radius = (size.width * 0.14f).coerceIn(9f, 22f)
        val accent = if (rideActive) RideColors.Emerald else RideColors.ElectricCyan

        // Ambient halo around rider chevron
        drawCircle(
            color = accent.copy(alpha = 0.24f),
            radius = radius * 1.55f,
            center = Offset(cx, cy)
        )

        rotate(degrees = arrowDeg, pivot = Offset(cx, cy)) {
            val chevron = Path().apply {
                moveTo(cx, cy - radius * 1.15f)
                lineTo(cx + radius * 0.88f, cy + radius * 0.92f)
                lineTo(cx, cy + radius * 0.42f)
                lineTo(cx - radius * 0.88f, cy + radius * 0.92f)
                close()
            }
            // High-contrast obsidian outline for daylight readability
            drawPath(
                path = chevron,
                color = RideColors.PureBlack,
                style = Stroke(width = 3.5f, join = StrokeJoin.Round)
            )
            drawPath(
                path = chevron,
                color = accent
            )
            // Crisp white center highlight
            drawCircle(
                color = RideColors.CrispWhite,
                radius = radius * 0.20f,
                center = Offset(cx, cy - radius * 0.08f)
            )
        }
    }
}

private data class ProjectedRider(
    val x: Float,
    val y: Float,
    val rotationDeg: Float
)

private fun computeProjectedRider(
    lat: Double,
    lon: Double,
    headingDeg: Float,
    headingUp: Boolean,
    anchor: MapAnchor?
): ProjectedRider {
    if (anchor == null || anchor.mpp <= 0.0) {
        val defaultY = if (headingUp) 318f else 260f
        val rotation = if (headingUp) 0f else headingDeg
        return ProjectedRider(x = 106f, y = defaultY, rotationDeg = rotation)
    }

    val metersPerDegLat = 111_320.0
    val metersPerDegLon = metersPerDegLat * cos(Math.toRadians(anchor.lat)).coerceAtLeast(0.01)
    val dxMeters = (lon - anchor.lon) * metersPerDegLon
    val dyMeters = -(lat - anchor.lat) * metersPerDegLat

    val (rotX, rotY) = if (anchor.hu) {
        val rad = Math.toRadians(-anchor.bearing)
        val c = cos(rad)
        val s = sin(rad)
        Pair(dxMeters * c - dyMeters * s, dxMeters * s + dyMeters * c)
    } else {
        Pair(dxMeters, dyMeters)
    }

    val px = (anchor.rx + rotX / anchor.mpp).toFloat().coerceIn(24f, BAND_WIDTH_PX - 24f)
    val py = (anchor.ry + rotY / anchor.mpp).toFloat().coerceIn(72f, BAND_HEIGHT_PX - 72f)
    val arrowDeg = if (anchor.hu) {
        (headingDeg - anchor.bearing.toFloat())
    } else {
        headingDeg
    }
    return ProjectedRider(x = px, y = py, rotationDeg = arrowDeg)
}

private fun turnGlyph(icon: String): String = when (icon.lowercase(Locale.US)) {
    "left", "turn_left" -> "↰"
    "right", "turn_right" -> "↱"
    "slight_left" -> "↖"
    "slight_right" -> "↗"
    "uturn", "u_turn" -> "↺"
    else -> "↑"
}

private fun formatShortMeters(meters: Int): String = when {
    meters >= 1000 -> String.format(Locale.US, "%.1fkm", meters / 1000f)
    else -> "${meters}m"
}
