package com.rideband.nav.protocol

import android.util.Base64
import com.rideband.nav.model.MapAnchor
import com.rideband.nav.model.OptionalRoute
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

object BandProtocol {
    const val VERSION = 1
    const val BAND_WIDTH = 212
    const val BAND_HEIGHT = 520
    const val DEFAULT_MAX_CHUNK = 2400
    const val MIN_ZOOM = 13
    const val MAX_ZOOM = 18

    // Safe inner pixel bounds for rider drift before requesting a fresh map snapshot
    const val SAFE_MIN_X = 44.0
    const val SAFE_MAX_X = 168.0
    const val SAFE_MIN_Y = 120.0
    const val SAFE_MAX_Y = 410.0
    const val HEADING_REFRESH_THRESHOLD_DEG = 22.0
    const val HEADING_REFRESH_MIN_INTERVAL_MS = 2500L

    // Message types
    const val TYPE_HELLO = "HELLO"
    const val TYPE_HELLO_ACK = "HELLO_ACK"
    const val TYPE_MAP_BEGIN = "MAP_BEGIN"
    const val TYPE_MAP_CHUNK = "MAP_CHUNK"
    const val TYPE_MAP_END = "MAP_END"
    const val TYPE_MAP_ACK = "MAP_ACK"
    const val TYPE_POS = "POS"
    const val TYPE_CMD = "CMD"
    const val TYPE_PING = "PING"
    const val TYPE_PONG = "PONG"

    // Band commands
    const val CMD_ZOOM_IN = "zoom_in"
    const val CMD_ZOOM_OUT = "zoom_out"
    const val CMD_TOGGLE_HEADING = "toggle_heading"
    const val CMD_TOGGLE_KEEP_ON = "toggle_keep_on"
    const val CMD_REFRESH_MAP = "refresh_map"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    sealed class IncomingMessage {
        data class HelloAck(
            val ok: Boolean,
            val model: String,
            val width: Int,
            val height: Int,
            val keepOn: Boolean,
            val zoom: Int,
            val headingUp: Boolean
        ) : IncomingMessage()

        data class MapAck(
            val frameId: Int,
            val ok: Boolean,
            val missing: List<Int>,
            val error: String?
        ) : IncomingMessage()

        data class Command(val cmd: String) : IncomingMessage()
        data class Ping(val nonce: Long) : IncomingMessage()
        data class Pong(val nonce: Long) : IncomingMessage()
        data class Unknown(val type: String, val raw: String) : IncomingMessage()
    }

    data class ProjectedPoint(val px: Double, val py: Double)

    enum class RefreshReason {
        INITIAL,
        ZOOM_CHANGED,
        ORIENTATION_CHANGED,
        OUT_OF_SAFE_BOX,
        HEADING_DELTA,
        FORCED
    }

    fun envelope(type: String, seq: Int, payload: JsonObject, ts: Long = System.currentTimeMillis()): String {
        val obj = buildJsonObject {
            put("v", VERSION)
            put("t", type)
            put("seq", seq)
            put("ts", ts)
            put("p", payload)
        }
        return obj.toString()
    }

    fun encodeHello(seq: Int, maxChunk: Int = DEFAULT_MAX_CHUNK, appVersion: String = "1.0.0"): String {
        val payload = buildJsonObject {
            put("role", "phone")
            put("app", "rideband")
            put("ver", appVersion)
            put("maxChunk", maxChunk)
            put(
                "modes",
                buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive("free"))
                    add(kotlinx.serialization.json.JsonPrimitive("route"))
                }
            )
        }
        return envelope(TYPE_HELLO, seq, payload)
    }

    fun encodeMapBegin(
        seq: Int,
        frameId: Int,
        totalBytes: Int,
        totalChunks: Int,
        anchor: MapAnchor,
        width: Int = BAND_WIDTH,
        height: Int = BAND_HEIGHT
    ): String {
        val anchorJson = buildJsonObject {
            put("lat", round6(anchor.lat))
            put("lon", round6(anchor.lon))
            put("mpp", round4(anchor.mpp))
            put("bearing", round1(normalizeDegrees(anchor.bearing)))
            put("rx", anchor.rx)
            put("ry", anchor.ry)
            put("zoom", anchor.zoom)
            put("hu", anchor.hu)
        }
        val payload = buildJsonObject {
            put("fid", frameId)
            put("fmt", "png")
            put("bytes", totalBytes)
            put("chunks", totalChunks)
            put("w", width)
            put("h", height)
            put("anchor", anchorJson)
        }
        return envelope(TYPE_MAP_BEGIN, seq, payload)
    }

    fun encodeMapChunk(
        seq: Int,
        frameId: Int,
        index: Int,
        totalChunks: Int,
        chunkBytes: ByteArray
    ): String {
        val b64 = Base64.encodeToString(chunkBytes, Base64.NO_WRAP)
        val payload = buildJsonObject {
            put("fid", frameId)
            put("i", index)
            put("n", totalChunks)
            put("d", b64)
        }
        return envelope(TYPE_MAP_CHUNK, seq, payload)
    }

    fun encodeMapEnd(seq: Int, frameId: Int, crc32Unsigned: Long): String {
        val payload = buildJsonObject {
            put("fid", frameId)
            put("crc", crc32Unsigned and 0xFFFFFFFFL)
        }
        return envelope(TYPE_MAP_END, seq, payload)
    }

    fun encodePos(
        seq: Int,
        lat: Double,
        lon: Double,
        headingDeg: Float,
        speedKmh: Float,
        accuracyM: Float,
        road: String,
        optionalRoute: OptionalRoute?
    ): String {
        val payload = buildJsonObject {
            put("lat", round6(lat))
            put("lon", round6(lon))
            put("hdg", round1(normalizeDegrees(headingDeg.toDouble())))
            put("spd", round1(speedKmh.toDouble().coerceAtLeast(0.0)))
            put("acc", round1(accuracyM.toDouble().coerceAtLeast(0.0)))
            put("road", road)
            put("mode", if (optionalRoute != null) "route" else "free")
            val turn = optionalRoute?.nextTurn
            if (turn != null) {
                put(
                    "turn",
                    buildJsonObject {
                        put("icon", turn.icon)
                        put("dist", turn.distMeters)
                        put("text", turn.text)
                    }
                )
            } else {
                put("turn", JsonNull)
            }
        }
        return envelope(TYPE_POS, seq, payload)
    }

    fun encodePing(seq: Int, nonce: Long): String {
        val payload = buildJsonObject { put("nonce", nonce) }
        return envelope(TYPE_PING, seq, payload)
    }

    fun encodePong(seq: Int, nonce: Long): String {
        val payload = buildJsonObject { put("nonce", nonce) }
        return envelope(TYPE_PONG, seq, payload)
    }

    fun decode(rawJson: String): IncomingMessage? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return null
        return try {
            val root = json.parseToJsonElement(trimmed).jsonObject
            val type = root["t"]?.jsonPrimitive?.content ?: return null
            val p = root["p"]?.jsonObject ?: buildJsonObject {}
            when (type) {
                TYPE_HELLO_ACK -> IncomingMessage.HelloAck(
                    ok = p["ok"]?.jsonPrimitive?.booleanOrNull ?: true,
                    model = p["model"]?.jsonPrimitive?.content ?: "xiaomi_band_11",
                    width = p["w"]?.jsonPrimitive?.intOrNull ?: BAND_WIDTH,
                    height = p["h"]?.jsonPrimitive?.intOrNull ?: BAND_HEIGHT,
                    keepOn = p["keepOn"]?.jsonPrimitive?.booleanOrNull ?: true,
                    zoom = p["zoom"]?.jsonPrimitive?.intOrNull ?: 16,
                    headingUp = p["hu"]?.jsonPrimitive?.booleanOrNull ?: true
                )

                TYPE_MAP_ACK -> {
                    val missing = p["missing"]?.jsonArray?.mapNotNull {
                        it.jsonPrimitive.intOrNull
                    } ?: emptyList()
                    IncomingMessage.MapAck(
                        frameId = p["fid"]?.jsonPrimitive?.intOrNull ?: -1,
                        ok = p["ok"]?.jsonPrimitive?.booleanOrNull ?: false,
                        missing = missing,
                        error = p["err"]?.jsonPrimitive?.content
                    )
                }

                TYPE_CMD -> IncomingMessage.Command(
                    cmd = p["cmd"]?.jsonPrimitive?.content ?: ""
                )

                TYPE_PING -> IncomingMessage.Ping(
                    nonce = p["nonce"]?.jsonPrimitive?.longOrNull ?: 0L
                )

                TYPE_PONG -> IncomingMessage.Pong(
                    nonce = p["nonce"]?.jsonPrimitive?.longOrNull ?: 0L
                )

                else -> IncomingMessage.Unknown(type = type, raw = trimmed)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun crc32Unsigned(data: ByteArray): Long {
        val crc = CRC32()
        crc.update(data)
        return crc.value and 0xFFFFFFFFL
    }

    fun splitChunks(data: ByteArray, maxChunkSize: Int = DEFAULT_MAX_CHUNK): List<ByteArray> {
        val chunkLen = maxChunkSize.coerceAtLeast(256)
        if (data.isEmpty()) return listOf(ByteArray(0))
        val out = ArrayList<ByteArray>((data.size + chunkLen - 1) / chunkLen)
        var offset = 0
        while (offset < data.size) {
            val end = (offset + chunkLen).coerceAtMost(data.size)
            out.add(data.copyOfRange(offset, end))
            offset = end
        }
        return out
    }

    /**
     * Exact Anchor Projection Math from protocol-v1.md (Geo -> Band Pixel).
     */
    fun projectToBandPixel(
        anchor: MapAnchor,
        lat: Double,
        lon: Double,
        width: Int = BAND_WIDTH,
        height: Int = BAND_HEIGHT
    ): ProjectedPoint {
        val dyNorth = (lat - anchor.lat) * 111320.0
        val dxEast = (lon - anchor.lon) * 111320.0 * cos(anchor.lat * PI / 180.0)
        val theta = anchor.bearing * PI / 180.0
        val xMap = dxEast * cos(theta) - dyNorth * sin(theta)
        val yMap = -(dxEast * sin(theta) + dyNorth * cos(theta))
        val safeMpp = anchor.mpp.coerceAtLeast(0.01)
        val px = (width / 2.0) + (xMap / safeMpp)
        val py = (height / 2.0) + (yMap / safeMpp)
        return ProjectedPoint(px, py)
    }

    fun shortestAngleDeltaDeg(aDeg: Double, bDeg: Double): Double {
        var diff = (aDeg - bDeg) % 360.0
        if (diff > 180.0) diff -= 360.0
        if (diff < -180.0) diff += 360.0
        return diff
    }

    fun normalizeDegrees(deg: Double): Double {
        val m = deg % 360.0
        return if (m < 0.0) m + 360.0 else m
    }

    fun isOutsideSafeBox(px: Double, py: Double): Boolean {
        return px < SAFE_MIN_X || px > SAFE_MAX_X || py < SAFE_MIN_Y || py > SAFE_MAX_Y
    }

    fun evaluateRefreshTrigger(
        anchor: MapAnchor?,
        lat: Double,
        lon: Double,
        headingDeg: Float,
        headingUp: Boolean,
        zoom: Int,
        lastRefreshAtMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): RefreshReason? {
        if (anchor == null) return RefreshReason.INITIAL
        if (anchor.zoom != zoom) return RefreshReason.ZOOM_CHANGED
        if (anchor.hu != headingUp) return RefreshReason.ORIENTATION_CHANGED

        val projected = projectToBandPixel(anchor, lat, lon)
        if (isOutsideSafeBox(projected.px, projected.py)) {
            return RefreshReason.OUT_OF_SAFE_BOX
        }

        if (headingUp && (nowMs - lastRefreshAtMs) >= HEADING_REFRESH_MIN_INTERVAL_MS) {
            val delta = abs(shortestAngleDeltaDeg(headingDeg.toDouble(), anchor.bearing))
            if (delta > HEADING_REFRESH_THRESHOLD_DEG) {
                return RefreshReason.HEADING_DELTA
            }
        }
        return null
    }

    private fun round1(v: Double): Double = kotlin.math.round(v * 10.0) / 10.0
    private fun round4(v: Double): Double = kotlin.math.round(v * 10000.0) / 10000.0
    private fun round6(v: Double): Double = kotlin.math.round(v * 1000000.0) / 1000000.0
}
