package com.rideband.nav.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.rideband.nav.MainActivity
import com.rideband.nav.R
import com.rideband.nav.model.BandCredentials
import com.rideband.nav.model.ConnectionStatus
import com.rideband.nav.model.MapAnchor
import com.rideband.nav.model.OptionalRoute
import com.rideband.nav.model.RideUiState
import com.rideband.nav.model.TransportBackend
import com.rideband.nav.protocol.BandProtocol
import com.rideband.nav.render.BandMapSnapshotter
import com.rideband.nav.transport.BandTransport
import com.rideband.nav.transport.InterconnectTransport
import com.rideband.nav.transport.SimulatorTransport
import com.rideband.nav.transport.XiaomiDirectTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Always-on foreground service managing GPS location, compass heading, offscreen MapLibre
 * snapshots, RideBand v1 1.5 Hz POS streaming, coverage/heading map refresh triggers,
 * missing-chunk retransmission on MAP_ACK, Band CMD handling, and Band transport lifecycle.
 */
class RideMapForegroundService : Service(), SensorEventListener {

    private data class PendingFrame(
        val frameId: Int,
        val anchor: MapAnchor,
        val totalBytes: Int,
        val chunks: List<ByteArray>,
        val crc32: Long,
        val sentAtMs: Long,
        var retries: Int = 0
    )

    private var fusedLocationClient: FusedLocationProviderClient? = null
    private var locationCallback: LocationCallback? = null
    private var sensorManager: SensorManager? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private var filteredCompassDeg: Float? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureEngineInitialized(applicationContext)
        activeService = this
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureEngineInitialized(applicationContext)
        when (intent?.action) {
            ACTION_STOP_RIDE -> {
                stopRideInternal()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START_RIDE, null -> {
                promoteToForeground()
                startRideInternal()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopSensorsAndLocation()
        releaseWakeLock()
        if (activeService === this) {
            activeService = null
        }
        super.onDestroy()
    }

    private fun promoteToForeground() {
        val notification = buildNotification(_state.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var fgsType = 0
            if (hasLocationPermission()) {
                fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            if (hasBluetoothPermission()) {
                fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            if (fgsType != 0) {
                try {
                    startForeground(NOTIFICATION_ID, notification, fgsType)
                } catch (_: SecurityException) {
                    startForeground(NOTIFICATION_ID, notification)
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startRideInternal() {
        acquireWakeLock()
        _state.update { it.copy(rideActive = true) }
        appendLog("Always-on Free-Ride streaming started")
        startLocationUpdates()
        startCompassSensor()
        ensurePosLoopRunning()
        triggerMapRefresh(BandProtocol.RefreshReason.FORCED)
        refreshNotification()
    }

    private fun stopRideInternal() {
        _state.update { it.copy(rideActive = false) }
        appendLog("Ride streaming stopped")
        stopSensorsAndLocation()
        releaseWakeLock()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (!hasLocationPermission()) {
            appendLog("Location permission not granted; using last/simulated GPS coordinates")
            return
        }
        val client = fusedLocationClient ?: LocationServices.getFusedLocationProviderClient(this).also {
            fusedLocationClient = it
        }
        val callback = locationCallback ?: object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                onGpsLocation(loc)
            }
        }.also { locationCallback = it }

        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(500L)
            .setWaitForAccurateLocation(false)
            .build()

        try {
            client.requestLocationUpdates(request, callback, Looper.getMainLooper())
            client.lastLocation.addOnSuccessListener { last ->
                if (last != null) onGpsLocation(last)
            }
        } catch (e: SecurityException) {
            appendLog("Location request blocked: ${e.message}")
        }
    }

    private fun onGpsLocation(location: Location) {
        // Don't clobber active simulated playback
        if (System.currentTimeMillis() - lastSimulatedPositionMs < SIMULATED_OVERRIDE_WINDOW_MS) {
            return
        }
        val speedKmh = if (location.hasSpeed()) {
            (location.speed * 3.6f).coerceAtLeast(0f)
        } else {
            0f
        }
        val current = _state.value
        val heading = when {
            speedKmh >= 5.0f && location.hasBearing() -> location.bearing
            filteredCompassDeg != null -> filteredCompassDeg!!
            location.hasBearing() -> location.bearing
            else -> current.headingDeg
        }
        val normalizedHeading = BandProtocol.normalizeDegrees(heading.toDouble()).toFloat()

        _state.update {
            it.copy(
                latitude = location.latitude,
                longitude = location.longitude,
                headingDeg = normalizedHeading,
                speedKmh = speedKmh,
                gpsAccuracyM = if (location.hasAccuracy()) location.accuracy else it.gpsAccuracyM
            )
        }
    }

    private fun startCompassSensor() {
        val sm = sensorManager ?: (getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.also {
            sensorManager = it
        } ?: return

        val sensor = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sm.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
            ?: return

        sm.unregisterListener(this)
        sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
    }

    private fun stopSensorsAndLocation() {
        val callback = locationCallback
        if (callback != null) {
            try {
                fusedLocationClient?.removeLocationUpdates(callback)
            } catch (_: Exception) {
            }
        }
        try {
            sensorManager?.unregisterListener(this)
        } catch (_: Exception) {
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR &&
            event.sensor.type != Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR
        ) {
            return
        }
        if (System.currentTimeMillis() - lastSimulatedPositionMs < SIMULATED_OVERRIDE_WINDOW_MS) {
            return
        }
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        SensorManager.getOrientation(rotationMatrix, orientationAngles)
        val rawAzimuth = BandProtocol.normalizeDegrees(Math.toDegrees(orientationAngles[0].toDouble())).toFloat()

        val prev = filteredCompassDeg
        val smoothed = if (prev == null) {
            rawAzimuth
        } else {
            val delta = BandProtocol.shortestAngleDeltaDeg(rawAzimuth.toDouble(), prev.toDouble())
            BandProtocol.normalizeDegrees(prev + delta * 0.22).toFloat()
        }
        filteredCompassDeg = smoothed

        val current = _state.value
        // Use compass heading at low speed; at riding speed GPS course bearing is cleaner
        if (current.speedKmh < 5.0f && abs(BandProtocol.shortestAngleDeltaDeg(smoothed.toDouble(), current.headingDeg.toDouble())) >= 1.0) {
            _state.update { it.copy(headingDeg = smoothed) }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val existing = nm.getNotificationChannel(NOTIFICATION_CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = getString(R.string.notif_channel_desc)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(ui: RideUiState): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, RideMapForegroundService::class.java).apply {
            action = ACTION_STOP_RIDE
        }
        val pendingStop = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val statusLine = "${ui.connectionStatus.name} · Z${ui.zoom} · ${
            if (ui.headingUp) "Heading-Up" else "North-Up"
        } · ${String.format(Locale.US, "%.0f km/h", ui.speedKmh)}"

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_ride)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(statusLine)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingOpen)
            .addAction(0, "Stop Ride", pendingStop)
            .build()
    }

    private fun refreshNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(_state.value))
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RideBand::LiveMapStream").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L) // 6h safety ceiling
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun hasBluetoothPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    // =========================================================================
    // Companion API Contract & Process-Wide Protocol Engine
    // =========================================================================

    companion object {
        private const val ACTION_START_RIDE = "com.rideband.nav.action.START_RIDE"
        private const val ACTION_STOP_RIDE = "com.rideband.nav.action.STOP_RIDE"
        private const val NOTIFICATION_CHANNEL_ID = "rideband_live_map"
        private const val NOTIFICATION_ID = 1101
        private const val POS_INTERVAL_MS = 650L // ~1.5 Hz smooth rider tracking
        private const val MAX_LOG_LINES = 120
        private const val MAX_FRAME_RETRIES = 3
        private const val SIMULATED_OVERRIDE_WINDOW_MS = 8_000L

        private val _state = MutableStateFlow(RideUiState())
        val state: StateFlow<RideUiState> = _state.asStateFlow()

        private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val seqCounter = AtomicInteger(0)
        private val frameIdCounter = AtomicInteger(0)
        private val renderMutex = Mutex()
        private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

        @Volatile private var activeService: RideMapForegroundService? = null
        @Volatile private var appContext: Context? = null
        @Volatile private var snapshotter: BandMapSnapshotter? = null
        @Volatile private var activeTransport: BandTransport? = null
        @Volatile private var transportCollectorJob: Job? = null
        @Volatile private var posLoopJob: Job? = null
        @Volatile private var pendingFrame: PendingFrame? = null
        @Volatile private var lastRefreshAtMs: Long = 0L
        @Volatile private var pendingRefreshQueued: Boolean = false
        @Volatile private var lastSimulatedPositionMs: Long = 0L

        private fun ensureEngineInitialized(context: Context) {
            if (appContext == null) {
                appContext = context.applicationContext
            }
            if (snapshotter == null) {
                snapshotter = BandMapSnapshotter(context.applicationContext)
            }
        }

        // ---- Required Companion API Methods ----

        fun startRide(context: Context) {
            ensureEngineInitialized(context)
            _state.update { it.copy(rideActive = true) }
            val intent = Intent(context.applicationContext, RideMapForegroundService::class.java).apply {
                action = ACTION_START_RIDE
            }
            ContextCompat.startForegroundService(context.applicationContext, intent)
            ensurePosLoopRunning()
        }

        fun stopRide(context: Context) {
            ensureEngineInitialized(context)
            _state.update { it.copy(rideActive = false) }
            val intent = Intent(context.applicationContext, RideMapForegroundService::class.java).apply {
                action = ACTION_STOP_RIDE
            }
            try {
                context.applicationContext.startService(intent)
            } catch (_: Exception) {
                activeService?.stopSelf()
            }
        }

        fun setZoom(zoom: Int) {
            val clamped = zoom.coerceIn(BandProtocol.MIN_ZOOM, BandProtocol.MAX_ZOOM)
            if (_state.value.zoom == clamped) return
            _state.update { it.copy(zoom = clamped) }
            appendLog("Zoom set to Z$clamped")
            triggerMapRefresh(BandProtocol.RefreshReason.ZOOM_CHANGED)
        }

        fun toggleHeadingUp() {
            val next = !_state.value.headingUp
            _state.update { it.copy(headingUp = next) }
            appendLog("Orientation: ${if (next) "Heading-Up" else "North-Up"}")
            triggerMapRefresh(BandProtocol.RefreshReason.ORIENTATION_CHANGED)
        }

        fun toggleKeepScreenOn() {
            val next = !_state.value.keepBandScreenOn
            _state.update { it.copy(keepBandScreenOn = next) }
            appendLog("Keep Band Screen On: $next")
            // Inform Band via fresh HELLO / state sync if connected
            engineScope.launch {
                val transport = activeTransport ?: return@launch
                if (_state.value.connectionStatus == ConnectionStatus.CONNECTED) {
                    val cmd = BandProtocol.envelope(
                        BandProtocol.TYPE_CMD,
                        nextSeq(),
                        kotlinx.serialization.json.buildJsonObject {
                            put("cmd", kotlinx.serialization.json.JsonPrimitive(BandProtocol.CMD_TOGGLE_KEEP_ON))
                            put("keepOn", kotlinx.serialization.json.JsonPrimitive(next))
                        }
                    )
                    transport.sendJson(cmd)
                }
            }
        }

        fun toggleDarkMapStyle() {
            val next = !_state.value.darkMapStyle
            _state.update { it.copy(darkMapStyle = next) }
            appendLog("Map style: ${if (next) "OpenFreeMap Dark (Fiord)" else "OpenFreeMap Light (Liberty)"}")
            triggerMapRefresh(BandProtocol.RefreshReason.FORCED)
        }

        fun forceRefreshMap() {
            triggerMapRefresh(BandProtocol.RefreshReason.FORCED)
        }

        fun setOptionalRoute(route: OptionalRoute?) {
            _state.update {
                it.copy(
                    optionalRoute = route,
                    currentRoad = route?.name ?: "Free Ride"
                )
            }
            appendLog(
                if (route != null) "Optional route overlay enabled: ${route.name} (${route.points.size} pts)"
                else "Optional route cleared (Free-Ride mode)"
            )
            triggerMapRefresh(BandProtocol.RefreshReason.FORCED)
        }

        fun selectBackend(backend: TransportBackend) {
            if (_state.value.backend == backend) return
            _state.update { it.copy(backend = backend) }
            appendLog("Transport backend selected: $backend")
            if (_state.value.connectionStatus != ConnectionStatus.DISCONNECTED) {
                disconnectBand()
            }
        }

        fun updateCredentials(credentials: BandCredentials) {
            _state.update { it.copy(credentials = credentials) }
            appendLog("Updated Band credentials (${credentials.mac.ifBlank { "no MAC" }})")
        }

        fun updateSimulatorUrl(url: String) {
            _state.update { it.copy(simulatorUrl = url.trim()) }
            appendLog("Simulator URL set to ${url.trim()}")
        }

        fun parseMiFitnessLogText(text: String): BandCredentials? {
            val parsed = XiaomiDirectTransport.parseMiFitnessLog(text) ?: return null
            val existing = _state.value.credentials
            val parsedHasFullMac = BluetoothAdapter.checkBluetoothAddress(parsed.mac)
            val existingHasFullMac = BluetoothAdapter.checkBluetoothAddress(existing.mac)
            val resolvedMac = when {
                parsedHasFullMac -> parsed.mac
                existingHasFullMac -> existing.mac
                else -> parsed.mac
            }
            val resolvedKey = parsed.encryptKeyHex.ifBlank { existing.encryptKeyHex }
            val resolvedName = parsed.deviceName.ifBlank { existing.deviceName }
            return BandCredentials(
                mac = resolvedMac,
                encryptKeyHex = resolvedKey,
                deviceName = resolvedName
            )
        }

        fun autoDetectBondedBand(context: Context): BandCredentials? {
            ensureEngineInitialized(context)
            val detected = XiaomiDirectTransport.findBondedXiaomiBand(context)
            if (detected == null) {
                appendLog("Auto-detect: no paired Xiaomi Band found in bonded Bluetooth devices")
                return null
            }
            val existingKey = _state.value.credentials.encryptKeyHex
            val merged = detected.copy(encryptKeyHex = existingKey)
            _state.update { it.copy(credentials = merged) }
            appendLog("Auto-detected bonded Band: ${merged.deviceName} (${merged.mac})")
            return merged
        }

        fun launchBandApp() {
            engineScope.launch {
                val transport = activeTransport
                if (transport == null || _state.value.connectionStatus != ConnectionStatus.CONNECTED) {
                    appendLog("Launch skipped: Band is not connected")
                    return@launch
                }
                appendLog("Launching RideBand QuickApp on Band...")
                transport.launchApp()
            }
        }

        fun connectBand(context: Context) {
            ensureEngineInitialized(context)
            engineScope.launch {
                disconnectInternal()
                val current = _state.value
                val transport = createTransport(context.applicationContext, current.backend)
                activeTransport = transport
                attachTransportCollectors(transport)
                ensurePosLoopRunning()
                transport.connect()
            }
        }

        fun disconnectBand() {
            engineScope.launch {
                disconnectInternal()
            }
        }

        fun sideloadRpk(context: Context, rpkBytes: ByteArray) {
            ensureEngineInitialized(context)
            engineScope.launch {
                val transport = activeTransport
                if (transport == null || _state.value.connectionStatus != ConnectionStatus.CONNECTED) {
                    appendLog("Sideload skipped: connect via Xiaomi Direct SPP or BLE first")
                    return@launch
                }
                appendLog("Starting .rpk sideload (${rpkBytes.size} bytes)...")
                val result = transport.sideloadRpk(rpkBytes)
                result.onSuccess {
                    appendLog("RPK sideload succeeded!")
                }.onFailure { err ->
                    appendLog("RPK sideload failed: ${err.message}")
                }
            }
        }

        fun updateSimulatedPosition(lat: Double, lon: Double, headingDeg: Float, speedKmh: Float) {
            lastSimulatedPositionMs = System.currentTimeMillis()
            val normalizedHeading = BandProtocol.normalizeDegrees(headingDeg.toDouble()).toFloat()
            _state.update {
                it.copy(
                    latitude = lat,
                    longitude = lon,
                    headingDeg = normalizedHeading,
                    speedKmh = speedKmh.coerceAtLeast(0f),
                    gpsAccuracyM = 3.0f
                )
            }
            val current = _state.value
            val trigger = BandProtocol.evaluateRefreshTrigger(
                anchor = current.lastAnchor,
                lat = lat,
                lon = lon,
                headingDeg = normalizedHeading,
                headingUp = current.headingUp,
                zoom = current.zoom,
                lastRefreshAtMs = lastRefreshAtMs
            )
            if (trigger != null) {
                triggerMapRefresh(trigger)
            }
        }

        // ---- Internal Protocol & Streaming Engine ----

        private fun createTransport(context: Context, backend: TransportBackend): BandTransport {
            return when (backend) {
                TransportBackend.XIAOMI_DIRECT_SPP -> XiaomiDirectTransport(
                    context = context,
                    mode = XiaomiDirectTransport.Mode.SPP_CLASSIC,
                    credentialsProvider = { _state.value.credentials }
                )

                TransportBackend.XIAOMI_DIRECT_BLE -> XiaomiDirectTransport(
                    context = context,
                    mode = XiaomiDirectTransport.Mode.BLE_GATT,
                    credentialsProvider = { _state.value.credentials }
                )

                TransportBackend.INTERCONNECT_SDK -> InterconnectTransport(context)

                TransportBackend.SIMULATOR_WS -> SimulatorTransport(
                    urlProvider = { _state.value.simulatorUrl }
                )
            }
        }

        private suspend fun disconnectInternal() {
            transportCollectorJob?.cancel()
            transportCollectorJob = null
            val existing = activeTransport
            activeTransport = null
            pendingFrame = null
            existing?.disconnect()
            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.DISCONNECTED,
                    connectionMessage = "Disconnected"
                )
            }
        }

        private fun attachTransportCollectors(transport: BandTransport) {
            transportCollectorJob?.cancel()
            transportCollectorJob = engineScope.launch {
                launch {
                    transport.status.collect { status ->
                        val prev = _state.value.connectionStatus
                        _state.update { it.copy(connectionStatus = status) }
                        activeService?.refreshNotification()
                        if (status == ConnectionStatus.CONNECTED && prev != ConnectionStatus.CONNECTED) {
                            onTransportConnected(transport)
                        }
                    }
                }
                launch {
                    transport.statusMessage.collect { msg ->
                        _state.update { it.copy(connectionMessage = msg) }
                    }
                }
                launch {
                    transport.logs.collect { entry ->
                        appendLog(entry)
                    }
                }
                launch {
                    transport.incomingMessages.collect { rawJson ->
                        handleIncomingJson(transport, rawJson)
                    }
                }
            }
        }

        private suspend fun onTransportConnected(transport: BandTransport) {
            val helloJson = BandProtocol.encodeHello(nextSeq())
            transport.sendJson(helloJson)
            appendLog("TX HELLO -> ${transport.name}")
            // Push an immediate map snapshot so Band renders right away with zero route needed
            triggerMapRefresh(BandProtocol.RefreshReason.INITIAL)
        }

        private fun ensurePosLoopRunning() {
            if (posLoopJob?.isActive == true) return
            posLoopJob = engineScope.launch {
                while (isActive) {
                    val ui = _state.value
                    val transport = activeTransport
                    if (transport != null && ui.connectionStatus == ConnectionStatus.CONNECTED) {
                        val posJson = BandProtocol.encodePos(
                            seq = nextSeq(),
                            lat = ui.latitude,
                            lon = ui.longitude,
                            headingDeg = ui.headingDeg,
                            speedKmh = ui.speedKmh,
                            accuracyM = ui.gpsAccuracyM,
                            road = ui.currentRoad,
                            optionalRoute = ui.optionalRoute
                        )
                        transport.sendJson(posJson)

                        val reason = BandProtocol.evaluateRefreshTrigger(
                            anchor = ui.lastAnchor,
                            lat = ui.latitude,
                            lon = ui.longitude,
                            headingDeg = ui.headingDeg,
                            headingUp = ui.headingUp,
                            zoom = ui.zoom,
                            lastRefreshAtMs = lastRefreshAtMs
                        )
                        if (reason != null) {
                            triggerMapRefresh(reason)
                        }
                    }
                    activeService?.refreshNotification()
                    delay(POS_INTERVAL_MS)
                }
            }
        }

        private fun triggerMapRefresh(reason: BandProtocol.RefreshReason) {
            if (snapshotter == null) return
            if (renderMutex.isLocked) {
                pendingRefreshQueued = true
                return
            }
            engineScope.launch {
                renderAndPushMapFrame(reason)
                while (pendingRefreshQueued) {
                    pendingRefreshQueued = false
                    renderAndPushMapFrame(BandProtocol.RefreshReason.FORCED)
                }
            }
        }

        private suspend fun renderAndPushMapFrame(reason: BandProtocol.RefreshReason) = renderMutex.withLock {
            val snap = snapshotter ?: return@withLock
            val ui = _state.value
            val startAt = System.currentTimeMillis()
            lastRefreshAtMs = startAt

            val output = snap.captureFrame(
                lat = ui.latitude,
                lon = ui.longitude,
                headingDeg = ui.headingDeg,
                zoom = ui.zoom,
                headingUp = ui.headingUp,
                darkStyle = ui.darkMapStyle,
                optionalRoute = ui.optionalRoute
            )

            val fid = frameIdCounter.incrementAndGet()
            val chunks = BandProtocol.splitChunks(output.pngBytes, BandProtocol.DEFAULT_MAX_CHUNK)
            val crc = BandProtocol.crc32Unsigned(output.pngBytes)

            _state.update {
                it.copy(
                    lastAnchor = output.anchor,
                    frameStats = it.frameStats.copy(
                        frameId = fid,
                        bytes = output.pngBytes.size,
                        chunks = chunks.size,
                        encodeMs = output.encodeMs,
                        previewBitmap = output.bitmap
                    )
                )
            }

            appendLog(
                "Rendered fid=$fid (${reason.name}) ${output.pngBytes.size}B " +
                    "(${chunks.size} chunks, ${output.encodeMs}ms" +
                    if (output.usedFallback) ", fallback)" else ")"
            )

            val transport = activeTransport ?: return@withLock
            if (_state.value.connectionStatus != ConnectionStatus.CONNECTED) return@withLock

            val txStart = System.currentTimeMillis()
            val frame = PendingFrame(
                frameId = fid,
                anchor = output.anchor,
                totalBytes = output.pngBytes.size,
                chunks = chunks,
                crc32 = crc,
                sentAtMs = txStart
            )
            pendingFrame = frame

            sendFullFrame(transport, frame)
            val transferMs = (System.currentTimeMillis() - txStart).coerceAtLeast(1L)
            _state.update {
                it.copy(frameStats = it.frameStats.copy(transferMs = transferMs))
            }
            appendLog("TX MAP fid=$fid (${frame.totalBytes}B, ${chunks.size} chunks in ${transferMs}ms)")
        }

        private suspend fun sendFullFrame(transport: BandTransport, frame: PendingFrame) {
            val pacingMs = if (_state.value.backend == TransportBackend.SIMULATOR_WS) 0L else 12L
            transport.sendJson(
                BandProtocol.encodeMapBegin(
                    seq = nextSeq(),
                    frameId = frame.frameId,
                    totalBytes = frame.totalBytes,
                    totalChunks = frame.chunks.size,
                    anchor = frame.anchor
                )
            )
            frame.chunks.forEachIndexed { idx, bytes ->
                if (pacingMs > 0L) delay(pacingMs)
                transport.sendJson(
                    BandProtocol.encodeMapChunk(
                        seq = nextSeq(),
                        frameId = frame.frameId,
                        index = idx,
                        totalChunks = frame.chunks.size,
                        chunkBytes = bytes
                    )
                )
            }
            if (pacingMs > 0L) delay(pacingMs)
            transport.sendJson(
                BandProtocol.encodeMapEnd(
                    seq = nextSeq(),
                    frameId = frame.frameId,
                    crc32Unsigned = frame.crc32
                )
            )
        }

        private suspend fun handleIncomingJson(transport: BandTransport, rawJson: String) {
            when (val msg = BandProtocol.decode(rawJson)) {
                is BandProtocol.IncomingMessage.HelloAck -> {
                    appendLog("RX HELLO_ACK model=${msg.model} ${msg.width}x${msg.height} keepOn=${msg.keepOn}")
                    _state.update {
                        it.copy(
                            keepBandScreenOn = msg.keepOn,
                            zoom = msg.zoom.coerceIn(BandProtocol.MIN_ZOOM, BandProtocol.MAX_ZOOM),
                            headingUp = msg.headingUp
                        )
                    }
                    if (_state.value.lastAnchor == null) {
                        triggerMapRefresh(BandProtocol.RefreshReason.INITIAL)
                    }
                }

                is BandProtocol.IncomingMessage.MapAck -> {
                    handleMapAck(transport, msg)
                }

                is BandProtocol.IncomingMessage.Command -> {
                    appendLog("RX CMD: ${msg.cmd}")
                    when (msg.cmd) {
                        BandProtocol.CMD_ZOOM_IN -> setZoom(_state.value.zoom + 1)
                        BandProtocol.CMD_ZOOM_OUT -> setZoom(_state.value.zoom - 1)
                        BandProtocol.CMD_TOGGLE_HEADING -> toggleHeadingUp()
                        BandProtocol.CMD_TOGGLE_KEEP_ON -> {
                            _state.update { it.copy(keepBandScreenOn = !it.keepBandScreenOn) }
                        }
                        BandProtocol.CMD_REFRESH_MAP -> forceRefreshMap()
                    }
                }

                is BandProtocol.IncomingMessage.Ping -> {
                    transport.sendJson(BandProtocol.encodePong(nextSeq(), msg.nonce))
                }

                is BandProtocol.IncomingMessage.Pong -> {
                    appendLog("RX PONG nonce=${msg.nonce}")
                }

                is BandProtocol.IncomingMessage.Unknown -> {
                    appendLog("RX ${msg.type}")
                }

                null -> {
                    appendLog("RX unparsed message (${rawJson.take(48)})")
                }
            }
        }

        private suspend fun handleMapAck(
            transport: BandTransport,
            ack: BandProtocol.IncomingMessage.MapAck
        ) {
            val current = pendingFrame
            if (ack.ok) {
                val now = System.currentTimeMillis()
                val rtt = if (current != null && current.frameId == ack.frameId) {
                    (now - current.sentAtMs).coerceAtLeast(1L)
                } else {
                    _state.value.frameStats.transferMs
                }
                _state.update {
                    it.copy(
                        frameStats = it.frameStats.copy(
                            lastAckAtMs = now,
                            transferMs = rtt
                        )
                    )
                }
                appendLog("RX MAP_ACK fid=${ack.frameId} OK (${rtt}ms)")
                if (current?.frameId == ack.frameId) {
                    pendingFrame = null
                }
                return
            }

            if (current == null || current.frameId != ack.frameId) {
                appendLog("RX MAP_ACK fid=${ack.frameId} failed (${ack.error ?: "missing=${ack.missing}"}), no cached frame")
                return
            }

            if (current.retries >= MAX_FRAME_RETRIES) {
                appendLog("MAP_ACK fid=${ack.frameId} exceeded $MAX_FRAME_RETRIES retries; dropping")
                pendingFrame = null
                return
            }
            current.retries++

            val pacingMs = if (_state.value.backend == TransportBackend.SIMULATOR_WS) 0L else 12L
            if (ack.missing.isNotEmpty()) {
                appendLog("Retransmitting missing chunks ${ack.missing} for fid=${ack.frameId} (attempt ${current.retries})")
                for (missingIdx in ack.missing) {
                    if (missingIdx in current.chunks.indices) {
                        if (pacingMs > 0L) delay(pacingMs)
                        transport.sendJson(
                            BandProtocol.encodeMapChunk(
                                seq = nextSeq(),
                                frameId = current.frameId,
                                index = missingIdx,
                                totalChunks = current.chunks.size,
                                chunkBytes = current.chunks[missingIdx]
                            )
                        )
                    }
                }
                if (pacingMs > 0L) delay(pacingMs)
                transport.sendJson(
                    BandProtocol.encodeMapEnd(
                        seq = nextSeq(),
                        frameId = current.frameId,
                        crc32Unsigned = current.crc32
                    )
                )
            } else {
                appendLog("MAP_ACK fid=${ack.frameId} err=${ack.error}; resending full frame (attempt ${current.retries})")
                sendFullFrame(transport, current)
            }
        }

        private fun nextSeq(): Int = seqCounter.incrementAndGet()

        private fun appendLog(message: String) {
            val ts = synchronized(timeFormat) { timeFormat.format(Date()) }
            val line = "$ts $message"
            _state.update { ui ->
                val next = (ui.protocolLog + line).takeLast(MAX_LOG_LINES)
                ui.copy(protocolLog = next)
            }
        }
    }
}
