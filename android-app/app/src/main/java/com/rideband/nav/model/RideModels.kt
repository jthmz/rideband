package com.rideband.nav.model

import android.graphics.Bitmap

enum class TransportBackend {
    XIAOMI_DIRECT_SPP,
    XIAOMI_DIRECT_BLE,
    INTERCONNECT_SDK,
    SIMULATOR_WS
}

enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    AUTHENTICATING,
    CONNECTED,
    ERROR
}

data class BandCredentials(
    val mac: String = "",
    val encryptKeyHex: String = "",
    val deviceName: String = "Xiaomi Smart Band 11"
)

data class GeoPoint(
    val lat: Double,
    val lon: Double
)

data class MapAnchor(
    val lat: Double,
    val lon: Double,
    val mpp: Double,
    val bearing: Double,
    val rx: Int,
    val ry: Int,
    val zoom: Int,
    val hu: Boolean
)

data class TurnCue(
    val icon: String,
    val distMeters: Int,
    val text: String
)

data class OptionalRoute(
    val name: String,
    val points: List<GeoPoint>,
    val nextTurn: TurnCue? = null
)

data class BandFrameStats(
    val frameId: Int = 0,
    val bytes: Int = 0,
    val chunks: Int = 0,
    val encodeMs: Long = 0,
    val transferMs: Long = 0,
    val lastAckAtMs: Long = 0,
    val previewBitmap: Bitmap? = null
)

data class RideUiState(
    val rideActive: Boolean = false,
    val keepBandScreenOn: Boolean = true,
    val headingUp: Boolean = true,
    val zoom: Int = 16,
    val darkMapStyle: Boolean = true,
    val latitude: Double = 37.7749,
    val longitude: Double = -122.4194,
    val headingDeg: Float = 0f,
    val speedKmh: Float = 0f,
    val gpsAccuracyM: Float = 0f,
    val currentRoad: String = "Free Ride",
    val optionalRoute: OptionalRoute? = null,
    val backend: TransportBackend = TransportBackend.XIAOMI_DIRECT_SPP,
    val connectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val connectionMessage: String = "Not connected",
    val credentials: BandCredentials = BandCredentials(),
    val simulatorUrl: String = "ws://127.0.0.1:8765/ws",
    val lastAnchor: MapAnchor? = null,
    val frameStats: BandFrameStats = BandFrameStats(),
    val protocolLog: List<String> = emptyList()
)
