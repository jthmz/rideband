package com.rideband.nav.transport

import com.rideband.nav.model.ConnectionStatus
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Unified transport abstraction for communicating RideBand v1 JSON envelopes
 * between the Android companion app and Xiaomi Smart Band 11 (or local simulator).
 */
interface BandTransport {
    val name: String
    val status: StateFlow<ConnectionStatus>
    val statusMessage: StateFlow<String>
    val incomingMessages: SharedFlow<String>
    val logs: SharedFlow<String>

    suspend fun connect()
    suspend fun disconnect()
    suspend fun sendJson(json: String): Boolean

    suspend fun launchApp() {}

    suspend fun sideloadRpk(
        rpkBytes: ByteArray,
        appId: String = "com.rideband.nav"
    ): Result<Unit> = Result.failure(
        UnsupportedOperationException("RPK sideloading requires Xiaomi Direct SPP or BLE transport")
    )
}
