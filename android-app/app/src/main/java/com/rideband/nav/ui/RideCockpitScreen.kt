package com.rideband.nav.ui

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.rideband.nav.model.ConnectionStatus
import com.rideband.nav.model.GeoPoint
import com.rideband.nav.model.OptionalRoute
import com.rideband.nav.model.RideUiState
import com.rideband.nav.model.TransportBackend
import com.rideband.nav.model.TurnCue
import com.rideband.nav.service.RideMapForegroundService
import com.rideband.nav.ui.components.BandPillPreview
import com.rideband.nav.ui.theme.MaxapacityColors
import com.rideband.nav.ui.theme.RideTextStyles
import kotlinx.coroutines.delay
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private const val STYLE_DARK = "https://tiles.openfreemap.org/styles/fiord"
private const val STYLE_LIGHT = "https://tiles.openfreemap.org/styles/liberty"

private const val SRC_ROUTE = "rideband-route-src"
private const val SRC_HEADING = "rideband-heading-src"
private const val SRC_RIDER = "rideband-rider-src"

private const val LAYER_ROUTE_CASING = "rideband-route-casing"
private const val LAYER_ROUTE_LINE = "rideband-route-line"
private const val LAYER_HEADING = "rideband-heading-line"
private const val LAYER_RIDER_HALO = "rideband-rider-halo"
private const val LAYER_RIDER_CORE = "rideband-rider-core"

@Composable
fun RideCockpitScreen(
    state: RideUiState,
    missingPermissions: List<String> = emptyList(),
    onRequestPermissions: () -> Unit = {}
) {
    val context = LocalContext.current

    var showConnectionSheet by remember { mutableStateOf(false) }
    var mirrorExpanded by remember { mutableStateOf(true) }
    var demoSimRunning by remember { mutableStateOf(false) }
    var followCamera by remember { mutableStateOf(true) }

    // Desk-friendly Demo Ride Simulator loop (tests live GPS motion & Band 11 streaming right on Pixel 4a)
    LaunchedEffect(demoSimRunning) {
        if (!demoSimRunning) return@LaunchedEffect
        val anchorLat = state.latitude
        val anchorLon = state.longitude
        val loop = buildDemoLoop(anchorLat, anchorLon)
        var stepIdx = 0
        var t = 0.0
        val subStepsPerSegment = 10

        while (demoSimRunning) {
            val a = loop[stepIdx % loop.size]
            val b = loop[(stepIdx + 1) % loop.size]
            val frac = t / subStepsPerSegment
            val lat = a.lat + (b.lat - a.lat) * frac
            val lon = a.lon + (b.lon - a.lon) * frac
            val bearing = computeBearingDeg(a, b)
            val speed = 29f + (sin((stepIdx * subStepsPerSegment + t) * 0.25) * 5.5).toFloat()

            RideMapForegroundService.updateSimulatedPosition(
                lat = lat,
                lon = lon,
                headingDeg = bearing,
                speedKmh = speed
            )

            t += 1.0
            if (t >= subStepsPerSegment) {
                t = 0.0
                stepIdx = (stepIdx + 1) % loop.size
            }
            delay(500L)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaxapacityColors.CockpitDeep)
    ) {
        // 1. Full-Bleed Live MapLibre Vector Map
        LiveMapLibreSurface(
            state = state,
            followCamera = followCamera,
            onUserManualPan = { followCamera = false },
            modifier = Modifier.fillMaxSize()
        )

        // Subtle Graphite Obsidian top & bottom scrims for crisp daylight HUD legibility
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(145.dp)
                .align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color(0xC80B0B0E), Color.Transparent)
                    )
                )
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(195.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color(0xD90B0B0E))
                    )
                )
        )

        // 2. Top Floating MAXAPACITY Telemetry Bar + Optional Turn Banner + Permission Prompt
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TopTelemetryCapsule(
                state = state,
                onOpenBandSheet = { showConnectionSheet = true }
            )

            if (missingPermissions.isNotEmpty()) {
                PermissionNoticePill(
                    count = missingPermissions.size,
                    onGrantClick = onRequestPermissions
                )
            }

            // Secondary Row: Left side optional Turn Cue / Recenter Pill, Right side Collapsible Band 11 Mirror
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val turn = state.optionalRoute?.nextTurn
                    if (turn != null) {
                        OptionalTurnCard(
                            routeName = state.optionalRoute.name,
                            turn = turn
                        )
                    }

                    if (!followCamera) {
                        RecenterPill(onClick = { followCamera = true })
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                // 3. Floating Collapsible Live Band 11 Mirror
                CollapsibleBandMirror(
                    state = state,
                    expanded = mirrorExpanded,
                    onToggle = { mirrorExpanded = !mirrorExpanded }
                )
            }
        }

        // 4. Right-Edge Glove-Friendly Race-Team Map Controls
        RightEdgeMapControls(
            state = state,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(end = 12.dp, bottom = 154.dp),
            onZoomIn = {
                RideMapForegroundService.setZoom((state.zoom + 1).coerceAtMost(19))
            },
            onZoomOut = {
                RideMapForegroundService.setZoom((state.zoom - 1).coerceAtLeast(11))
            },
            onToggleHeadingUp = {
                RideMapForegroundService.toggleHeadingUp()
            },
            onToggleDarkStyle = {
                RideMapForegroundService.toggleDarkMapStyle()
            },
            onForceSync = {
                RideMapForegroundService.forceRefreshMap()
            }
        )

        // 5. Bottom Floating MAXAPACITY Rider Control Dock
        BottomRiderControlDock(
            state = state,
            demoSimRunning = demoSimRunning,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            onToggleRide = {
                if (state.rideActive) {
                    RideMapForegroundService.stopRide(context)
                } else {
                    followCamera = true
                    RideMapForegroundService.startRide(context)
                }
            },
            onToggleAodLock = {
                RideMapForegroundService.toggleKeepScreenOn()
            },
            onToggleOptionalRoute = {
                if (state.optionalRoute != null) {
                    RideMapForegroundService.setOptionalRoute(null)
                } else {
                    RideMapForegroundService.setOptionalRoute(
                        buildOptionalDemoRoute(state.latitude, state.longitude)
                    )
                }
            },
            onToggleDemoSim = {
                demoSimRunning = !demoSimRunning
                if (demoSimRunning) {
                    followCamera = true
                }
            }
        )
    }

    if (showConnectionSheet) {
        BandConnectionSheet(
            state = state,
            onDismiss = { showConnectionSheet = false }
        )
    }
}

@Composable
private fun LiveMapLibreSurface(
    state: RideUiState,
    followCamera: Boolean,
    onUserManualPan: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = remember(context) { context.findLifecycleOwner() }

    val mapView = remember {
        MapLibre.getInstance(context.applicationContext)
        MapView(context).apply {
            onCreate(null)
        }
    }

    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }
    var loadedStyleUri by remember { mutableStateOf<String?>(null) }
    var styleReady by remember { mutableStateOf(false) }

    // Wire MapView lifecycle cleanly
    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                Lifecycle.Event.ON_DESTROY -> mapView.onDestroy()
                else -> Unit
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose {
            lifecycleOwner?.lifecycle?.removeObserver(observer)
            mapView.onPause()
            mapView.onStop()
            mapView.onDestroy()
        }
    }

    // Load or switch OpenFreeMap style when darkMapStyle changes
    val targetStyleUri = if (state.darkMapStyle) STYLE_DARK else STYLE_LIGHT
    LaunchedEffect(mapLibreMap, targetStyleUri) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (loadedStyleUri == targetStyleUri) return@LaunchedEffect
        styleReady = false
        loadedStyleUri = targetStyleUri
        map.setStyle(Style.Builder().fromUri(targetStyleUri)) { style ->
            installCockpitOverlayLayers(style, state)
            styleReady = true
        }
    }

    // Push live rider position, heading beam, and optional route into MapLibre GeoJSON sources
    LaunchedEffect(
        mapLibreMap,
        styleReady,
        state.latitude,
        state.longitude,
        state.headingDeg,
        state.optionalRoute,
        state.rideActive
    ) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (!styleReady) return@LaunchedEffect
        map.getStyle { style ->
            updateCockpitOverlayGeoJson(style, state)
        }
    }

    // Smooth camera auto-follow for rider GPS + zoom + heading
    LaunchedEffect(
        mapLibreMap,
        followCamera,
        state.rideActive,
        state.latitude,
        state.longitude,
        state.headingDeg,
        state.headingUp,
        state.zoom
    ) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (!followCamera) return@LaunchedEffect
        val targetBearing = if (state.headingUp) state.headingDeg.toDouble() else 0.0
        val targetTilt = if (state.rideActive && state.headingUp) 34.0 else 0.0
        val camera = CameraPosition.Builder()
            .target(LatLng(state.latitude, state.longitude))
            .zoom(state.zoom.toDouble())
            .bearing(targetBearing)
            .tilt(targetTilt)
            .build()
        map.animateCamera(CameraUpdateFactory.newCameraPosition(camera), 420)
    }

    AndroidView(
        factory = {
            mapView.getMapAsync { map ->
                map.uiSettings.apply {
                    isCompassEnabled = false
                    isLogoEnabled = false
                    isAttributionEnabled = false
                    isRotateGesturesEnabled = true
                    isTiltGesturesEnabled = true
                }
                map.addOnCameraMoveStartedListener { reason ->
                    if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                        onUserManualPan()
                    }
                }
                map.cameraPosition = CameraPosition.Builder()
                    .target(LatLng(state.latitude, state.longitude))
                    .zoom(state.zoom.toDouble())
                    .build()
                mapLibreMap = map
            }
            mapView
        },
        modifier = modifier
    )
}

private fun installCockpitOverlayLayers(style: Style, state: RideUiState) {
    if (style.getSource(SRC_ROUTE) == null) {
        style.addSource(GeoJsonSource(SRC_ROUTE, buildRouteGeoJson(state.optionalRoute)))
    }
    if (style.getSource(SRC_HEADING) == null) {
        style.addSource(
            GeoJsonSource(SRC_HEADING, buildHeadingRayGeoJson(state.latitude, state.longitude, state.headingDeg))
        )
    }
    if (style.getSource(SRC_RIDER) == null) {
        style.addSource(GeoJsonSource(SRC_RIDER, buildRiderPointGeoJson(state.latitude, state.longitude)))
    }

    if (style.getLayer(LAYER_ROUTE_CASING) == null) {
        style.addLayer(
            LineLayer(LAYER_ROUTE_CASING, SRC_ROUTE).withProperties(
                PropertyFactory.lineColor("#0B0B14"),
                PropertyFactory.lineWidth(9.5f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                PropertyFactory.lineOpacity(0.90f)
            )
        )
    }
    if (style.getLayer(LAYER_ROUTE_LINE) == null) {
        style.addLayer(
            LineLayer(LAYER_ROUTE_LINE, SRC_ROUTE).withProperties(
                PropertyFactory.lineColor("#1FE0FA"),
                PropertyFactory.lineWidth(5f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                PropertyFactory.lineOpacity(0.95f)
            )
        )
    }
    // Tron Cyan directional heading beam
    if (style.getLayer(LAYER_HEADING) == null) {
        style.addLayer(
            LineLayer(LAYER_HEADING, SRC_HEADING).withProperties(
                PropertyFactory.lineColor("#1FE0FA"),
                PropertyFactory.lineWidth(5f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineOpacity(0.92f)
            )
        )
    }
    // Tron Cyan ambient rider halo
    if (style.getLayer(LAYER_RIDER_HALO) == null) {
        style.addLayer(
            CircleLayer(LAYER_RIDER_HALO, SRC_RIDER).withProperties(
                PropertyFactory.circleRadius(if (state.rideActive) 21f else 18f),
                PropertyFactory.circleColor("#1FE0FA"),
                PropertyFactory.circleOpacity(if (state.rideActive) 0.30f else 0.22f)
            )
        )
    }
    // Voltage Yellow rider core marker
    if (style.getLayer(LAYER_RIDER_CORE) == null) {
        style.addLayer(
            CircleLayer(LAYER_RIDER_CORE, SRC_RIDER).withProperties(
                PropertyFactory.circleRadius(9f),
                PropertyFactory.circleColor("#FFEA19"),
                PropertyFactory.circleStrokeWidth(3f),
                PropertyFactory.circleStrokeColor("#0B0B14")
            )
        )
    }
}

private fun updateCockpitOverlayGeoJson(style: Style, state: RideUiState) {
    style.getSourceAs<GeoJsonSource>(SRC_ROUTE)?.setGeoJson(buildRouteGeoJson(state.optionalRoute))
    style.getSourceAs<GeoJsonSource>(SRC_HEADING)?.setGeoJson(
        buildHeadingRayGeoJson(state.latitude, state.longitude, state.headingDeg)
    )
    style.getSourceAs<GeoJsonSource>(SRC_RIDER)?.setGeoJson(
        buildRiderPointGeoJson(state.latitude, state.longitude)
    )
    style.getLayerAs<CircleLayer>(LAYER_RIDER_HALO)?.setProperties(
        PropertyFactory.circleRadius(if (state.rideActive) 21f else 18f),
        PropertyFactory.circleColor("#1FE0FA"),
        PropertyFactory.circleOpacity(if (state.rideActive) 0.30f else 0.22f)
    )
    style.getLayerAs<CircleLayer>(LAYER_RIDER_CORE)?.setProperties(
        PropertyFactory.circleColor("#FFEA19")
    )
}

@Composable
private fun TopTelemetryCapsule(
    state: RideUiState,
    onOpenBandSheet: () -> Unit
) {
    val gpsColor = when {
        state.gpsAccuracyM <= 0f -> MaxapacityColors.DimGraphite
        state.gpsAccuracyM <= 12f -> MaxapacityColors.OkEmerald
        state.gpsAccuracyM <= 28f -> MaxapacityColors.WarnAmber
        else -> MaxapacityColors.ErrorRed
    }
    val statusColor = when (state.connectionStatus) {
        ConnectionStatus.CONNECTED -> MaxapacityColors.OkEmerald
        ConnectionStatus.CONNECTING, ConnectionStatus.AUTHENTICATING -> MaxapacityColors.WarnAmber
        ConnectionStatus.ERROR -> MaxapacityColors.ErrorRed
        ConnectionStatus.DISCONNECTED -> MaxapacityColors.DimGraphite
    }
    val backendTag = when (state.backend) {
        TransportBackend.XIAOMI_DIRECT_SPP -> "SPP"
        TransportBackend.XIAOMI_DIRECT_BLE -> "BLE"
        TransportBackend.INTERCONNECT_SDK -> "SDK"
        TransportBackend.SIMULATOR_WS -> "SIM"
    }
    val statusText = when (state.connectionStatus) {
        ConnectionStatus.CONNECTED -> "BAND 11"
        ConnectionStatus.CONNECTING -> "LINKING"
        ConnectionStatus.AUTHENTICATING -> "AUTH..."
        ConnectionStatus.ERROR -> "LINK ERR"
        ConnectionStatus.DISCONNECTED -> "BAND LINK"
    }

    val cardShape = RoundedCornerShape(12.dp)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(MaxapacityColors.GraphiteGlass)
            .border(1.dp, MaxapacityColors.GraphiteBorder, cardShape)
    ) {
        // Signature MAXAPACITY Voltage Yellow -> Tron Cyan top energy rail
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp)
                .background(MaxapacityColors.VoltageGradient)
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Sleek MAXAPACITY corner wordmark tag + live telemetry state
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(MaxapacityColors.TronCyan)
                    )
                    Text(
                        text = "MAXAPACITY",
                        style = RideTextStyles.BrandWordmark
                    )
                    Text(
                        text = "// NAV",
                        style = RideTextStyles.BrandWordmark.copy(
                            color = MaxapacityColors.ChromeSilver,
                            fontWeight = FontWeight.ExtraBold
                        )
                    )
                }

                Text(
                    text = if (state.rideActive) "LIVE STREAM" else "STANDBY",
                    style = RideTextStyles.MetricCaption.copy(
                        color = if (state.rideActive) MaxapacityColors.VoltageYellow else MaxapacityColors.DimGraphite,
                        fontSize = 9.sp,
                        letterSpacing = 1.6.sp,
                        fontWeight = FontWeight.Black
                    )
                )
            }

            // Main Telemetry Row: Huge Speed + Heading & GPS Pill + Band 11 Status Chip
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            text = "${state.speedKmh.roundToInt()}",
                            style = RideTextStyles.SpeedHero
                        )
                        Spacer(modifier = Modifier.width(3.dp))
                        Text(
                            text = "KM/H",
                            style = RideTextStyles.SpeedUnit,
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                    }

                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(30.dp)
                            .background(MaxapacityColors.GraphiteBorder)
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "${cardinalFromDeg(state.headingDeg)} ${normalizeDeg(state.headingDeg)}°",
                                style = RideTextStyles.MetricTabular.copy(
                                    color = MaxapacityColors.TronCyan,
                                    fontSize = 13.sp
                                )
                            )
                            // GPS Accuracy Tag
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(gpsColor.copy(alpha = 0.16f))
                                    .border(0.75.dp, gpsColor.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
                                    .padding(horizontal = 5.dp, vertical = 1.5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(4.5.dp)
                                        .clip(CircleShape)
                                        .background(gpsColor)
                                )
                                Text(
                                    text = if (state.gpsAccuracyM > 0f) "±${state.gpsAccuracyM.roundToInt()}m" else "GPS",
                                    style = RideTextStyles.MetricCaption.copy(
                                        color = gpsColor,
                                        fontSize = 9.sp,
                                        letterSpacing = 0.6.sp
                                    )
                                )
                            }
                        }
                        Text(
                            text = (state.optionalRoute?.name ?: state.currentRoad.ifBlank { "Free Ride" })
                                .uppercase(Locale.US),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.1.sp,
                            color = MaxapacityColors.MutedGraphite,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                // Right: Tappable Band 11 Status Chip
                val chipShape = RoundedCornerShape(10.dp)
                val chipBorder = when (state.connectionStatus) {
                    ConnectionStatus.CONNECTED -> MaxapacityColors.OkEmerald
                    ConnectionStatus.ERROR -> MaxapacityColors.ErrorRed
                    else -> MaxapacityColors.VoltageYellow.copy(alpha = 0.72f)
                }

                Row(
                    modifier = Modifier
                        .clip(chipShape)
                        .background(MaxapacityColors.GraphiteElevated)
                        .border(width = 1.5.dp, color = chipBorder, shape = chipShape)
                        .clickable(onClick = onOpenBandSheet)
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.5.dp)
                            .clip(CircleShape)
                            .background(statusColor)
                    )
                    Column(horizontalAlignment = Alignment.Start) {
                        Text(
                            text = statusText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 1.1.sp,
                            color = MaxapacityColors.WarmInk,
                            maxLines = 1
                        )
                        Text(
                            text = backendTag,
                            style = RideTextStyles.MetricCaption.copy(
                                color = MaxapacityColors.TronCyan,
                                fontSize = 9.sp,
                                letterSpacing = 1.2.sp
                            )
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CollapsibleBandMirror(
    state: RideUiState,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    val toggleShape = RoundedCornerShape(8.dp)
    Column(
        horizontalAlignment = Alignment.End
    ) {
        Row(
            modifier = Modifier
                .clip(toggleShape)
                .background(MaxapacityColors.GraphiteGlass)
                .border(
                    width = 1.dp,
                    color = if (state.rideActive) {
                        MaxapacityColors.VoltageYellow.copy(alpha = 0.75f)
                    } else {
                        MaxapacityColors.GraphiteBorder
                    },
                    shape = toggleShape
                )
                .clickable(onClick = onToggle)
                .padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(5.5.dp)
                    .clip(CircleShape)
                    .background(if (state.rideActive) MaxapacityColors.VoltageYellow else MaxapacityColors.TronCyan)
            )
            Text(
                text = if (expanded) "BAND 11 ▴" else "BAND 11 ▾",
                style = RideTextStyles.MetricCaption.copy(
                    color = MaxapacityColors.WarmInk,
                    fontSize = 9.sp,
                    letterSpacing = 1.4.sp,
                    fontWeight = FontWeight.Black
                )
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn() + expandVertically(expandFrom = Alignment.Top),
            exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Top)
        ) {
            BandPillPreview(
                state = state,
                pillWidth = 76.dp,
                modifier = Modifier
                    .padding(top = 6.dp)
                    .clickable(onClick = onToggle)
            )
        }
    }
}

@Composable
private fun OptionalTurnCard(
    routeName: String,
    turn: TurnCue
) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(MaxapacityColors.GraphiteGlass)
            .border(1.5.dp, MaxapacityColors.TronCyan.copy(alpha = 0.75f), shape)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaxapacityColors.TronCyanMuted)
                .border(1.dp, MaxapacityColors.TronCyan.copy(alpha = 0.5f), RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = when (turn.icon.lowercase(Locale.US)) {
                    "left", "turn_left" -> "↰"
                    "right", "turn_right" -> "↱"
                    "uturn", "u_turn" -> "↺"
                    else -> "↑"
                },
                fontSize = 20.sp,
                fontWeight = FontWeight.Black,
                color = MaxapacityColors.VoltageYellow
            )
        }
        Column {
            Text(
                text = "${turn.distMeters}M · ${routeName.uppercase(Locale.US)}",
                style = RideTextStyles.MetricTabular.copy(
                    color = MaxapacityColors.TronCyan,
                    fontSize = 11.sp,
                    letterSpacing = 0.9.sp
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = turn.text,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = MaxapacityColors.WarmInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun RecenterPill(onClick: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(MaxapacityColors.GraphiteCard)
            .border(1.5.dp, MaxapacityColors.VoltageYellow, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.5.dp)
                .clip(CircleShape)
                .background(MaxapacityColors.VoltageYellow)
        )
        Text(
            text = "RECENTER",
            style = RideTextStyles.MetricCaption.copy(
                color = MaxapacityColors.VoltageYellow,
                fontWeight = FontWeight.Black,
                letterSpacing = 1.6.sp
            )
        )
    }
}

@Composable
private fun PermissionNoticePill(
    count: Int,
    onGrantClick: () -> Unit
) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaxapacityColors.WarnAmberMuted)
            .border(1.5.dp, MaxapacityColors.WarnAmber.copy(alpha = 0.85f), shape)
            .clickable(onClick = onGrantClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "Grant $count GPS / Bluetooth permission(s) for live Band 11 telemetry",
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
            color = MaxapacityColors.WarmInk,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = "ALLOW",
            style = RideTextStyles.MetricCaption.copy(
                color = MaxapacityColors.VoltageYellow,
                fontWeight = FontWeight.Black,
                fontSize = 11.sp,
                letterSpacing = 1.6.sp
            )
        )
    }
}

@Composable
private fun RightEdgeMapControls(
    state: RideUiState,
    modifier: Modifier = Modifier,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    onToggleHeadingUp: () -> Unit,
    onToggleDarkStyle: () -> Unit,
    onForceSync: () -> Unit
) {
    val stackShape = RoundedCornerShape(10.dp)
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Grouped + / Z / - glove-friendly race-team zoom stack
        Column(
            modifier = Modifier
                .clip(stackShape)
                .background(MaxapacityColors.GraphiteGlass)
                .border(1.dp, MaxapacityColors.GraphiteBorder, stackShape),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clickable(onClick = onZoomIn),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "+",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Black,
                    color = MaxapacityColors.WarmInk
                )
            }
            Box(
                modifier = Modifier
                    .width(30.dp)
                    .height(1.dp)
                    .background(MaxapacityColors.GraphiteBorder)
            )
            Text(
                text = "Z${state.zoom}",
                style = RideTextStyles.MetricCaption.copy(
                    color = MaxapacityColors.VoltageYellow,
                    fontSize = 10.sp,
                    letterSpacing = 0.8.sp,
                    fontWeight = FontWeight.Black
                ),
                modifier = Modifier.padding(vertical = 3.5.dp)
            )
            Box(
                modifier = Modifier
                    .width(30.dp)
                    .height(1.dp)
                    .background(MaxapacityColors.GraphiteBorder)
            )
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clickable(onClick = onZoomOut),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "−",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Black,
                    color = MaxapacityColors.WarmInk
                )
            }
        }

        // Heading-Up / North-Up Button (Tron Cyan active border)
        GloveIconButton(
            active = state.headingUp,
            accentColor = MaxapacityColors.TronCyan,
            onClick = onToggleHeadingUp
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CompassGlyph(
                    headingUp = state.headingUp,
                    headingDeg = state.headingDeg,
                    modifier = Modifier.size(19.dp)
                )
                Text(
                    text = if (state.headingUp) "HU" else "NU",
                    style = RideTextStyles.MetricCaption.copy(
                        color = if (state.headingUp) MaxapacityColors.TronCyan else MaxapacityColors.MutedGraphite,
                        fontSize = 8.5.sp,
                        letterSpacing = 0.8.sp,
                        fontWeight = FontWeight.Black
                    )
                )
            }
        }

        // Dark / Light Map Style Toggle (Voltage Yellow active border)
        GloveIconButton(
            active = state.darkMapStyle,
            accentColor = MaxapacityColors.VoltageYellow,
            onClick = onToggleDarkStyle
        ) {
            MapThemeGlyph(
                dark = state.darkMapStyle,
                modifier = Modifier.size(21.dp)
            )
        }

        // Force Sync Frame to Band Button
        GloveIconButton(
            active = false,
            accentColor = MaxapacityColors.TronCyan,
            onClick = onForceSync
        ) {
            SyncGlyph(
                color = MaxapacityColors.TronCyan,
                modifier = Modifier.size(21.dp)
            )
        }
    }
}

@Composable
private fun GloveIconButton(
    active: Boolean,
    accentColor: Color,
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(shape)
            .background(if (active) accentColor.copy(alpha = 0.14f) else MaxapacityColors.GraphiteGlass)
            .border(
                width = if (active) 1.5.dp else 1.dp,
                color = if (active) accentColor else MaxapacityColors.GraphiteBorder,
                shape = shape
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
private fun BottomRiderControlDock(
    state: RideUiState,
    demoSimRunning: Boolean,
    modifier: Modifier = Modifier,
    onToggleRide: () -> Unit,
    onToggleAodLock: () -> Unit,
    onToggleOptionalRoute: () -> Unit,
    onToggleDemoSim: () -> Unit
) {
    val dockShape = RoundedCornerShape(12.dp)
    val buttonShape = RoundedCornerShape(10.dp)
    val primaryBrush = remember(state.rideActive) {
        if (state.rideActive) {
            MaxapacityColors.AlertGradient
        } else {
            MaxapacityColors.VoltageGradient
        }
    }

    Column(
        modifier = modifier
            .clip(dockShape)
            .background(MaxapacityColors.GraphiteGlass)
            .border(1.dp, MaxapacityColors.GraphiteBorder, dockShape)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Electric Voltage Yellow -> Tron Cyan Primary Action CTA (flips to high-contrast alert red when active)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .clip(buttonShape)
                .background(primaryBrush)
                .clickable(onClick = onToggleRide),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = if (state.rideActive) "STOP RIDE MAP" else "START ALWAYS-ON MAP",
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 1.6.sp,
                    color = if (state.rideActive) MaxapacityColors.WarmInk else MaxapacityColors.DarkInk
                )
                Text(
                    text = if (state.rideActive) {
                        "STREAMING TO BAND 11 · ${if (state.optionalRoute != null) "ROUTE OVERLAY" else "FREE-RIDE"}"
                    } else {
                        "FREE-RIDE TELEMETRY · ZERO DESTINATION NEEDED"
                    },
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.2.sp,
                    color = if (state.rideActive) {
                        MaxapacityColors.WarmInk.copy(alpha = 0.88f)
                    } else {
                        MaxapacityColors.DarkInk.copy(alpha = 0.78f)
                    }
                )
            }
        }

        // Secondary Glove-Friendly Race-Team Toggle Chips
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DockToggleChip(
                label = if (state.keepBandScreenOn) "AOD LOCK" else "AOD OFF",
                active = state.keepBandScreenOn,
                activeColor = MaxapacityColors.OkEmerald,
                modifier = Modifier.weight(1f),
                onClick = onToggleAodLock
            )
            DockToggleChip(
                label = if (state.optionalRoute != null) "ROUTE ON" else "FREE RIDE",
                active = state.optionalRoute != null,
                activeColor = MaxapacityColors.TronCyan,
                modifier = Modifier.weight(1f),
                onClick = onToggleOptionalRoute
            )
            DockToggleChip(
                label = if (demoSimRunning) "SIM ACTIVE" else "DEMO SIM",
                active = demoSimRunning,
                activeColor = MaxapacityColors.VoltageYellow,
                modifier = Modifier.weight(1f),
                onClick = onToggleDemoSim
            )
        }
    }
}

@Composable
private fun DockToggleChip(
    label: String,
    active: Boolean,
    activeColor: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = modifier
            .height(40.dp)
            .clip(shape)
            .background(if (active) activeColor.copy(alpha = 0.14f) else MaxapacityColors.GraphiteCard)
            .border(
                width = if (active) 1.5.dp else 1.dp,
                color = if (active) activeColor else MaxapacityColors.GraphiteBorder,
                shape = shape
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(5.5.dp)
                .clip(CircleShape)
                .background(if (active) activeColor else MaxapacityColors.DimGraphite)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = 1.0.sp,
            color = if (active) activeColor else MaxapacityColors.MutedGraphite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun CompassGlyph(
    headingUp: Boolean,
    headingDeg: Float,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val c = Offset(size.width / 2f, size.height / 2f)
        val r = size.minDimension * 0.44f
        val angle = if (headingUp) 0f else -headingDeg
        rotate(degrees = angle, pivot = c) {
            val northNeedle = Path().apply {
                moveTo(c.x, c.y - r)
                lineTo(c.x + r * 0.44f, c.y)
                lineTo(c.x - r * 0.44f, c.y)
                close()
            }
            val southNeedle = Path().apply {
                moveTo(c.x, c.y + r)
                lineTo(c.x + r * 0.44f, c.y)
                lineTo(c.x - r * 0.44f, c.y)
                close()
            }
            drawPath(
                northNeedle,
                color = if (headingUp) MaxapacityColors.TronCyan else MaxapacityColors.VoltageYellow
            )
            drawPath(southNeedle, color = MaxapacityColors.MutedGraphite)
        }
    }
}

@Composable
private fun MapThemeGlyph(
    dark: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val c = Offset(size.width / 2f, size.height / 2f)
        val r = size.minDimension * 0.34f
        if (dark) {
            // Voltage Yellow crescent moon
            drawCircle(color = MaxapacityColors.VoltageYellow, radius = r, center = c)
            drawCircle(
                color = MaxapacityColors.GraphiteCard,
                radius = r * 0.85f,
                center = Offset(c.x + r * 0.45f, c.y - r * 0.3f)
            )
        } else {
            // Crisp Chrome sun
            drawCircle(color = MaxapacityColors.ChromeSilver, radius = r * 0.65f, center = c)
            for (i in 0 until 8) {
                val rad = i * (PI / 4.0)
                val p1 = Offset(
                    (c.x + cos(rad) * r * 0.95f).toFloat(),
                    (c.y + sin(rad) * r * 0.95f).toFloat()
                )
                val p2 = Offset(
                    (c.x + cos(rad) * r * 1.3f).toFloat(),
                    (c.y + sin(rad) * r * 1.3f).toFloat()
                )
                drawLine(MaxapacityColors.ChromeSilver, p1, p2, strokeWidth = 2f, cap = StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun SyncGlyph(
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val pad = size.minDimension * 0.2f
        val stroke = Stroke(width = 2.4f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawArc(
            color = color,
            startAngle = -140f,
            sweepAngle = 125f,
            useCenter = false,
            topLeft = Offset(pad, pad),
            size = androidx.compose.ui.geometry.Size(size.width - pad * 2f, size.height - pad * 2f),
            style = stroke
        )
        drawArc(
            color = color,
            startAngle = 40f,
            sweepAngle = 125f,
            useCenter = false,
            topLeft = Offset(pad, pad),
            size = androidx.compose.ui.geometry.Size(size.width - pad * 2f, size.height - pad * 2f),
            style = stroke
        )
        // Arrowheads
        drawLine(color, Offset(size.width * 0.72f, size.height * 0.22f), Offset(size.width * 0.84f, size.height * 0.36f), strokeWidth = 2.4f, cap = StrokeCap.Round)
        drawLine(color, Offset(size.width * 0.28f, size.height * 0.78f), Offset(size.width * 0.16f, size.height * 0.64f), strokeWidth = 2.4f, cap = StrokeCap.Round)
    }
}

private fun buildRiderPointGeoJson(lat: Double, lon: Double): String {
    return String.format(
        Locale.US,
        """{"type":"Feature","geometry":{"type":"Point","coordinates":[%.6f,%.6f]},"properties":{}}""",
        lon,
        lat
    )
}

private fun buildHeadingRayGeoJson(lat: Double, lon: Double, headingDeg: Float): String {
    val distMeters = 48.0
    val rad = Math.toRadians(headingDeg.toDouble())
    val dLat = (distMeters * cos(rad)) / 111_320.0
    val dLon = (distMeters * sin(rad)) / (111_320.0 * cos(Math.toRadians(lat)).coerceAtLeast(0.01))
    return String.format(
        Locale.US,
        """{"type":"Feature","geometry":{"type":"LineString","coordinates":[[%.6f,%.6f],[%.6f,%.6f]]},"properties":{}}""",
        lon,
        lat,
        lon + dLon,
        lat + dLat
    )
}

private fun buildRouteGeoJson(route: OptionalRoute?): String {
    if (route == null || route.points.size < 2) {
        return """{"type":"FeatureCollection","features":[]}"""
    }
    val coords = route.points.joinToString(",") { pt ->
        String.format(Locale.US, "[%.6f,%.6f]", pt.lon, pt.lat)
    }
    return """{"type":"Feature","geometry":{"type":"LineString","coordinates":[$coords]},"properties":{}}"""
}

private fun buildDemoLoop(centerLat: Double, centerLon: Double): List<GeoPoint> {
    val dLat = 0.0028
    val dLon = 0.0034
    return listOf(
        GeoPoint(centerLat, centerLon),
        GeoPoint(centerLat + dLat * 0.6, centerLon + dLon * 0.35),
        GeoPoint(centerLat + dLat, centerLon + dLon * 0.95),
        GeoPoint(centerLat + dLat * 0.75, centerLon + dLon * 1.45),
        GeoPoint(centerLat + dLat * 0.1, centerLon + dLon * 1.35),
        GeoPoint(centerLat - dLat * 0.45, centerLon + dLon * 0.85),
        GeoPoint(centerLat - dLat * 0.35, centerLon + dLon * 0.25)
    )
}

private fun buildOptionalDemoRoute(lat: Double, lon: Double): OptionalRoute {
    val loop = buildDemoLoop(lat, lon)
    return OptionalRoute(
        name = "Bayfront Loop",
        points = loop + loop.first(),
        nextTurn = TurnCue(
            icon = "right",
            distMeters = 240,
            text = "Turn right onto Bayfront Pkwy"
        )
    )
}

private fun computeBearingDeg(from: GeoPoint, to: GeoPoint): Float {
    val lat1 = Math.toRadians(from.lat)
    val lat2 = Math.toRadians(to.lat)
    val dLon = Math.toRadians(to.lon - from.lon)
    val y = sin(dLon) * cos(lat2)
    val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
    val brng = Math.toDegrees(atan2(y, x))
    return ((brng + 360.0) % 360.0).toFloat()
}

private fun normalizeDeg(deg: Float): Int = ((deg.roundToInt() % 360) + 360) % 360

private fun cardinalFromDeg(deg: Float): String {
    val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
    val index = (((deg % 360f) + 360f) % 360f / 45f).roundToInt() % 8
    return dirs[index]
}

private tailrec fun Context.findLifecycleOwner(): LifecycleOwner? = when (this) {
    is LifecycleOwner -> this
    is ContextWrapper -> baseContext.findLifecycleOwner()
    else -> null
}
