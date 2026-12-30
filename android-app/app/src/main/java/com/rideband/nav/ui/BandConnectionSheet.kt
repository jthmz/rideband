package com.rideband.nav.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rideband.nav.model.BandCredentials
import com.rideband.nav.model.ConnectionStatus
import com.rideband.nav.model.RideUiState
import com.rideband.nav.model.TransportBackend
import com.rideband.nav.service.RideMapForegroundService
import com.rideband.nav.ui.theme.MaxapacityColors
import com.rideband.nav.ui.theme.RideTextStyles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipInputStream

private enum class LinkModeGroup {
    DIRECT_BT,
    INTERCONNECT,
    SIMULATOR
}

private val KEY_FALLBACK_REGEX = Regex(
    """(?:encryptKey|authKey|secretKey|token|key)["']?\s*[:=]\s*["']?([0-9a-fA-F]{32})["']?""",
    RegexOption.IGNORE_CASE
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BandConnectionSheet(
    state: RideUiState,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var macInput by remember(state.credentials.mac) { mutableStateOf(state.credentials.mac) }
    var keyInput by remember(state.credentials.encryptKeyHex) { mutableStateOf(state.credentials.encryptKeyHex) }
    var deviceNameInput by remember(state.credentials.deviceName) { mutableStateOf(state.credentials.deviceName) }
    var simulatorUrlInput by remember(state.simulatorUrl) { mutableStateOf(state.simulatorUrl) }

    var showPasteBox by remember { mutableStateOf(false) }
    var pastedLogText by remember { mutableStateOf("") }
    var feedbackBanner by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    val selectedGroup = when (state.backend) {
        TransportBackend.XIAOMI_DIRECT_SPP, TransportBackend.XIAOMI_DIRECT_BLE -> LinkModeGroup.DIRECT_BT
        TransportBackend.INTERCONNECT_SDK -> LinkModeGroup.INTERCONNECT
        TransportBackend.SIMULATOR_WS -> LinkModeGroup.SIMULATOR
    }

    // Mi Fitness log / txt / zip picker — extracts 32-hex encryptKey while preserving auto-detected MAC
    val logFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            feedbackBanner = true to "Scanning Mi Fitness log for 32-hex encryptKey..."
            val existingMac = macInput.trim()
            val existingName = deviceNameInput.trim()
            val parsed = withContext(Dispatchers.IO) {
                extractCredentialsFromUri(context, uri)
            }
            if (parsed != null && (parsed.encryptKeyHex.isNotBlank() || parsed.mac.isNotBlank())) {
                val mergedMac = existingMac.ifBlank { parsed.mac.trim() }
                val mergedKey = parsed.encryptKeyHex.trim().ifBlank { keyInput.trim() }
                val mergedName = existingName.ifBlank {
                    parsed.deviceName.trim().ifBlank { "Xiaomi Smart Band 11" }
                }
                val merged = BandCredentials(
                    mac = mergedMac,
                    encryptKeyHex = mergedKey,
                    deviceName = mergedName
                )
                macInput = merged.mac
                keyInput = merged.encryptKeyHex
                deviceNameInput = merged.deviceName
                RideMapForegroundService.updateCredentials(merged)

                val macNote = if (existingMac.isNotBlank()) "MAC preserved ($mergedMac)" else "MAC $mergedMac"
                feedbackBanner = true to "Imported 32-hex encryptKey · $macNote"
            } else {
                feedbackBanner = false to "No 32-hex encryptKey found in selected file. Choose XiaomiFit.main.log or ZIP."
            }
        }
    }

    // Vela Quick App .rpk picker for sideloading
    val rpkFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val fileName = queryDisplayName(context, uri) ?: "rideband.rpk"
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("Unable to open selected file")
                    fileName to bytes
                }
            }
            result.onSuccess { (fileName, bytes) ->
                RideMapForegroundService.sideloadRpk(context, bytes)
                val kb = String.format(Locale.US, "%.1f KB", bytes.size / 1024f)
                feedbackBanner = true to "Queued sideload of $fileName ($kb) to Band 11."
            }.onFailure { err ->
                feedbackBanner = false to "Failed reading .rpk: ${err.message ?: "unknown error"}"
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp),
        containerColor = MaxapacityColors.GraphiteBg,
        contentColor = MaxapacityColors.WarmInk,
        dragHandle = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .background(MaxapacityColors.VoltageGradient)
                )
                Box(
                    modifier = Modifier
                        .padding(vertical = 10.dp)
                        .width(44.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(MaxapacityColors.GraphiteBorderStrong)
                )
            }
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp)
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header + MAXAPACITY Wordmark + Connection Status Badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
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
                            text = "MAXAPACITY // LINK CONSOLE",
                            style = RideTextStyles.BrandWordmark.copy(fontSize = 10.sp)
                        )
                    }
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "XIAOMI SMART BAND 11",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 1.2.sp,
                        color = MaxapacityColors.WarmInk
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = state.connectionMessage,
                        fontSize = 11.5.sp,
                        color = MaxapacityColors.MutedGraphite,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                ConnectionBadge(status = state.connectionStatus)
            }

            // Feedback Banner (Auto-Detect / Log Extraction / Sideload / Launch)
            feedbackBanner?.let { (isOk, msg) ->
                val accent = if (isOk) MaxapacityColors.OkEmerald else MaxapacityColors.WarnAmber
                val bg = if (isOk) MaxapacityColors.OkEmeraldMuted else MaxapacityColors.WarnAmberMuted
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(bg)
                        .border(1.5.dp, accent.copy(alpha = 0.75f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = msg,
                        color = MaxapacityColors.WarmInk,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // 3 Connection Modes Segmented Selector
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaxapacityColors.CockpitDeep)
                    .border(1.dp, MaxapacityColors.GraphiteBorder, RoundedCornerShape(10.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                ModeTabButton(
                    title = "DIRECT BT",
                    subtitle = "SPP / BLE",
                    selected = selectedGroup == LinkModeGroup.DIRECT_BT,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (selectedGroup != LinkModeGroup.DIRECT_BT) {
                            RideMapForegroundService.selectBackend(TransportBackend.XIAOMI_DIRECT_SPP)
                        }
                    }
                )
                ModeTabButton(
                    title = "INTERCONNECT",
                    subtitle = "NOTIFY / SDK",
                    selected = selectedGroup == LinkModeGroup.INTERCONNECT,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        RideMapForegroundService.selectBackend(TransportBackend.INTERCONNECT_SDK)
                    }
                )
                ModeTabButton(
                    title = "SIMULATOR",
                    subtitle = "DESKTOP WS",
                    selected = selectedGroup == LinkModeGroup.SIMULATOR,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        RideMapForegroundService.selectBackend(TransportBackend.SIMULATOR_WS)
                    }
                )
            }

            // Mode-specific Configuration Card
            when (selectedGroup) {
                LinkModeGroup.DIRECT_BT -> {
                    DirectBluetoothPanel(
                        backend = state.backend,
                        connectionStatus = state.connectionStatus,
                        macInput = macInput,
                        keyInput = keyInput,
                        deviceNameInput = deviceNameInput,
                        showPasteBox = showPasteBox,
                        pastedLogText = pastedLogText,
                        onSelectTransport = { RideMapForegroundService.selectBackend(it) },
                        onAutoDetectBand = {
                            val detected = RideMapForegroundService.autoDetectBondedBand(context)
                            if (detected != null) {
                                val mergedMac = detected.mac.trim()
                                val mergedKey = detected.encryptKeyHex.trim().ifBlank { keyInput.trim() }
                                val mergedName = detected.deviceName.trim().ifBlank { "Xiaomi Smart Band 11" }
                                val merged = BandCredentials(
                                    mac = mergedMac,
                                    encryptKeyHex = mergedKey,
                                    deviceName = mergedName
                                )
                                macInput = merged.mac
                                keyInput = merged.encryptKeyHex
                                deviceNameInput = merged.deviceName
                                RideMapForegroundService.updateCredentials(merged)
                                val msg = "Detected ${merged.deviceName} (${merged.mac})"
                                feedbackBanner = true to msg
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            } else {
                                val msg = "No bonded Xiaomi Smart Band 11 found. Pair in Bluetooth / Mi Fitness first."
                                feedbackBanner = false to msg
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onMacChange = {
                            macInput = it
                            RideMapForegroundService.updateCredentials(
                                BandCredentials(
                                    mac = it.trim(),
                                    encryptKeyHex = keyInput.trim(),
                                    deviceName = deviceNameInput.trim()
                                )
                            )
                        },
                        onKeyChange = {
                            keyInput = it
                            RideMapForegroundService.updateCredentials(
                                BandCredentials(
                                    mac = macInput.trim(),
                                    encryptKeyHex = it.trim(),
                                    deviceName = deviceNameInput.trim()
                                )
                            )
                        },
                        onDeviceNameChange = {
                            deviceNameInput = it
                            RideMapForegroundService.updateCredentials(
                                BandCredentials(
                                    mac = macInput.trim(),
                                    encryptKeyHex = keyInput.trim(),
                                    deviceName = it.trim()
                                )
                            )
                        },
                        onPickLogFile = { logFilePicker.launch(arrayOf("*/*")) },
                        onTogglePasteBox = { showPasteBox = !showPasteBox },
                        onPastedLogChange = { pastedLogText = it },
                        onParsePastedLog = {
                            val parsed = parseLogTextWithFallback(pastedLogText)
                            if (parsed != null && (parsed.encryptKeyHex.isNotBlank() || parsed.mac.isNotBlank())) {
                                val mergedMac = macInput.trim().ifBlank { parsed.mac.trim() }
                                val mergedKey = parsed.encryptKeyHex.trim().ifBlank { keyInput.trim() }
                                val mergedName = deviceNameInput.trim().ifBlank {
                                    parsed.deviceName.trim().ifBlank { "Xiaomi Smart Band 11" }
                                }
                                val merged = BandCredentials(
                                    mac = mergedMac,
                                    encryptKeyHex = mergedKey,
                                    deviceName = mergedName
                                )
                                macInput = merged.mac
                                keyInput = merged.encryptKeyHex
                                deviceNameInput = merged.deviceName
                                RideMapForegroundService.updateCredentials(merged)
                                showPasteBox = false
                                feedbackBanner = true to "Extracted 32-hex encryptKey (${merged.mac.ifBlank { "set MAC" }})."
                            } else {
                                feedbackBanner = false to "Could not locate MAC or 32-hex encryptKey in pasted text."
                            }
                        },
                        onConnect = {
                            RideMapForegroundService.updateCredentials(
                                BandCredentials(
                                    mac = macInput.trim(),
                                    encryptKeyHex = keyInput.trim(),
                                    deviceName = deviceNameInput.trim().ifEmpty { "Xiaomi Smart Band 11" }
                                )
                            )
                            RideMapForegroundService.connectBand(context)
                        },
                        onDisconnect = { RideMapForegroundService.disconnectBand() },
                        onPickRpk = { rpkFilePicker.launch(arrayOf("*/*")) },
                        onLaunchBandApp = {
                            RideMapForegroundService.launchBandApp()
                            val msg = "Sent Launch Band App command to Band 11."
                            feedbackBanner = true to msg
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    )
                }

                LinkModeGroup.INTERCONNECT -> {
                    InterconnectPanel(
                        connectionStatus = state.connectionStatus,
                        onConnect = { RideMapForegroundService.connectBand(context) },
                        onDisconnect = { RideMapForegroundService.disconnectBand() }
                    )
                }

                LinkModeGroup.SIMULATOR -> {
                    SimulatorPanel(
                        simulatorUrl = simulatorUrlInput,
                        connectionStatus = state.connectionStatus,
                        onUrlChange = {
                            simulatorUrlInput = it
                            RideMapForegroundService.updateSimulatorUrl(it.trim())
                        },
                        onConnect = {
                            RideMapForegroundService.updateSimulatorUrl(simulatorUrlInput.trim())
                            RideMapForegroundService.connectBand(context)
                        },
                        onDisconnect = { RideMapForegroundService.disconnectBand() }
                    )
                }
            }

            // Live Protocol & Link Diagnostics Console
            ProtocolDiagnosticsConsole(state = state)
        }
    }
}

@Composable
private fun DirectBluetoothPanel(
    backend: TransportBackend,
    connectionStatus: ConnectionStatus,
    macInput: String,
    keyInput: String,
    deviceNameInput: String,
    showPasteBox: Boolean,
    pastedLogText: String,
    onSelectTransport: (TransportBackend) -> Unit,
    onAutoDetectBand: () -> Unit,
    onMacChange: (String) -> Unit,
    onKeyChange: (String) -> Unit,
    onDeviceNameChange: (String) -> Unit,
    onPickLogFile: () -> Unit,
    onTogglePasteBox: () -> Unit,
    onPastedLogChange: (String) -> Unit,
    onParsePastedLog: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onPickRpk: () -> Unit,
    onLaunchBandApp: () -> Unit
) {
    val isConnectedOrBusy = connectionStatus == ConnectionStatus.CONNECTED ||
        connectionStatus == ConnectionStatus.CONNECTING ||
        connectionStatus == ConnectionStatus.AUTHENTICATING

    val cleanHexLen = keyInput.trim().count { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    val keyValid = cleanHexLen == 32 && keyInput.trim().length == 32

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaxapacityColors.GraphiteCard)
            .border(1.dp, MaxapacityColors.GraphiteBorder, RoundedCornerShape(12.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        // 3-Step Band 11 Quick Setup Guide
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(MaxapacityColors.CockpitDeep)
                .border(1.dp, MaxapacityColors.GraphiteBorder, RoundedCornerShape(8.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "BAND 11 DIRECT SETUP // 3 STEPS",
                style = RideTextStyles.SectionHeader.copy(
                    color = MaxapacityColors.VoltageYellow,
                    fontSize = 10.sp
                )
            )
            ChecklistRow("1", "Tap Auto-Detect Bonded Band 11 to grab your Band 11 MAC.")
            ChecklistRow("2", "Tap Import Mi Fitness Log (XiaomiFit.main.log in Downloads) for 32-hex encryptKey.")
            ChecklistRow("3", "Force-stop Mi Fitness → Connect Band 11 & Sideload .rpk.")
        }

        // SPP vs BLE transport switch
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SubPillOption(
                label = "SPP CLASSIC (FAST)",
                selected = backend == TransportBackend.XIAOMI_DIRECT_SPP,
                modifier = Modifier.weight(1f),
                onClick = { onSelectTransport(TransportBackend.XIAOMI_DIRECT_SPP) }
            )
            SubPillOption(
                label = "BLE GATT",
                selected = backend == TransportBackend.XIAOMI_DIRECT_BLE,
                modifier = Modifier.weight(1f),
                onClick = { onSelectTransport(TransportBackend.XIAOMI_DIRECT_BLE) }
            )
        }

        // Prominent Voltage Yellow One-Tap Auto-Detect Bonded Band 11 CTA
        Button(
            onClick = onAutoDetectBand,
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp),
            shape = RoundedCornerShape(9.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaxapacityColors.VoltageYellow,
                contentColor = MaxapacityColors.DarkInk
            )
        ) {
            Text(
                text = "AUTO-DETECT BONDED BAND 11",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 1.4.sp,
                maxLines = 1
            )
        }

        // Import Mi Fitness Log + Paste Log Text Helpers
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onPickLogFile,
                modifier = Modifier.weight(1.15f),
                shape = RoundedCornerShape(9.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                border = BorderStroke(1.5.dp, MaxapacityColors.TronCyan),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaxapacityColors.TronCyan)
            ) {
                Text(
                    text = "IMPORT MI FITNESS LOG",
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.8.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            OutlinedButton(
                onClick = onTogglePasteBox,
                modifier = Modifier.weight(0.85f),
                shape = RoundedCornerShape(9.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                border = BorderStroke(1.dp, MaxapacityColors.GraphiteBorderStrong),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaxapacityColors.ChromeSilver)
            ) {
                Text(
                    text = if (showPasteBox) "HIDE PASTE" else "PASTE LOG",
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.8.sp,
                    maxLines = 1
                )
            }
        }

        if (showPasteBox) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = pastedLogText,
                    onValueChange = onPastedLogChange,
                    label = { Text("Paste XiaomiFit.main.log snippet") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 84.dp, max = 140.dp),
                    textStyle = RideTextStyles.MonoConsole,
                    colors = cockpitFieldColors()
                )
                Button(
                    onClick = onParsePastedLog,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaxapacityColors.TronCyan,
                        contentColor = MaxapacityColors.DarkInk
                    )
                ) {
                    Text(
                        text = "EXTRACT ENCRYPTKEY",
                        fontWeight = FontWeight.Black,
                        letterSpacing = 1.2.sp
                    )
                }
            }
        }

        // Manual / Auto-Filled Credentials
        OutlinedTextField(
            value = deviceNameInput,
            onValueChange = onDeviceNameChange,
            label = { Text("Band Name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = cockpitFieldColors()
        )

        OutlinedTextField(
            value = macInput,
            onValueChange = onMacChange,
            label = { Text("Bluetooth MAC (AA:BB:CC:DD:EE:FF)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            textStyle = RideTextStyles.MonoConsole.copy(fontSize = 13.sp),
            colors = cockpitFieldColors(
                accentBorder = if (macInput.trim().length >= 17) {
                    MaxapacityColors.VoltageYellow
                } else {
                    MaxapacityColors.TronCyan
                }
            )
        )

        OutlinedTextField(
            value = keyInput,
            onValueChange = onKeyChange,
            label = {
                Text(
                    if (keyValid) "EncryptKey (32/32 hex ✓)"
                    else "EncryptKey ($cleanHexLen/32 hex chars)"
                )
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            textStyle = RideTextStyles.MonoConsole.copy(fontSize = 12.sp),
            colors = cockpitFieldColors(
                accentBorder = if (keyValid) MaxapacityColors.OkEmerald else MaxapacityColors.TronCyan
            )
        )

        // Primary Connect Band 11 CTA (Voltage Yellow -> Tron Cyan gradient, Alert Red when connected/busy)
        val connectShape = RoundedCornerShape(10.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(connectShape)
                .background(
                    if (isConnectedOrBusy) MaxapacityColors.AlertGradient
                    else MaxapacityColors.VoltageGradient
                )
                .clickable { if (isConnectedOrBusy) onDisconnect() else onConnect() },
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = when (connectionStatus) {
                    ConnectionStatus.CONNECTED -> "DISCONNECT BAND 11"
                    ConnectionStatus.CONNECTING, ConnectionStatus.AUTHENTICATING -> "CANCEL LINK"
                    else -> "CONNECT BAND 11"
                },
                fontWeight = FontWeight.Black,
                fontSize = 13.5.sp,
                letterSpacing = 1.5.sp,
                color = if (isConnectedOrBusy) MaxapacityColors.WarmInk else MaxapacityColors.DarkInk
            )
        }

        // Secondary Hardware Actions: Sideload .rpk + Launch Band App
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onPickRpk,
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp),
                shape = RoundedCornerShape(9.dp),
                contentPadding = PaddingValues(horizontal = 8.dp),
                border = BorderStroke(1.5.dp, MaxapacityColors.TronCyan),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaxapacityColors.TronCyan)
            ) {
                Text(
                    text = "SIDELOAD .RPK",
                    fontWeight = FontWeight.Black,
                    fontSize = 11.sp,
                    letterSpacing = 1.0.sp,
                    maxLines = 1
                )
            }

            OutlinedButton(
                onClick = onLaunchBandApp,
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp),
                shape = RoundedCornerShape(9.dp),
                contentPadding = PaddingValues(horizontal = 8.dp),
                border = BorderStroke(1.5.dp, MaxapacityColors.VoltageYellow),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaxapacityColors.VoltageYellow)
            ) {
                Text(
                    text = "LAUNCH BAND APP",
                    fontWeight = FontWeight.Black,
                    fontSize = 11.sp,
                    letterSpacing = 1.0.sp,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun InterconnectPanel(
    connectionStatus: ConnectionStatus,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit
) {
    val isConnected = connectionStatus == ConnectionStatus.CONNECTED
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaxapacityColors.GraphiteCard)
            .border(1.dp, MaxapacityColors.GraphiteBorder, RoundedCornerShape(12.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "MI FITNESS / NOTIFY INTERCONNECT",
            style = RideTextStyles.SectionHeader.copy(color = MaxapacityColors.VoltageYellow)
        )
        ChecklistRow("1", "Pair Xiaomi Smart Band 11 in Mi Fitness or Notify for Xiaomi.")
        ChecklistRow("2", "Ensure MAXAPACITY Nav Vela app (com.rideband.nav) is installed on the Band.")
        ChecklistRow("3", "Add Xiaomi xms-wearable-lib AAR or enable Notify Broadcast Bridge.")
        ChecklistRow("4", "Keep Bluetooth active — map chunks stream automatically over Interconnect.")

        Spacer(modifier = Modifier.height(2.dp))
        Button(
            onClick = { if (isConnected) onDisconnect() else onConnect() },
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp),
            shape = RoundedCornerShape(9.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isConnected) MaxapacityColors.ErrorRed else MaxapacityColors.VoltageYellow,
                contentColor = if (isConnected) MaxapacityColors.WarmInk else MaxapacityColors.DarkInk
            )
        ) {
            Text(
                text = if (isConnected) "DISCONNECT INTERCONNECT" else "BIND INTERCONNECT BRIDGE",
                fontWeight = FontWeight.Black,
                letterSpacing = 1.3.sp
            )
        }
    }
}

@Composable
private fun SimulatorPanel(
    simulatorUrl: String,
    connectionStatus: ConnectionStatus,
    onUrlChange: (String) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit
) {
    val isConnectedOrBusy = connectionStatus == ConnectionStatus.CONNECTED ||
        connectionStatus == ConnectionStatus.CONNECTING
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaxapacityColors.GraphiteCard)
            .border(1.dp, MaxapacityColors.GraphiteBorder, RoundedCornerShape(12.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "DESKTOP BAND 11 WEBSOCKET SIMULATOR",
            style = RideTextStyles.SectionHeader.copy(color = MaxapacityColors.VoltageYellow)
        )
        OutlinedTextField(
            value = simulatorUrl,
            onValueChange = onUrlChange,
            label = { Text("Simulator WebSocket URL") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            textStyle = RideTextStyles.MonoConsole.copy(fontSize = 13.sp),
            colors = cockpitFieldColors()
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(MaxapacityColors.ConsoleDeep)
                .border(1.dp, MaxapacityColors.GraphiteBorder, RoundedCornerShape(8.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "USB PIXEL 4A FORWARDING TIP",
                style = RideTextStyles.MetricCaption.copy(color = MaxapacityColors.TronCyan)
            )
            Text(
                text = "adb reverse tcp:8765 tcp:8765",
                style = RideTextStyles.MonoConsole.copy(
                    color = MaxapacityColors.VoltageYellow,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp
                )
            )
            Text(
                text = "Run once over USB so 127.0.0.1:8765 reaches your host Band 11 simulator.",
                fontSize = 11.sp,
                color = MaxapacityColors.MutedGraphite
            )
        }

        Button(
            onClick = { if (isConnectedOrBusy) onDisconnect() else onConnect() },
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp),
            shape = RoundedCornerShape(9.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isConnectedOrBusy) MaxapacityColors.ErrorRed else MaxapacityColors.TronCyan,
                contentColor = if (isConnectedOrBusy) MaxapacityColors.WarmInk else MaxapacityColors.DarkInk
            )
        ) {
            Text(
                text = if (isConnectedOrBusy) "DISCONNECT SIMULATOR" else "CONNECT BAND 11 SIMULATOR",
                fontWeight = FontWeight.Black,
                letterSpacing = 1.3.sp
            )
        }
    }
}

@Composable
private fun ProtocolDiagnosticsConsole(state: RideUiState) {
    val stats = state.frameStats
    val logScroll = rememberScrollState()

    LaunchedEffect(state.protocolLog.size) {
        logScroll.animateScrollTo(logScroll.maxValue)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaxapacityColors.ConsoleDeep)
            .border(1.dp, MaxapacityColors.GraphiteBorder, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "PROTOCOL DIAGNOSTICS",
                style = RideTextStyles.MetricCaption.copy(color = MaxapacityColors.TronCyan)
            )
            Text(
                text = "F#${stats.frameId} · ${String.format(Locale.US, "%.1f", stats.bytes / 1024f)}KB · ${stats.chunks}CH · ${stats.encodeMs}ms/${stats.transferMs}ms",
                style = RideTextStyles.MetricCaption.copy(
                    color = MaxapacityColors.MutedGraphite,
                    letterSpacing = 0.4.sp
                )
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(140.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF050507))
                .border(0.75.dp, MaxapacityColors.GraphiteBorder, RoundedCornerShape(8.dp))
                .padding(8.dp)
                .verticalScroll(logScroll)
        ) {
            if (state.protocolLog.isEmpty()) {
                Text(
                    text = "Awaiting handshake, chunk frames, or ACKs...",
                    style = RideTextStyles.MonoConsole.copy(color = MaxapacityColors.DimGraphite)
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    state.protocolLog.takeLast(80).forEach { line ->
                        val lineColor = when {
                            line.contains("ERR", ignoreCase = true) ||
                                line.contains("FAIL", ignoreCase = true) -> MaxapacityColors.ErrorRed
                            line.contains("ACK", ignoreCase = true) ||
                                line.contains("CONNECTED", ignoreCase = true) ||
                                line.contains("AUTH OK", ignoreCase = true) -> MaxapacityColors.OkEmerald
                            line.contains("TX", ignoreCase = true) ||
                                line.contains("FRAME", ignoreCase = true) ||
                                line.contains("CHUNK", ignoreCase = true) -> MaxapacityColors.TronCyan
                            line.contains("LAUNCH", ignoreCase = true) ||
                                line.contains("DETECT", ignoreCase = true) -> MaxapacityColors.VoltageYellow
                            else -> MaxapacityColors.WarmInk.copy(alpha = 0.88f)
                        }
                        Text(
                            text = line,
                            style = RideTextStyles.MonoConsole.copy(
                                color = lineColor,
                                fontFamily = FontFamily.Monospace
                            )
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ModeTabButton(
    title: String,
    subtitle: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(if (selected) MaxapacityColors.GraphiteCard else Color.Transparent)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) MaxapacityColors.VoltageYellow else Color.Transparent,
                shape = shape
            )
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = title,
            fontSize = 11.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = 1.0.sp,
            color = if (selected) MaxapacityColors.VoltageYellow else MaxapacityColors.WarmInk,
            maxLines = 1
        )
        Text(
            text = subtitle,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.8.sp,
            color = if (selected) MaxapacityColors.TronCyan else MaxapacityColors.MutedGraphite,
            maxLines = 1
        )
    }
}

@Composable
private fun SubPillOption(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(if (selected) MaxapacityColors.TronCyanMuted else MaxapacityColors.CockpitDeep)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) MaxapacityColors.TronCyan else MaxapacityColors.GraphiteBorder,
                shape = shape
            )
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = 1.0.sp,
            color = if (selected) MaxapacityColors.TronCyan else MaxapacityColors.MutedGraphite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ConnectionBadge(status: ConnectionStatus) {
    val (color, label) = when (status) {
        ConnectionStatus.CONNECTED -> MaxapacityColors.OkEmerald to "CONNECTED"
        ConnectionStatus.CONNECTING -> MaxapacityColors.WarnAmber to "LINKING"
        ConnectionStatus.AUTHENTICATING -> MaxapacityColors.WarnAmber to "AUTH"
        ConnectionStatus.ERROR -> MaxapacityColors.ErrorRed to "ERROR"
        ConnectionStatus.DISCONNECTED -> MaxapacityColors.DimGraphite to "OFFLINE"
    }
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(color.copy(alpha = 0.16f))
            .border(1.5.dp, color.copy(alpha = 0.75f), shape)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.5.dp)
                .clip(CircleShape)
                .background(color)
        )
        Text(
            text = label,
            style = RideTextStyles.MetricCaption.copy(
                color = color,
                fontWeight = FontWeight.Black,
                letterSpacing = 1.2.sp
            )
        )
    }
}

@Composable
private fun ChecklistRow(step: String, text: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .size(19.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(MaxapacityColors.VoltageYellowMuted)
                .border(1.dp, MaxapacityColors.VoltageYellow.copy(alpha = 0.7f), RoundedCornerShape(5.dp)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = step,
                fontSize = 10.sp,
                fontWeight = FontWeight.Black,
                color = MaxapacityColors.VoltageYellow
            )
        }
        Text(
            text = text,
            fontSize = 11.5.sp,
            color = MaxapacityColors.WarmInk.copy(alpha = 0.90f),
            lineHeight = 16.sp,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun cockpitFieldColors(accentBorder: Color = MaxapacityColors.TronCyan) =
    OutlinedTextFieldDefaults.colors(
        focusedBorderColor = accentBorder,
        unfocusedBorderColor = MaxapacityColors.GraphiteBorder,
        focusedTextColor = MaxapacityColors.WarmInk,
        unfocusedTextColor = MaxapacityColors.WarmInk,
        focusedContainerColor = MaxapacityColors.CockpitDeep,
        unfocusedContainerColor = MaxapacityColors.CockpitDeep,
        cursorColor = MaxapacityColors.VoltageYellow,
        focusedLabelColor = accentBorder,
        unfocusedLabelColor = MaxapacityColors.MutedGraphite
    )

private fun parseLogTextWithFallback(content: String): BandCredentials? {
    val parsed = RideMapForegroundService.parseMiFitnessLogText(content)
    if (parsed != null) return parsed
    val keyMatch = KEY_FALLBACK_REGEX.find(content)?.groupValues?.getOrNull(1)
    return if (!keyMatch.isNullOrBlank()) {
        BandCredentials(
            mac = "",
            encryptKeyHex = keyMatch.lowercase(Locale.US),
            deviceName = "Xiaomi Smart Band 11"
        )
    } else {
        null
    }
}

private fun extractCredentialsFromUri(context: Context, uri: Uri): BandCredentials? {
    val resolver = context.contentResolver
    val rawStream = resolver.openInputStream(uri) ?: return null
    return rawStream.use { stream ->
        val buffered = BufferedInputStream(stream)
        buffered.mark(4)
        val header = ByteArray(4)
        val readCount = buffered.read(header)
        buffered.reset()

        val isZip = readCount >= 2 && header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()
        if (isZip) {
            ZipInputStream(buffered).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val content = readBoundedText(zis, maxBytes = 4 * 1024 * 1024)
                        val parsed = parseLogTextWithFallback(content)
                        if (parsed != null) return parsed
                    }
                    entry = zis.nextEntry
                }
            }
            null
        } else {
            val content = readBoundedText(buffered, maxBytes = 6 * 1024 * 1024)
            parseLogTextWithFallback(content)
        }
    }
}

private fun readBoundedText(input: java.io.InputStream, maxBytes: Int): String {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0
    while (total < maxBytes) {
        val toRead = minOf(buf.size, maxBytes - total)
        val n = input.read(buf, 0, toRead)
        if (n <= 0) break
        out.write(buf, 0, n)
        total += n
    }
    return String(out.toByteArray(), StandardCharsets.UTF_8)
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
    }.getOrNull()
}
