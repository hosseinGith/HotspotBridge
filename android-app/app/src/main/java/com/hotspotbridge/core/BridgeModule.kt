package com.hotspotbridge.core

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/**
 * Runtime context passed to every registered [BridgeModule] when started.
 */
interface ModuleContext {
    val appContext: Context
    val scope: CoroutineScope
    val audioUdpPort: Int
    val screenTcpPort: Int
    val screenControlMode: ScreenControlMode
    val initialJitterBufferMs: Int
    fun getAuthorizedSessions(moduleId: String): List<DeviceSession>
    fun onModuleStateChanged(moduleId: String)
    fun onScreenProjectionConsentRequested()
}

/**
 * Contract for pluggable HotspotBridge modules (e.g., audio_out, clipboard, file_transfer, media).
 *
 * Adding a new module requires implementing this interface and registering it in [ModuleRegistry]
 * without modifying authentication, TLS, or control-plane framing.
 */
interface BridgeModule {
    val id: String
    val displayName: String
    val description: String
    val isRunning: StateFlow<Boolean>

    /** Start the module with the host service context (called when authorized sessions exist or on demand). */
    fun start(context: ModuleContext)

    /** Stop the module and release all network/hardware resources immediately. */
    fun stop()

    /** Called whenever the set of authenticated sessions permitted to use this module changes. */
    fun onSessionsChanged(authorizedSessions: List<DeviceSession>)

    /**
     * Handle a module-scoped JSON control message received over an authenticated TLS session.
     * Return a JSON response payload (sent back as a `module_response`), or null for no reply.
     */
    fun onControlMessage(session: DeviceSession, message: JSONObject): JSONObject?
}

