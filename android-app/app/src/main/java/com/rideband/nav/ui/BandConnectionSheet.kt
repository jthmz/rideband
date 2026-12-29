package com.rideband.nav.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import com.rideband.nav.ui.theme.RideColors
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

    // Mi Fitness log / txt / zip picker
    val logFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            feedbackBanner = true to "Scanning Mi Fitness log for MAC & 32-hex encryptKey..."
            val parsed = withContext(Dispatchers.IO) {
                extractCredentialsFromUri(context, uri)
            }
            if (parsed != null) {
                macInput = parsed.mac
                keyInput = parsed.encryptKeyHex
                deviceNameInput = parsed.deviceName
                RideMapForegroundService.updateCredentials(parsed)
                feedbackBanner = true to "Extracted ${parsed.deviceName} (${parsed.mac}) + 32-hex key."
            } else {
                feedbackBanner = false to "No MAC + 32-hex encryptKey found in selected file. Try XiaomiWear / MiFitness log."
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
        containerColor = RideColors.CockpitGlass,
        contentColor = RideColors.CrispWhite,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 10.dp)
                    .width(42.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(50))
                    .background(RideColors.HighlightBorder)
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header + Connection Status Pill
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Xiaomi Smart Band 11",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = RideColors.CrispWhite
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = state.connectionMessage,
                        fontSize = 12.sp,
                        color = RideColors.MutedSteel,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                ConnectionBadge(status = state.connectionStatus)
            }

            // Feedback Banner (Log extraction / RPK sideload feedback)
            feedbackBanner?.let { (isOk, msg) ->
                val accent = if (isOk) RideColors.Emerald else RideColors.Amber
                val bg = if (isOk) RideColors.EmeraldMuted else RideColors.AmberMuted
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(bg)
                        .border(1.dp, accent.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = msg,
                        color = RideColors.CrispWhite,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // 3 Connection Modes Segmented Selector
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(RideColors.Obsidian)
                    .border(1.dp, RideColors.SubtleBorder, RoundedCornerShape(14.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                ModeTabButton(
                    title = "Direct BT",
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
                    title = "Interconnect",
                    subtitle = "Notify / SDK",
                    selected = selectedGroup == LinkModeGroup.INTERCONNECT,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        RideMapForegroundService.selectBackend(TransportBackend.INTERCONNECT_SDK)
                    }
                )
                ModeTabButton(
                    title = "Simulator",
                    subtitle = "Desktop WS",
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
                        onMacChange = {
                            macInput = it
                            RideMapForegroundService.updateCredentials(
                                BandCredentials(mac = it.trim(), encryptKeyHex = keyInput.trim(), deviceName = deviceNameInput.trim())
                            )
                        },
                        onKeyChange = {
                            keyInput = it
                            RideMapForegroundService.updateCredentials(
                                BandCredentials(mac = macInput.trim(), encryptKeyHex = it.trim(), deviceName = deviceNameInput.trim())
                            )
                        },
                        onDeviceNameChange = {
                            deviceNameInput = it
                            RideMapForegroundService.updateCredentials(
                                BandCredentials(mac = macInput.trim(), encryptKeyHex = keyInput.trim(), deviceName = it.trim())
                            )
                        },
                        onPickLogFile = { logFilePicker.launch(arrayOf("*/*")) },
                        onTogglePasteBox = { showPasteBox = !showPasteBox },
                        onPastedLogChange = { pastedLogText = it },
                        onParsePastedLog = {
                            val parsed = RideMapForegroundService.parseMiFitnessLogText(pastedLogText)
                            if (parsed != null) {
                                macInput = parsed.mac
                                keyInput = parsed.encryptKeyHex
                                deviceNameInput = parsed.deviceName
                                RideMapForegroundService.updateCredentials(parsed)
                                showPasteBox = false
                                feedbackBanner = true to "Parsed ${parsed.mac} + 32-hex encryptKey from pasted text."
                            } else {
                                feedbackBanner = false to "Could not locate MAC + 32-hex encryptKey in pasted text."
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
                        onPickRpk = { rpkFilePicker.launch(arrayOf("*/*")) }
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
    onMacChange: (String) -> Unit,
    onKeyChange: (String) -> Unit,
    onDeviceNameChange: (String) -> Unit,
    onPickLogFile: () -> Unit,
    onTogglePasteBox: () -> Unit,
    onPastedLogChange: (String) -> Unit,
    onParsePastedLog: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onPickRpk: () -> Unit
) {
    val isConnectedOrBusy = connectionStatus == ConnectionStatus.CONNECTED ||
        connectionStatus == ConnectionStatus.CONNECTING ||
        connectionStatus == ConnectionStatus.AUTHENTICATING

    val cleanHexLen = keyInput.trim().count { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    val keyValid = cleanHexLen == 32 && keyInput.trim().length == 32

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(RideColors.CockpitElevated)
            .border(1.dp, RideColors.SubtleBorder, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // SPP vs BLE transport switch
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SubPillOption(
                label = "SPP Classic (Fast Map)",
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

        // Key Extraction helpers
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onPickLogFile,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, RideColors.ElectricCyan),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = RideColors.ElectricCyan)
            ) {
                Text(
                    text = "Import Log / ZIP",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
            OutlinedButton(
                onClick = onTogglePasteBox,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, RideColors.HighlightBorder),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = RideColors.CrispWhite)
            ) {
                Text(
                    text = if (showPasteBox) "Hide Paste Box" else "Paste Log Text",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
        }

        if (showPasteBox) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = pastedLogText,
                    onValueChange = onPastedLogChange,
                    label = { Text("Paste Mi Fitness / XiaomiWear log snippet") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 84.dp, max = 140.dp),
                    textStyle = RideTextStyles.MonoConsole,
                    colors = cockpitFieldColors()
                )
                Button(
                    onClick = onParsePastedLog,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = RideColors.ElectricCyan,
                        contentColor = RideColors.Obsidian
                    )
                ) {
                    Text("Extract MAC & EncryptKey", fontWeight = FontWeight.ExtraBold)
                }
            }
        }

        // Manual edit fields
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
            colors = cockpitFieldColors()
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
                accentBorder = if (keyValid) RideColors.Emerald else RideColors.ElectricCyan
            )
        )

        // Primary Actions: Connect Band 11 + Sideload .rpk
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = { if (isConnectedOrBusy) onDisconnect() else onConnect() },
                modifier = Modifier
                    .weight(1.35f)
                    .height(48.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isConnectedOrBusy) RideColors.DangerCoral else RideColors.ElectricCyan,
                    contentColor = if (isConnectedOrBusy) RideColors.CrispWhite else RideColors.Obsidian
                )
            ) {
                Text(
                    text = when (connectionStatus) {
                        ConnectionStatus.CONNECTED -> "Disconnect Band"
                        ConnectionStatus.CONNECTING, ConnectionStatus.AUTHENTICATING -> "Cancel Link"
                        else -> "Connect Band 11"
                    },
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 13.sp
                )
            }

            OutlinedButton(
                onClick = onPickRpk,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, RideColors.Emerald),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = RideColors.Emerald)
            ) {
                Text(
                    text = "Sideload .rpk",
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 12.sp,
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
            .clip(RoundedCornerShape(16.dp))
            .background(RideColors.CockpitElevated)
            .border(1.dp, RideColors.SubtleBorder, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "Mi Fitness / Notify Interconnect Checklist",
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
            color = RideColors.CrispWhite
        )
        ChecklistRow("1", "Pair Xiaomi Smart Band 11 in Mi Fitness or Notify for Xiaomi.")
        ChecklistRow("2", "Ensure RideBand Vela app (com.rideband.nav) is installed on the Band.")
        ChecklistRow("3", "Add Xiaomi xms-wearable-lib AAR or enable Notify Broadcast Bridge.")
        ChecklistRow("4", "Keep Bluetooth active — RideBand streams map chunks over Interconnect.")

        Spacer(modifier = Modifier.height(2.dp))
        Button(
            onClick = { if (isConnected) onDisconnect() else onConnect() },
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isConnected) RideColors.DangerCoral else RideColors.ElectricCyan,
                contentColor = if (isConnected) RideColors.CrispWhite else RideColors.Obsidian
            )
        ) {
            Text(
                text = if (isConnected) "Disconnect Interconnect" else "Bind Interconnect Bridge",
                fontWeight = FontWeight.ExtraBold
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
            .clip(RoundedCornerShape(16.dp))
            .background(RideColors.CockpitElevated)
            .border(1.dp, RideColors.SubtleBorder, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "Desktop Band 11 WebSocket Simulator",
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
            color = RideColors.CrispWhite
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
                .clip(RoundedCornerShape(10.dp))
                .background(RideColors.ConsoleSurface)
                .border(1.dp, RideColors.SubtleBorder, RoundedCornerShape(10.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "USB PIXEL 4A FORWARDING TIP",
                style = RideTextStyles.MetricCaption.copy(color = RideColors.ElectricCyan)
            )
            Text(
                text = "adb reverse tcp:8765 tcp:8765",
                style = RideTextStyles.MonoConsole.copy(
                    color = RideColors.Emerald,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp
                )
            )
            Text(
                text = "Run once over USB so 127.0.0.1:8765 reaches your host Band 11 simulator.",
                fontSize = 11.sp,
                color = RideColors.MutedSteel
            )
        }

        Button(
            onClick = { if (isConnectedOrBusy) onDisconnect() else onConnect() },
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isConnectedOrBusy) RideColors.DangerCoral else RideColors.ElectricCyan,
                contentColor = if (isConnectedOrBusy) RideColors.CrispWhite else RideColors.Obsidian
            )
        ) {
            Text(
                text = if (isConnectedOrBusy) "Disconnect Simulator" else "Connect Band 11 Simulator",
                fontWeight = FontWeight.ExtraBold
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
            .clip(RoundedCornerShape(16.dp))
            .background(RideColors.ConsoleSurface)
            .border(1.dp, RideColors.SubtleBorder, RoundedCornerShape(16.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "PROTOCOL & LINK DIAGNOSTICS",
                style = RideTextStyles.MetricCaption.copy(color = RideColors.ElectricCyan)
            )
            Text(
                text = "F#${stats.frameId} · ${String.format(Locale.US, "%.1f", stats.bytes / 1024f)}KB · ${stats.chunks}ch · ${stats.encodeMs}ms/${stats.transferMs}ms",
                style = RideTextStyles.MetricCaption.copy(color = RideColors.MutedSteel)
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(145.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF020408))
                .border(0.75.dp, RideColors.SubtleBorder, RoundedCornerShape(10.dp))
                .padding(8.dp)
                .verticalScroll(logScroll)
        ) {
            if (state.protocolLog.isEmpty()) {
                Text(
                    text = "Awaiting handshake, chunk frames, or ACKs...",
                    style = RideTextStyles.MonoConsole.copy(color = RideColors.DimSteel)
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    state.protocolLog.takeLast(80).forEach { line ->
                        val lineColor = when {
                            line.contains("ERR", ignoreCase = true) ||
                                line.contains("FAIL", ignoreCase = true) -> RideColors.DangerCoral
                            line.contains("ACK", ignoreCase = true) ||
                                line.contains("CONNECTED", ignoreCase = true) ||
                                line.contains("AUTH OK", ignoreCase = true) -> RideColors.Emerald
                            line.contains("TX", ignoreCase = true) ||
                                line.contains("FRAME", ignoreCase = true) ||
                                line.contains("CHUNK", ignoreCase = true) -> RideColors.ElectricCyan
                            else -> RideColors.CrispWhite.copy(alpha = 0.88f)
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
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) RideColors.CockpitElevated else Color.Transparent)
            .border(
                width = 1.dp,
                color = if (selected) RideColors.ElectricCyan else Color.Transparent,
                shape = RoundedCornerShape(10.dp)
            )
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = title,
            fontSize = 12.sp,
            fontWeight = FontWeight.ExtraBold,
            color = if (selected) RideColors.ElectricCyan else RideColors.CrispWhite,
            maxLines = 1
        )
        Text(
            text = subtitle,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = RideColors.MutedSteel,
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
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) RideColors.CyanMuted else RideColors.Obsidian)
            .border(
                width = 1.dp,
                color = if (selected) RideColors.ElectricCyan else RideColors.SubtleBorder,
                shape = RoundedCornerShape(10.dp)
            )
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = if (selected) RideColors.ElectricCyan else RideColors.MutedSteel,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ConnectionBadge(status: ConnectionStatus) {
    val (color, label) = when (status) {
        ConnectionStatus.CONNECTED -> RideColors.Emerald to "CONNECTED"
        ConnectionStatus.CONNECTING -> RideColors.Amber to "CONNECTING"
        ConnectionStatus.AUTHENTICATING -> RideColors.Amber to "AUTH"
        ConnectionStatus.ERROR -> RideColors.DangerCoral to "ERROR"
        ConnectionStatus.DISCONNECTED -> RideColors.DimSteel to "OFFLINE"
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.16f))
            .border(1.dp, color.copy(alpha = 0.65f), RoundedCornerShape(50))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(color)
        )
        Text(
            text = label,
            style = RideTextStyles.MetricCaption.copy(color = color, fontWeight = FontWeight.ExtraBold)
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
                .size(20.dp)
                .clip(CircleShape)
                .background(RideColors.CyanMuted)
                .border(1.dp, RideColors.ElectricCyan.copy(alpha = 0.6f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = step,
                fontSize = 10.sp,
                fontWeight = FontWeight.ExtraBold,
                color = RideColors.ElectricCyan
            )
        }
        Text(
            text = text,
            fontSize = 12.sp,
            color = RideColors.CrispWhite.copy(alpha = 0.9f),
            lineHeight = 17.sp,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun cockpitFieldColors(accentBorder: Color = RideColors.ElectricCyan) =
    OutlinedTextFieldDefaults.colors(
        focusedBorderColor = accentBorder,
        unfocusedBorderColor = RideColors.SubtleBorder,
        focusedTextColor = RideColors.CrispWhite,
        unfocusedTextColor = RideColors.CrispWhite,
        focusedContainerColor = RideColors.Obsidian,
        unfocusedContainerColor = RideColors.Obsidian,
        cursorColor = RideColors.ElectricCyan,
        focusedLabelColor = accentBorder,
        unfocusedLabelColor = RideColors.MutedSteel
    )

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
                        val parsed = RideMapForegroundService.parseMiFitnessLogText(content)
                        if (parsed != null) return parsed
                    }
                    entry = zis.nextEntry
                }
            }
            null
        } else {
            val content = readBoundedText(buffered, maxBytes = 6 * 1024 * 1024)
            RideMapForegroundService.parseMiFitnessLogText(content)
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
