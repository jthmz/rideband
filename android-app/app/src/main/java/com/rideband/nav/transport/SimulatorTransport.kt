package com.rideband.nav.transport

import com.rideband.nav.model.ConnectionStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/**
 * OkHttp WebSocket client connecting directly to the RideBand Band 11 desktop simulator
 * (default `ws://127.0.0.1:8765/ws`, usable over USB via `adb reverse tcp:8765 tcp:8765`).
 */
class SimulatorTransport(
    private val urlProvider: () -> String
) : BandTransport {

    override val name: String = "Simulator WebSocket"

    private val _status = MutableStateFlow(ConnectionStatus.DISCONNECTED)
    override val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val _statusMessage = MutableStateFlow("Not connected")
    override val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _incomingMessages = MutableSharedFlow<String>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val incomingMessages: SharedFlow<String> = _incomingMessages.asSharedFlow()

    private val _logs = MutableSharedFlow<String>(
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val logs: SharedFlow<String> = _logs.asSharedFlow()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null

    private fun log(msg: String) {
        _logs.tryEmit("[$name] $msg")
    }

    override suspend fun connect() = withContext(Dispatchers.IO) {
        disconnect()
        val url = urlProvider().trim()
        if (!url.startsWith("ws://") && !url.startsWith("wss://")) {
            _status.value = ConnectionStatus.ERROR
            _statusMessage.value = "Invalid WebSocket URL: $url"
            log("Invalid URL: $url")
            return@withContext
        }

        _status.value = ConnectionStatus.CONNECTING
        _statusMessage.value = "Connecting to $url..."
        log("Opening WebSocket to $url")

        val openResult = CompletableDeferred<Boolean>()

        val request = try {
            Request.Builder().url(url).build()
        } catch (e: Exception) {
            _status.value = ConnectionStatus.ERROR
            _statusMessage.value = "Malformed WebSocket URL: ${e.message}"
            log("Malformed URL: ${e.message}")
            return@withContext
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                webSocket = ws
                _status.value = ConnectionStatus.CONNECTED
                _statusMessage.value = "Connected to Band 11 Simulator ($url)"
                log("WebSocket open (${response.code})")
                if (!openResult.isCompleted) openResult.complete(true)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                _incomingMessages.tryEmit(text)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                log("WebSocket closing ($code $reason)")
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (webSocket === ws) webSocket = null
                _status.value = ConnectionStatus.DISCONNECTED
                _statusMessage.value = "Simulator disconnected ($code)"
                log("WebSocket closed ($code $reason)")
                if (!openResult.isCompleted) openResult.complete(false)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (webSocket === ws) webSocket = null
                val detail = t.message ?: t.javaClass.simpleName
                _status.value = ConnectionStatus.ERROR
                _statusMessage.value = "Simulator error: $detail"
                log("WebSocket failure: $detail")
                if (!openResult.isCompleted) openResult.complete(false)
            }
        }

        webSocket = client.newWebSocket(request, listener)
        val ok = withTimeoutOrNull(8_000L) { openResult.await() } ?: false
        if (!ok && _status.value == ConnectionStatus.CONNECTING) {
            webSocket?.cancel()
            webSocket = null
            _status.value = ConnectionStatus.ERROR
            _statusMessage.value = "Timed out connecting to $url"
            log("Connection timed out")
        }
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        val ws = webSocket
        webSocket = null
        ws?.close(1000, "Client disconnect")
        _status.value = ConnectionStatus.DISCONNECTED
        _statusMessage.value = "Disconnected"
    }

    override suspend fun sendJson(json: String): Boolean {
        val ws = webSocket ?: return false
        if (_status.value != ConnectionStatus.CONNECTED) return false
        return try {
            ws.send(json)
        } catch (e: Exception) {
            log("sendJson failed: ${e.message}")
            false
        }
    }
}
