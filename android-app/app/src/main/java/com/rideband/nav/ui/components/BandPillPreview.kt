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
import com.rideband.nav.ui.theme.MaxapacityColors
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
            state.connectionStatus == ConnectionStatus.ERROR -> MaxapacityColors.ErrorRed
            state.connectionStatus == ConnectionStatus.CONNECTED && state.rideActive -> MaxapacityColors.OkEmerald
            state.connectionStatus == ConnectionStatus.CONNECTED -> MaxapacityColors.TronCyan
            state.connectionStatus == ConnectionStatus.CONNECTING ||
                state.connectionStatus == ConnectionStatus.AUTHENTICATING -> MaxapacityColors.WarnAmber
            state.rideActive -> MaxapacityColors.VoltageYellow
            else -> MaxapacityColors.DimGraphite
        }
    }

    val pillShape = RoundedCornerShape(percent = 50)
    val bezelBrush = remember {
        Brush.linearGradient(
            colors = listOf(
                MaxapacityColors.BezelChrome.copy(alpha = 0.72f),
                MaxapacityColors.BezelOuter,
                MaxapacityColors.BezelMid,
                MaxapacityColors.BezelInner
            )
        )
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Neo-Chrome / Graphite Xiaomi Smart Band 11 Hardware Bezel (212:520)
        Box(
            modifier = Modifier
                .width(pillWidth)
                .aspectRatio(BAND_ASPECT_RATIO)
                .clip(pillShape)
                .background(MaxapacityColors.PureBlack)
                .border(width = 3.dp, brush = bezelBrush, shape = pillShape)
                .padding(3.5.dp)
                .clip(pillShape)
                .background(MaxapacityColors.PureBlack)
                .border(
                    width = 0.75.dp,
                    color = if (state.rideActive) {
                        MaxapacityColors.VoltageYellow.copy(alpha = 0.55f)
                    } else {
                        MaxapacityColors.ChromeSilver.copy(alpha = 0.28f)
                    },
                    shape = pillShape
                )
        ) {
            // 1. Live streamed raster bitmap OR MAXAPACITY dark AMOLED vector grid placeholder
            if (imageBitmap != null) {
                Image(
                    bitmap = imageBitmap,
                    contentDescription = "MAXAPACITY Xiaomi Smart Band 11 live map frame",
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

            // 2. Projected live rider chevron arrow matching MAXAPACITY Band 11 screen
            RiderChevronCanvas(
                lat = state.latitude,
                lon = state.longitude,
                headingDeg = state.headingDeg,
                headingUp = state.headingUp,
                rideActive = state.rideActive,
                anchor = state.lastAnchor,
                modifier = Modifier.fillMaxSize()
            )

            // 3. Top MAXAPACITY micro-label + Voltage Yellow speed capsule mirroring wrist HUD
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "MAXAPACITY",
                    color = MaxapacityColors.ChromeSilver.copy(alpha = 0.88f),
                    fontSize = 5.sp,
                    lineHeight = 6.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 0.8.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Clip
                )

                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xE60B0B0E))
                        .border(
                            width = 0.85.dp,
                            color = MaxapacityColors.VoltageYellow.copy(alpha = 0.7f),
                            shape = RoundedCornerShape(6.dp)
                        )
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(4.5.dp)
                            .clip(CircleShape)
                            .background(statusColor)
                    )
                    Text(
                        text = "${state.speedKmh.roundToInt()}",
                        style = RideTextStyles.PillSpeed.copy(
                            color = MaxapacityColors.VoltageYellow,
                            fontSize = 13.sp,
                            lineHeight = 14.sp
                        )
                    )
                    Text(
                        text = "KM/H",
                        color = MaxapacityColors.MutedGraphite,
                        fontSize = 6.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.4.sp,
                        maxLines = 1
                    )
                }

                val nextTurn = state.optionalRoute?.nextTurn
                if (nextTurn != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(Color(0xEB0B0B0E))
                            .border(0.75.dp, MaxapacityColors.TronCyan, RoundedCornerShape(5.dp))
                            .padding(horizontal = 5.dp, vertical = 1.dp)
                    ) {
                        Text(
                            text = "${turnGlyph(nextTurn.icon)} ${formatShortMeters(nextTurn.distMeters)}",
                            color = MaxapacityColors.TronCyan,
                            fontSize = 7.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            overflow = TextOverflow.Clip
                        )
                    }
                }
            }

            // 4. Bottom zoom & Tron Cyan heading/mode indicator mirroring wrist HUD
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 8.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xE60B0B0E))
                    .border(
                        width = 0.75.dp,
                        color = MaxapacityColors.TronCyan.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(6.dp)
                    )
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Z${state.zoom}",
                    style = RideTextStyles.MetricCaption.copy(
                        color = MaxapacityColors.WarmInk,
                        fontSize = 7.5.sp,
                        letterSpacing = 0.5.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                )
                Text(
                    text = if (state.headingUp) "HU" else "NU",
                    style = RideTextStyles.MetricCaption.copy(
                        color = MaxapacityColors.TronCyan,
                        fontSize = 7.5.sp,
                        letterSpacing = 0.5.sp,
                        fontWeight = FontWeight.Black
                    )
                )
                if (state.keepBandScreenOn) {
                    Box(
                        modifier = Modifier
                            .size(4.5.dp)
                            .clip(CircleShape)
                            .background(MaxapacityColors.OkEmerald)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        // Compact angular race-team stats tag underneath
        val kbText = if (state.frameStats.bytes > 0) {
            String.format(Locale.US, "%.1f KB", state.frameStats.bytes / 1024f)
        } else {
            "READY"
        }
        val chunksText = if (state.frameStats.chunks > 0) {
            "${state.frameStats.chunks}CH"
        } else {
            "212×520"
        }

        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(MaxapacityColors.GraphiteGlass)
                .border(1.dp, MaxapacityColors.GraphiteBorder, RoundedCornerShape(8.dp))
                .padding(horizontal = 8.dp, vertical = 3.5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(5.5.dp)
                    .clip(CircleShape)
                    .background(statusColor)
            )
            Text(
                text = "$kbText · $chunksText",
                style = RideTextStyles.MetricCaption.copy(
                    color = MaxapacityColors.WarmInk,
                    fontSize = 8.5.sp,
                    letterSpacing = 0.8.sp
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
        val bgColor = if (darkStyle) MaxapacityColors.CockpitDeep else Color(0xFFE6E8EC)
        val gridColor = if (darkStyle) Color(0xFF1A1A22) else Color(0xFFCFD4DC)
        val roadSecondary = if (darkStyle) Color(0xFF2B2B35) else Color(0xFF9EA5B2)
        val roadPrimary = if (darkStyle) Color(0xFF3E3E4C) else Color(0xFF6B7280)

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
                color = if (hasRoute) MaxapacityColors.TronCyan else roadPrimary,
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
        val radius = (size.width * 0.145f).coerceIn(9f, 22f)

        // Trailing Tron Cyan directional energy halo ("yellow leads, cyan trails")
        drawCircle(
            color = MaxapacityColors.TronCyan.copy(alpha = if (rideActive) 0.30f else 0.20f),
            radius = radius * 1.6f,
            center = Offset(cx, cy)
        )

        rotate(degrees = arrowDeg, pivot = Offset(cx, cy)) {
            // Subtle Tron Cyan directional ray ahead of rider
            drawLine(
                color = MaxapacityColors.TronCyan.copy(alpha = 0.85f),
                start = Offset(cx, cy - radius * 1.05f),
                end = Offset(cx, cy - radius * 2.25f),
                strokeWidth = 2.2f,
                cap = StrokeCap.Round
            )

            val chevron = Path().apply {
                moveTo(cx, cy - radius * 1.18f)
                lineTo(cx + radius * 0.90f, cy + radius * 0.92f)
                lineTo(cx, cy + radius * 0.40f)
                lineTo(cx - radius * 0.90f, cy + radius * 0.92f)
                close()
            }
            // High-contrast dark ink outline for daylight readability
            drawPath(
                path = chevron,
                color = MaxapacityColors.DarkInk,
                style = Stroke(width = 3.6f, join = StrokeJoin.Miter)
            )
            // Voltage Yellow core chevron
            drawPath(
                path = chevron,
                color = MaxapacityColors.VoltageYellow
            )
            // Neo-chrome precision center pip
            drawCircle(
                color = MaxapacityColors.DarkInk,
                radius = radius * 0.20f,
                center = Offset(cx, cy - radius * 0.06f)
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
