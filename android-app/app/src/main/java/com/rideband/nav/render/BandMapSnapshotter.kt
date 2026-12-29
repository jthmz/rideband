package com.rideband.nav.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import com.rideband.nav.model.MapAnchor
import com.rideband.nav.model.OptionalRoute
import com.rideband.nav.protocol.BandProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.Style
import org.maplibre.android.snapshotter.MapSnapshot
import org.maplibre.android.snapshotter.MapSnapshotter
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Offscreen MapLibre snapshotter for Xiaomi Smart Band 11 (212x520).
 *
 * Works immediately in always-on Free-Ride mode with ZERO active route required.
 * When [OptionalRoute] is provided, cleanly injects a GeoJSON polyline overlay.
 * Falls back to a geographically accurate vector-grid canvas renderer if offline or
 * headless so the Band always receives a crisp valid map frame.
 */
class BandMapSnapshotter(private val context: Context) {

    companion object {
        const val STYLE_DARK_URL = "https://tiles.openfreemap.org/styles/fiord"
        const val STYLE_LIGHT_URL = "https://tiles.openfreemap.org/styles/liberty"

        private const val ROUTE_SOURCE_ID = "rideband-optional-route-src"
        private const val ROUTE_CASING_LAYER_ID = "rideband-optional-route-casing"
        private const val ROUTE_LINE_LAYER_ID = "rideband-optional-route-line"

        private const val SNAPSHOT_TIMEOUT_MS = 12_000L
        private const val HEADING_UP_RIDER_Y = 340
        private const val NORTH_UP_RIDER_Y = 260
        private const val CENTER_X = 106
    }

    data class SnapshotOutput(
        val bitmap: Bitmap,
        val pngBytes: ByteArray,
        val anchor: MapAnchor,
        val encodeMs: Long,
        val usedFallback: Boolean
    )

    @Volatile
    private var activeSnapshotter: MapSnapshotter? = null

    suspend fun captureFrame(
        lat: Double,
        lon: Double,
        headingDeg: Float,
        zoom: Int,
        headingUp: Boolean,
        darkStyle: Boolean,
        optionalRoute: OptionalRoute?,
        width: Int = BandProtocol.BAND_WIDTH,
        height: Int = BandProtocol.BAND_HEIGHT
    ): SnapshotOutput {
        val clampedZoom = zoom.coerceIn(BandProtocol.MIN_ZOOM, BandProtocol.MAX_ZOOM)
        val bearing = if (headingUp) BandProtocol.normalizeDegrees(headingDeg.toDouble()) else 0.0
        val rx = width / 2
        val ry = if (headingUp) HEADING_UP_RIDER_Y else NORTH_UP_RIDER_Y

        // MapLibre GL uses 512px world tile size at zoom 0 (pixelRatio = 1.0)
        val estMpp = estimateMapLibreMpp(lat, clampedZoom)
        val (targetLat, targetLon) = if (headingUp) {
            val forwardPixels = (ry - height / 2).toDouble()
            offsetForwardMeters(lat, lon, bearing, forwardPixels * estMpp)
        } else {
            Pair(lat, lon)
        }

        val mapLibreAttempt = withTimeoutOrNull(SNAPSHOT_TIMEOUT_MS) {
            renderWithMapLibre(
                targetLat = targetLat,
                targetLon = targetLon,
                bearing = bearing,
                zoom = clampedZoom,
                rx = rx,
                ry = ry,
                headingUp = headingUp,
                darkStyle = darkStyle,
                optionalRoute = optionalRoute,
                estMpp = estMpp,
                width = width,
                height = height
            )
        }

        val (bitmap, anchor, usedFallback) = if (mapLibreAttempt != null) {
            Triple(mapLibreAttempt.first, mapLibreAttempt.second, false)
        } else {
            val fallbackAnchor = MapAnchor(
                lat = targetLat,
                lon = targetLon,
                mpp = estMpp,
                bearing = bearing,
                rx = rx,
                ry = ry,
                zoom = clampedZoom,
                hu = headingUp
            )
            val fallbackBitmap = renderFallbackMapBitmap(
                anchor = fallbackAnchor,
                darkStyle = darkStyle,
                optionalRoute = optionalRoute,
                width = width,
                height = height
            )
            Triple(fallbackBitmap, fallbackAnchor, true)
        }

        val encodeStart = System.currentTimeMillis()
        val pngBytes = withContext(Dispatchers.Default) {
            PalettePngEncoder.encode(bitmap, maxColors = 32)
        }
        val encodeMs = (System.currentTimeMillis() - encodeStart).coerceAtLeast(1L)

        return SnapshotOutput(
            bitmap = bitmap,
            pngBytes = pngBytes,
            anchor = anchor,
            encodeMs = encodeMs,
            usedFallback = usedFallback
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    fun cancelActive() {
        val current = activeSnapshotter
        activeSnapshotter = null
        if (current != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                try {
                    current.cancel()
                } catch (_: Throwable) {
                }
            } else {
                mainHandler.post {
                    try {
                        current.cancel()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private suspend fun renderWithMapLibre(
        targetLat: Double,
        targetLon: Double,
        bearing: Double,
        zoom: Int,
        rx: Int,
        ry: Int,
        headingUp: Boolean,
        darkStyle: Boolean,
        optionalRoute: OptionalRoute?,
        estMpp: Double,
        width: Int,
        height: Int
    ): Pair<Bitmap, MapAnchor>? = withContext(Dispatchers.Main) {
        try {
            MapLibre.getInstance(context.applicationContext)
        } catch (_: Throwable) {
            return@withContext null
        }

        val styleUrl = if (darkStyle) STYLE_DARK_URL else STYLE_LIGHT_URL
        val styleBuilder = Style.Builder().fromUri(styleUrl)

        // Optional route overlay: completely skipped when optionalRoute == null
        if (optionalRoute != null && optionalRoute.points.size >= 2) {
            val geoJson = buildRouteGeoJson(optionalRoute)
            styleBuilder
                .withSource(GeoJsonSource(ROUTE_SOURCE_ID, geoJson))
                .withLayer(
                    LineLayer(ROUTE_CASING_LAYER_ID, ROUTE_SOURCE_ID).withProperties(
                        PropertyFactory.lineColor(if (darkStyle) "#09131E" else "#102030"),
                        PropertyFactory.lineWidth(7.0f),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                    )
                )
                .withLayer(
                    LineLayer(ROUTE_LINE_LAYER_ID, ROUTE_SOURCE_ID).withProperties(
                        PropertyFactory.lineColor(if (darkStyle) "#00E5FF" else "#0077FF"),
                        PropertyFactory.lineWidth(4.0f),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                    )
                )
        }

        val cameraPosition = CameraPosition.Builder()
            .target(LatLng(targetLat, targetLon))
            .zoom(zoom.toDouble())
            .bearing(bearing)
            .tilt(0.0)
            .build()

        val options = MapSnapshotter.Options(width, height)
            .withPixelRatio(1.0f)
            .withStyleBuilder(styleBuilder)
            .withCameraPosition(cameraPosition)
            .withLogo(false)

        suspendCancellableCoroutine { cont ->
            try {
                cancelActive()
                val snapshotter = MapSnapshotter(context.applicationContext, options)
                activeSnapshotter = snapshotter

                cont.invokeOnCancellation {
                    mainHandler.post {
                        try {
                            snapshotter.cancel()
                        } catch (_: Throwable) {
                        }
                    }
                    if (activeSnapshotter === snapshotter) activeSnapshotter = null
                }

                snapshotter.start(
                    object : MapSnapshotter.SnapshotReadyCallback {
                        override fun onSnapshotReady(snapshot: MapSnapshot) {
                            if (activeSnapshotter === snapshotter) activeSnapshotter = null
                            if (!cont.isActive) return
                            try {
                                val raw = snapshot.bitmap
                                val copy = raw.copy(Bitmap.Config.ARGB_8888, false)
                                val anchor = computeExactAnchor(
                                    snapshot = snapshot,
                                    fallbackLat = targetLat,
                                    fallbackLon = targetLon,
                                    fallbackMpp = estMpp,
                                    bearing = bearing,
                                    rx = rx,
                                    ry = ry,
                                    zoom = zoom,
                                    headingUp = headingUp,
                                    width = width,
                                    height = height
                                )
                                cont.resume(Pair(copy, anchor))
                            } catch (_: Throwable) {
                                cont.resume(null)
                            }
                        }
                    },
                    object : MapSnapshotter.ErrorHandler {
                        override fun onError(error: String) {
                            if (activeSnapshotter === snapshotter) activeSnapshotter = null
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private fun computeExactAnchor(
        snapshot: MapSnapshot,
        fallbackLat: Double,
        fallbackLon: Double,
        fallbackMpp: Double,
        bearing: Double,
        rx: Int,
        ry: Int,
        zoom: Int,
        headingUp: Boolean,
        width: Int,
        height: Int
    ): MapAnchor {
        return try {
            val cx = width / 2f
            val cy = height / 2f
            val center = snapshot.latLngForPixel(PointF(cx, cy))
            val probe = snapshot.latLngForPixel(PointF(cx + 50f, cy))
            val measuredMpp = haversineMeters(
                center.latitude, center.longitude,
                probe.latitude, probe.longitude
            ) / 50.0
            val mpp = if (measuredMpp.isFinite() && measuredMpp in 0.05..2000.0) {
                measuredMpp
            } else {
                fallbackMpp
            }
            MapAnchor(
                lat = center.latitude,
                lon = center.longitude,
                mpp = mpp,
                bearing = bearing,
                rx = rx,
                ry = ry,
                zoom = zoom,
                hu = headingUp
            )
        } catch (_: Throwable) {
            MapAnchor(
                lat = fallbackLat,
                lon = fallbackLon,
                mpp = fallbackMpp,
                bearing = bearing,
                rx = rx,
                ry = ry,
                zoom = zoom,
                hu = headingUp
            )
        }
    }

    /**
     * Offline/headless fallback tactical map canvas using exact anchor projection.
     */
    private fun renderFallbackMapBitmap(
        anchor: MapAnchor,
        darkStyle: Boolean,
        optionalRoute: OptionalRoute?,
        width: Int,
        height: Int
    ): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val bgColor = if (darkStyle) Color.rgb(14, 22, 33) else Color.rgb(236, 241, 246)
        val blockColor = if (darkStyle) Color.rgb(20, 32, 46) else Color.rgb(220, 228, 236)
        val gridColor = if (darkStyle) Color.rgb(34, 54, 74) else Color.rgb(184, 198, 212)
        val majorRoadColor = if (darkStyle) Color.rgb(58, 92, 122) else Color.rgb(138, 158, 178)
        val accentColor = if (darkStyle) Color.rgb(0, 229, 255) else Color.rgb(0, 119, 255)

        canvas.drawColor(bgColor)

        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = gridColor
            strokeWidth = 1.5f
            style = Paint.Style.STROKE
        }
        val majorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = majorRoadColor
            strokeWidth = 3.0f
            style = Paint.Style.STROKE
        }
        val blockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = blockColor
            style = Paint.Style.FILL
        }

        // Draw world-aligned metric street grid rotated by anchor.bearing so movement feels natural
        val spacingMeters = when {
            anchor.mpp < 1.5 -> 100.0
            anchor.mpp < 4.0 -> 250.0
            else -> 500.0
        }
        val latStep = spacingMeters / 111320.0
        val lonStep = spacingMeters / (111320.0 * cos(anchor.lat * PI / 180.0).coerceAtLeast(0.1))

        val baseLat = kotlin.math.floor(anchor.lat / latStep) * latStep
        val baseLon = kotlin.math.floor(anchor.lon / lonStep) * lonStep

        // Draw subtle urban blocks on alternating grid cells
        for (i in -6..6) {
            for (j in -6..6) {
                if ((i + j) % 2 == 0) continue
                val cLat = baseLat + i * latStep
                val cLon = baseLon + j * lonStep
                val p0 = BandProtocol.projectToBandPixel(anchor, cLat + latStep * 0.15, cLon + lonStep * 0.15, width, height)
                val p1 = BandProtocol.projectToBandPixel(anchor, cLat + latStep * 0.85, cLon + lonStep * 0.15, width, height)
                val p2 = BandProtocol.projectToBandPixel(anchor, cLat + latStep * 0.85, cLon + lonStep * 0.85, width, height)
                val p3 = BandProtocol.projectToBandPixel(anchor, cLat + latStep * 0.15, cLon + lonStep * 0.85, width, height)
                val path = Path().apply {
                    moveTo(p0.px.toFloat(), p0.py.toFloat())
                    lineTo(p1.px.toFloat(), p1.py.toFloat())
                    lineTo(p2.px.toFloat(), p2.py.toFloat())
                    lineTo(p3.px.toFloat(), p3.py.toFloat())
                    close()
                }
                canvas.drawPath(path, blockPaint)
            }
        }

        for (i in -8..8) {
            val lineLat = baseLat + i * latStep
            val a = BandProtocol.projectToBandPixel(anchor, lineLat, baseLon - 8 * lonStep, width, height)
            val b = BandProtocol.projectToBandPixel(anchor, lineLat, baseLon + 8 * lonStep, width, height)
            canvas.drawLine(
                a.px.toFloat(), a.py.toFloat(),
                b.px.toFloat(), b.py.toFloat(),
                if (i % 3 == 0) majorPaint else gridPaint
            )

            val lineLon = baseLon + i * lonStep
            val c = BandProtocol.projectToBandPixel(anchor, baseLat - 8 * latStep, lineLon, width, height)
            val d = BandProtocol.projectToBandPixel(anchor, baseLat + 8 * latStep, lineLon, width, height)
            canvas.drawLine(
                c.px.toFloat(), c.py.toFloat(),
                d.px.toFloat(), d.py.toFloat(),
                if (i % 3 == 0) majorPaint else gridPaint
            )
        }

        // Range ring centered on ideal rider anchor
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (darkStyle) Color.rgb(42, 72, 96) else Color.rgb(160, 178, 198)
            style = Paint.Style.STROKE
            strokeWidth = 1.2f
        }
        canvas.drawCircle(anchor.rx.toFloat(), anchor.ry.toFloat(), 65f, ringPaint)

        // Optional route polyline overlay
        if (optionalRoute != null && optionalRoute.points.size >= 2) {
            val routePath = Path()
            optionalRoute.points.forEachIndexed { idx, pt ->
                val p = BandProtocol.projectToBandPixel(anchor, pt.lat, pt.lon, width, height)
                if (idx == 0) routePath.moveTo(p.px.toFloat(), p.py.toFloat())
                else routePath.lineTo(p.px.toFloat(), p.py.toFloat())
            }
            val casingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (darkStyle) Color.rgb(8, 16, 26) else Color.rgb(16, 32, 48)
                style = Paint.Style.STROKE
                strokeWidth = 7f
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = accentColor
                style = Paint.Style.STROKE
                strokeWidth = 4f
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            canvas.drawPath(routePath, casingPaint)
            canvas.drawPath(routePath, linePaint)
        }

        return bmp
    }

    private fun buildRouteGeoJson(route: OptionalRoute): String {
        val sb = StringBuilder(route.points.size * 28 + 128)
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"properties\":{},\"geometry\":{\"type\":\"LineString\",\"coordinates\":[")
        route.points.forEachIndexed { idx, pt ->
            if (idx > 0) sb.append(',')
            sb.append('[').append(pt.lon).append(',').append(pt.lat).append(']')
        }
        sb.append("]}}]}")
        return sb.toString()
    }

    private fun estimateMapLibreMpp(lat: Double, zoom: Int): Double {
        val latRad = lat * PI / 180.0
        // MapLibre GL 512px world tile at zoom 0 => 40075016.686 / 512 = 78271.51696 m/px
        return (78271.51696 * cos(latRad)).coerceAtLeast(1.0) / 2.0.pow(zoom.toDouble())
    }

    private fun offsetForwardMeters(
        lat: Double,
        lon: Double,
        bearingDeg: Double,
        distanceMeters: Double
    ): Pair<Double, Double> {
        val rad = bearingDeg * PI / 180.0
        val dNorth = distanceMeters * cos(rad)
        val dEast = distanceMeters * sin(rad)
        val newLat = lat + (dNorth / 111320.0)
        val newLon = lon + (dEast / (111320.0 * cos(lat * PI / 180.0).coerceAtLeast(1e-5)))
        return Pair(newLat, newLon)
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return 2.0 * r * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
    }
}
