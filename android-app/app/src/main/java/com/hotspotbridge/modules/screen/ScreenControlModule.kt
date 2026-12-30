package com.hotspotbridge.modules.screen

import android.content.Context
import android.util.Log
import com.hotspotbridge.core.BridgeConstants
import com.hotspotbridge.core.BridgeModule
import com.hotspotbridge.core.DeviceSession
import com.hotspotbridge.core.ModuleContext
import com.hotspotbridge.core.ScreenControlMode
import com.hotspotbridge.core.ScreenControlStats
import com.hotspotbridge.security.AuthManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference

/**
 * Dual-mode screen viewing & remote input control module (`screen_control`).
 *
 * - Prefers **ADB / scrcpy** mode when available (lowest latency, full hardware H.264 & input).
 * - Falls back to **Standalone** mode (`MediaProjection` + `MediaCodec` H.264 + `AccessibilityService`)
 *   when Wireless Debugging / ADB is unavailable (e.g., hotspot-only usage).
 *
 * Security:
 * - Both H.264 TCP streaming and Accessibility input injection require an active authenticated
 *   session with `screen_control` permission. Revoking or toggling off immediately tears down both.
 */
class ScreenControlModule : BridgeModule {
    override val id: String = BridgeConstants.MODULE_SCREEN_CONTROL
    override val displayName: String = "Screen Control"
    override val description: String = "Dual-mode screen view & input (prefers ADB/scrcpy, falls back to Standalone H.264 + Accessibility)."

    private val _isRunning = MutableStateFlow(false)
    override val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _stats = MutableStateFlow(ScreenControlStats())
    val stats: StateFlow<ScreenControlStats> = _stats.asStateFlow()

    private val authorizedSessionsRef = AtomicReference<List<DeviceSession>>(emptyList())

    @Volatile
    private var moduleContext: ModuleContext? = null
    @Volatile
    private var modePreference: ScreenControlMode = ScreenControlMode.AUTO
    @Volatile
    private var activeMode: String = "idle"
    @Volatile
    private var awaitingConsent: Boolean = false
    @Volatile
    private var pendingStandaloneStart: Boolean = false

    fun setModePreference(mode: ScreenControlMode) {
        modePreference = mode
    }

    fun refreshCapabilityStatus(context: Context) {
        val a11y = BridgeAccessibilityService.isEnabled(context)
        val projReady = ScreenCaptureService.hasProjectionConsent()
        _stats.value = _stats.value.copy(
            accessibilityEnabled = a11y,
            projectionReady = projReady,
            awaitingProjectionConsent = awaitingConsent
        )
    }

    fun onProjectionConsentGranted(context: Context) {
        awaitingConsent = false
        refreshCapabilityStatus(context)
        if (pendingStandaloneStart && authorizedSessionsRef.get().isNotEmpty()) {
            pendingStandaloneStart = false
            startStandaloneStream(context)
            notifySessionsOfProjectionReady()
        }
    }

    fun onProjectionConsentDenied(context: Context) {
        awaitingConsent = false
        pendingStandaloneStart = false
        refreshCapabilityStatus(context)
        val msg = JSONObject()
            .put("type", "module_state")
            .put("module_id", id)
            .put("event", "projection_denied")
            .toString()
        sendToAuthorizedSessionsAsync(msg)
    }

    override fun start(context: ModuleContext) {
        moduleContext = context
        modePreference = context.screenControlMode

        ScreenCaptureService.authCallback = { remoteIp, token ->
            isAuthorizedStreamClient(remoteIp, token)
        }
        ScreenCaptureService.onConsentInvalidatedCallback = {
            val ctx = moduleContext?.appContext
            if (ctx != null && authorizedSessionsRef.get().isNotEmpty()) {
                pendingStandaloneStart = true
                awaitingConsent = true
                refreshCapabilityStatus(ctx)
                moduleContext?.onScreenProjectionConsentRequested()
            }
        }
        ScreenCaptureService.statsCallback = { streaming, kbps, fps, width, height, port ->
            val ctx = moduleContext?.appContext
            _stats.value = _stats.value.copy(
                active = _isRunning.value,
                mode = if (streaming || ScreenCaptureService.isRunning) "standalone" else activeMode,
                streaming = streaming,
                tcpPort = if (port > 0) port else (moduleContext?.screenTcpPort ?: BridgeConstants.DEFAULT_SCREEN_TCP_PORT),
                width = width,
                height = height,
                kbps = kbps,
                fps = fps,
                accessibilityEnabled = ctx?.let { BridgeAccessibilityService.isEnabled(it) } ?: false,
                projectionReady = ScreenCaptureService.hasProjectionConsent(),
                awaitingProjectionConsent = awaitingConsent
            )
        }

        _isRunning.value = true
        refreshCapabilityStatus(context.appContext)
        _stats.value = _stats.value.copy(
            active = true,
            tcpPort = context.screenTcpPort
        )
    }

    override fun stop() {
        authorizedSessionsRef.set(emptyList())
        pendingStandaloneStart = false
        awaitingConsent = false
        activeMode = "idle"

        moduleContext?.appContext?.let { ctx ->
            if (ScreenCaptureService.isRunning) {
                ScreenCaptureService.stop(ctx)
            }
        }
        ScreenCaptureService.authCallback = null
        ScreenCaptureService.statsCallback = null
        ScreenCaptureService.onConsentInvalidatedCallback = null

        _isRunning.value = false
        _stats.value = ScreenControlStats(
            active = false,
            mode = "idle",
            streaming = false,
            tcpPort = moduleContext?.screenTcpPort ?: BridgeConstants.DEFAULT_SCREEN_TCP_PORT,
            accessibilityEnabled = moduleContext?.appContext?.let { BridgeAccessibilityService.isEnabled(it) } ?: false,
            projectionReady = ScreenCaptureService.hasProjectionConsent(),
            awaitingProjectionConsent = false
        )
    }

    override fun onSessionsChanged(authorizedSessions: List<DeviceSession>) {
        authorizedSessionsRef.set(authorizedSessions)
        if (authorizedSessions.isEmpty()) {
            pendingStandaloneStart = false
            awaitingConsent = false
            activeMode = "idle"
            moduleContext?.appContext?.let { ctx ->
                if (ScreenCaptureService.isRunning) {
                    ScreenCaptureService.stop(ctx)
                }
            }
        }
    }

    override fun onControlMessage(session: DeviceSession, message: JSONObject): JSONObject {
        val ctx = moduleContext?.appContext
        val action = message.optString("action").trim().lowercase()

        return when (action) {
            "negotiate" -> {
                val clientMode = message.optString("client_mode", "auto")
                val scrcpyAvailable = message.optBoolean("scrcpy_available", false)
                val negotiated = ScreenControlProtocol.negotiateMode(
                    phoneMode = modePreference,
                    clientMode = clientMode,
                    scrcpyAvailable = scrcpyAvailable
                )
                activeMode = negotiated.wireName
                _stats.value = _stats.value.copy(
                    mode = activeMode,
                    accessibilityEnabled = ctx?.let { BridgeAccessibilityService.isEnabled(it) } ?: false,
                    projectionReady = ScreenCaptureService.hasProjectionConsent()
                )
                JSONObject()
                    .put("ok", negotiated != NegotiatedScreenMode.UNAVAILABLE)
                    .put("mode", negotiated.wireName)
                    .put("stream_port", moduleContext?.screenTcpPort ?: BridgeConstants.DEFAULT_SCREEN_TCP_PORT)
                    .put("accessibility_enabled", ctx?.let { BridgeAccessibilityService.isEnabled(it) } ?: false)
                    .put("projection_ready", ScreenCaptureService.hasProjectionConsent())
            }

            "start_standalone" -> {
                if (ctx == null) {
                    return JSONObject().put("ok", false).put("error", "service_not_ready")
                }
                if (modePreference == ScreenControlMode.SCRCPY_ONLY) {
                    return JSONObject().put("ok", false).put("error", "standalone_disabled_on_phone")
                }
                activeMode = "standalone"
                if (ScreenCaptureService.hasProjectionConsent()) {
                    startStandaloneStream(ctx)
                    JSONObject()
                        .put("ok", true)
                        .put("state", "streaming_ready")
                        .put("stream_port", moduleContext?.screenTcpPort ?: BridgeConstants.DEFAULT_SCREEN_TCP_PORT)
                        .put("accessibility_enabled", BridgeAccessibilityService.isEnabled(ctx))
                } else {
                    pendingStandaloneStart = true
                    awaitingConsent = true
                    refreshCapabilityStatus(ctx)
                    moduleContext?.onScreenProjectionConsentRequested()
                    JSONObject()
                        .put("ok", true)
                        .put("state", "awaiting_projection_consent")
                        .put("stream_port", moduleContext?.screenTcpPort ?: BridgeConstants.DEFAULT_SCREEN_TCP_PORT)
                        .put("accessibility_enabled", BridgeAccessibilityService.isEnabled(ctx))
                }
            }

            "stop_standalone" -> {
                pendingStandaloneStart = false
                awaitingConsent = false
                if (ctx != null && ScreenCaptureService.isRunning) {
                    ScreenCaptureService.stop(ctx)
                }
                activeMode = "idle"
                JSONObject().put("ok", true)
            }

            "get_status" -> {
                if (ctx != null) refreshCapabilityStatus(ctx)
                val s = _stats.value
                JSONObject()
                    .put("ok", true)
                    .put("mode", s.mode)
                    .put("streaming", s.streaming)
                    .put("stream_port", s.tcpPort)
                    .put("accessibility_enabled", s.accessibilityEnabled)
                    .put("projection_ready", s.projectionReady)
                    .put("awaiting_projection_consent", s.awaitingProjectionConsent)
            }

            "input" -> {
                // Double-check session still has screen_control permission.
                if (authorizedSessionsRef.get().none { it.sessionId == session.sessionId }) {
                    return JSONObject().put("ok", false).put("error", "not_authorized")
                }
                val cmd = ScreenControlProtocol.parseInputCommand(message)
                    ?: return JSONObject().put("ok", false).put("error", "invalid_input_command")
                val a11y = BridgeAccessibilityService.instance
                    ?: return JSONObject().put("ok", false).put("error", "accessibility_not_enabled")
                val ok = a11y.executeCommand(cmd)
                JSONObject().put("ok", ok)
            }

            else -> JSONObject()
                .put("ok", false)
                .put("error", "unsupported_action")
        }
    }

    private fun startStandaloneStream(context: Context) {
        val port = moduleContext?.screenTcpPort ?: BridgeConstants.DEFAULT_SCREEN_TCP_PORT
        ScreenCaptureService.start(context, port)
        activeMode = "standalone"
        _stats.value = _stats.value.copy(
            active = true,
            mode = "standalone",
            tcpPort = port,
            projectionReady = true,
            awaitingProjectionConsent = false
        )
        Log.i(TAG, "Starting Standalone H.264 stream on TCP :$port")
    }

    private fun isAuthorizedStreamClient(remoteIp: String, suppliedToken: String): Boolean {
        if (suppliedToken.isBlank()) return false
        return authorizedSessionsRef.get().any { session ->
            session.remoteIp == remoteIp && AuthManager.constantTimeEquals(session.sessionToken, suppliedToken)
        }
    }

    private fun notifySessionsOfProjectionReady() {
        val port = moduleContext?.screenTcpPort ?: BridgeConstants.DEFAULT_SCREEN_TCP_PORT
        val msg = JSONObject()
            .put("type", "module_state")
            .put("module_id", id)
            .put("event", "projection_ready")
            .put("stream_port", port)
            .toString()
        sendToAuthorizedSessionsAsync(msg)
    }

    private fun sendToAuthorizedSessionsAsync(message: String) {
        val sessions = authorizedSessionsRef.get()
        if (sessions.isEmpty()) return
        val scope = moduleContext?.scope
        if (scope != null) {
            scope.launch(Dispatchers.IO) {
                sessions.forEach { it.sendMessage(message) }
            }
        } else {
            Thread {
                sessions.forEach { it.sendMessage(message) }
            }.start()
        }
    }

    companion object {
        private const val TAG = "ScreenControlModule"
    }
}

