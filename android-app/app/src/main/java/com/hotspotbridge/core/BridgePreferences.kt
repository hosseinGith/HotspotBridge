package com.hotspotbridge.core

import android.content.Context
import android.content.SharedPreferences

class BridgePreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("hotspot_bridge_prefs", Context.MODE_PRIVATE)

    var authMode: AuthMode
        get() = runCatching {
            AuthMode.valueOf(prefs.getString(KEY_AUTH_MODE, AuthMode.PIN.name) ?: AuthMode.PIN.name)
        }.getOrDefault(AuthMode.PIN)
        set(value) {
            prefs.edit().putString(KEY_AUTH_MODE, value.name).apply()
        }

    var customPassword: String
        get() = prefs.getString(KEY_CUSTOM_PASSWORD, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_CUSTOM_PASSWORD, value).apply()
        }

    var jitterBufferMs: Int
        get() = prefs.getInt(KEY_JITTER_BUFFER_MS, BridgeConstants.DEFAULT_JITTER_BUFFER_MS)
            .coerceIn(BridgeConstants.MIN_JITTER_BUFFER_MS, BridgeConstants.MAX_JITTER_BUFFER_MS)
        set(value) {
            prefs.edit().putInt(
                KEY_JITTER_BUFFER_MS,
                value.coerceIn(BridgeConstants.MIN_JITTER_BUFFER_MS, BridgeConstants.MAX_JITTER_BUFFER_MS)
            ).apply()
        }

    var autoJitterBuffer: Boolean
        get() = prefs.getBoolean(KEY_AUTO_JITTER_BUFFER, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_JITTER_BUFFER, value).apply()
        }

    var lowLatencyAudio: Boolean
        get() = prefs.getBoolean(KEY_LOW_LATENCY_AUDIO, false)
        set(value) {
            prefs.edit().putBoolean(KEY_LOW_LATENCY_AUDIO, value).apply()
        }

    var controlPort: Int
        get() = prefs.getInt(KEY_CONTROL_PORT, BridgeConstants.DEFAULT_CONTROL_PORT)
        set(value) {
            prefs.edit().putInt(KEY_CONTROL_PORT, value.coerceIn(1024, 65535)).apply()
        }

    var audioUdpPort: Int
        get() = prefs.getInt(KEY_AUDIO_UDP_PORT, BridgeConstants.DEFAULT_AUDIO_UDP_PORT)
        set(value) {
            prefs.edit().putInt(KEY_AUDIO_UDP_PORT, value.coerceIn(1024, 65535)).apply()
        }

    var screenTcpPort: Int
        get() = prefs.getInt(KEY_SCREEN_TCP_PORT, BridgeConstants.DEFAULT_SCREEN_TCP_PORT)
        set(value) {
            prefs.edit().putInt(KEY_SCREEN_TCP_PORT, value.coerceIn(1024, 65535)).apply()
        }

    var screenControlMode: ScreenControlMode
        get() = runCatching {
            ScreenControlMode.valueOf(
                prefs.getString(KEY_SCREEN_CONTROL_MODE, ScreenControlMode.AUTO.name)
                    ?: ScreenControlMode.AUTO.name
            )
        }.getOrDefault(ScreenControlMode.AUTO)
        set(value) {
            prefs.edit().putString(KEY_SCREEN_CONTROL_MODE, value.name).apply()
        }

    var shouldStayRunning: Boolean
        get() = prefs.getBoolean(KEY_SHOULD_STAY_RUNNING, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SHOULD_STAY_RUNNING, value).apply()
        }

    private companion object {
        const val KEY_AUTH_MODE = "auth_mode"
        const val KEY_CUSTOM_PASSWORD = "custom_password"
        const val KEY_JITTER_BUFFER_MS = "jitter_buffer_ms"
        const val KEY_AUTO_JITTER_BUFFER = "auto_jitter_buffer"
        const val KEY_LOW_LATENCY_AUDIO = "low_latency_audio"
        const val KEY_CONTROL_PORT = "control_port"
        const val KEY_AUDIO_UDP_PORT = "audio_udp_port"
        const val KEY_SCREEN_TCP_PORT = "screen_tcp_port"
        const val KEY_SCREEN_CONTROL_MODE = "screen_control_mode"
        const val KEY_SHOULD_STAY_RUNNING = "should_stay_running"
    }
}

