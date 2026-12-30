package com.hotspotbridge.modules.audio

import com.hotspotbridge.core.BridgeConstants
import java.util.TreeMap

/**
 * Thread-safe, sequence-ordered PCM jitter buffer tuned for Wi-Fi hotspot + Bluetooth A2DP playback.
 *
 * Features:
 * - Configurable target depth (40–300 ms, default 120 ms)
 * - Hysteresis prebuffering (~60% of target depth) before starting or resuming after underrun
 *   so brief Wi-Fi stalls do not trigger rapid re-underrun stutter loops
 * - 32-bit wrap-safe sequence reordering and out-of-order tracking
 * - Late / duplicate packet rejection
 * - Generous overflow cap to prevent latency runaway without shedding healthy bursts
 */
class JitterBuffer(
    initialTargetMs: Int = BridgeConstants.DEFAULT_JITTER_BUFFER_MS
) {
    private val lock = Any()

    // Keyed by unwrapped monotonic sequence index (Long) for clean wraparound handling.
    private val packets = TreeMap<Long, ByteArray>()

    @Volatile
    private var targetMs: Int = initialTargetMs.coerceIn(
        BridgeConstants.MIN_JITTER_BUFFER_MS,
        BridgeConstants.MAX_JITTER_BUFFER_MS
    )

    private var primed = false
    private var hasReceivedAny = false
    private var lastRawSeq = 0
    private var baseEpoch = 0L
    private var maxUnwrappedSeq = -1L
    private var nextPlaySeq = 0L
    private var bufferedBytes = 0

    var droppedLateCount: Long = 0L
        private set
    var droppedOverflowCount: Long = 0L
        private set
    var outOfOrderCount: Long = 0L
        private set

    fun setTargetBufferMs(ms: Int) {
        val clamped = ms.coerceIn(
            BridgeConstants.MIN_JITTER_BUFFER_MS,
            BridgeConstants.MAX_JITTER_BUFFER_MS
        )
        synchronized(lock) {
            targetMs = clamped
            trimOverflowLocked()
        }
    }

    fun getTargetBufferMs(): Int = targetMs

    fun getBufferedMs(): Int = synchronized(lock) {
        bufferedBytes / BridgeConstants.AUDIO_BYTES_PER_MS
    }

    fun push(rawSeq: Int, pcmData: ByteArray) {
        if (pcmData.isEmpty()) return
        synchronized(lock) {
            if (!hasReceivedAny) {
                hasReceivedAny = true
                lastRawSeq = rawSeq
                baseEpoch = 0L
                val initial = rawSeq.toLong() and 0xFFFF_FFFFL
                nextPlaySeq = initial
                maxUnwrappedSeq = initial
            } else {
                val delta = rawSeq - lastRawSeq // wraps correctly in 32-bit two's complement
                if (delta < -RESET_SEQ_THRESHOLD || delta > RESET_SEQ_THRESHOLD) {
                    // Sender restarted or jumped wildly — reset buffer cleanly.
                    clearLocked()
                    lastRawSeq = rawSeq
                    baseEpoch = 0L
                    val resetSeq = rawSeq.toLong() and 0xFFFF_FFFFL
                    nextPlaySeq = resetSeq
                    maxUnwrappedSeq = resetSeq
                } else {
                    if (rawSeq < lastRawSeq && delta > 0) {
                        baseEpoch += (1L shl 32)
                    }
                    if (delta > 0) {
                        lastRawSeq = rawSeq
                    }
                }
            }

            val unwrapped = unwrapSeq(rawSeq)
            if (primed && unwrapped < nextPlaySeq) {
                droppedLateCount++
                return
            }
            if (packets.containsKey(unwrapped)) {
                return
            }

            if (maxUnwrappedSeq >= 0L && unwrapped < maxUnwrappedSeq) {
                outOfOrderCount++
            } else {
                maxUnwrappedSeq = unwrapped
            }

            packets[unwrapped] = pcmData
            bufferedBytes += pcmData.size
            if (!primed && unwrapped < nextPlaySeq) {
                nextPlaySeq = unwrapped
            }

            trimOverflowLocked()
        }
    }

    /**
     * Pulls the next ordered PCM chunk if prebuffered/primed and available.
     * Returns null when still prebuffering or on underrun (caller emits smooth fade/silence).
     */
    fun pop(): ByteArray? = synchronized(lock) {
        val prebufferBytes = prebufferThresholdBytesLocked()
        if (!primed) {
            if (bufferedBytes >= prebufferBytes && packets.isNotEmpty()) {
                primed = true
                nextPlaySeq = packets.firstKey()
            } else {
                return null
            }
        }

        val exact = packets.remove(nextPlaySeq)
        if (exact != null) {
            bufferedBytes -= exact.size
            nextPlaySeq++
            return exact
        }

        // If the buffer drained completely, drop back to unprimed so we smoothly refill to ~60%.
        if (packets.isEmpty()) {
            primed = false
            bufferedBytes = 0
            return null
        }

        // If missing packet(s) while future packets are already queued, skip ahead when the gap
        // exceeds tolerance or enough audio is queued to keep playback continuous.
        val firstAvailable = packets.firstKey()
        val gap = firstAvailable - nextPlaySeq
        if (gap > MAX_SKIP_GAP || bufferedBytes >= prebufferBytes) {
            nextPlaySeq = firstAvailable
            val data = packets.remove(nextPlaySeq) ?: return null
            bufferedBytes -= data.size
            nextPlaySeq++
            return data
        }

        return null
    }

    fun reset() = synchronized(lock) {
        hasReceivedAny = false
        maxUnwrappedSeq = -1L
        clearLocked()
        droppedLateCount = 0L
        droppedOverflowCount = 0L
        outOfOrderCount = 0L
    }

    private fun prebufferThresholdBytesLocked(): Int {
        // Wait until ~50% of target depth before starting or resuming after underrun.
        val prebufferMs = ((targetMs * PREBUFFER_RATIO) + 0.5).toInt()
            .coerceAtLeast(MIN_PREBUFFER_MS)
        return prebufferMs * BridgeConstants.AUDIO_BYTES_PER_MS
    }

    private fun trimOverflowLocked() {
        val maxBytes = (targetMs * 2 + 60) * BridgeConstants.AUDIO_BYTES_PER_MS
        while (bufferedBytes > maxBytes && packets.size > 1) {
            val dropped = packets.pollFirstEntry() ?: break
            bufferedBytes -= dropped.value.size
            droppedOverflowCount++
            if (primed && dropped.key >= nextPlaySeq) {
                nextPlaySeq = dropped.key + 1
            }
        }
    }

    private fun unwrapSeq(rawSeq: Int): Long {
        val unsigned = rawSeq.toLong() and 0xFFFF_FFFFL
        val lastUnsigned = lastRawSeq.toLong() and 0xFFFF_FFFFL
        return if (rawSeq > lastRawSeq && (rawSeq - lastRawSeq) < 0 && baseEpoch >= (1L shl 32)) {
            (baseEpoch - (1L shl 32)) + unsigned
        } else if (rawSeq < lastRawSeq && (rawSeq - lastRawSeq) > 0 && unsigned < lastUnsigned) {
            baseEpoch + unsigned
        } else {
            baseEpoch + unsigned
        }
    }

    private fun clearLocked() {
        packets.clear()
        bufferedBytes = 0
        primed = false
    }

    private companion object {
        const val PREBUFFER_RATIO = 0.50
        const val MIN_PREBUFFER_MS = 10
        const val RESET_SEQ_THRESHOLD = 10_000
        const val MAX_SKIP_GAP = 6
    }
}
