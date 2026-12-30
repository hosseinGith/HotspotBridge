package com.hotspotbridge.modules.screen

import com.hotspotbridge.core.BridgeConstants
import com.hotspotbridge.core.ScreenControlMode
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class NegotiatedScreenMode(val wireName: String) {
    SCRCPY("scrcpy"),
    STANDALONE("standalone"),
    UNAVAILABLE("unavailable")
}

sealed class ScreenInputCommand {
    data class Tap(val x: Float, val y: Float) : ScreenInputCommand()
    data class Swipe(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val durationMs: Long
    ) : ScreenInputCommand()
    data class GlobalAction(val action: String) : ScreenInputCommand()
    data class Text(val text: String) : ScreenInputCommand()
}

/**
 * Pure-JVM helpers for `screen_control` mode negotiation, input parsing,
 * normalized coordinate clamping, and H.264 stream frame framing.
 */
object ScreenControlProtocol {
    const val FLAG_CONFIG = 1
    const val FLAG_KEYFRAME = 2
    const val MIN_SWIPE_DURATION_MS = 30L
    const val MAX_SWIPE_DURATION_MS = 2_000L
    const val DEFAULT_SWIPE_DURATION_MS = 220L
    const val MAX_TEXT_LENGTH = 1_000

    private val VALID_GLOBAL_ACTIONS = setOf("back", "home", "recents", "notifications")

    fun negotiateMode(
        phoneMode: ScreenControlMode,
        clientMode: String,
        scrcpyAvailable: Boolean
    ): NegotiatedScreenMode {
        val normalizedClient = clientMode.trim().lowercase()
        val clientPrefersScrcpyOnly = normalizedClient == "scrcpy"
        val clientPrefersStandaloneOnly = normalizedClient == "standalone"

        return when (phoneMode) {
            ScreenControlMode.SCRCPY_ONLY -> {
                if (!clientPrefersStandaloneOnly && scrcpyAvailable) {
                    NegotiatedScreenMode.SCRCPY
                } else {
                    NegotiatedScreenMode.UNAVAILABLE
                }
            }

            ScreenControlMode.STANDALONE_ONLY -> {
                if (clientPrefersScrcpyOnly) {
                    NegotiatedScreenMode.UNAVAILABLE
                } else {
                    NegotiatedScreenMode.STANDALONE
                }
            }

            ScreenControlMode.AUTO -> when {
                clientPrefersScrcpyOnly -> if (scrcpyAvailable) NegotiatedScreenMode.SCRCPY else NegotiatedScreenMode.UNAVAILABLE
                clientPrefersStandaloneOnly -> NegotiatedScreenMode.STANDALONE
                scrcpyAvailable -> NegotiatedScreenMode.SCRCPY
                else -> NegotiatedScreenMode.STANDALONE
            }
        }
    }

    fun clampNormalized(value: Double): Float {
        if (value.isNaN() || value.isInfinite()) return 0f
        return value.coerceIn(0.0, 1.0).toFloat()
    }

    fun parseInputCommand(json: JSONObject): ScreenInputCommand? {
        val map = HashMap<String, Any?>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            map[k] = json.opt(k)
        }
        return parseInputCommandMap(map)
    }

    fun parseInputCommandMap(fields: Map<String, Any?>): ScreenInputCommand? {
        val event = (fields["event"] as? String)?.trim()?.lowercase() ?: return null
        return when (event) {
            "tap" -> {
                val x = (fields["x"] as? Number)?.toDouble() ?: return null
                val y = (fields["y"] as? Number)?.toDouble() ?: return null
                ScreenInputCommand.Tap(
                    x = clampNormalized(x),
                    y = clampNormalized(y)
                )
            }

            "swipe" -> {
                val x1 = (fields["x1"] as? Number)?.toDouble() ?: return null
                val y1 = (fields["y1"] as? Number)?.toDouble() ?: return null
                val x2 = (fields["x2"] as? Number)?.toDouble() ?: return null
                val y2 = (fields["y2"] as? Number)?.toDouble() ?: return null
                val rawDur = (fields["duration_ms"] as? Number)?.toLong() ?: DEFAULT_SWIPE_DURATION_MS
                val duration = rawDur.coerceIn(MIN_SWIPE_DURATION_MS, MAX_SWIPE_DURATION_MS)
                ScreenInputCommand.Swipe(
                    x1 = clampNormalized(x1),
                    y1 = clampNormalized(y1),
                    x2 = clampNormalized(x2),
                    y2 = clampNormalized(y2),
                    durationMs = duration
                )
            }

            "global_action" -> {
                val action = (fields["name"] as? String)?.trim()?.lowercase() ?: return null
                if (action in VALID_GLOBAL_ACTIONS) {
                    ScreenInputCommand.GlobalAction(action)
                } else {
                    null
                }
            }

            "text" -> {
                val text = (fields["value"] as? String).orEmpty()
                if (text.isEmpty()) null else ScreenInputCommand.Text(text.take(MAX_TEXT_LENGTH))
            }

            else -> null
        }
    }

    /**
     * Builds a 16-byte big-endian frame header for the length-prefixed H.264 TCP stream:
     * - bytes 0..3  : uint32 payload length
     * - bytes 4..7  : uint32 flags (bit 0 = codec config SPS/PPS, bit 1 = IDR keyframe)
     * - bytes 8..15 : uint64 presentation timestamp in microseconds
     */
    fun buildStreamFrameHeader(flags: Int, ptsUs: Long, payloadLength: Int): ByteArray {
        return ByteBuffer.allocate(BridgeConstants.SCREEN_FRAME_HEADER_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(payloadLength)
            .putInt(flags)
            .putLong(ptsUs)
            .array()
    }
}

