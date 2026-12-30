package com.hotspotbridge.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ScreenShare
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hotspotbridge.core.AudioStats
import com.hotspotbridge.core.AuthMode
import com.hotspotbridge.core.BridgeConstants
import com.hotspotbridge.core.BridgeUiState
import com.hotspotbridge.core.ConnectedDeviceSnapshot
import com.hotspotbridge.core.ModuleDescriptor
import com.hotspotbridge.core.PendingPairRequest
import com.hotspotbridge.core.ScreenControlMode
import com.hotspotbridge.core.ScreenControlStats
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HotspotBridgeScreen(
    state: BridgeUiState,
    onToggleService: () -> Unit,
    onRefreshNetwork: () -> Unit,
    onSetAuthMode: (AuthMode) -> Unit,
    onRegeneratePin: () -> Unit,
    onSavePassword: (String) -> Unit,
    onJitterBufferChange: (Int) -> Unit,
    onAutoJitterBufferChange: (Boolean) -> Unit,
    onLowLatencyAudioChange: (Boolean) -> Unit,
    onScreenControlModeChange: (ScreenControlMode) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestProjectionConsent: () -> Unit,
    onAcceptPair: (String) -> Unit,
    onRejectPair: (String) -> Unit,
    onRevokeDevice: (String) -> Unit,
    onToggleModulePermission: (String, String, Boolean) -> Unit
) {
    val context = LocalContext.current

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                ),
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.WifiTethering,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(
                                text = "HotspotBridge",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = if (state.isRunning) "TLS server active" else "Server stopped",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                actions = {
                    StatusPill(isRunning = state.isRunning)
                    Spacer(Modifier.width(12.dp))
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            ServerNetworkCard(
                state = state,
                onToggleService = onToggleService,
                onRefreshNetwork = onRefreshNetwork,
                onCopy = { label, value -> copyToClipboard(context, label, value) }
            )

            CredentialsCard(
                state = state,
                onSetAuthMode = onSetAuthMode,
                onRegeneratePin = onRegeneratePin,
                onSavePassword = onSavePassword,
                onCopy = { label, value -> copyToClipboard(context, label, value) }
            )

            ConnectedDevicesCard(
                devices = state.connectedDevices,
                modules = state.modules,
                onRevokeDevice = onRevokeDevice,
                onToggleModulePermission = onToggleModulePermission
            )

            AudioOutCard(
                stats = state.audioStats,
                jitterBufferMs = state.jitterBufferMs,
                autoJitterBuffer = state.autoJitterBuffer,
                lowLatencyAudio = state.lowLatencyAudio,
                onJitterBufferChange = onJitterBufferChange,
                onAutoJitterBufferChange = onAutoJitterBufferChange,
                onLowLatencyAudioChange = onLowLatencyAudioChange
            )

            ScreenControlCard(
                mode = state.screenControlMode,
                stats = state.screenStats,
                onModeChange = onScreenControlModeChange,
                onEnableAccessibility = onOpenAccessibilitySettings,
                onRequestProjection = onRequestProjectionConsent
            )

            ModulesCard(modules = state.modules)

            Spacer(Modifier.height(16.dp))
        }
    }

    // Explicit on-device confirmation dialog for every incoming pairing attempt.
    val nextRequest = state.pendingRequests.firstOrNull()
    if (nextRequest != null) {
        PairRequestDialog(
            request = nextRequest,
            onAccept = { onAcceptPair(nextRequest.requestId) },
            onReject = { onRejectPair(nextRequest.requestId) }
        )
    }
}

@Composable
private fun StatusPill(isRunning: Boolean) {
    val dotColor = if (isRunning) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val container = if (isRunning) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = container
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = if (isRunning) "LIVE" else "OFF",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = if (isRunning) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServerNetworkCard(
    state: BridgeUiState,
    onToggleService: () -> Unit,
    onRefreshNetwork: () -> Unit,
    onCopy: (String, String) -> Unit
) {
    var showFullFingerprint by remember { mutableStateOf(false) }

    SectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Hotspot Endpoint",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = state.hotspotIp ?: "Not detected",
                        style = MaterialTheme.typography.headlineSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = if (state.hotspotIp != null) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.error
                        }
                    )
                    if (state.hotspotInterface != null) {
                        Spacer(Modifier.width(8.dp))
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            Text(
                                text = state.hotspotInterface,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                Text(
                    text = "TLS Control: :${state.controlPort}  •  Audio UDP: :${state.audioUdpPort}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row {
                IconButton(onClick = onRefreshNetwork) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Refresh network interfaces")
                }
                if (state.hotspotIp != null) {
                    IconButton(onClick = { onCopy("Hotspot IP", state.hotspotIp) }) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy IP")
                    }
                }
            }
        }

        if (state.candidateInterfaces.size > 1) {
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                state.candidateInterfaces.forEach { iface ->
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Text(
                            text = "${iface.interfaceName}: ${iface.ipv4Address}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
        Spacer(Modifier.height(10.dp))

        // TLS Fingerprint row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = state.certFingerprint.isNotEmpty()) {
                    showFullFingerprint = !showFullFingerprint
                },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Rounded.Security,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "TLS Cert SHA-256",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val fp = state.certFingerprint
                val displayFp = when {
                    fp.isEmpty() -> "Initializing keystore..."
                    showFullFingerprint -> fp
                    else -> fp.take(23) + "…"
                }
                Text(
                    text = displayFp,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = if (showFullFingerprint) 4 else 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (state.certFingerprint.isNotEmpty()) {
                IconButton(onClick = { onCopy("TLS Fingerprint", state.certFingerprint) }) {
                    Icon(
                        Icons.Rounded.ContentCopy,
                        contentDescription = "Copy TLS fingerprint",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        Button(
            onClick = onToggleService,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            colors = if (state.isRunning) {
                ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                )
            } else {
                ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                )
            }
        ) {
            Icon(
                imageVector = if (state.isRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                contentDescription = null
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (state.isRunning) "Stop Bridge Service" else "Start Bridge Service",
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun CredentialsCard(
    state: BridgeUiState,
    onSetAuthMode: (AuthMode) -> Unit,
    onRegeneratePin: () -> Unit,
    onSavePassword: (String) -> Unit,
    onCopy: (String, String) -> Unit
) {
    var passwordDraft by remember { mutableStateOf(state.customPassword) }
    var showPassword by remember { mutableStateOf(false) }

    LaunchedEffect(state.customPassword) {
        if (passwordDraft.isEmpty() && state.customPassword.isNotEmpty()) {
            passwordDraft = state.customPassword
        }
    }

    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "Pairing Authentication",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        }

        Spacer(Modifier.height(10.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = state.authMode == AuthMode.PIN,
                onClick = { onSetAuthMode(AuthMode.PIN) },
                label = { Text("6-Digit PIN") }
            )
            FilterChip(
                selected = state.authMode == AuthMode.PASSWORD,
                onClick = { onSetAuthMode(AuthMode.PASSWORD) },
                label = { Text("Custom Password") }
            )
        }

        Spacer(Modifier.height(12.dp))

        if (state.authMode == AuthMode.PIN) {
            val formattedPin = if (state.currentPin.length == 6) {
                "${state.currentPin.substring(0, 3)} ${state.currentPin.substring(3, 6)}"
            } else {
                state.currentPin.ifEmpty { "------" }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = formattedPin,
                    fontSize = 30.sp,
                    letterSpacing = 4.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Row {
                    IconButton(onClick = { onCopy("Pairing PIN", state.currentPin) }) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy PIN")
                    }
                    IconButton(onClick = onRegeneratePin) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Generate new PIN")
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Every pairing attempt still requires explicit on-device approval.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            OutlinedTextField(
                value = passwordDraft,
                onValueChange = { passwordDraft = it },
                label = { Text("Bridge password") },
                singleLine = true,
                visualTransformation = if (showPassword) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    IconButton(onClick = { showPassword = !showPassword }) {
                        Icon(
                            imageVector = if (showPassword) {
                                Icons.Rounded.VisibilityOff
                            } else {
                                Icons.Rounded.Visibility
                            },
                            contentDescription = "Toggle password visibility"
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (state.customPassword.isEmpty()) {
                        "Set a password before connecting."
                    } else {
                        "Saved (${state.customPassword.length} chars)"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.customPassword.isEmpty()) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                FilledTonalButton(
                    onClick = { onSavePassword(passwordDraft) },
                    enabled = passwordDraft.isNotBlank() && passwordDraft != state.customPassword
                ) {
                    Text("Save")
                }
            }
        }
    }
}

@Composable
private fun ConnectedDevicesCard(
    devices: List<ConnectedDeviceSnapshot>,
    modules: List<ModuleDescriptor>,
    onRevokeDevice: (String) -> Unit,
    onToggleModulePermission: (String, String, Boolean) -> Unit
) {
    val timeFormatter = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    SectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.Devices,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Connected Devices",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Text(
                    text = "${devices.size}",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp)
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        if (devices.isEmpty()) {
            Text(
                text = "No authenticated devices connected.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            devices.forEachIndexed { idx, device ->
                if (idx > 0) {
                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
                    Spacer(Modifier.height(10.dp))
                }
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = device.deviceName,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "${device.remoteIp} • Since ${timeFormatter.format(Date(device.connectedAtEpochMs))}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        OutlinedButton(
                            onClick = { onRevokeDevice(device.sessionId) },
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error
                            )
                        ) {
                            Text("Revoke")
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    modules.forEach { mod ->
                        val enabled = mod.id in device.approvedModules
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text(
                                    text = mod.displayName,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    text = mod.id,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = enabled,
                                onCheckedChange = { checked ->
                                    onToggleModulePermission(device.sessionId, mod.id, checked)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AudioOutCard(
    stats: AudioStats,
    jitterBufferMs: Int,
    autoJitterBuffer: Boolean,
    lowLatencyAudio: Boolean,
    onJitterBufferChange: (Int) -> Unit,
    onAutoJitterBufferChange: (Boolean) -> Unit,
    onLowLatencyAudioChange: (Boolean) -> Unit
) {
    var sliderValue by remember { mutableFloatStateOf(jitterBufferMs.toFloat()) }
    LaunchedEffect(jitterBufferMs) {
        sliderValue = jitterBufferMs.toFloat()
    }

    SectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.BluetoothAudio,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Audio Receiver (audio_out)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = if (stats.listening) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                }
            ) {
                Text(
                    text = if (stats.listening) "UDP :${stats.boundPort}" else "CLOSED",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = if (stats.listening) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = "Output route: ${stats.outputRouteLabel}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary
        )

        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Auto Jitter Buffer",
                    style = MaterialTheme.typography.bodyMedium
                )
                val autoSubtitle = when {
                    !autoJitterBuffer -> "Manual: ${sliderValue.roundToInt()} ms"
                    stats.autoCalibrating -> "Calibrating… (measuring arrival jitter)"
                    stats.listening && stats.packetsReceived > 0 ->
                        "Auto: ${stats.targetJitterBufferMs} ms (jitter ${"%.1f".format(stats.smoothedJitterMs)} ms • P95 ${"%.0f".format(stats.recentP95GapMs)} ms)"
                    else -> "Auto: ${stats.targetJitterBufferMs} ms (calibrates on stream start)"
                }
                Text(
                    text = autoSubtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (autoJitterBuffer) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            Switch(
                checked = autoJitterBuffer,
                onCheckedChange = onAutoJitterBufferChange
            )
        }

        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Jitter Buffer",
                style = MaterialTheme.typography.bodyMedium
            )
            val labelText = when {
                autoJitterBuffer && stats.autoCalibrating -> "Calibrating…"
                autoJitterBuffer -> "Auto: ${sliderValue.roundToInt()} ms"
                else -> "${sliderValue.roundToInt()} ms"
            }
            Text(
                text = labelText,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Slider(
            value = sliderValue,
            onValueChange = { sliderValue = it },
            onValueChangeFinished = {
                val snapped = ((sliderValue / 10f).roundToInt() * 10)
                    .coerceIn(BridgeConstants.MIN_JITTER_BUFFER_MS, BridgeConstants.MAX_JITTER_BUFFER_MS)
                sliderValue = snapped.toFloat()
                onJitterBufferChange(snapped)
            },
            valueRange = BridgeConstants.MIN_JITTER_BUFFER_MS.toFloat()..BridgeConstants.MAX_JITTER_BUFFER_MS.toFloat(),
            steps = (BridgeConstants.MAX_JITTER_BUFFER_MS - BridgeConstants.MIN_JITTER_BUFFER_MS) / 10 - 1
        )

        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Low Latency / Fast Track",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = if (lowLatencyAudio) {
                        "On (1× min buffer, PERFORMANCE_MODE_LOW_LATENCY)"
                    } else {
                        "Off (2× min buffer, ~30–50 ms for Bluetooth stability)"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = lowLatencyAudio,
                onCheckedChange = onLowLatencyAudioChange
            )
        }

        Spacer(Modifier.height(6.dp))
        Text(
            text = "48 kHz • 16-bit LE • Stereo • USAGE_MEDIA (auto-routes to Bluetooth A2DP)",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (stats.listening) {
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
            Spacer(Modifier.height(8.dp))
            Text(
                text = "App latency: ~${stats.bufferedMs + stats.audioTrackBufferMs} ms " +
                    "(JitterBuf ${stats.bufferedMs} ms + AudioTrack ${stats.audioTrackBufferMs} ms)",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.secondary
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                MetricItem("Rate", "${stats.kbps} kbps")
                MetricItem("Buffer", "${stats.bufferedMs} ms")
                MetricItem("Underrun", "${stats.underruns}")
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                MetricItem("Late/Drop", "${stats.packetsDroppedUnauthorized + stats.packetsDroppedLate + stats.packetsDroppedMalformed}")
                MetricItem("Out-of-Ord", "${stats.outOfOrderPackets}")
                MetricItem("RX Pkts", "${stats.packetsReceived}")
            }
        }
    }
}

@Composable
private fun MetricItem(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = MaterialTheme.typography.labelLarge,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScreenControlCard(
    mode: ScreenControlMode,
    stats: ScreenControlStats,
    onModeChange: (ScreenControlMode) -> Unit,
    onEnableAccessibility: () -> Unit,
    onRequestProjection: () -> Unit
) {
    SectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ScreenShare,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Screen Control (screen_control)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = if (stats.streaming) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                }
            ) {
                Text(
                    text = if (stats.streaming) "TCP :${stats.tcpPort}" else stats.mode.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = if (stats.streaming) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = mode == ScreenControlMode.AUTO,
                onClick = { onModeChange(ScreenControlMode.AUTO) },
                label = { Text("Auto") }
            )
            FilterChip(
                selected = mode == ScreenControlMode.SCRCPY_ONLY,
                onClick = { onModeChange(ScreenControlMode.SCRCPY_ONLY) },
                label = { Text("scrcpy/ADB") }
            )
            FilterChip(
                selected = mode == ScreenControlMode.STANDALONE_ONLY,
                onClick = { onModeChange(ScreenControlMode.STANDALONE_ONLY) },
                label = { Text("Standalone") }
            )
        }

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = "Accessibility Input", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = if (stats.accessibilityEnabled) "Enabled (tap/swipe/text active)" else "Required for Standalone touch & keys",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (stats.accessibilityEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (stats.accessibilityEnabled) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = "ENABLED",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            } else {
                FilledTonalButton(onClick = onEnableAccessibility) {
                    Text("Enable")
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = "MediaProjection", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = when {
                        stats.awaitingProjectionConsent -> "Awaiting your consent dialog…"
                        stats.projectionReady -> "Ready (H.264 720p @ 30 fps)"
                        else -> "Prompts on connect in Standalone mode"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (stats.projectionReady) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (stats.projectionReady) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = "READY",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            } else {
                OutlinedButton(onClick = onRequestProjection) {
                    Text("Grant")
                }
            }
        }

        if (stats.streaming) {
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                MetricItem("Size", "${stats.width}×${stats.height}")
                MetricItem("FPS", "${stats.fps}")
                MetricItem("Rate", "${stats.kbps} kbps")
                MetricItem("Mode", stats.mode)
            }
        }
    }
}

@Composable
private fun ModulesCard(modules: List<ModuleDescriptor>) {
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Rounded.Extension,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "Registered Modules",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        }
        Spacer(Modifier.height(10.dp))
        modules.forEach { mod ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${mod.displayName} (${mod.id})",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = mod.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (mod.isRunning) "ACTIVE" else "IDLE",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (mod.isRunning) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }
    }
}

@Composable
private fun PairRequestDialog(
    request: PendingPairRequest,
    onAccept: () -> Unit,
    onReject: () -> Unit
) {
    AlertDialog(
        onDismissRequest = { /* Require explicit Accept or Reject */ },
        title = { Text("Incoming Pairing Request") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "A device has provided the correct PIN/password and wants to connect:",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(4.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "Device: ${request.deviceName}",
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "IP: ${request.remoteIp}",
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = "Modules: ${request.requestedModules.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = "Verification code: ${request.verificationCode}",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onReject) {
                Text("Reject", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(onClick = onAccept) {
                Text("Accept")
            }
        }
    )
}

@Composable
private fun SectionCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            content()
        }
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
}

