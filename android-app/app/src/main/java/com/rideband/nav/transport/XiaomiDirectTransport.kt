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
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Direct Xiaomi Smart Band 11 (miwear.watch.q66gl) Bluetooth transport supporting:
 *  - Bluetooth Classic SPP v2 RFCOMM (00001101-0000-1000-8000-00805F9B34FB)
 *  - BLE GATT (Service 0xFE95, Notify 0x0051, Write 0x0052)
 *
 * Implements the hardware-verified Xiaomi Band 11 SPP v2 wire protocol:
 *  - Step 0: SPP v1 version query probe (BA DC FE 00 C0 03 00 00 00 00 EF)
 *  - SPP v2 L1 framing (8-byte LE header: A5 A5 | type|frx | seq | lenLE16 | crc16ArcLE16)
 *    with immediate L1 ACK for incoming DATA frames and retry-on-NAK/timeout for outgoing DATA
 *  - L1StartReq (type=2, seq=0) / L1StartRsp handshake
 *  - L2 framing (channel=1 PB WearPacket, channel=2 MASS; opcode=1 plaintext, opcode=2 encrypted)
 *  - Proto2 Account auth handshake (1/26 AppVerify/DeviceVerify -> HKDF-SHA256 "miwear-auth" ->
 *    HMAC-SHA256 mutual verify -> AES-128-CCM CompanionDevice -> 1/27 AppConfirm/DeviceConfirm)
 *  - Post-auth AES-128-CTR per-packet cipher (IV = key, counter reset per packet)
 *  - Third-party Vela QuickApp protocol (WearPacket type=20, field 22):
 *    20/0 GET_INSTALLED_LIST, 20/4 LAUNCH_APP, 20/6->20/7 auto PHONE_APP_STATUS,
 *    20/8 SEND_PHONE_MESSAGE, 20/9 SEND_WEAR_MESSAGE
 *  - .rpk sideloading (20/1 AppInstaller + 22/0 Mass Prepare + L2 channel=2 MASS blob transfer
 *    + 20/2 install result + 20/0 fingerprint refresh + 20/4 auto-launch)
 */
class XiaomiDirectTransport(
    private val context: Context,
    private val mode: Mode,
    private val credentialsProvider: () -> BandCredentials
) : BandTransport {

    enum class Mode { SPP_CLASSIC, BLE_GATT }

    private sealed interface L1AckEvent {
        data class Ack(val seq: Int) : L1AckEvent
        data class Nak(val expectedSeq: Int) : L1AckEvent
    }

    companion object {
        val UUID_SPP_RFCOMM: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        val UUID_BLE_SERVICE_FE95: UUID = UUID.fromString("0000fe95-0000-1000-8000-00805f9b34fb")
        val UUID_BLE_CHAR_NOTIFY_0051: UUID = UUID.fromString("00000051-0000-1000-8000-00805f9b34fb")
        val UUID_BLE_CHAR_WRITE_0052: UUID = UUID.fromString("00000052-0000-1000-8000-00805f9b34fb")
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // Step 0: SPP v1 Version Query probe
        private val SPP_V1_VERSION_QUERY = byteArrayOf(
            0xBA.toByte(), 0xDC.toByte(), 0xFE.toByte(),
            0x00, 0xC0.toByte(), 0x03,
            0x00, 0x00, 0x00, 0x00,
            0xEF.toByte()
        )

        // L1 framing constants
        private const val L1_MAGIC_0: Byte = 0xA5.toByte()
        private const val L1_MAGIC_1: Byte = 0xA5.toByte()
        private const val L1_TYPE_NAK = 0
        private const val L1_TYPE_ACK = 1
        private const val L1_TYPE_CMD = 2
        private const val L1_TYPE_DATA = 3
        private const val L1_FLAG_FRX = 0x10
        private const val L1_CMD_START_RSP: Byte = 0x02

        // Exact 22-byte L1StartReq payload
        private val L1_START_REQ_PAYLOAD = byteArrayOf(
            0x01,
            0x01, 0x03, 0x00, 0x01, 0x00, 0x00,
            0x02, 0x02, 0x00, 0x00, 0xFC.toByte(),
            0x03, 0x02, 0x00, 0x20, 0x00,
            0x04, 0x02, 0x00, 0x10, 0x27
        )

        // L2 header constants
        private const val L2_CHANNEL_PB = 1
        private const val L2_CHANNEL_MASS = 2
        private const val L2_OP_WRITE = 1
        private const val L2_OP_WRITE_ENC = 2

        // WearPacket types
        private const val WEAR_TYPE_ACCOUNT = 1
        private const val WEAR_TYPE_THIRDPARTY_APP = 20
        private const val WEAR_TYPE_MASS = 22

        // Account packet IDs
        private const val ACCOUNT_ID_VERIFY = 26
        private const val ACCOUNT_ID_CONFIRM = 27

        // ThirdpartyApp packet IDs
        private const val TP_ID_GET_INSTALLED_LIST = 0
        private const val TP_ID_INSTALL_PREPARE = 1
        private const val TP_ID_REPORT_INSTALL_RESULT = 2
        private const val TP_ID_LAUNCH_APP = 4
        private const val TP_ID_REQUEST_PHONE_APP_STATUS = 6
        private const val TP_ID_SYNC_PHONE_APP_STATUS = 7
        private const val TP_ID_SEND_PHONE_MESSAGE = 8
        private const val TP_ID_SEND_WEAR_MESSAGE = 9

        // Mass packet IDs & data type
        private const val MASS_ID_PREPARE = 0
        private const val MASS_DATA_TYPE_RPK = 64 // 0x40

        private const val APP_PACKAGE_NAME = "com.rideband.nav"
        private const val FALLBACK_RPK_VERSION_CODE = 114514
        private const val BLE_DEFAULT_MTU = 247

        // Mi Fitness log extractors (strictly prioritizing "encryptKey")
        private val REGEX_ENCRYPT_KEY_JSON = Regex(
            """"encryptKey"\s*:\s*"([0-9a-fA-F]{32})""""
        )
        private val REGEX_ENCRYPT_KEY_LOOSE = Regex(
            """(?i)\b(?:encryptKey|encrypt_key)["'\s:=]+([0-9a-f]{32})\b"""
        )
        private val REGEX_AUTH_KEY_FALLBACK = Regex(
            """(?i)\b(?:authKey|auth_key|bleKey|ble_key)["'\s:=]+([0-9a-f]{32})\b"""
        )
        private val REGEX_MAC_KEYED = Regex(
            """(?i)(?:mac|did_mac|bt_mac|address)["'\s:=]+([0-9a-f]{2}(?::[0-9a-f]{2}){5})"""
        )
        private val REGEX_MAC_ANY = Regex(
            """\b([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\b"""
        )
        private val REGEX_MAC_PARTIAL = Regex(
            """(?i)"?(?:mac|bt_mac)"?\s*[:=]\s*"([0-9a-f]{2}(?::[0-9a-f]{2}){1,4})""""
        )
        private val REGEX_DEVICE_NAME = Regex(
            """(?i)(?:deviceName|device_name|modelName|model_name)["'\s:=]+["']?([A-Za-z0-9 _.-]{3,40})"""
        )

        /**
         * Extracts Band MAC address (full or partial suffix like "B5:10") and 32-hex-char
         * encryptKey from Mi Fitness log text (e.g. XiaomiFit.main.log).
         *
         * Strictly prioritizes `"encryptKey": "<32-hex>"` so `"beaconKey"`, `"irqKey"`,
         * and `"token"` never shadow the real session auth key.
         */
        fun parseMiFitnessLog(logText: String): BandCredentials? {
            if (logText.isBlank()) return null

            val keyMatch = REGEX_ENCRYPT_KEY_JSON.findAll(logText).lastOrNull()
                ?: REGEX_ENCRYPT_KEY_LOOSE.findAll(logText).lastOrNull()
                ?: REGEX_AUTH_KEY_FALLBACK.findAll(logText).lastOrNull()

            val fullMacMatch = REGEX_MAC_KEYED.findAll(logText).lastOrNull()
                ?: REGEX_MAC_ANY.findAll(logText).lastOrNull()
            val partialMacMatch = if (fullMacMatch == null) {
                REGEX_MAC_PARTIAL.findAll(logText).lastOrNull()
            } else {
                null
            }
            val nameMatch = REGEX_DEVICE_NAME.findAll(logText).lastOrNull()

            val mac = (fullMacMatch?.groupValues?.getOrNull(1)
                ?: partialMacMatch?.groupValues?.getOrNull(1)
                ?: "").uppercase()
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
                                    if (BluetoothAdapter.checkBluetoothAddress(parsed.mac) &&
                                        parsed.encryptKeyHex.length == 32
                                    ) {
                                        return parsed
                                    }
                                    if (bestPartial == null || parsed.encryptKeyHex.length == 32) {
                                        bestPartial = parsed
                                    }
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

        /**
         * Scans Android's paired/bonded Bluetooth devices for a Xiaomi Band/Watch,
         * preferring "Band 11" / "Xiaomi Smart Band", and returns its real full MAC and name.
         */
        @SuppressLint("MissingPermission")
        fun findBondedXiaomiBand(context: Context): BandCredentials? {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return null
            }

            val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = btManager?.adapter ?: return null
            val bonded = try {
                adapter.bondedDevices.orEmpty()
            } catch (_: SecurityException) {
                return null
            }

            var bestDevice: BluetoothDevice? = null
            var bestScore = -1
            for (device in bonded) {
                val devName = try {
                    device.name?.trim().orEmpty()
                } catch (_: SecurityException) {
                    ""
                }
                val lower = devName.lowercase()
                val score = when {
                    lower.contains("band 11") || lower.contains("q66gl") -> 100
                    lower.contains("xiaomi smart band") -> 90
                    lower.contains("mi smart band") || lower.contains("mi band") -> 80
                    lower.contains("xiaomi") && (lower.contains("band") || lower.contains("watch")) -> 70
                    lower.contains("xiaomi") || lower.contains("miwear") -> 50
                    lower.contains("band") || lower.contains("watch") -> 30
                    else -> -1
                }
                if (score > bestScore && BluetoothAdapter.checkBluetoothAddress(device.address)) {
                    bestScore = score
                    bestDevice = device
                }
            }

            val chosen = bestDevice ?: return null
            val chosenName = try {
                chosen.name?.trim()?.takeIf { it.isNotEmpty() } ?: "Xiaomi Smart Band 11"
            } catch (_: SecurityException) {
                "Xiaomi Smart Band 11"
            }
            return BandCredentials(
                mac = chosen.address.uppercase(),
                encryptKeyHex = "",
                deviceName = chosenName
            )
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

        private fun bytesToHex(bytes: ByteArray, maxLen: Int = 64): String {
            val count = minOf(bytes.size, maxLen)
            val sb = StringBuilder(count * 3)
            for (i in 0 until count) {
                if (i > 0) sb.append(' ')
                sb.append(String.format(Locale.US, "%02X", bytes[i].toInt() and 0xFF))
            }
            if (bytes.size > maxLen) sb.append(" ...")
            return sb.toString()
        }
    }

    override val name: String = if (mode == Mode.SPP_CLASSIC) {
        "Xiaomi Direct SPP v2"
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
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val logs: SharedFlow<String> = _logs.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Separate mutexes: rawWriteMutex guards physical socket/BLE writes (including immediate L1 ACKs);
    // dataSendMutex serializes outgoing L1 DATA frames awaiting L1 ACKs so ACKs never deadlock.
    private val rawWriteMutex = Mutex()
    private val dataSendMutex = Mutex()
    private val txDataSeq = AtomicInteger(0)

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

    // L1 & WearPacket coordination state
    @Volatile private var pendingL1AckSeq: Int = -1
    @Volatile private var pendingL1Ack: CompletableDeferred<L1AckEvent>? = null
    @Volatile private var pendingL1StartRsp: CompletableDeferred<ByteArray>? = null
    private val pendingWearReplies = ConcurrentHashMap<Pair<Int, Int>, CompletableDeferred<WearProto.WearPacket>>()

    // Session & ThirdpartyApp state
    @Volatile private var sessionCrypto: SessionCrypto? = null
    @Volatile private var installedAppFingerprint: ByteArray? = null
    @Volatile private var appListFetched: Boolean = false
    private val isSideloading = AtomicBoolean(false)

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
        disconnectInternal()

        if (!hasBluetoothConnectPermission()) {
            setError("Missing BLUETOOTH_CONNECT permission")
            return@withContext
        }

        val creds = credentialsProvider()
        val mac = creds.mac.trim().uppercase()
        if (!BluetoothAdapter.checkBluetoothAddress(mac)) {
            setError("Invalid Band MAC address: '${creds.mac}'. Auto-detect bonded Band or enter XX:XX:XX:XX:XX:XX.")
            return@withContext
        }

        val authKey16 = hexToBytes(creds.encryptKeyHex)
        if (authKey16 == null || authKey16.size != 16) {
            setError("Invalid 16-byte encryptKey (need 32 hex characters from Mi Fitness log)")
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

        txDataSeq.set(0)
        sessionCrypto = null
        installedAppFingerprint = null
        appListFetched = false

        val linkReady = when (mode) {
            Mode.SPP_CLASSIC -> connectSppV2(adapter, device)
            Mode.BLE_GATT -> connectBle(device)
        }
        if (!linkReady) {
            disconnectInternal()
            return@withContext
        }

        // L1StartReq / L1StartRsp handshake
        _statusMessage.value = "Handshaking SPP v2 L1 link..."
        val l1Ok = performL1StartHandshake()
        if (!l1Ok) {
            setError("SPP v2 L1StartReq handshake failed (no L1StartRsp)")
            disconnectInternal()
            return@withContext
        }

        // Account Auth Handshake (1/26 + HKDF-SHA256 + AES-128-CCM CompanionDevice + 1/27)
        _status.value = ConnectionStatus.AUTHENTICATING
        _statusMessage.value = "Authenticating Band 11 (HKDF-SHA256 + AES-CCM)..."
        log("Starting Band 11 Account auth handshake (1/26 -> 1/27)")

        val authOk = performAuthHandshake(authKey16)
        if (!authOk) {
            setError("Band authentication failed (verify 32-hex encryptKey)")
            disconnectInternal()
            return@withContext
        }

        // Fetch installed third-party Vela QuickApps (20/0) to capture com.rideband.nav fingerprint
        _statusMessage.value = "Querying installed QuickApps (20/0)..."
        refreshInstalledAppList()

        _status.value = ConnectionStatus.CONNECTED
        _statusMessage.value = "Connected to ${creds.deviceName} ($mac)"
        log("Connected & AES-128-CTR session active")
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        disconnectInternal()
        _status.value = ConnectionStatus.DISCONNECTED
        _statusMessage.value = "Disconnected"
        log("Disconnected")
    }

    override suspend fun sendJson(json: String): Boolean = withContext(Dispatchers.IO) {
        if (_status.value != ConnectionStatus.CONNECTED) return@withContext false
        if (isSideloading.get()) return@withContext false

        val fp = installedAppFingerprint
        if (appListFetched && fp == null) {
            return@withContext false
        }

        val basicInfo = WearProto.encodeBasicInfo(APP_PACKAGE_NAME, fp ?: ByteArray(0))
        val msgContent = WearProto.encodeMessageContent(basicInfo, json.toByteArray(Charsets.UTF_8))
        val tpApp = WearProto.encodeThirdpartyField(9, msgContent)
        val packet = WearProto.encodeWearPacket(
            type = WEAR_TYPE_THIRDPARTY_APP,
            id = TP_ID_SEND_PHONE_MESSAGE,
            payloadField = 22,
            payload = tpApp
        )
        sendWearPacket(packet, encrypted = true)
    }

    override suspend fun launchApp() = withContext(Dispatchers.IO) {
        if (_status.value != ConnectionStatus.CONNECTED) {
            log("Cannot launch app: not connected")
            return@withContext
        }
        val fp = installedAppFingerprint
        if (fp == null) {
            log("Refreshing installed app list before launch...")
            refreshInstalledAppList()
        }
        val resolvedFp = installedAppFingerprint ?: ByteArray(0)
        val basicInfo = WearProto.encodeBasicInfo(APP_PACKAGE_NAME, resolvedFp)
        val launchInfo = WearProto.encodeLaunchInfo(basicInfo, APP_PACKAGE_NAME)
        val tpApp = WearProto.encodeThirdpartyField(6, launchInfo)
        val packet = WearProto.encodeWearPacket(
            type = WEAR_TYPE_THIRDPARTY_APP,
            id = TP_ID_LAUNCH_APP,
            payloadField = 22,
            payload = tpApp
        )
        log("TX 20/4 LAUNCH_APP ($APP_PACKAGE_NAME, fp=${resolvedFp.size}B)")
        val ok = sendWearPacket(packet, encrypted = true)
        if (!ok) {
            log("Failed to send 20/4 LAUNCH_APP")
        }
    }

    override suspend fun sideloadRpk(rpkBytes: ByteArray, appId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (_status.value != ConnectionStatus.CONNECTED) {
                return@withContext Result.failure(IllegalStateException("Band is not connected"))
            }
            if (rpkBytes.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("RPK payload is empty"))
            }
            if (!isSideloading.compareAndSet(false, true)) {
                return@withContext Result.failure(IllegalStateException("Another RPK sideload is already in progress"))
            }

            try {
                // 1. Parse package & versionCode from .rpk manifest.json
                val manifest = parseRpkManifest(rpkBytes, fallbackPackage = appId.ifBlank { APP_PACKAGE_NAME })
                log("Sideloading .rpk pkg='${manifest.packageName}' v=${manifest.versionCode} (${rpkBytes.size} B)")

                // 2. Send 20/1 (AppInstaller.Request) and await 20/1 (AppInstaller.Response)
                val installReq = WearProto.encodeAppInstallRequest(
                    packageName = manifest.packageName,
                    versionCode = manifest.versionCode,
                    size = rpkBytes.size
                )
                val tpReq = WearProto.encodeThirdpartyField(2, installReq)
                val installPkt = WearProto.encodeWearPacket(
                    type = WEAR_TYPE_THIRDPARTY_APP,
                    id = TP_ID_INSTALL_PREPARE,
                    payloadField = 22,
                    payload = tpReq
                )
                log("TX 20/1 AppInstaller.Request")
                val installRspPkt = sendAndAwaitWearPacket(
                    packetBytes = installPkt,
                    encrypted = true,
                    expectType = WEAR_TYPE_THIRDPARTY_APP,
                    expectId = TP_ID_INSTALL_PREPARE,
                    timeoutMs = 12_000L
                ) ?: return@withContext Result.failure(IllegalStateException("Timed out waiting for 20/1 AppInstaller.Response"))

                val tpInstallRspBytes = WearProto.extractFieldBytes(installRspPkt.payload, 3)
                    ?: return@withContext Result.failure(IllegalStateException("Missing ThirdpartyApp.3 in 20/1 response"))
                val installRsp = WearProto.decodeAppInstallResponse(tpInstallRspBytes)
                log("RX 20/1 AppInstaller.Response status=${installRsp.prepareStatus} slice=${installRsp.expectedSliceLength}")
                if (installRsp.prepareStatus != 0) {
                    return@withContext Result.failure(
                        IllegalStateException("Band rejected RPK install prepare (20/1 status=${installRsp.prepareStatus})")
                    )
                }

                // 3. Send 22/0 (Mass.PrepareRequest) and await 22/0 (Mass.PrepareResponse)
                val md5 = MessageDigest.getInstance("MD5").digest(rpkBytes)
                val massPrepReq = WearProto.encodeMassPrepareRequest(
                    dataType = MASS_DATA_TYPE_RPK,
                    md5 = md5,
                    totalLength = rpkBytes.size
                )
                val massBody = WearProto.encodeSubmessageField(1, massPrepReq)
                val massPkt = WearProto.encodeWearPacket(
                    type = WEAR_TYPE_MASS,
                    id = MASS_ID_PREPARE,
                    payloadField = 24,
                    payload = massBody
                )
                log("TX 22/0 Mass.PrepareRequest (type=64, md5=${bytesToHex(md5, 16)}, len=${rpkBytes.size})")
                val massRspPkt = sendAndAwaitWearPacket(
                    packetBytes = massPkt,
                    encrypted = true,
                    expectType = WEAR_TYPE_MASS,
                    expectId = MASS_ID_PREPARE,
                    timeoutMs = 12_000L
                ) ?: return@withContext Result.failure(IllegalStateException("Timed out waiting for 22/0 Mass.PrepareResponse"))

                val massPrepRspBytes = WearProto.extractFieldBytes(massRspPkt.payload, 2)
                    ?: return@withContext Result.failure(IllegalStateException("Missing Mass.2 in 22/0 response"))
                val massRsp = WearProto.decodeMassPrepareResponse(massPrepRspBytes)
                log(
                    "RX 22/0 Mass.PrepareResponse status=${massRsp.prepareStatus} " +
                        "remained=${massRsp.remainedDataLength} slice=${massRsp.expectedSliceLength}"
                )
                if (massRsp.prepareStatus != 0) {
                    return@withContext Result.failure(
                        IllegalStateException("Band rejected MASS prepare (22/0 status=${massRsp.prepareStatus})")
                    )
                }

                val remLen = if (massRsp.hasRemainedDataLength && massRsp.remainedDataLength in 1..rpkBytes.size) {
                    massRsp.remainedDataLength
                } else {
                    rpkBytes.size
                }
                val offset = (rpkBytes.size - remLen).coerceIn(0, rpkBytes.size)
                val expectedSlice = when {
                    massRsp.expectedSliceLength > 0 -> massRsp.expectedSliceLength
                    installRsp.expectedSliceLength > 0 -> installRsp.expectedSliceLength
                    else -> 1024
                }

                // 4. Build logical MASS blob:
                //    [0x00][0x40][md5(16)][remLen_u32_le][rpkBytes[offset..]][crc32_u32_le]
                val dataLen = rpkBytes.size - offset
                val blob = ByteArray(22 + dataLen + 4)
                blob[0] = 0x00
                blob[1] = MASS_DATA_TYPE_RPK.toByte()
                System.arraycopy(md5, 0, blob, 2, 16)
                writeU32Le(blob, 18, remLen.toLong())
                System.arraycopy(rpkBytes, offset, blob, 22, dataLen)
                val crc32 = CRC32().apply { update(blob, 0, 22 + dataLen) }.value
                writeU32Le(blob, 22 + dataLen, crc32)

                // Register listener for unsolicited 20/2 REPORT_INSTALL_RESULT before streaming chunks
                val installResultDeferred = CompletableDeferred<WearProto.WearPacket>()
                val installResultKey = WEAR_TYPE_THIRDPARTY_APP to TP_ID_REPORT_INSTALL_RESULT
                pendingWearReplies[installResultKey]?.cancel()
                pendingWearReplies[installResultKey] = installResultDeferred

                // 5. Slice into chunks & transmit on L2 channel=2, opcode=1 (plaintext):
                //    [0x02][0x01][totalParts_u16_le][partNum_1based_u16_le][fragment]
                val maxSlice = (expectedSlice - 6).coerceIn(256, 4090)
                val totalParts = (blob.size + maxSlice - 1) / maxSlice
                log("Streaming MASS blob: ${blob.size}B in $totalParts parts (maxSlice=$maxSlice, offset=$offset)")

                var nextProgressPct = 20
                for (partIdx in 0 until totalParts) {
                    val start = partIdx * maxSlice
                    val end = (start + maxSlice).coerceAtMost(blob.size)
                    val fragLen = end - start
                    val l2Chunk = ByteArray(6 + fragLen)
                    l2Chunk[0] = L2_CHANNEL_MASS.toByte()
                    l2Chunk[1] = L2_OP_WRITE.toByte()
                    writeU16Le(l2Chunk, 2, totalParts)
                    writeU16Le(l2Chunk, 4, partIdx + 1) // 1-based part number
                    System.arraycopy(blob, start, l2Chunk, 6, fragLen)

                    val sent = sendL1DataFrame(l2Chunk)
                    if (!sent) {
                        pendingWearReplies.remove(installResultKey, installResultDeferred)
                        return@withContext Result.failure(
                            IllegalStateException("Failed transmitting MASS part ${partIdx + 1}/$totalParts")
                        )
                    }

                    val pct = ((partIdx + 1) * 100) / totalParts
                    if (pct >= nextProgressPct || partIdx + 1 == totalParts) {
                        log("MASS upload progress: $pct% (${partIdx + 1}/$totalParts parts)")
                        while (nextProgressPct <= pct) nextProgressPct += 20
                    }
                }

                // 6. Wait for unsolicited 20/2 REPORT_INSTALL_RESULT
                log("Waiting for 20/2 REPORT_INSTALL_RESULT from Band...")
                val resultPkt = withTimeoutOrNull(35_000L) { installResultDeferred.await() }
                pendingWearReplies.remove(installResultKey, installResultDeferred)
                if (resultPkt == null) {
                    return@withContext Result.failure(
                        IllegalStateException("Timed out waiting for 20/2 REPORT_INSTALL_RESULT")
                    )
                }

                val resultFieldBytes = WearProto.extractFieldBytes(resultPkt.payload, 4) ?: ByteArray(0)
                val installResult = WearProto.decodeAppInstallResult(resultFieldBytes)
                log(
                    "RX 20/2 REPORT_INSTALL_RESULT code=${installResult.resultCode} " +
                        "pkg='${installResult.packageName}' raw=[${bytesToHex(resultFieldBytes, 32)}]"
                )
                if (installResult.resultCode != 0) {
                    return@withContext Result.failure(
                        IllegalStateException("Band reported RPK install failure (code=${installResult.resultCode})")
                    )
                }

                // 7. Refresh 20/0 installed list to capture newly installed fingerprint & launch 20/4
                log("RPK install succeeded! Refreshing 20/0 app list and launching QuickApp...")
                refreshInstalledAppList()
                launchApp()
                Result.success(Unit)
            } catch (e: Exception) {
                log("RPK sideload error: ${e.message}")
                Result.failure(e)
            } finally {
                isSideloading.set(false)
            }
        }

    // -------------------------------------------------------------------------
    // Step 0: SPP Classic RFCOMM + SPP v1 Version Query
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private suspend fun connectSppV2(adapter: BluetoothAdapter, device: BluetoothDevice): Boolean {
        try {
            adapter.cancelDiscovery()
        } catch (_: Exception) {
        }

        val socket = openRfcommSocket(device) ?: return false
        sppSocket = socket
        val out = socket.outputStream
        val input = socket.inputStream
        sppOut = out

        // Step 0: Send exact 11-byte SPP v1 Version Query probe
        log("TX Step 0 SPP v1 probe: ${bytesToHex(SPP_V1_VERSION_QUERY)}")
        try {
            out.write(SPP_V1_VERSION_QUERY)
            out.flush()
        } catch (e: Exception) {
            setError("Failed sending SPP v1 version probe: ${e.message}")
            return false
        }

        // Wait for v1 response (BA DC FE ... EF, channel=0, version>=2) OR direct A5 A5 v2 frame
        val initialCarryover = ByteArrayOutputStream()
        val probeOk = awaitSppV1ProbeResponse(input, initialCarryover)
        if (!probeOk) {
            return false
        }

        // Start continuous SPP v2 L1 read loop (feeding any leftover bytes already read)
        startSppReadLoop(input, initialCarryover.toByteArray())
        return true
    }

    @SuppressLint("MissingPermission")
    private fun openRfcommSocket(device: BluetoothDevice): BluetoothSocket? {
        try {
            log("Opening secure RFCOMM socket ($UUID_SPP_RFCOMM)")
            val secure = device.createRfcommSocketToServiceRecord(UUID_SPP_RFCOMM)
            secure.connect()
            log("Secure RFCOMM socket connected")
            return secure
        } catch (secureErr: Exception) {
            log("Secure RFCOMM failed (${secureErr.message}); falling back to insecure RFCOMM")
        }

        return try {
            val insecure = device.createInsecureRfcommSocketToServiceRecord(UUID_SPP_RFCOMM)
            insecure.connect()
            log("Insecure RFCOMM socket connected")
            insecure
        } catch (insecureErr: Exception) {
            setError("RFCOMM connection failed (secure & insecure): ${insecureErr.message}")
            null
        }
    }

    private suspend fun awaitSppV1ProbeResponse(
        input: InputStream,
        carryoverOut: ByteArrayOutputStream
    ): Boolean {
        val result = CompletableDeferred<Boolean>()
        val probeJob = scope.launch {
            val accum = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            try {
                while (isActive && !result.isCompleted) {
                    val read = input.read(buf)
                    if (read < 0) {
                        result.complete(false)
                        return@launch
                    }
                    if (read == 0) continue
                    accum.write(buf, 0, read)
                    val data = accum.toByteArray()

                    // Check if Band immediately speaks SPP v2 (A5 A5)
                    val v2Idx = findSequence(data, L1_MAGIC_0, L1_MAGIC_1)
                    val v1Idx = findSequence3(data, 0xBA.toByte(), 0xDC.toByte(), 0xFE.toByte())

                    if (v2Idx >= 0 && (v1Idx < 0 || v2Idx < v1Idx)) {
                        log("Band replied directly with SPP v2 (A5 A5); accepting v2")
                        carryoverOut.write(data, v2Idx, data.size - v2Idx)
                        result.complete(true)
                        return@launch
                    }

                    if (v1Idx >= 0) {
                        val parsed = tryParseSppV1Frame(data, v1Idx)
                        if (parsed != null) {
                            log(
                                "RX Step 0 SPP v1 response: [${bytesToHex(parsed.frame)}] " +
                                    "(channel=${parsed.channel}, version=${parsed.version})"
                            )
                            val trailingStart = v1Idx + parsed.frame.size
                            if (trailingStart < data.size) {
                                carryoverOut.write(data, trailingStart, data.size - trailingStart)
                            }
                            if (parsed.channel != 0) {
                                log("SPP v1 response unexpected channel=${parsed.channel} (expected 0)")
                                result.complete(false)
                            } else if (parsed.version < 2) {
                                log("Band reported SPP version ${parsed.version} (< 2); v2 required")
                                result.complete(false)
                            } else {
                                log("SPP v2 confirmed (version=${parsed.version})")
                                result.complete(true)
                            }
                            return@launch
                        }
                    }
                }
            } catch (e: Exception) {
                log("SPP v1 probe read error: ${e.message}")
                if (!result.isCompleted) result.complete(false)
            }
        }

        val ok = withTimeoutOrNull(6_000L) { result.await() }
        if (ok == null) {
            probeJob.cancel()
            setError("Timed out waiting for SPP v1 version response from Band")
            return false
        }
        if (!ok) {
            probeJob.cancel()
            setError("SPP v1 version query rejected (requires channel 0 and version >= 2)")
            return false
        }
        probeJob.join()
        return true
    }

    private data class SppV1Frame(val frame: ByteArray, val channel: Int, val version: Int)

    private fun tryParseSppV1Frame(data: ByteArray, start: Int): SppV1Frame? {
        val avail = data.size - start
        if (avail < 9) return null

        val channel = data[start + 3].toInt() and 0xFF

        // Layout A: [0..2]=BA DC FE, [3]=ch, [4]=flag, [5]=op, [6..9]=u32LE payloadLen, [10..]=payload, [end-1]=EF
        if (avail >= 11) {
            val len32 = readU32Le(data, start + 6)
            if (len32 in 0L..256L) {
                val totalA = (11 + len32).toInt()
                if (avail >= totalA && data[start + totalA - 1] == 0xEF.toByte()) {
                    val frame = data.copyOfRange(start, start + totalA)
                    val payload = if (len32 > 0) frame.copyOfRange(10, 10 + len32.toInt()) else ByteArray(0)
                    val version = extractSppV1Version(payload, frame)
                    return SppV1Frame(frame, channel, version)
                }
            }
        }

        // Layout B: [0..2]=BA DC FE, [3]=ch, [4]=flag, [5..6]=u16LE payloadLen, [7..]=payload, [end-1]=EF
        val len16At5 = readU16Le(data, start + 5)
        if (len16At5 in 0..256) {
            val totalB = 8 + len16At5
            if (avail >= totalB && data[start + totalB - 1] == 0xEF.toByte()) {
                val frame = data.copyOfRange(start, start + totalB)
                val payload = if (len16At5 > 0) frame.copyOfRange(7, 7 + len16At5) else ByteArray(0)
                val version = extractSppV1Version(payload, frame)
                return SppV1Frame(frame, channel, version)
            }
        }

        // Layout C: [0..2]=BA DC FE, [3]=ch, [4]=flag, [5]=op, [6..7]=u16LE payloadLen, [8..]=payload, [end-1]=EF
        val len16At6 = readU16Le(data, start + 6)
        if (len16At6 in 0..256) {
            val totalC = 9 + len16At6
            if (avail >= totalC && data[start + totalC - 1] == 0xEF.toByte()) {
                val frame = data.copyOfRange(start, start + totalC)
                val payload = if (len16At6 > 0) frame.copyOfRange(8, 8 + len16At6) else ByteArray(0)
                val version = extractSppV1Version(payload, frame)
                return SppV1Frame(frame, channel, version)
            }
        }

        // Fallback: scan for trailing 0xEF terminator after byte 6
        for (i in start + 7 until data.size) {
            if (data[i] == 0xEF.toByte()) {
                val frame = data.copyOfRange(start, i + 1)
                val payload = frame.copyOfRange(6, frame.size - 1)
                val version = extractSppV1Version(payload, frame)
                return SppV1Frame(frame, channel, version)
            }
        }
        return null
    }

    private fun extractSppV1Version(payload: ByteArray, fullFrame: ByteArray): Int {
        if (payload.isNotEmpty()) {
            val first = payload[0].toInt() and 0xFF
            if (first > 0) return first
            for (b in payload) {
                val v = b.toInt() and 0xFF
                if (v > 0) return v
            }
        }
        // Fallback scan bytes [5..size-2]
        var maxV = 0
        for (i in 5 until fullFrame.size - 1) {
            val v = fullFrame[i].toInt() and 0xFF
            if (v > maxV) maxV = v
        }
        return maxV
    }

    private fun startSppReadLoop(input: InputStream, initialBytes: ByteArray) {
        sppReadJob?.cancel()
        sppReadJob = scope.launch {
            val buf = ByteArray(4096)
            val rxAccum = ByteArrayOutputStream()
            if (initialBytes.isNotEmpty()) {
                rxAccum.write(initialBytes)
                drainL1Frames(rxAccum)
            }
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
                if (_status.value == ConnectionStatus.CONNECTED ||
                    _status.value == ConnectionStatus.AUTHENTICATING
                ) {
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
    // L1StartReq Handshake (type=2, seq=0)
    // -------------------------------------------------------------------------

    private suspend fun performL1StartHandshake(): Boolean {
        val frame = buildL1Frame(type = L1_TYPE_CMD, seq = 0, payload = L1_START_REQ_PAYLOAD)
        for (attempt in 1..2) {
            val rspDeferred = CompletableDeferred<ByteArray>()
            pendingL1StartRsp = rspDeferred
            log("TX L1StartReq (attempt $attempt, ${L1_START_REQ_PAYLOAD.size}B payload)")
            if (!writeRawFrame(frame)) {
                pendingL1StartRsp = null
                return false
            }
            val rsp = withTimeoutOrNull(5_000L) { rspDeferred.await() }
            pendingL1StartRsp = null
            if (rsp != null) {
                log("RX L1StartRsp (${rsp.size}B): ${bytesToHex(rsp, 32)}")
                return true
            }
            log("L1StartRsp timed out (attempt $attempt)")
        }
        return false
    }

    // -------------------------------------------------------------------------
    // Auth Handshake (WearPacket type=1, id=26 & id=27, L2 channel=1 opcode=1)
    // -------------------------------------------------------------------------

    private suspend fun performAuthHandshake(authKey16: ByteArray): Boolean {
        // Step 1: Send 1/26 AppVerify{ 1=phoneNonce[16] }
        val phoneNonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val appVerify = WearProto.encodeBytesField(1, phoneNonce)
        val accountStep1 = WearProto.encodeSubmessageField(30, appVerify)
        val step1Pkt = WearProto.encodeWearPacket(
            type = WEAR_TYPE_ACCOUNT,
            id = ACCOUNT_ID_VERIFY,
            payloadField = 3,
            payload = accountStep1
        )

        log("TX Auth Step 1 (1/26 AppVerify)")
        val step1Rsp = sendAndAwaitWearPacket(
            packetBytes = step1Pkt,
            encrypted = false,
            expectType = WEAR_TYPE_ACCOUNT,
            expectId = ACCOUNT_ID_VERIFY,
            timeoutMs = 8_000L
        ) ?: run {
            log("Auth Step 1 (1/26) reply timed out")
            return false
        }

        // Parse Account.31 = DeviceVerify{ 1=watchNonce[16], 2=watchHmac[32] }
        val deviceVerifyBytes = WearProto.extractFieldBytes(step1Rsp.payload, 31) ?: run {
            log("Missing Account.31 (DeviceVerify) in 1/26 reply")
            return false
        }
        val watchNonce = WearProto.extractFieldBytes(deviceVerifyBytes, 1) ?: ByteArray(0)
        val watchHmac = WearProto.extractFieldBytes(deviceVerifyBytes, 2) ?: ByteArray(0)
        if (watchNonce.size != 16 || watchHmac.size != 32) {
            log("Invalid DeviceVerify fields (watchNonce=${watchNonce.size}B, watchHmac=${watchHmac.size}B)")
            return false
        }

        // HKDF-SHA256 (64 bytes OKM)
        val session = SessionCrypto.derive(authKey16, phoneNonce, watchNonce)

        // Verify watchHmac == HMAC-SHA256(decryptionKey, watchNonce || phoneNonce)
        val expectedWatchHmac = hmacSha256(session.decryptionKey, watchNonce + phoneNonce)
        if (!constantTimeEquals(watchHmac, expectedWatchHmac)) {
            log("Band HMAC-SHA256 verification FAILED (wrong encryptKey!)")
            return false
        }
        log("RX Auth Step 1 (1/26 DeviceVerify): watchHmac verified OK")

        // Compute phoneHmac = HMAC-SHA256(encryptionKey, phoneNonce || watchNonce)
        val phoneHmac = hmacSha256(session.encryptionKey, phoneNonce + watchNonce)

        // Serialize CompanionDevice (proto2 — MUST emit field 1 = 0!)
        val companionDeviceBytes = WearProto.encodeCompanionDevice(
            osType = 0,
            deviceName = "RideBand",
            appCapability = 0xFFFFFFFFL
        )

        // AES-128-CCM: key=encryptionKey, nonce=encryptionNonce[0..4] || 0x00*8, 4-byte tag, empty AAD
        val ccmNonce = ByteArray(12).apply {
            System.arraycopy(session.encryptionNonce, 0, this, 0, 4)
        }
        val ccmOut = AesCcmCipher.encrypt(
            key = session.encryptionKey,
            nonce = ccmNonce,
            plaintext = companionDeviceBytes,
            aad = ByteArray(0),
            tagLength = 4
        )

        // Step 2: Send 1/27 AppConfirm{ 1=phoneHmac, 2=ccmOut }
        val appConfirm = WearProto.encodeAppConfirm(phoneHmac, ccmOut)
        val accountStep2 = WearProto.encodeSubmessageField(32, appConfirm)
        val step2Pkt = WearProto.encodeWearPacket(
            type = WEAR_TYPE_ACCOUNT,
            id = ACCOUNT_ID_CONFIRM,
            payloadField = 3,
            payload = accountStep2
        )

        log("TX Auth Step 2 (1/27 AppConfirm)")
        val step2Rsp = sendAndAwaitWearPacket(
            packetBytes = step2Pkt,
            encrypted = false,
            expectType = WEAR_TYPE_ACCOUNT,
            expectId = ACCOUNT_ID_CONFIRM,
            timeoutMs = 8_000L
        ) ?: run {
            log("Auth Step 2 (1/27) reply timed out")
            return false
        }

        // Parse Account.33 = DeviceConfirm{ 1=confirm_result (bool == true) }
        val deviceConfirmBytes = WearProto.extractFieldBytes(step2Rsp.payload, 33) ?: run {
            log("Missing Account.33 (DeviceConfirm) in 1/27 reply")
            return false
        }
        val confirmResult = WearProto.extractFieldVarint(deviceConfirmBytes, 1)
        if (confirmResult != 1L) {
            log("Band rejected Auth Step 2 (DeviceConfirm.confirm_result=$confirmResult)")
            return false
        }

        sessionCrypto = session
        log("RX Auth Step 2 (1/27 DeviceConfirm): confirm_result=true! Post-auth AES-128-CTR active")
        return true
    }

    // -------------------------------------------------------------------------
    // Third-Party Vela QuickApp Helpers (20/0, 20/6 -> 20/7)
    // -------------------------------------------------------------------------

    private suspend fun refreshInstalledAppList() {
        val packet = WearProto.encodeWearPacket(
            type = WEAR_TYPE_THIRDPARTY_APP,
            id = TP_ID_GET_INSTALLED_LIST,
            payloadField = 22,
            payload = ByteArray(0)
        )
        log("TX 20/0 GET_INSTALLED_LIST")
        val rsp = sendAndAwaitWearPacket(
            packetBytes = packet,
            encrypted = true,
            expectType = WEAR_TYPE_THIRDPARTY_APP,
            expectId = TP_ID_GET_INSTALLED_LIST,
            timeoutMs = 8_000L
        )
        if (rsp == null) {
            log("20/0 GET_INSTALLED_LIST timed out")
            return
        }

        val listBytes = WearProto.extractFieldBytes(rsp.payload, 1)
        val apps = if (listBytes != null) WearProto.decodeAppItemList(listBytes) else emptyList()
        appListFetched = true
        log("RX 20/0 installed QuickApps: ${apps.size} app(s)")
        for (app in apps) {
            log("  - ${app.packageName} v${app.versionCode} (${app.appName}) fp=${app.fingerprint.size}B")
        }

        val rideBand = apps.firstOrNull { it.packageName == APP_PACKAGE_NAME }
        if (rideBand != null) {
            installedAppFingerprint = rideBand.fingerprint
            log("Captured $APP_PACKAGE_NAME fingerprint (${rideBand.fingerprint.size}B, v${rideBand.versionCode})")
        } else {
            installedAppFingerprint = null
            log("$APP_PACKAGE_NAME is not installed on Band — sideload rideband.rpk to install it")
        }
    }

    private suspend fun handleRequestPhoneAppStatus(thirdpartyPayload: ByteArray) {
        val basicInfoBytes = WearProto.extractFieldBytes(thirdpartyPayload, 5)
        val basicInfo = if (basicInfoBytes != null) {
            WearProto.decodeBasicInfo(basicInfoBytes)
        } else {
            WearProto.BasicInfo(APP_PACKAGE_NAME, installedAppFingerprint ?: ByteArray(0))
        }

        if (basicInfo.packageName == APP_PACKAGE_NAME &&
            basicInfo.fingerprint.isNotEmpty() &&
            installedAppFingerprint == null
        ) {
            installedAppFingerprint = basicInfo.fingerprint
            log("Captured $APP_PACKAGE_NAME fingerprint from 20/6 (${basicInfo.fingerprint.size}B)")
        }

        val echoBasicInfo = basicInfoBytes
            ?: WearProto.encodeBasicInfo(basicInfo.packageName, basicInfo.fingerprint)
        val statusMsg = WearProto.encodePhoneAppStatus(echoBasicInfo, status = 1)
        val tpApp = WearProto.encodeThirdpartyField(8, statusMsg)
        val replyPkt = WearProto.encodeWearPacket(
            type = WEAR_TYPE_THIRDPARTY_APP,
            id = TP_ID_SYNC_PHONE_APP_STATUS,
            payloadField = 22,
            payload = tpApp
        )
        log("RX 20/6 REQUEST_PHONE_APP_STATUS (${basicInfo.packageName}) -> TX 20/7 CONNECTED")
        sendWearPacket(replyPkt, encrypted = true)
    }

    // -------------------------------------------------------------------------
    // L2 & Post-Auth AES-128-CTR (IV = key, counter reset per packet)
    // -------------------------------------------------------------------------

    private suspend fun sendWearPacket(wearPacketBytes: ByteArray, encrypted: Boolean): Boolean {
        val l2Body = if (encrypted) {
            val crypto = sessionCrypto ?: return false
            aes128CtrTransform(Cipher.ENCRYPT_MODE, crypto.encryptionKey, wearPacketBytes)
        } else {
            wearPacketBytes
        }
        val opCode = if (encrypted) L2_OP_WRITE_ENC else L2_OP_WRITE
        val l2Packet = buildL2Packet(L2_CHANNEL_PB, opCode, l2Body)
        return sendL1DataFrame(l2Packet)
    }

    private suspend fun sendAndAwaitWearPacket(
        packetBytes: ByteArray,
        encrypted: Boolean,
        expectType: Int,
        expectId: Int,
        timeoutMs: Long
    ): WearProto.WearPacket? {
        val key = expectType to expectId
        val deferred = CompletableDeferred<WearProto.WearPacket>()
        pendingWearReplies[key]?.cancel()
        pendingWearReplies[key] = deferred

        val sent = sendWearPacket(packetBytes, encrypted)
        if (!sent) {
            pendingWearReplies.remove(key, deferred)
            return null
        }

        val reply = withTimeoutOrNull(timeoutMs) { deferred.await() }
        pendingWearReplies.remove(key, deferred)
        return reply
    }

    private fun buildL2Packet(channel: Int, opCode: Int, body: ByteArray): ByteArray {
        val out = ByteArray(2 + body.size)
        out[0] = channel.toByte()
        out[1] = opCode.toByte()
        System.arraycopy(body, 0, out, 2, body.size)
        return out
    }

    private fun aes128CtrTransform(cipherMode: Int, key: ByteArray, input: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(cipherMode, SecretKeySpec(key, "AES"), IvParameterSpec(key))
        return cipher.doFinal(input)
    }

    // -------------------------------------------------------------------------
    // SPP v2 L1 Framing:
    //   [0..1] A5 A5
    //   [2]    type | frx (0=NAK, 1=ACK, 2=CMD, 3=DATA; 0x10=frx)
    //   [3]    seq (u8)
    //   [4..5] length (u16 LE)
    //   [6..7] crc16 (u16 LE, CRC-16/ARC over payload ONLY; 0x0000 when empty)
    //   [8..]  payload
    // -------------------------------------------------------------------------

    private fun buildL1Frame(type: Int, seq: Int, payload: ByteArray): ByteArray {
        val len = payload.size
        val crc = crc16Arc(payload, 0, len)
        val frame = ByteArray(8 + len)
        frame[0] = L1_MAGIC_0
        frame[1] = L1_MAGIC_1
        frame[2] = (type and 0xFF).toByte()
        frame[3] = (seq and 0xFF).toByte()
        writeU16Le(frame, 4, len)
        writeU16Le(frame, 6, crc)
        if (len > 0) {
            System.arraycopy(payload, 0, frame, 8, len)
        }
        return frame
    }

    private fun buildL1AckFrame(seq: Int): ByteArray = byteArrayOf(
        L1_MAGIC_0, L1_MAGIC_1,
        L1_TYPE_ACK.toByte(),
        (seq and 0xFF).toByte(),
        0x00, 0x00,
        0x00, 0x00
    )

    private fun buildL1NakFrame(expectedSeq: Int): ByteArray = byteArrayOf(
        L1_MAGIC_0, L1_MAGIC_1,
        L1_TYPE_NAK.toByte(),
        (expectedSeq and 0xFF).toByte(),
        0x00, 0x00,
        0x00, 0x00
    )

    private suspend fun sendL1DataFrame(l2Payload: ByteArray): Boolean = dataSendMutex.withLock {
        val seq = txDataSeq.getAndIncrement() and 0xFF
        val frame = buildL1Frame(type = L1_TYPE_DATA, seq = seq, payload = l2Payload)

        for (attempt in 0..3) {
            val ackDeferred = CompletableDeferred<L1AckEvent>()
            pendingL1AckSeq = seq
            pendingL1Ack = ackDeferred

            if (!writeRawFrame(frame)) {
                pendingL1Ack = null
                pendingL1AckSeq = -1
                return@withLock false
            }

            val event = withTimeoutOrNull(2_500L) { ackDeferred.await() }
            pendingL1Ack = null
            pendingL1AckSeq = -1

            when (event) {
                is L1AckEvent.Ack -> return@withLock true
                is L1AckEvent.Nak -> {
                    log("L1 NAK received for seq=$seq (expected=${event.expectedSeq}, retry ${attempt + 1}/3)")
                    delay(40)
                }
                null -> {
                    log("L1 ACK timeout for seq=$seq (retry ${attempt + 1}/3)")
                }
            }
        }
        log("L1 DATA seq=$seq failed after 3 retries")
        false
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeRawFrame(frame: ByteArray): Boolean = rawWriteMutex.withLock {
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
            log("L1 write error: ${e.message}")
            false
        }
    }

    private fun drainL1Frames(accum: ByteArrayOutputStream) {
        val bytes = accum.toByteArray()
        var pos = 0
        while (pos + 8 <= bytes.size) {
            if (bytes[pos] != L1_MAGIC_0 || bytes[pos + 1] != L1_MAGIC_1) {
                pos++
                continue
            }
            val typeAndFrx = bytes[pos + 2].toInt() and 0xFF
            val type = typeAndFrx and 0x0F
            val frx = (typeAndFrx and L1_FLAG_FRX) != 0
            val seq = bytes[pos + 3].toInt() and 0xFF
            val payloadLen = readU16Le(bytes, pos + 4)
            val headerCrc = readU16Le(bytes, pos + 6)
            val totalFrameLen = 8 + payloadLen

            if (payloadLen > 65535 || pos + totalFrameLen > bytes.size) {
                break
            }

            val computedCrc = crc16Arc(bytes, pos + 8, payloadLen)
            if (headerCrc != computedCrc) {
                log("L1 CRC-16/ARC mismatch (type=$type seq=$seq len=$payloadLen exp=$headerCrc got=$computedCrc)")
                if (type == L1_TYPE_DATA && !frx) {
                    val nakFrame = buildL1NakFrame(seq)
                    scope.launch { writeRawFrame(nakFrame) }
                }
                pos += 2
                continue
            }

            val payload = if (payloadLen > 0) {
                bytes.copyOfRange(pos + 8, pos + totalFrameLen)
            } else {
                ByteArray(0)
            }
            pos += totalFrameLen
            handleIncomingL1Frame(type, frx, seq, payload)
        }

        if (pos > 0) {
            val remaining = bytes.copyOfRange(pos, bytes.size)
            accum.reset()
            accum.write(remaining)
        }
    }

    private fun handleIncomingL1Frame(type: Int, frx: Boolean, seq: Int, payload: ByteArray) {
        when (type) {
            L1_TYPE_ACK -> {
                val pending = pendingL1Ack
                if (pending != null && !pending.isCompleted && (pendingL1AckSeq < 0 || pendingL1AckSeq == seq)) {
                    pending.complete(L1AckEvent.Ack(seq))
                }
            }

            L1_TYPE_NAK -> {
                val pending = pendingL1Ack
                if (pending != null && !pending.isCompleted) {
                    pending.complete(L1AckEvent.Nak(seq))
                }
            }

            L1_TYPE_CMD -> {
                if (payload.isNotEmpty() && payload[0] == L1_CMD_START_RSP) {
                    pendingL1StartRsp?.complete(payload)
                } else {
                    log("RX L1 CMD seq=$seq len=${payload.size} [${bytesToHex(payload, 24)}]")
                }
            }

            L1_TYPE_DATA -> {
                // Immediately send L1 ACK for incoming DATA frames without frx bit (0x10)
                if (!frx) {
                    val ackFrame = buildL1AckFrame(seq)
                    scope.launch { writeRawFrame(ackFrame) }
                }
                handleIncomingL2Payload(payload)
            }

            else -> {
                log("RX unknown L1 frame type=$type seq=$seq len=${payload.size}")
            }
        }
    }

    private fun handleIncomingL2Payload(l2Bytes: ByteArray) {
        if (l2Bytes.size < 2) return
        val channel = l2Bytes[0].toInt() and 0xFF
        val opCode = l2Bytes[1].toInt() and 0xFF
        val body = l2Bytes.copyOfRange(2, l2Bytes.size)

        when (channel) {
            L2_CHANNEL_PB -> {
                val wearBytes = when (opCode) {
                    L2_OP_WRITE -> body
                    L2_OP_WRITE_ENC -> {
                        val crypto = sessionCrypto
                        if (crypto == null) {
                            log("RX encrypted PB packet before session key derived")
                            return
                        }
                        try {
                            aes128CtrTransform(Cipher.DECRYPT_MODE, crypto.decryptionKey, body)
                        } catch (e: Exception) {
                            log("AES-128-CTR decrypt error: ${e.message}")
                            return
                        }
                    }
                    else -> {
                        log("RX PB unknown opCode=$opCode (${body.size}B)")
                        return
                    }
                }
                handleIncomingWearPacket(wearBytes)
            }

            L2_CHANNEL_MASS -> {
                log("RX L2 MASS op=$opCode len=${body.size}")
            }

            else -> {
                log("RX L2 channel=$channel op=$opCode len=${body.size}")
            }
        }
    }

    private fun handleIncomingWearPacket(wearBytes: ByteArray) {
        val packet = WearProto.decodeWearPacket(wearBytes) ?: run {
            log("Failed to decode WearPacket (${wearBytes.size}B)")
            return
        }

        // Complete any awaiting request/response deferred for (type, id)
        val key = packet.type to packet.id
        val waiter = pendingWearReplies.remove(key)
        if (waiter != null && !waiter.isCompleted) {
            waiter.complete(packet)
            return
        }

        // Handle unsolicited WearPackets
        when (packet.type) {
            WEAR_TYPE_THIRDPARTY_APP -> {
                when (packet.id) {
                    TP_ID_REQUEST_PHONE_APP_STATUS -> {
                        scope.launch { handleRequestPhoneAppStatus(packet.payload) }
                    }

                    TP_ID_SEND_WEAR_MESSAGE -> {
                        val msgBytes = WearProto.extractFieldBytes(packet.payload, 9)
                        if (msgBytes != null) {
                            val msg = WearProto.decodeMessageContent(msgBytes)
                            if (msg.basicInfo.packageName == APP_PACKAGE_NAME &&
                                msg.basicInfo.fingerprint.isNotEmpty() &&
                                installedAppFingerprint == null
                            ) {
                                installedAppFingerprint = msg.basicInfo.fingerprint
                            }
                            if (msg.data.isNotEmpty()) {
                                _incomingMessages.tryEmit(msg.data.toString(Charsets.UTF_8))
                            }
                        }
                    }

                    TP_ID_REPORT_INSTALL_RESULT -> {
                        val resBytes = WearProto.extractFieldBytes(packet.payload, 4) ?: ByteArray(0)
                        val res = WearProto.decodeAppInstallResult(resBytes)
                        log("RX unsolicited 20/2 install result code=${res.resultCode} pkg='${res.packageName}'")
                    }

                    TP_ID_LAUNCH_APP -> {
                        log("RX 20/4 LAUNCH_APP ack (${packet.payload.size}B)")
                    }

                    else -> {
                        log("RX ThirdpartyApp 20/${packet.id} (${packet.payload.size}B)")
                    }
                }
            }

            WEAR_TYPE_MASS -> {
                log("RX MASS 22/${packet.id} (${packet.payload.size}B)")
            }

            else -> {
                log("RX WearPacket ${packet.type}/${packet.id} (${packet.payload.size}B)")
            }
        }
    }

    // -------------------------------------------------------------------------
    // Cleanup & Low-Level Utilities
    // -------------------------------------------------------------------------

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

        pendingL1Ack?.cancel()
        pendingL1Ack = null
        pendingL1AckSeq = -1
        pendingL1StartRsp?.cancel()
        pendingL1StartRsp = null
        for ((_, deferred) in pendingWearReplies) {
            deferred.cancel()
        }
        pendingWearReplies.clear()

        sessionCrypto = null
        installedAppFingerprint = null
        appListFetched = false
        isSideloading.set(false)
    }

    private fun setError(message: String) {
        _status.value = ConnectionStatus.ERROR
        _statusMessage.value = message
        log("ERROR: $message")
    }

    /**
     * CRC-16/ARC: poly=0xA001 (reflected 0x8005), init=0x0000, xorout=0x0000.
     * Returns 0x0000 for empty payload.
     */
    private fun crc16Arc(data: ByteArray, offset: Int, length: Int): Int {
        if (length <= 0) return 0x0000
        var crc = 0x0000
        for (i in offset until offset + length) {
            crc = crc xor (data[i].toInt() and 0xFF)
            for (bit in 0 until 8) {
                crc = if ((crc and 0x0001) != 0) {
                    (crc ushr 1) xor 0xA001
                } else {
                    crc ushr 1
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

    private fun writeU16Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun readU16Le(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun writeU32Le(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = (value and 0xFFL).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFFL).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFFL).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFFL).toByte()
    }

    private fun readU32Le(buf: ByteArray, offset: Int): Long {
        return (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)
    }

    private fun findSequence(data: ByteArray, b0: Byte, b1: Byte): Int {
        for (i in 0 until data.size - 1) {
            if (data[i] == b0 && data[i + 1] == b1) return i
        }
        return -1
    }

    private fun findSequence3(data: ByteArray, b0: Byte, b1: Byte, b2: Byte): Int {
        for (i in 0 until data.size - 2) {
            if (data[i] == b0 && data[i + 1] == b1 && data[i + 2] == b2) return i
        }
        return -1
    }

    private data class RpkManifestInfo(val packageName: String, val versionCode: Int)

    private fun parseRpkManifest(rpkBytes: ByteArray, fallbackPackage: String): RpkManifestInfo {
        return try {
            ZipInputStream(ByteArrayInputStream(rpkBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val entryName = entry.name.lowercase()
                    if (!entry.isDirectory && (entryName == "manifest.json" || entryName.endsWith("/manifest.json"))) {
                        val jsonText = zis.readBytes().toString(Charsets.UTF_8)
                        val obj = JSONObject(jsonText)
                        val pkg = obj.optString("package", "").trim().ifEmpty { fallbackPackage }
                        val ver = obj.optInt("versionCode", FALLBACK_RPK_VERSION_CODE)
                            .takeIf { it > 0 } ?: FALLBACK_RPK_VERSION_CODE
                        return RpkManifestInfo(pkg, ver)
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            RpkManifestInfo(fallbackPackage, FALLBACK_RPK_VERSION_CODE)
        } catch (_: Exception) {
            RpkManifestInfo(fallbackPackage, FALLBACK_RPK_VERSION_CODE)
        }
    }

    // -------------------------------------------------------------------------
    // HKDF-SHA256 Session Key Material ("miwear-auth")
    // -------------------------------------------------------------------------

    private class SessionCrypto(
        val decryptionKey: ByteArray,
        val encryptionKey: ByteArray,
        val decryptionNonce: ByteArray,
        val encryptionNonce: ByteArray
    ) {
        companion object {
            fun derive(authKey16: ByteArray, phoneNonce: ByteArray, watchNonce: ByteArray): SessionCrypto {
                val salt = phoneNonce + watchNonce
                val prk = hmac(salt, authKey16)
                val info = "miwear-auth".toByteArray(Charsets.US_ASCII)
                val t1 = hmac(prk, info + byteArrayOf(0x01))
                val t2 = hmac(prk, t1 + info + byteArrayOf(0x02))
                val okm = t1 + t2 // 64 bytes
                return SessionCrypto(
                    decryptionKey = okm.copyOfRange(0, 16),
                    encryptionKey = okm.copyOfRange(16, 32),
                    decryptionNonce = okm.copyOfRange(32, 36),
                    encryptionNonce = okm.copyOfRange(36, 40)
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
    // Pure-JCA RFC 3610 AES-128-CCM (used for CompanionDevice in Auth Step 2)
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

            val tag = computeCbcMac(aes, nonce, plaintext, aad, tagLength, l)
            val s0 = aes.doFinal(buildCounterBlock(nonce, l, 0))
            val encryptedTag = ByteArray(tagLength) { i ->
                (tag[i].toInt() xor s0[i].toInt()).toByte()
            }

            val output = ByteArray(plaintext.size + tagLength)
            ctrTransform(aes, nonce, l, plaintext, output, 0)
            System.arraycopy(encryptedTag, 0, output, plaintext.size, tagLength)
            return output
        }

        private fun computeCbcMac(
            aes: Cipher,
            nonce: ByteArray,
            plaintext: ByteArray,
            aad: ByteArray,
            tagLength: Int,
            l: Int
        ): ByteArray {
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

            if (aad.isNotEmpty()) {
                val aadBlock = ByteArrayOutputStream(aad.size + 18)
                aadBlock.write((aad.size ushr 8) and 0xFF)
                aadBlock.write(aad.size and 0xFF)
                aadBlock.write(aad)
                val pad = (16 - (aadBlock.size() % 16)) % 16
                repeat(pad) { aadBlock.write(0) }
                x = cbcFold(aes, x, aadBlock.toByteArray())
            }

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
    // Manual Proto2 Wire Codec for Xiaomi WearPacket (Account / ThirdpartyApp / Mass)
    // -------------------------------------------------------------------------

    private object WearProto {
        data class WearPacket(val type: Int, val id: Int, val payloadField: Int, val payload: ByteArray)
        data class BasicInfo(val packageName: String, val fingerprint: ByteArray)
        data class AppItem(
            val packageName: String,
            val fingerprint: ByteArray,
            val versionCode: Int,
            val appName: String
        )
        data class MessageContent(val basicInfo: BasicInfo, val data: ByteArray)
        data class AppInstallResponse(val prepareStatus: Int, val expectedSliceLength: Int)
        data class AppInstallResult(val resultCode: Int, val packageName: String)
        data class MassPrepareResponse(
            val prepareStatus: Int,
            val remainedDataLength: Int,
            val hasRemainedDataLength: Boolean,
            val expectedSliceLength: Int
        )

        fun encodeWearPacket(type: Int, id: Int, payloadField: Int, payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(payload.size + 16)
            writeVarintField(out, 1, type.toLong())
            writeVarintField(out, 2, id.toLong())
            writeBytesField(out, payloadField, payload)
            return out.toByteArray()
        }

        fun decodeWearPacket(bytes: ByteArray): WearPacket? {
            var type = 0
            var id = 0
            var payloadField = 0
            var payload = ByteArray(0)
            val reader = ProtoReader(bytes)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint()
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 0x07L).toInt()
                when {
                    field == 1 && wireType == 0 -> type = reader.readVarint().toInt()
                    field == 2 && wireType == 0 -> id = reader.readVarint().toInt()
                    wireType == 2 && (field == 3 || field == 22 || field == 24) -> {
                        payloadField = field
                        payload = reader.readLengthDelimited()
                    }
                    wireType == 2 && payloadField == 0 -> {
                        payloadField = field
                        payload = reader.readLengthDelimited()
                    }
                    else -> reader.skipField(wireType)
                }
            }
            return if (type != 0) WearPacket(type, id, payloadField, payload) else null
        }

        fun encodeBytesField(fieldNumber: Int, data: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(data.size + 8)
            writeBytesField(out, fieldNumber, data)
            return out.toByteArray()
        }

        fun encodeSubmessageField(fieldNumber: Int, submessage: ByteArray): ByteArray =
            encodeBytesField(fieldNumber, submessage)

        fun encodeThirdpartyField(fieldNumber: Int, submessage: ByteArray): ByteArray =
            encodeBytesField(fieldNumber, submessage)

        fun encodeCompanionDevice(osType: Int, deviceName: String, appCapability: Long): ByteArray {
            // Proto2: MUST emit field 1 = 0 (ANDROID) explicitly!
            val out = ByteArrayOutputStream(32)
            writeVarintField(out, 1, osType.toLong())
            writeBytesField(out, 3, deviceName.toByteArray(Charsets.UTF_8))
            writeVarintField(out, 4, appCapability)
            return out.toByteArray()
        }

        fun encodeAppConfirm(phoneHmac: ByteArray, ccmOut: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(phoneHmac.size + ccmOut.size + 16)
            writeBytesField(out, 1, phoneHmac)
            writeBytesField(out, 2, ccmOut)
            return out.toByteArray()
        }

        fun encodeBasicInfo(packageName: String, fingerprint: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(packageName.length + fingerprint.size + 16)
            writeBytesField(out, 1, packageName.toByteArray(Charsets.UTF_8))
            writeBytesField(out, 2, fingerprint)
            return out.toByteArray()
        }

        fun decodeBasicInfo(bytes: ByteArray): BasicInfo {
            var pkg = ""
            var fp = ByteArray(0)
            val reader = ProtoReader(bytes)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint()
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 0x07L).toInt()
                when {
                    field == 1 && wireType == 2 -> pkg = reader.readLengthDelimited().toString(Charsets.UTF_8)
                    field == 2 && wireType == 2 -> fp = reader.readLengthDelimited()
                    else -> reader.skipField(wireType)
                }
            }
            return BasicInfo(pkg, fp)
        }

        fun encodePhoneAppStatus(basicInfoBytes: ByteArray, status: Int): ByteArray {
            val out = ByteArrayOutputStream(basicInfoBytes.size + 12)
            writeBytesField(out, 1, basicInfoBytes)
            writeVarintField(out, 2, status.toLong())
            return out.toByteArray()
        }

        fun encodeLaunchInfo(basicInfoBytes: ByteArray, pageOrPkg: String): ByteArray {
            val out = ByteArrayOutputStream(basicInfoBytes.size + pageOrPkg.length + 12)
            writeBytesField(out, 1, basicInfoBytes)
            writeBytesField(out, 2, pageOrPkg.toByteArray(Charsets.UTF_8))
            return out.toByteArray()
        }

        fun encodeMessageContent(basicInfoBytes: ByteArray, data: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(basicInfoBytes.size + data.size + 16)
            writeBytesField(out, 1, basicInfoBytes)
            writeBytesField(out, 2, data)
            return out.toByteArray()
        }

        fun decodeMessageContent(bytes: ByteArray): MessageContent {
            var basicInfo = BasicInfo("", ByteArray(0))
            var data = ByteArray(0)
            val reader = ProtoReader(bytes)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint()
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 0x07L).toInt()
                when {
                    field == 1 && wireType == 2 -> basicInfo = decodeBasicInfo(reader.readLengthDelimited())
                    field == 2 && wireType == 2 -> data = reader.readLengthDelimited()
                    else -> reader.skipField(wireType)
                }
            }
            return MessageContent(basicInfo, data)
        }

        fun decodeAppItemList(bytes: ByteArray): List<AppItem> {
            val items = mutableListOf<AppItem>()
            val reader = ProtoReader(bytes)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint()
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 0x07L).toInt()
                if (field == 1 && wireType == 2) {
                    val itemBytes = reader.readLengthDelimited()
                    val item = decodeAppItem(itemBytes)
                    if (item.packageName.isNotEmpty()) {
                        items.add(item)
                    }
                } else {
                    reader.skipField(wireType)
                }
            }
            return items
        }

        private fun decodeAppItem(bytes: ByteArray): AppItem {
            var pkg = ""
            var fp = ByteArray(0)
            var versionCode = 0
            var appName = ""
            val reader = ProtoReader(bytes)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint()
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 0x07L).toInt()
                when {
                    field == 1 && wireType == 2 -> pkg = reader.readLengthDelimited().toString(Charsets.UTF_8)
                    field == 2 && wireType == 2 -> fp = reader.readLengthDelimited()
                    field == 3 && wireType == 0 -> versionCode = reader.readVarint().toInt()
                    field == 5 && wireType == 2 -> appName = reader.readLengthDelimited().toString(Charsets.UTF_8)
                    else -> reader.skipField(wireType)
                }
            }
            return AppItem(pkg, fp, versionCode, appName)
        }

        fun encodeAppInstallRequest(packageName: String, versionCode: Int, size: Int): ByteArray {
            val out = ByteArrayOutputStream(packageName.length + 24)
            writeBytesField(out, 1, packageName.toByteArray(Charsets.UTF_8))
            writeVarintField(out, 2, versionCode.toLong())
            writeVarintField(out, 3, size.toLong())
            return out.toByteArray()
        }

        fun decodeAppInstallResponse(bytes: ByteArray): AppInstallResponse {
            var status = 0
            var sliceLen = 0
            val reader = ProtoReader(bytes)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint()
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 0x07L).toInt()
                when {
                    field == 1 && wireType == 0 -> status = reader.readVarint().toInt()
                    field == 2 && wireType == 0 -> sliceLen = reader.readVarint().toInt()
                    else -> reader.skipField(wireType)
                }
            }
            return AppInstallResponse(status, sliceLen)
        }

        fun decodeAppInstallResult(bytes: ByteArray): AppInstallResult {
            var resultCode = 0
            var hasCode = false
            var pkg = ""
            val reader = ProtoReader(bytes)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint()
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 0x07L).toInt()
                when {
                    field == 1 && wireType == 0 -> {
                        resultCode = reader.readVarint().toInt()
                        hasCode = true
                    }
                    field == 1 && wireType == 2 -> {
                        pkg = reader.readLengthDelimited().toString(Charsets.UTF_8)
                    }
                    field == 2 && wireType == 0 && !hasCode -> {
                        resultCode = reader.readVarint().toInt()
                        hasCode = true
                    }
                    field == 3 && wireType == 0 && !hasCode -> {
                        resultCode = reader.readVarint().toInt()
                        hasCode = true
                    }
                    else -> reader.skipField(wireType)
                }
            }
            return AppInstallResult(resultCode, pkg)
        }

        fun encodeMassPrepareRequest(dataType: Int, md5: ByteArray, totalLength: Int): ByteArray {
            val out = ByteArrayOutputStream(32)
            writeVarintField(out, 1, dataType.toLong())
            writeBytesField(out, 2, md5)
            writeVarintField(out, 3, totalLength.toLong())
            return out.toByteArray()
        }

        fun decodeMassPrepareResponse(bytes: ByteArray): MassPrepareResponse {
            var status = 0
            var remained = 0
            var hasRemained = false
            var sliceLen = 0
            val reader = ProtoReader(bytes)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint()
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 0x07L).toInt()
                when {
                    field == 2 && wireType == 0 -> status = reader.readVarint().toInt()
                    field == 4 && wireType == 0 -> {
                        remained = reader.readVarint().toInt()
                        hasRemained = true
                    }
                    field == 5 && wireType == 0 -> sliceLen = reader.readVarint().toInt()
                    else -> reader.skipField(wireType)
                }
            }
            return MassPrepareResponse(status, remained, hasRemained, sliceLen)
        }

        fun extractFieldBytes(bytes: ByteArray, targetField: Int): ByteArray? {
            val reader = ProtoReader(bytes)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint()
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 0x07L).toInt()
                if (field == targetField && wireType == 2) {
                    return reader.readLengthDelimited()
                }
                reader.skipField(wireType)
            }
            return null
        }

        fun extractFieldVarint(bytes: ByteArray, targetField: Int): Long? {
            val reader = ProtoReader(bytes)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint()
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 0x07L).toInt()
                if (field == targetField && wireType == 0) {
                    return reader.readVarint()
                }
                reader.skipField(wireType)
            }
            return null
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
