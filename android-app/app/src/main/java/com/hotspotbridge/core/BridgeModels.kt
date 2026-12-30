package com.hotspotbridge.core

import kotlinx.coroutines.CompletableDeferred
import java.net.InetAddress

enum class AuthMode {
    PIN,
    PASSWORD
}

enum class ScreenControlMode {
    AUTO,
    SCRCPY_ONLY,
    STANDALONE_ONLY
}

data class ScreenControlStats(
    val active: Boolean = false,
    val mode: String = "idle",
    val streaming: Boolean = false,
    val tcpPort: Int = BridgeConstants.DEFAULT_SCREEN_TCP_PORT,
    val width: Int = 0,
    val height: Int = 0,
    val kbps: Int = 0,
    val fps: Int = 0,
    val accessibilityEnabled: Boolean = false,
    val projectionReady: Boolean = false,
    val awaitingProjectionConsent: Boolean = false
)

data class NetworkInterfaceAddress(
    val interfaceName: String,
    val ipv4Address: String,
    val isHotspotCandidate: Boolean
)

data class ModuleDescriptor(
    val id: String,
    val displayName: String,
    val description: String,
    val isRunning: Boolean
)

data class DeviceSession(
    val sessionId: String,
    val sessionToken: String,
    val audioSessionTag: ByteArray,
    val deviceName: String,
    val remoteAddress: InetAddress,
    val remoteIp: String,
    val approvedModules: Set<String>,
    val connectedAtEpochMs: Long,
    val sendMessage: (String) -> Boolean,
    val closeTransport: () -> Unit
) {
    fun toSnapshot(): ConnectedDeviceSnapshot = ConnectedDeviceSnapshot(
        sessionId = sessionId,
        deviceName = deviceName,
        remoteIp = remoteIp,
        approvedModules = approvedModules,
        connectedAtEpochMs = connectedAtEpochMs
    )
}

data class ConnectedDeviceSnapshot(
    val sessionId: String,
    val deviceName: String,
    val remoteIp: String,
    val approvedModules: Set<String>,
    val connectedAtEpochMs: Long
)

data class PendingPairRequest(
    val requestId: String,
    val deviceName: String,
    val remoteIp: String,
    val requestedModules: List<String>,
    val verificationCode: String,
    val createdAtEpochMs: Long,
    internal val decision: CompletableDeferred<PairDecision>
)

data class PairDecision(
    val accepted: Boolean,
    val approvedModules: Set<String> = emptySet(),
    val reason: String? = null
)

data class AudioStats(
    val listening: Boolean = false,
    val boundPort: Int = 0,
    val targetJitterBufferMs: Int = BridgeConstants.DEFAULT_JITTER_BUFFER_MS,
    val bufferedMs: Int = 0,
    val audioTrackBufferMs: Int = 0,
    val packetsReceived: Long = 0,
    val packetsDroppedUnauthorized: Long = 0,
    val packetsDroppedMalformed: Long = 0,
    val packetsDroppedLate: Long = 0,
    val outOfOrderPackets: Long = 0,
    val underruns: Long = 0,
    val kbps: Int = 0,
    val lowLatencyMode: Boolean = false,
    val autoJitterBuffer: Boolean = true,
    val autoCalibrating: Boolean = false,
    val smoothedJitterMs: Double = 0.0,
    val recentP95GapMs: Double = 0.0,
    val outputRouteLabel: String = "Default output"
)

data class BridgeUiState(
    val isRunning: Boolean = false,
    val hotspotIp: String? = null,
    val hotspotInterface: String? = null,
    val candidateInterfaces: List<NetworkInterfaceAddress> = emptyList(),
    val controlPort: Int = BridgeConstants.DEFAULT_CONTROL_PORT,
    val audioUdpPort: Int = BridgeConstants.DEFAULT_AUDIO_UDP_PORT,
    val screenTcpPort: Int = BridgeConstants.DEFAULT_SCREEN_TCP_PORT,
    val screenControlMode: ScreenControlMode = ScreenControlMode.AUTO,
    val certFingerprint: String = "",
    val authMode: AuthMode = AuthMode.PIN,
    val currentPin: String = "",
    val customPassword: String = "",
    val jitterBufferMs: Int = BridgeConstants.DEFAULT_JITTER_BUFFER_MS,
    val autoJitterBuffer: Boolean = true,
    val lowLatencyAudio: Boolean = false,
    val connectedDevices: List<ConnectedDeviceSnapshot> = emptyList(),
    val pendingRequests: List<PendingPairRequest> = emptyList(),
    val modules: List<ModuleDescriptor> = emptyList(),
    val audioStats: AudioStats = AudioStats(),
    val screenStats: ScreenControlStats = ScreenControlStats(),
    val statusMessage: String = "Stopped"
)

object BridgeConstants {
    const val PROTOCOL_VERSION = 1
    const val DEFAULT_CONTROL_PORT = 8765
    const val DEFAULT_AUDIO_UDP_PORT = 5005
    const val DEFAULT_SCREEN_TCP_PORT = 5006
    const val SCREEN_DEFAULT_WIDTH = 720
    const val SCREEN_DEFAULT_HEIGHT = 1280
    const val SCREEN_DEFAULT_FPS = 30
    const val SCREEN_DEFAULT_BITRATE = 3_000_000
    const val SCREEN_FRAME_HEADER_BYTES = 16
    const val MIN_JITTER_BUFFER_MS = 20
    const val MAX_JITTER_BUFFER_MS = 250
    const val DEFAULT_JITTER_BUFFER_MS = 60
    const val AUDIO_SAMPLE_RATE = 48_000
    const val AUDIO_CHANNELS = 2
    const val AUDIO_BYTES_PER_SAMPLE = 2
    const val AUDIO_FRAME_BYTES = AUDIO_CHANNELS * AUDIO_BYTES_PER_SAMPLE // 4 bytes
    const val AUDIO_BYTES_PER_MS = AUDIO_SAMPLE_RATE * AUDIO_FRAME_BYTES / 1000 // 192 bytes/ms
    const val AUDIO_HEADER_BYTES = 16 // 8-byte session tag + 4-byte seq + 4-byte timestamp_ms
    const val MODULE_AUDIO_OUT = "audio_out"
    const val MODULE_SCREEN_CONTROL = "screen_control"
    const val MAX_CONTROL_LINE_BYTES = 16 * 1024
    const val PAIR_TIMEOUT_MS = 60_000L
}

