package com.rideband.nav.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.rideband.nav.model.BandCredentials
import com.rideband.nav.model.ConnectionStatus
import com.rideband.nav.protocol.BandProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Direct Xiaomi Smart Band 11 Bluetooth transport supporting both:
 *  - Bluetooth Classic SPP RFCOMM (00001101-0000-1000-8000-00805F9B34FB)
 *  - BLE GATT (Service 0xFE95, Notify 0x0051, Write 0x0052)
 *
 * Implements:
 *  - Mi Fitness log credential extractor (plain XiaomiFit.main.log and .zip archives)
 *  - Xiaomi L1 framing (0xA5 0xA5 header + CRC-16/CCITT-FALSE)
 *  - HMAC-SHA256 challenge handshake & session key derivation
 *  - Pure-JCA RFC 3610 AES-128-CCM encryption (zero external native dependencies)
 *  - Lightweight manual Protobuf WearPacket wire codec:
 *      type=1  ACCOUNT        (session handshake)
 *      type=20 THIRDPARTY_APP (RideBand v1 JSON Interconnect messages)
 *      type=22 MASS           (chunked .rpk sideloading)
 */
class XiaomiDirectTransport(
    private val context: Context,
    private val mode: Mode,
    private val credentialsProvider: () -> BandCredentials
) : BandTransport {

    enum class Mode { SPP_CLASSIC, BLE_GATT }

    companion object {
        val UUID_SPP_RFCOMM: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        val UUID_BLE_SERVICE_FE95: UUID = UUID.fromString("0000fe95-0000-1000-8000-00805f9b34fb")
        val UUID_BLE_CHAR_NOTIFY_0051: UUID = UUID.fromString("00000051-0000-1000-8000-00805f9b34fb")
        val UUID_BLE_CHAR_WRITE_0052: UUID = UUID.fromString("00000052-0000-1000-8000-00805f9b34fb")
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val WEAR_TYPE_ACCOUNT = 1
        private const val WEAR_TYPE_THIRDPARTY_APP = 20
        private const val WEAR_TYPE_MASS = 22

        private const val ACCOUNT_ID_HANDSHAKE_INIT = 1
        private const val ACCOUNT_ID_HANDSHAKE_VERIFY = 2
        private const val THIRDPARTY_ID_SEND_MESSAGE = 1
        private const val MASS_ID_PREPARE = 1
        private const val MASS_ID_DATA_CHUNK = 2
        private const val MASS_ID_COMMIT = 3

        private const val L1_MAGIC_0: Byte = 0xA5.toByte()
        private const val L1_MAGIC_1: Byte = 0xA5.toByte()
        private const val L1_CHANNEL_WEAR: Byte = 0x01
        private const val L1_CHANNEL_MASS: Byte = 0x02

        private const val APP_PACKAGE_NAME = "com.rideband.nav"
        private const val APP_FINGERPRINT = "rideband-v1"
        private const val BLE_DEFAULT_MTU = 247

        private val REGEX_MAC_KEYED = Regex(
            """(?i)(?:mac|did_mac|bt_mac|address)["'\s:=]+([0-9a-f]{2}(?::[0-9a-f]{2}){5})"""
        )
        private val REGEX_MAC_ANY = Regex(
            """\b([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\b"""
        )
        private val REGEX_KEY = Regex(
            """(?i)(?:encryptKey|encrypt_key|authKey|auth_key|bleKey|ble_key|token)["'\s:=]+([0-9a-f]{32})\b"""
        )
        private val REGEX_DEVICE_NAME = Regex(
            """(?i)(?:deviceName|device_name|modelName|model_name)["'\s:=]+["']?([A-Za-z0-9 _.-]{3,40})"""
        )

        /**
         * Extracts Band MAC address and 32-hex-char encryptKey from Mi Fitness log text
         * (e.g., XiaomiFit.main.log).
         */
        fun parseMiFitnessLog(logText: String): BandCredentials? {
            if (logText.isBlank()) return null
            val keyMatch = REGEX_KEY.find(logText)
            val macMatch = REGEX_MAC_KEYED.find(logText) ?: REGEX_MAC_ANY.find(logText)
            val nameMatch = REGEX_DEVICE_NAME.find(logText)

            val mac = macMatch?.groupValues?.getOrNull(1)?.uppercase() ?: ""
            val key = keyMatch?.groupValues?.getOrNull(1)?.lowercase() ?: ""
            if (mac.isEmpty() && key.isEmpty()) return null

            val deviceName = nameMatch?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: "Xiaomi Smart Band 11"
            return BandCredentials(
                mac = mac,
                encryptKeyHex = key,
                deviceName = deviceName
            )
        }

        /**
         * Extracts credentials from either a plain text Mi Fitness log stream or a .zip export archive.
         */
        fun parseMiFitnessLogStream(bytes: ByteArray): BandCredentials? {
            // ZIP magic PK\x03\x04
            if (bytes.size >= 4 &&
                bytes[0] == 0x50.toByte() &&
                bytes[1] == 0x4B.toByte() &&
                bytes[2] == 0x03.toByte() &&
                bytes[3] == 0x04.toByte()
            ) {
                return try {
                    ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                        var entry = zis.nextEntry
                        var bestPartial: BandCredentials? = null
                        while (entry != null) {
                            if (!entry.isDirectory) {
                                val text = zis.readBytes().toString(Charsets.UTF_8)
                                val parsed = parseMiFitnessLog(text)
                                if (parsed != null) {
                                    if (parsed.mac.isNotEmpty() && parsed.encryptKeyHex.length == 32) {
                                        return parsed
                                    }
                                    bestPartial = parsed
                                }
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                        bestPartial
                    }
                } catch (_: Exception) {
                    null
                }
            }
            return parseMiFitnessLog(bytes.toString(Charsets.UTF_8))
        }

        fun hexToBytes(hex: String): ByteArray? {
            val clean = hex.trim().replace(":", "").replace(" ", "")
            if (clean.length % 2 != 0 || clean.isEmpty()) return null
            val out = ByteArray(clean.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(clean[i * 2], 16)
                val lo = Character.digit(clean[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
    }

    override val name: String = if (mode == Mode.SPP_CLASSIC) {
        "Xiaomi Direct SPP"
    } else {
        "Xiaomi Direct BLE"
    }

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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sendMutex = Mutex()
    private val frameSeq = AtomicInteger(0)
    private val txCounter = AtomicInteger(0)
    private val rxCounter = AtomicInteger(0)

    // SPP state
    @Volatile private var sppSocket: BluetoothSocket? = null
    @Volatile private var sppOut: OutputStream? = null
    @Volatile private var sppReadJob: Job? = null

    // BLE GATT state
    @Volatile private var bleGatt: BluetoothGatt? = null
    @Volatile private var bleWriteChar: BluetoothGattCharacteristic? = null
    @Volatile private var bleNotifyChar: BluetoothGattCharacteristic? = null
    @Volatile private var bleMtu: Int = 23
    private var bleReadyDeferred: CompletableDeferred<Boolean>? = null
    private var bleWriteAck: CompletableDeferred<Boolean>? = null
    private val bleRxBuffer = ByteArrayOutputStream()

    // Session crypto state
    @Volatile private var sessionCrypto: SessionCrypto? = null
    @Volatile private var handshakeReply: CompletableDeferred<ByteArray>? = null

    private fun log(msg: String) {
        _logs.tryEmit("[$name] $msg")
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun connect() = withContext(Dispatchers.IO) {
        disconnect()

        if (!hasBluetoothConnectPermission()) {
            setError("Missing BLUETOOTH_CONNECT permission")
            return@withContext
        }

        val creds = credentialsProvider()
        val mac = creds.mac.trim().uppercase()
        if (!BluetoothAdapter.checkBluetoothAddress(mac)) {
            setError("Invalid Band MAC address: '${creds.mac}'. Import Mi Fitness log or enter XX:XX:XX:XX:XX:XX.")
            return@withContext
        }

        val encryptKey = hexToBytes(creds.encryptKeyHex)
        if (encryptKey == null || encryptKey.size != 16) {
            setError("Invalid 16-byte encryptKey (need 32 hex characters)")
            return@withContext
        }

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            setError("Bluetooth adapter is disabled")
            return@withContext
        }

        _status.value = ConnectionStatus.CONNECTING
        _statusMessage.value = "Connecting to $mac ($name)..."
        log("Connecting to $mac via $mode")

        val device = try {
            adapter.getRemoteDevice(mac)
        } catch (e: Exception) {
            setError("Failed to resolve Bluetooth device: ${e.message}")
            return@withContext
        }

        val linkReady = when (mode) {
            Mode.SPP_CLASSIC -> connectSpp(device)
            Mode.BLE_GATT -> connectBle(device)
        }

        if (!linkReady) {
            return@withContext
        }

        // Perform Xiaomi HMAC-SHA256 challenge & AES-CCM session key derivation
        _status.value = ConnectionStatus.AUTHENTICATING
        _statusMessage.value = "Authenticating Xiaomi session (HMAC-SHA256 + AES-CCM)..."
        log("Starting HMAC-SHA256 handshake")

        val authOk = performSessionHandshake(encryptKey)
        if (authOk) {
            _status.value = ConnectionStatus.CONNECTED
            _statusMessage.value = "Connected to ${creds.deviceName} ($mac)"
            log("Session authenticated & AES-CCM cipher active")
        } else {
            setError("Band authentication handshake failed (check encryptKey)")
            disconnectInternal()
        }
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        disconnectInternal()
        _status.value = ConnectionStatus.DISCONNECTED
        _statusMessage.value = "Disconnected"
        log("Disconnected")
    }

    override suspend fun sendJson(json: String): Boolean = withContext(Dispatchers.IO) {
        if (_status.value != ConnectionStatus.CONNECTED) return@withContext false
        val appPayload = WearProto.encodeThirdPartyApp(
            packageName = APP_PACKAGE_NAME,
            fingerprint = APP_FINGERPRINT,
            data = json.toByteArray(Charsets.UTF_8)
        )
        val packet = WearProto.encodeWearPacket(
            type = WEAR_TYPE_THIRDPARTY_APP,
            id = THIRDPARTY_ID_SEND_MESSAGE,
            payload = appPayload
        )
        val wirePayload = encryptIfActive(packet)
        sendL1Frame(L1_CHANNEL_WEAR, wirePayload)
    }

    override suspend fun sideloadRpk(rpkBytes: ByteArray, appId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (_status.value != ConnectionStatus.CONNECTED) {
                return@withContext Result.failure(IllegalStateException("Band is not connected"))
            }
            if (rpkBytes.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("RPK payload is empty"))
            }
            try {
                val chunkSize = if (mode == Mode.SPP_CLASSIC) 2048 else (bleMtu - 32).coerceIn(128, 480)
                val totalChunks = (rpkBytes.size + chunkSize - 1) / chunkSize
                val crc = BandProtocol.crc32Unsigned(rpkBytes)
                log("Sideloading RPK '$appId' (${rpkBytes.size} B, $totalChunks chunks, crc=$crc)")

                // 1. MASS PREPARE
                val prepareBody = WearProto.encodeMassPrepare(appId, rpkBytes.size, chunkSize, crc)
                val preparePkt = WearProto.encodeWearPacket(WEAR_TYPE_MASS, MASS_ID_PREPARE, prepareBody)
                if (!sendL1Frame(L1_CHANNEL_MASS, encryptIfActive(preparePkt))) {
                    return@withContext Result.failure(IllegalStateException("Failed to send MASS PREPARE"))
                }
                delay(40)

                // 2. MASS DATA CHUNKS
                for (i in 0 until totalChunks) {
                    val start = i * chunkSize
                    val end = (start + chunkSize).coerceAtMost(rpkBytes.size)
                    val chunk = rpkBytes.copyOfRange(start, end)
                    val chunkBody = WearProto.encodeMassChunk(start, i, totalChunks, chunk)
                    val chunkPkt = WearProto.encodeWearPacket(WEAR_TYPE_MASS, MASS_ID_DATA_CHUNK, chunkBody)
                    if (!sendL1Frame(L1_CHANNEL_MASS, encryptIfActive(chunkPkt))) {
                        return@withContext Result.failure(
                            IllegalStateException("Failed sending RPK chunk $i/$totalChunks")
                        )
                    }
                    if (mode == Mode.BLE_GATT) delay(12)
                }

                // 3. MASS COMMIT
                val commitBody = WearProto.encodeMassCommit(appId, crc)
                val commitPkt = WearProto.encodeWearPacket(WEAR_TYPE_MASS, MASS_ID_COMMIT, commitBody)
                if (!sendL1Frame(L1_CHANNEL_MASS, encryptIfActive(commitPkt))) {
                    return@withContext Result.failure(IllegalStateException("Failed to send MASS COMMIT"))
                }

                log("RPK sideload complete ($totalChunks chunks transmitted)")
                Result.success(Unit)
            } catch (e: Exception) {
                log("RPK sideload error: ${e.message}")
                Result.failure(e)
            }
        }

    // -------------------------------------------------------------------------
    // SPP Classic RFCOMM (00001101-0000-1000-8000-00805F9B34FB)
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun connectSpp(device: BluetoothDevice): Boolean {
        return try {
            val socket = device.createRfcommSocketToServiceRecord(UUID_SPP_RFCOMM)
            socket.connect()
            sppSocket = socket
            sppOut = socket.outputStream
            startSppReadLoop(socket.inputStream)
            log("SPP RFCOMM socket connected")
            true
        } catch (e: Exception) {
            setError("SPP RFCOMM connection failed: ${e.message}")
            false
        }
    }

    private fun startSppReadLoop(input: InputStream) {
        sppReadJob?.cancel()
        sppReadJob = scope.launch {
            val buf = ByteArray(4096)
            val rxAccum = ByteArrayOutputStream()
            try {
                while (isActive) {
                    val read = input.read(buf)
                    if (read < 0) break
                    if (read > 0) {
                        rxAccum.write(buf, 0, read)
                        drainL1Frames(rxAccum)
                    }
                }
            } catch (e: Exception) {
                if (_status.value == ConnectionStatus.CONNECTED) {
                    log("SPP read stream closed: ${e.message}")
                    _status.value = ConnectionStatus.DISCONNECTED
                    _statusMessage.value = "SPP connection closed"
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // BLE GATT (Service 0xFE95, Notify 0x0051, Write 0x0052)
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private suspend fun connectBle(device: BluetoothDevice): Boolean {
        val ready = CompletableDeferred<Boolean>()
        bleReadyDeferred = ready

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("BLE GATT error status=$status")
                    if (!ready.isCompleted) ready.complete(false)
                    if (_status.value == ConnectionStatus.CONNECTED) {
                        _status.value = ConnectionStatus.DISCONNECTED
                        _statusMessage.value = "BLE disconnected (status=$status)"
                    }
                    return
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    log("BLE connected; requesting MTU $BLE_DEFAULT_MTU")
                    if (!gatt.requestMtu(BLE_DEFAULT_MTU)) {
                        gatt.discoverServices()
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    log("BLE disconnected")
                    if (!ready.isCompleted) ready.complete(false)
                    _status.value = ConnectionStatus.DISCONNECTED
                    _statusMessage.value = "BLE disconnected"
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                bleMtu = mtu.coerceAtLeast(23)
                log("BLE MTU negotiated: $bleMtu")
                gatt.discoverServices()
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    if (!ready.isCompleted) ready.complete(false)
                    return
                }
                val service = gatt.getService(UUID_BLE_SERVICE_FE95)
                    ?: gatt.services.firstOrNull {
                        it.uuid.toString().lowercase().startsWith("0000fe95")
                    }
                if (service == null) {
                    log("BLE service 0xFE95 not found")
                    if (!ready.isCompleted) ready.complete(false)
                    return
                }

                val notifyChar = service.getCharacteristic(UUID_BLE_CHAR_NOTIFY_0051)
                    ?: service.characteristics.firstOrNull {
                        it.uuid.toString().lowercase().startsWith("00000051")
                    }
                val writeChar = service.getCharacteristic(UUID_BLE_CHAR_WRITE_0052)
                    ?: service.characteristics.firstOrNull {
                        it.uuid.toString().lowercase().startsWith("00000052")
                    }

                if (notifyChar == null || writeChar == null) {
                    log("BLE characteristics 0x0051 / 0x0052 missing")
                    if (!ready.isCompleted) ready.complete(false)
                    return
                }

                bleNotifyChar = notifyChar
                bleWriteChar = writeChar

                gatt.setCharacteristicNotification(notifyChar, true)
                val cccd = notifyChar.getDescriptor(UUID_CCCD)
                if (cccd != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(cccd)
                    }
                } else {
                    if (!ready.isCompleted) ready.complete(true)
                }
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int
            ) {
                log("BLE 0x0051 notifications enabled (status=$status)")
                if (!ready.isCompleted) ready.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                bleWriteAck?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                synchronized(bleRxBuffer) {
                    bleRxBuffer.write(value)
                    drainL1Frames(bleRxBuffer)
                }
            }

            @Deprecated("Deprecated in Android 13+")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                @Suppress("DEPRECATION")
                val value = characteristic.value ?: return
                synchronized(bleRxBuffer) {
                    bleRxBuffer.write(value)
                    drainL1Frames(bleRxBuffer)
                }
            }
        }

        bleGatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        val ok = withTimeoutOrNull(12_000L) { ready.await() } ?: false
        if (!ok) {
            setError("BLE GATT setup failed on service 0xFE95 (0x0051/0x0052)")
            disconnectInternal()
        }
        return ok
    }

    // -------------------------------------------------------------------------
    // Session Handshake (HMAC-SHA256) + Pure-JCA AES-128-CCM
    // -------------------------------------------------------------------------

    private suspend fun performSessionHandshake(encryptKey: ByteArray): Boolean {
        val phoneNonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val initBody = WearProto.encodeAccountChallenge(phoneNonce = phoneNonce, confirm = null)
        val initPacket = WearProto.encodeWearPacket(
            type = WEAR_TYPE_ACCOUNT,
            id = ACCOUNT_ID_HANDSHAKE_INIT,
            payload = initBody
        )

        val replyDeferred = CompletableDeferred<ByteArray>()
        handshakeReply = replyDeferred

        if (!sendL1Frame(L1_CHANNEL_WEAR, initPacket)) {
            handshakeReply = null
            return false
        }

        val rawReply = withTimeoutOrNull(5_000L) { replyDeferred.await() }
        handshakeReply = null
        if (rawReply == null) {
            log("Handshake challenge reply timed out")
            return false
        }

        val parsed = WearProto.decodeWearPacket(rawReply) ?: return false
        if (parsed.type != WEAR_TYPE_ACCOUNT) {
            log("Unexpected packet type ${parsed.type} during handshake")
            return false
        }

        val replyFields = WearProto.decodeAccountReply(parsed.payload)
        val bandNonce = replyFields.bandNonce
        val bandConfirm = replyFields.confirm
        if (bandNonce.size < 8) {
            log("Invalid bandNonce length: ${bandNonce.size}")
            return false
        }

        val session = SessionCrypto.derive(encryptKey, phoneNonce, bandNonce)
        val expectedBandConfirm = hmacSha256(session.decryptionKey, phoneNonce + bandNonce)
        if (bandConfirm.isNotEmpty() && !constantTimeEquals(bandConfirm, expectedBandConfirm)) {
            log("Band HMAC-SHA256 confirmation mismatch")
            return false
        }

        val phoneConfirm = hmacSha256(session.encryptionKey, bandNonce + phoneNonce)
        val verifyBody = WearProto.encodeAccountChallenge(phoneNonce = null, confirm = phoneConfirm)
        val verifyPacket = WearProto.encodeWearPacket(
            type = WEAR_TYPE_ACCOUNT,
            id = ACCOUNT_ID_HANDSHAKE_VERIFY,
            payload = verifyBody
        )
        if (!sendL1Frame(L1_CHANNEL_WEAR, verifyPacket)) return false

        txCounter.set(0)
        rxCounter.set(0)
        sessionCrypto = session
        return true
    }

    private fun encryptIfActive(plainWearPacket: ByteArray): ByteArray {
        val crypto = sessionCrypto ?: return plainWearPacket
        val counter = txCounter.incrementAndGet()
        val nonce = crypto.buildNonce(crypto.encryptionNoncePrefix, counter)
        val cipherBytes = AesCcmCipher.encrypt(
            key = crypto.encryptionKey,
            nonce = nonce,
            plaintext = plainWearPacket,
            tagLength = 4
        )
        // Prefix 4-byte LE sequence counter + ciphertext + 4-byte CCM MIC
        val out = ByteArray(4 + cipherBytes.size)
        out[0] = (counter and 0xFF).toByte()
        out[1] = ((counter ushr 8) and 0xFF).toByte()
        out[2] = ((counter ushr 16) and 0xFF).toByte()
        out[3] = ((counter ushr 24) and 0xFF).toByte()
        System.arraycopy(cipherBytes, 0, out, 4, cipherBytes.size)
        return out
    }

    private fun decryptIfActive(wirePayload: ByteArray): ByteArray? {
        val crypto = sessionCrypto ?: return wirePayload
        if (wirePayload.size < 9) return null
        val counter = (wirePayload[0].toInt() and 0xFF) or
            ((wirePayload[1].toInt() and 0xFF) shl 8) or
            ((wirePayload[2].toInt() and 0xFF) shl 16) or
            ((wirePayload[3].toInt() and 0xFF) shl 24)
        val cipherAndTag = wirePayload.copyOfRange(4, wirePayload.size)
        val nonce = crypto.buildNonce(crypto.decryptionNoncePrefix, counter)
        rxCounter.set(counter)
        return AesCcmCipher.decrypt(
            key = crypto.decryptionKey,
            nonce = nonce,
            ciphertextWithTag = cipherAndTag,
            tagLength = 4
        )
    }

    // -------------------------------------------------------------------------
    // Xiaomi L1 Packet Framing (0xA5 0xA5 | channel | seq | lenLE16 | payload | crc16LE)
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private suspend fun sendL1Frame(channel: Byte, payload: ByteArray): Boolean = sendMutex.withLock {
        val seq = (frameSeq.incrementAndGet() and 0xFF).toByte()
        val frame = buildL1Frame(channel, seq, payload)
        return try {
            when (mode) {
                Mode.SPP_CLASSIC -> {
                    val out = sppOut ?: return@withLock false
                    out.write(frame)
                    out.flush()
                    true
                }

                Mode.BLE_GATT -> {
                    val gatt = bleGatt ?: return@withLock false
                    val ch = bleWriteChar ?: return@withLock false
                    val maxWrite = (bleMtu - 3).coerceAtLeast(20)
                    var offset = 0
                    while (offset < frame.size) {
                        val end = (offset + maxWrite).coerceAtMost(frame.size)
                        val slice = frame.copyOfRange(offset, end)
                        val ack = CompletableDeferred<Boolean>()
                        bleWriteAck = ack
                        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            gatt.writeCharacteristic(
                                ch,
                                slice,
                                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                            ) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                        } else {
                            @Suppress("DEPRECATION")
                            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                            @Suppress("DEPRECATION")
                            ch.value = slice
                            @Suppress("DEPRECATION")
                            gatt.writeCharacteristic(ch)
                        }
                        if (!started) return@withLock false
                        val writeOk = withTimeoutOrNull(3_000L) { ack.await() } ?: false
                        if (!writeOk) return@withLock false
                        offset = end
                    }
                    true
                }
            }
        } catch (e: Exception) {
            log("L1 send error: ${e.message}")
            false
        }
    }

    private fun buildL1Frame(channel: Byte, seq: Byte, payload: ByteArray): ByteArray {
        val len = payload.size
        val frame = ByteArray(6 + len + 2)
        frame[0] = L1_MAGIC_0
        frame[1] = L1_MAGIC_1
        frame[2] = channel
        frame[3] = seq
        frame[4] = (len and 0xFF).toByte()
        frame[5] = ((len ushr 8) and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, 6, len)
        val crc = crc16Ccitt(frame, 2, 4 + len)
        frame[6 + len] = (crc and 0xFF).toByte()
        frame[7 + len] = ((crc ushr 8) and 0xFF).toByte()
        return frame
    }

    private fun drainL1Frames(accum: ByteArrayOutputStream) {
        val bytes = accum.toByteArray()
        var pos = 0
        while (pos + 8 <= bytes.size) {
            if (bytes[pos] != L1_MAGIC_0 || bytes[pos + 1] != L1_MAGIC_1) {
                pos++
                continue
            }
            val payloadLen = (bytes[pos + 4].toInt() and 0xFF) or
                ((bytes[pos + 5].toInt() and 0xFF) shl 8)
            val totalFrameLen = 6 + payloadLen + 2
            if (payloadLen > 65535 || pos + totalFrameLen > bytes.size) {
                break
            }
            val expectedCrc = (bytes[pos + 6 + payloadLen].toInt() and 0xFF) or
                ((bytes[pos + 7 + payloadLen].toInt() and 0xFF) shl 8)
            val computedCrc = crc16Ccitt(bytes, pos + 2, 4 + payloadLen)
            if (expectedCrc == computedCrc) {
                val payload = bytes.copyOfRange(pos + 6, pos + 6 + payloadLen)
                onL1PayloadReceived(payload)
                pos += totalFrameLen
            } else {
                log("L1 CRC16 mismatch (exp=$expectedCrc got=$computedCrc)")
                pos += 2
            }
        }
        if (pos > 0) {
            val remaining = bytes.copyOfRange(pos, bytes.size)
            accum.reset()
            accum.write(remaining)
        }
    }

    private fun onL1PayloadReceived(rawPayload: ByteArray) {
        // Pending handshake receives plaintext WearPacket(type=1 ACCOUNT)
        val pendingHandshake = handshakeReply
        if (pendingHandshake != null && !pendingHandshake.isCompleted) {
            pendingHandshake.complete(rawPayload)
            return
        }

        val decrypted = decryptIfActive(rawPayload)
        if (decrypted == null) {
            log("Failed to decrypt incoming AES-CCM frame")
            return
        }
        val wearPacket = WearProto.decodeWearPacket(decrypted) ?: return
        when (wearPacket.type) {
            WEAR_TYPE_THIRDPARTY_APP -> {
                val msg = WearProto.decodeThirdPartyApp(wearPacket.payload)
                if (msg.data.isNotEmpty()) {
                    _incomingMessages.tryEmit(msg.data.toString(Charsets.UTF_8))
                }
            }

            WEAR_TYPE_MASS -> {
                log("Received MASS status packet id=${wearPacket.id}")
            }

            else -> {
                log("Received WearPacket type=${wearPacket.type} id=${wearPacket.id}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun disconnectInternal() {
        sppReadJob?.cancel()
        sppReadJob = null
        try {
            sppOut?.close()
        } catch (_: Exception) {
        }
        sppOut = null
        try {
            sppSocket?.close()
        } catch (_: Exception) {
        }
        sppSocket = null

        try {
            bleGatt?.disconnect()
            bleGatt?.close()
        } catch (_: Exception) {
        }
        bleGatt = null
        bleWriteChar = null
        bleNotifyChar = null
        bleReadyDeferred?.cancel()
        bleReadyDeferred = null
        bleWriteAck?.cancel()
        bleWriteAck = null
        synchronized(bleRxBuffer) { bleRxBuffer.reset() }
        sessionCrypto = null
        handshakeReply?.cancel()
        handshakeReply = null
    }

    private fun setError(message: String) {
        _status.value = ConnectionStatus.ERROR
        _statusMessage.value = message
        log("ERROR: $message")
    }

    private fun crc16Ccitt(data: ByteArray, offset: Int, length: Int): Int {
        var crc = 0xFFFF
        for (i in offset until offset + length) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            for (bit in 0 until 8) {
                crc = if ((crc and 0x8000) != 0) {
                    ((crc shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return crc and 0xFFFF
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }

    // -------------------------------------------------------------------------
    // HKDF-SHA256 Session Key Material
    // -------------------------------------------------------------------------

    private class SessionCrypto(
        val decryptionKey: ByteArray,
        val encryptionKey: ByteArray,
        val decryptionNoncePrefix: ByteArray,
        val encryptionNoncePrefix: ByteArray
    ) {
        fun buildNonce(prefix4: ByteArray, counter: Int): ByteArray {
            // 12-byte Xiaomi AES-CCM nonce: prefix(4) || 0x00000000(4) || counterLE(4)
            return byteArrayOf(
                prefix4[0], prefix4[1], prefix4[2], prefix4[3],
                0, 0, 0, 0,
                (counter and 0xFF).toByte(),
                ((counter ushr 8) and 0xFF).toByte(),
                ((counter ushr 16) and 0xFF).toByte(),
                ((counter ushr 24) and 0xFF).toByte()
            )
        }

        companion object {
            fun derive(encryptKey: ByteArray, phoneNonce: ByteArray, bandNonce: ByteArray): SessionCrypto {
                val salt = phoneNonce + bandNonce
                val prk = hmac(salt, encryptKey)
                val info = "miwear-auth".toByteArray(Charsets.US_ASCII)
                val t1 = hmac(prk, info + byteArrayOf(1))
                val t2 = hmac(prk, t1 + info + byteArrayOf(2))
                val okm = t1 + t2 // 64 bytes
                return SessionCrypto(
                    decryptionKey = okm.copyOfRange(0, 16),
                    encryptionKey = okm.copyOfRange(16, 32),
                    decryptionNoncePrefix = okm.copyOfRange(32, 36),
                    encryptionNoncePrefix = okm.copyOfRange(36, 40)
                )
            }

            private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(key, "HmacSHA256"))
                return mac.doFinal(data)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Pure-JCA RFC 3610 AES-128-CCM (CTR + CBC-MAC using AES/ECB/NoPadding)
    // -------------------------------------------------------------------------

    private object AesCcmCipher {

        fun encrypt(
            key: ByteArray,
            nonce: ByteArray,
            plaintext: ByteArray,
            aad: ByteArray = ByteArray(0),
            tagLength: Int = 4
        ): ByteArray {
            val l = 15 - nonce.size
            require(l in 2..8) { "Invalid CCM nonce length: ${nonce.size}" }
            require(tagLength in listOf(4, 6, 8, 10, 12, 14, 16)) { "Invalid CCM tag length" }

            val aes = Cipher.getInstance("AES/ECB/NoPadding")
            aes.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))

            // 1. Compute CBC-MAC Tag T
            val tag = computeCbcMac(aes, nonce, plaintext, aad, tagLength, l)

            // 2. Encrypt Tag with S_0 = E(K, A_0)
            val s0 = aes.doFinal(buildCounterBlock(nonce, l, 0))
            val encryptedTag = ByteArray(tagLength) { i ->
                (tag[i].toInt() xor s0[i].toInt()).toByte()
            }

            // 3. Encrypt plaintext in CTR mode with A_1, A_2, ...
            val output = ByteArray(plaintext.size + tagLength)
            ctrTransform(aes, nonce, l, plaintext, output, 0)
            System.arraycopy(encryptedTag, 0, output, plaintext.size, tagLength)
            return output
        }

        fun decrypt(
            key: ByteArray,
            nonce: ByteArray,
            ciphertextWithTag: ByteArray,
            aad: ByteArray = ByteArray(0),
            tagLength: Int = 4
        ): ByteArray? {
            if (ciphertextWithTag.size < tagLength) return null
            val l = 15 - nonce.size
            if (l !in 2..8) return null

            val aes = Cipher.getInstance("AES/ECB/NoPadding")
            aes.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))

            val cipherLen = ciphertextWithTag.size - tagLength
            val ciphertext = ciphertextWithTag.copyOfRange(0, cipherLen)
            val encryptedTag = ciphertextWithTag.copyOfRange(cipherLen, ciphertextWithTag.size)

            // 1. Decrypt plaintext via CTR
            val plaintext = ByteArray(cipherLen)
            ctrTransform(aes, nonce, l, ciphertext, plaintext, 0)

            // 2. Recover received tag T = encryptedTag XOR S_0
            val s0 = aes.doFinal(buildCounterBlock(nonce, l, 0))
            val receivedTag = ByteArray(tagLength) { i ->
                (encryptedTag[i].toInt() xor s0[i].toInt()).toByte()
            }

            // 3. Recompute CBC-MAC over decrypted plaintext and verify constant-time
            val expectedTag = computeCbcMac(aes, nonce, plaintext, aad, tagLength, l)
            var diff = 0
            for (i in 0 until tagLength) {
                diff = diff or (receivedTag[i].toInt() xor expectedTag[i].toInt())
            }
            return if (diff == 0) plaintext else null
        }

        private fun computeCbcMac(
            aes: Cipher,
            nonce: ByteArray,
            plaintext: ByteArray,
            aad: ByteArray,
            tagLength: Int,
            l: Int
        ): ByteArray {
            // Build B_0
            val b0 = ByteArray(16)
            val hasAad = if (aad.isNotEmpty()) 0x40 else 0x00
            val mPrime = ((tagLength - 2) / 2) shl 3
            val lPrime = (l - 1) and 0x07
            b0[0] = (hasAad or mPrime or lPrime).toByte()
            System.arraycopy(nonce, 0, b0, 1, nonce.size)
            var remLen = plaintext.size
            for (i in 15 downTo 16 - l) {
                b0[i] = (remLen and 0xFF).toByte()
                remLen = remLen ushr 8
            }

            var x = aes.doFinal(b0)

            // Process AAD if present (length < 0xFF00 encoded in 2 bytes big-endian)
            if (aad.isNotEmpty()) {
                val aadBlock = ByteArrayOutputStream(aad.size + 18)
                aadBlock.write((aad.size ushr 8) and 0xFF)
                aadBlock.write(aad.size and 0xFF)
                aadBlock.write(aad)
                val pad = (16 - (aadBlock.size() % 16)) % 16
                repeat(pad) { aadBlock.write(0) }
                x = cbcFold(aes, x, aadBlock.toByteArray())
            }

            // Process plaintext blocks (zero-padded to 16 bytes)
            if (plaintext.isNotEmpty()) {
                val paddedLen = ((plaintext.size + 15) / 16) * 16
                val padded = ByteArray(paddedLen)
                System.arraycopy(plaintext, 0, padded, 0, plaintext.size)
                x = cbcFold(aes, x, padded)
            }

            return x.copyOfRange(0, tagLength)
        }

        private fun cbcFold(aes: Cipher, initialX: ByteArray, blocks: ByteArray): ByteArray {
            var x = initialX
            val tmp = ByteArray(16)
            var offset = 0
            while (offset < blocks.size) {
                for (i in 0 until 16) {
                    tmp[i] = (x[i].toInt() xor blocks[offset + i].toInt()).toByte()
                }
                x = aes.doFinal(tmp)
                offset += 16
            }
            return x
        }

        private fun ctrTransform(
            aes: Cipher,
            nonce: ByteArray,
            l: Int,
            input: ByteArray,
            output: ByteArray,
            outputOffset: Int
        ) {
            var counter = 1
            var offset = 0
            while (offset < input.size) {
                val keystream = aes.doFinal(buildCounterBlock(nonce, l, counter++))
                val blockLen = (input.size - offset).coerceAtMost(16)
                for (i in 0 until blockLen) {
                    output[outputOffset + offset + i] =
                        (input[offset + i].toInt() xor keystream[i].toInt()).toByte()
                }
                offset += blockLen
            }
        }

        private fun buildCounterBlock(nonce: ByteArray, l: Int, counter: Int): ByteArray {
            val a = ByteArray(16)
            a[0] = ((l - 1) and 0x07).toByte()
            System.arraycopy(nonce, 0, a, 1, nonce.size)
            var c = counter
            for (i in 15 downTo 16 - l) {
                a[i] = (c and 0xFF).toByte()
                c = c ushr 8
            }
            return a
        }
    }

    // -------------------------------------------------------------------------
    // Lightweight Manual Protobuf Wire Codec for Xiaomi WearPacket
    // -------------------------------------------------------------------------

    private object WearProto {
        data class WearPacket(val type: Int, val id: Int, val payload: ByteArray)
        data class AccountReply(val bandNonce: ByteArray, val confirm: ByteArray)
        data class ThirdPartyAppMsg(val packageName: String, val fingerprint: String, val data: ByteArray)

        fun encodeWearPacket(type: Int, id: Int, payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(payload.size + 16)
            writeVarintField(out, 1, type.toLong())
            writeVarintField(out, 2, id.toLong())
            writeBytesField(out, 3, payload)
            return out.toByteArray()
        }

        fun decodeWearPacket(bytes: ByteArray): WearPacket? {
            var type = 0
            var id = 0
            var payload = ByteArray(0)
            val reader = ProtoReader(bytes)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint().toInt()
                val field = tag ushr 3
                val wireType = tag and 0x07
                when (field) {
                    1 -> type = reader.readVarint().toInt()
                    2 -> id = reader.readVarint().toInt()
                    3 -> payload = reader.readLengthDelimited()
                    else -> reader.skipField(wireType)
                }
            }
            return if (type != 0) WearPacket(type, id, payload) else null
        }

        fun encodeAccountChallenge(phoneNonce: ByteArray?, confirm: ByteArray?): ByteArray {
            val out = ByteArrayOutputStream(64)
            if (phoneNonce != null) writeBytesField(out, 1, phoneNonce)
            if (confirm != null) writeBytesField(out, 3, confirm)
            return out.toByteArray()
        }

        fun decodeAccountReply(bytes: ByteArray): AccountReply {
            var bandNonce = ByteArray(0)
            var confirm = ByteArray(0)
            val reader = ProtoReader(bytes)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint().toInt()
                val field = tag ushr 3
                val wireType = tag and 0x07
                when (field) {
                    2 -> bandNonce = reader.readLengthDelimited()
                    3 -> confirm = reader.readLengthDelimited()
                    else -> reader.skipField(wireType)
                }
            }
            return AccountReply(bandNonce, confirm)
        }

        fun encodeThirdPartyApp(packageName: String, fingerprint: String, data: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(data.size + 64)
            writeBytesField(out, 1, packageName.toByteArray(Charsets.UTF_8))
            writeBytesField(out, 2, fingerprint.toByteArray(Charsets.UTF_8))
            writeBytesField(out, 3, data)
            return out.toByteArray()
        }

        fun decodeThirdPartyApp(bytes: ByteArray): ThirdPartyAppMsg {
            var pkg = ""
            var fp = ""
            var data = ByteArray(0)
            val reader = ProtoReader(bytes)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint().toInt()
                val field = tag ushr 3
                val wireType = tag and 0x07
                when (field) {
                    1 -> pkg = reader.readLengthDelimited().toString(Charsets.UTF_8)
                    2 -> fp = reader.readLengthDelimited().toString(Charsets.UTF_8)
                    3 -> data = reader.readLengthDelimited()
                    else -> reader.skipField(wireType)
                }
            }
            return ThirdPartyAppMsg(pkg, fp, data)
        }

        fun encodeMassPrepare(appId: String, fileSize: Int, chunkSize: Int, crc32: Long): ByteArray {
            val out = ByteArrayOutputStream(64)
            writeBytesField(out, 1, appId.toByteArray(Charsets.UTF_8))
            writeVarintField(out, 2, fileSize.toLong())
            writeVarintField(out, 3, chunkSize.toLong())
            writeVarintField(out, 4, crc32 and 0xFFFFFFFFL)
            return out.toByteArray()
        }

        fun encodeMassChunk(offset: Int, index: Int, total: Int, chunk: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(chunk.size + 24)
            writeVarintField(out, 1, offset.toLong())
            writeVarintField(out, 2, index.toLong())
            writeVarintField(out, 3, total.toLong())
            writeBytesField(out, 4, chunk)
            return out.toByteArray()
        }

        fun encodeMassCommit(appId: String, crc32: Long): ByteArray {
            val out = ByteArrayOutputStream(48)
            writeBytesField(out, 1, appId.toByteArray(Charsets.UTF_8))
            writeVarintField(out, 2, crc32 and 0xFFFFFFFFL)
            return out.toByteArray()
        }

        private fun writeVarintField(out: ByteArrayOutputStream, fieldNumber: Int, value: Long) {
            writeVarint(out, ((fieldNumber shl 3) or 0).toLong())
            writeVarint(out, value)
        }

        private fun writeBytesField(out: ByteArrayOutputStream, fieldNumber: Int, data: ByteArray) {
            writeVarint(out, ((fieldNumber shl 3) or 2).toLong())
            writeVarint(out, data.size.toLong())
            out.write(data)
        }

        private fun writeVarint(out: ByteArrayOutputStream, v: Long) {
            var value = v
            while (true) {
                if ((value and 0x7FL.inv()) == 0L) {
                    out.write(value.toInt())
                    return
                }
                out.write(((value and 0x7FL) or 0x80L).toInt())
                value = value ushr 7
            }
        }

        private class ProtoReader(private val buf: ByteArray) {
            private var pos = 0

            fun hasRemaining(): Boolean = pos < buf.size

            fun readVarint(): Long {
                var shift = 0
                var result = 0L
                while (pos < buf.size && shift < 64) {
                    val b = buf[pos++].toInt() and 0xFF
                    result = result or ((b and 0x7F).toLong() shl shift)
                    if ((b and 0x80) == 0) return result
                    shift += 7
                }
                return result
            }

            fun readLengthDelimited(): ByteArray {
                val len = readVarint().toInt().coerceAtLeast(0)
                val end = (pos + len).coerceAtMost(buf.size)
                val slice = buf.copyOfRange(pos, end)
                pos = end
                return slice
            }

            fun skipField(wireType: Int) {
                when (wireType) {
                    0 -> readVarint()
                    1 -> pos = (pos + 8).coerceAtMost(buf.size)
                    2 -> readLengthDelimited()
                    5 -> pos = (pos + 4).coerceAtMost(buf.size)
                    else -> pos = buf.size
                }
            }
        }
    }
}
