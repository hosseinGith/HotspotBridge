package com.hotspotbridge.modules.screen

import com.hotspotbridge.core.BridgeConstants
import com.hotspotbridge.core.ScreenControlMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ScreenControlProtocolTest {

    @Test
    fun negotiatesModesCorrectly() {
        assertEquals(
            NegotiatedScreenMode.SCRCPY,
            ScreenControlProtocol.negotiateMode(ScreenControlMode.AUTO, "auto", scrcpyAvailable = true)
        )
        assertEquals(
            NegotiatedScreenMode.STANDALONE,
            ScreenControlProtocol.negotiateMode(ScreenControlMode.AUTO, "auto", scrcpyAvailable = false)
        )
        assertEquals(
            NegotiatedScreenMode.STANDALONE,
            ScreenControlProtocol.negotiateMode(ScreenControlMode.AUTO, "standalone", scrcpyAvailable = true)
        )
        assertEquals(
            NegotiatedScreenMode.UNAVAILABLE,
            ScreenControlProtocol.negotiateMode(ScreenControlMode.SCRCPY_ONLY, "auto", scrcpyAvailable = false)
        )
        assertEquals(
            NegotiatedScreenMode.UNAVAILABLE,
            ScreenControlProtocol.negotiateMode(ScreenControlMode.SCRCPY_ONLY, "standalone", scrcpyAvailable = true)
        )
        assertEquals(
            NegotiatedScreenMode.STANDALONE,
            ScreenControlProtocol.negotiateMode(ScreenControlMode.STANDALONE_ONLY, "auto", scrcpyAvailable = true)
        )
        assertEquals(
            NegotiatedScreenMode.UNAVAILABLE,
            ScreenControlProtocol.negotiateMode(ScreenControlMode.STANDALONE_ONLY, "scrcpy", scrcpyAvailable = true)
        )
    }

    @Test
    fun clampsNormalizedCoordinatesAndDuration() {
        val tap = ScreenControlProtocol.parseInputCommandMap(
            mapOf("event" to "tap", "x" to -0.4, "y" to 1.7)
        ) as ScreenInputCommand.Tap
        assertEquals(0f, tap.x, 0.0001f)
        assertEquals(1f, tap.y, 0.0001f)

        val swipe = ScreenControlProtocol.parseInputCommandMap(
            mapOf("event" to "swipe", "x1" to 0.1, "y1" to 0.9, "x2" to 2.0, "y2" to -1.0, "duration_ms" to 99999L)
        ) as ScreenInputCommand.Swipe
        assertEquals(0.1f, swipe.x1, 0.0001f)
        assertEquals(0.9f, swipe.y1, 0.0001f)
        assertEquals(1f, swipe.x2, 0.0001f)
        assertEquals(0f, swipe.y2, 0.0001f)
        assertEquals(ScreenControlProtocol.MAX_SWIPE_DURATION_MS, swipe.durationMs)
    }

    @Test
    fun parsesGlobalActionsAndRejectsInvalidCommands() {
        val back = ScreenControlProtocol.parseInputCommandMap(
            mapOf("event" to "global_action", "name" to "back")
        )
        assertTrue(back is ScreenInputCommand.GlobalAction && back.action == "back")

        assertNull(
            ScreenControlProtocol.parseInputCommandMap(
                mapOf("event" to "global_action", "name" to "format_device")
            )
        )
        assertNull(
            ScreenControlProtocol.parseInputCommandMap(
                mapOf("event" to "tap", "x" to 0.5)
            )
        )
        assertNull(
            ScreenControlProtocol.parseInputCommandMap(
                mapOf("event" to "text", "value" to "")
            )
        )
    }

    @Test
    fun buildsBigEndianStreamFrameHeader() {
        val hdr = ScreenControlProtocol.buildStreamFrameHeader(
            flags = ScreenControlProtocol.FLAG_CONFIG or ScreenControlProtocol.FLAG_KEYFRAME,
            ptsUs = 123_456_789L,
            payloadLength = 4096
        )
        assertEquals(BridgeConstants.SCREEN_FRAME_HEADER_BYTES, hdr.size)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
        assertEquals(4096, bb.int)
        assertEquals(3, bb.int)
        assertEquals(123_456_789L, bb.long)
    }
}

