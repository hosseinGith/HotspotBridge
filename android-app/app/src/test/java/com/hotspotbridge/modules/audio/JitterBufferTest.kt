package com.hotspotbridge.modules.audio

import com.hotspotbridge.core.BridgeConstants
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JitterBufferTest {

    private fun pcmChunk(value: Byte, durationMs: Int = 5): ByteArray =
        ByteArray(durationMs * BridgeConstants.AUDIO_BYTES_PER_MS) { value }

    @Test
    fun prebuffersToFiftyPercentBeforeStarting() {
        // Target 100 ms -> 50% prebuffer threshold = 50 ms (10 x 5 ms chunks)
        val jb = JitterBuffer(initialTargetMs = 100)
        for (i in 0 until 9) {
            jb.push(i, pcmChunk(i.toByte(), 5))
        }
        assertEquals(45, jb.getBufferedMs())
        assertNull("Should wait until ~50% (50 ms) buffered", jb.pop())

        jb.push(9, pcmChunk(9, 5))
        assertEquals(50, jb.getBufferedMs())
        val first = jb.pop()
        assertNotNull(first)
        assertArrayEquals(pcmChunk(0, 5), first)
    }

    @Test
    fun reordersOutOfOrderPacketsAndTracksCount() {
        // Target 40 ms -> 60% prebuffer = 24 ms (5 x 5 ms chunks = 25 ms)
        val jb = JitterBuffer(initialTargetMs = 40)
        jb.push(10, pcmChunk(10))
        jb.push(12, pcmChunk(12))
        jb.push(11, pcmChunk(11))
        jb.push(14, pcmChunk(14))
        jb.push(13, pcmChunk(13))

        assertEquals(2L, jb.outOfOrderCount)
        assertEquals(10.toByte(), jb.pop()!![0])
        assertEquals(11.toByte(), jb.pop()!![0])
        assertEquals(12.toByte(), jb.pop()!![0])
        assertEquals(13.toByte(), jb.pop()!![0])
        assertEquals(14.toByte(), jb.pop()!![0])
    }

    @Test
    fun dropsLatePacketsAfterPlaybackAdvances() {
        val jb = JitterBuffer(initialTargetMs = 40)
        for (i in 0..6) {
            jb.push(i, pcmChunk(i.toByte()))
        }
        assertEquals(0.toByte(), jb.pop()!![0])
        assertEquals(1.toByte(), jb.pop()!![0])

        jb.push(0, pcmChunk(99))
        assertEquals(1L, jb.droppedLateCount)
    }

    @Test
    fun rePrebuffersAfterDrainingEmpty() {
        val jb = JitterBuffer(initialTargetMs = 50) // 50% = 25 ms (5 chunks)
        for (i in 0 until 5) {
            jb.push(i, pcmChunk(i.toByte()))
        }
        // Drain completely
        for (i in 0 until 5) {
            assertNotNull(jb.pop())
        }
        assertNull(jb.pop()) // now unprimed

        // Pushing only 2 chunks (10 ms) must not immediately start choppy playback
        jb.push(5, pcmChunk(5))
        jb.push(6, pcmChunk(6))
        assertNull("Should re-prebuffer to 50% before resuming", jb.pop())

        for (i in 7 until 10) {
            jb.push(i, pcmChunk(i.toByte()))
        }
        assertNotNull(jb.pop())
    }

    @Test
    fun capsOverflowToBoundLatency() {
        val jb = JitterBuffer(initialTargetMs = 40)
        for (i in 0 until 60) {
            jb.push(i, pcmChunk(i.toByte()))
        }
        assertTrue("Overflow should shed old packets", jb.droppedOverflowCount > 0)
        assertTrue("Buffered depth must stay bounded", jb.getBufferedMs() <= 145)
    }

    @Test
    fun autoCalibratesLowJitterWiredToFloor() {
        val auto = AutoJitterController(
            initialTargetMs = 120,
            calibrationWindowMs = 4_000L
        )
        auto.setBluetoothOutput(false)

        var result: Int? = null
        // Steady 5 ms spacing -> ~0 ms jitter, 5 ms P95 gap -> wired floor 40 ms
        for (i in 0..820) {
            val t = i * 5L
            val r = auto.onPacketArrived(arrivalMs = t, senderTimestampMs = t)
            if (r != null) {
                result = r
                break
            }
        }
        assertNotNull("Expected calibration result after 4 seconds", result)
        assertEquals(AutoJitterController.WIRED_OR_SPEAKER_FLOOR_MS, result)
    }

    @Test
    fun autoCalibratesSpikyBluetoothHigherThanFloor() {
        val auto = AutoJitterController(
            initialTargetMs = 120,
            calibrationWindowMs = 4_000L
        )
        auto.setBluetoothOutput(true)

        var result: Int? = null
        var arrival = 0L
        for (i in 0..900) {
            val senderTs = i * 5L
            // Inject periodic 60 ms Wi-Fi burst gaps every 10th packet
            arrival += if (i > 0 && i % 10 == 0) 60L else 2L
            val r = auto.onPacketArrived(arrivalMs = arrival, senderTimestampMs = senderTs)
            if (r != null) {
                result = r
                break
            }
        }
        assertNotNull("Expected calibration result for spiky stream", result)
        assertTrue(
            "Spiky Bluetooth stream should calibrate above 80 ms floor, got $result",
            result!! > AutoJitterController.BLUETOOTH_FLOOR_MS
        )
        assertTrue("Target must stay within 40..300 ms", result <= BridgeConstants.MAX_JITTER_BUFFER_MS)
    }

    @Test
    fun autoScalesUpWithCooldownAndScalesDownSlowlyWithoutOscillating() {
        val auto = AutoJitterController(
            initialTargetMs = 120,
            calibrationWindowMs = 4_000L,
            scaleUpCooldownMs = 3_000L,
            scaleDownCleanWindowMs = 25_000L
        )
        auto.setBluetoothOutput(true)

        // Calibrate steady stream -> Bluetooth floor = 60 ms
        var t = 0L
        var calibrated: Int? = null
        while (t <= 4_100L && calibrated == null) {
            calibrated = auto.onPacketArrived(arrivalMs = t, senderTimestampMs = t)
            t += 5L
        }
        assertEquals(60, calibrated)

        // Underrun triggers +20 ms scale-up (60 -> 80 ms)
        assertEquals(80, auto.evaluateAdaptation(nowMs = 5_000L, newUnderruns = 2, newLateDrops = 0))
        // Within 3 s cooldown -> must NOT jump again
        assertNull(auto.evaluateAdaptation(nowMs = 6_000L, newUnderruns = 3, newLateDrops = 1))
        // After cooldown -> scales up +20 ms (80 -> 100 ms)
        assertEquals(100, auto.evaluateAdaptation(nowMs = 8_500L, newUnderruns = 1, newLateDrops = 0))

        // Clean playback shorter than 25 s -> must NOT scale down yet
        assertNull(auto.evaluateAdaptation(nowMs = 20_000L, newUnderruns = 0, newLateDrops = 0))
        // After 25 s of clean playback -> slowly steps down -10 ms (100 -> 90 ms)
        assertEquals(90, auto.evaluateAdaptation(nowMs = 34_000L, newUnderruns = 0, newLateDrops = 0))
        // Immediately after stepping down -> resets clean window, no oscillation
        assertNull(auto.evaluateAdaptation(nowMs = 35_000L, newUnderruns = 0, newLateDrops = 0))
    }
}
