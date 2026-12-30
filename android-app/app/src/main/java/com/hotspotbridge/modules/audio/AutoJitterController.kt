package com.hotspotbridge.modules.audio

import com.hotspotbridge.core.BridgeConstants
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Estimates arrival jitter (RFC 3550 EWMA + rolling P95 inter-arrival gap) and
 * automatically selects/adapts the jitter buffer target depth.
 *
 * All timing inputs are explicit (`arrivalMs`) so the controller is deterministic
 * and fully unit-testable without real wall-clock sleeps.
 */
class AutoJitterController(
    initialTargetMs: Int = BridgeConstants.DEFAULT_JITTER_BUFFER_MS,
    private val calibrationWindowMs: Long = DEFAULT_CALIBRATION_WINDOW_MS,
    private val scaleUpCooldownMs: Long = DEFAULT_SCALE_UP_COOLDOWN_MS,
    private val scaleDownCleanWindowMs: Long = DEFAULT_SCALE_DOWN_CLEAN_WINDOW_MS
) {
    private val lock = Any()

    // Rolling window of (arrivalMs, gapMs) over the last ~4 seconds.
    private val recentGaps = ArrayDeque<GapSample>(MAX_GAP_SAMPLES)

    private var hasPacket = false
    private var calibrationStartMs = 0L
    private var calibrated = false
    private var lastArrivalMs = 0L
    private var lastTransitMs = 0L
    private var smoothedJitterMs = 0.0
    private var recentP95GapMs = 0.0
    private var currentTargetMs = initialTargetMs.coerceIn(
        BridgeConstants.MIN_JITTER_BUFFER_MS,
        BridgeConstants.MAX_JITTER_BUFFER_MS
    )
    private var lastScaleUpMs = Long.MIN_VALUE / 2
    private var lastCleanWindowStartMs = 0L
    private var lastUnderrunSeenMs = Long.MIN_VALUE / 2
    private var isBluetoothOutput = false

    fun reset(initialTargetMs: Int = currentTargetMs) = synchronized(lock) {
        recentGaps.clear()
        hasPacket = false
        calibrationStartMs = 0L
        calibrated = false
        lastArrivalMs = 0L
        lastTransitMs = 0L
        smoothedJitterMs = 0.0
        recentP95GapMs = 0.0
        currentTargetMs = initialTargetMs.coerceIn(
            BridgeConstants.MIN_JITTER_BUFFER_MS,
            BridgeConstants.MAX_JITTER_BUFFER_MS
        )
        lastScaleUpMs = Long.MIN_VALUE / 2
        lastCleanWindowStartMs = 0L
        lastUnderrunSeenMs = Long.MIN_VALUE / 2
    }

    fun setBluetoothOutput(isBluetooth: Boolean) = synchronized(lock) {
        isBluetoothOutput = isBluetooth
    }

    /**
     * Records one arriving packet. Returns a new target buffer depth (in ms) when calibration
     * finishes or a gentle adjustment fires, or null if no change is needed.
     */
    fun onPacketArrived(arrivalMs: Long, senderTimestampMs: Long): Int? = synchronized(lock) {
        val transitMs = arrivalMs - senderTimestampMs
        if (!hasPacket) {
            hasPacket = true
            calibrationStartMs = arrivalMs
            lastCleanWindowStartMs = arrivalMs
            lastArrivalMs = arrivalMs
            lastTransitMs = transitMs
            return null
        }

        val gapMs = (arrivalMs - lastArrivalMs).coerceAtLeast(0L)
        if (gapMs <= MAX_VALID_GAP_MS) {
            // RFC 3550 §6.4.1 smoothed inter-arrival jitter estimate.
            val d = abs(transitMs - lastTransitMs).toDouble()
            smoothedJitterMs += (d - smoothedJitterMs) / 16.0

            recentGaps.addLast(GapSample(arrivalMs, gapMs.toDouble()))
            trimGapWindowLocked(arrivalMs)
        }

        lastArrivalMs = arrivalMs
        lastTransitMs = transitMs

        if (!calibrated) {
            val elapsed = arrivalMs - calibrationStartMs
            if (elapsed >= calibrationWindowMs && recentGaps.size >= MIN_CALIBRATION_SAMPLES) {
                recentP95GapMs = computeP95GapLocked()
                val recommended = computeTargetLocked()
                calibrated = true
                lastCleanWindowStartMs = arrivalMs
                currentTargetMs = recommended
                return recommended
            }
            return null
        }

        return null
    }

    /**
     * Periodic evaluation called from the playback loop (~500 ms).
     * Handles fast scale-up on underrun/late spikes and slow scale-down after clean playback.
     */
    fun evaluateAdaptation(
        nowMs: Long,
        newUnderruns: Long,
        newLateDrops: Long
    ): Int? = synchronized(lock) {
        if (!hasPacket || !calibrated) return null

        recentP95GapMs = computeP95GapLocked()
        val floorMs = outputFloorMsLocked()

        if (newUnderruns > 0L || newLateDrops > 0L) {
            lastUnderrunSeenMs = nowMs
            lastCleanWindowStartMs = nowMs
            if (nowMs - lastScaleUpMs >= scaleUpCooldownMs && currentTargetMs < BridgeConstants.MAX_JITTER_BUFFER_MS) {
                val stepped = (currentTargetMs + SCALE_UP_STEP_MS)
                    .coerceIn(BridgeConstants.MIN_JITTER_BUFFER_MS, BridgeConstants.MAX_JITTER_BUFFER_MS)
                lastScaleUpMs = nowMs
                currentTargetMs = stepped
                return stepped
            }
            return null
        }

        // Slow scale-down only after a long clean window with zero underruns/late drops
        // and measured target comfortably below the current target.
        val recommended = computeTargetLocked()
        val cleanElapsed = nowMs - lastCleanWindowStartMs
        val sinceUnderrun = nowMs - lastUnderrunSeenMs
        if (cleanElapsed >= scaleDownCleanWindowMs &&
            sinceUnderrun >= scaleDownCleanWindowMs &&
            currentTargetMs > floorMs &&
            recommended <= currentTargetMs - SCALE_DOWN_HYSTERESIS_MS
        ) {
            val stepped = (currentTargetMs - SCALE_DOWN_STEP_MS)
                .coerceAtLeast(floorMs)
                .coerceIn(BridgeConstants.MIN_JITTER_BUFFER_MS, BridgeConstants.MAX_JITTER_BUFFER_MS)
            if (stepped < currentTargetMs) {
                currentTargetMs = stepped
                lastCleanWindowStartMs = nowMs
                return stepped
            }
        }

        return null
    }

    fun snapshot(autoEnabled: Boolean): AutoJitterSnapshot = synchronized(lock) {
        AutoJitterSnapshot(
            calibrating = autoEnabled && hasPacket && !calibrated,
            calibrated = calibrated,
            targetMs = currentTargetMs,
            smoothedJitterMs = smoothedJitterMs,
            recentP95GapMs = recentP95GapMs
        )
    }

    private fun outputFloorMsLocked(): Int =
        if (isBluetoothOutput) BLUETOOTH_FLOOR_MS else WIRED_OR_SPEAKER_FLOOR_MS

    private fun computeTargetLocked(): Int {
        val floorMs = outputFloorMsLocked()
        val raw = max(floorMs.toDouble(), smoothedJitterMs * 3.0 + recentP95GapMs * 1.1)
        return roundTo10(raw).coerceIn(
            BridgeConstants.MIN_JITTER_BUFFER_MS,
            BridgeConstants.MAX_JITTER_BUFFER_MS
        )
    }

    private fun trimGapWindowLocked(nowMs: Long) {
        val cutoff = nowMs - GAP_WINDOW_MS
        while (recentGaps.isNotEmpty() && (recentGaps.first().arrivalMs < cutoff || recentGaps.size > MAX_GAP_SAMPLES)) {
            recentGaps.removeFirst()
        }
    }

    private fun computeP95GapLocked(): Double {
        if (recentGaps.isEmpty()) return 0.0
        val sorted = DoubleArray(recentGaps.size)
        var idx = 0
        for (sample in recentGaps) {
            sorted[idx++] = sample.gapMs
        }
        sorted.sort()
        val p95Index = (ceil(sorted.size * 0.95).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[p95Index]
    }

    private fun roundTo10(value: Double): Int =
        ((value / 10.0).roundToInt() * 10)

    private data class GapSample(
        val arrivalMs: Long,
        val gapMs: Double
    )

    data class AutoJitterSnapshot(
        val calibrating: Boolean,
        val calibrated: Boolean,
        val targetMs: Int,
        val smoothedJitterMs: Double,
        val recentP95GapMs: Double
    )

    companion object {
        const val BLUETOOTH_FLOOR_MS = 60
        const val WIRED_OR_SPEAKER_FLOOR_MS = 30
        const val DEFAULT_CALIBRATION_WINDOW_MS = 4_000L
        const val DEFAULT_SCALE_UP_COOLDOWN_MS = 3_000L
        const val DEFAULT_SCALE_DOWN_CLEAN_WINDOW_MS = 25_000L
        const val SCALE_UP_STEP_MS = 20
        const val SCALE_DOWN_STEP_MS = 10
        const val SCALE_DOWN_HYSTERESIS_MS = 15
        private const val GAP_WINDOW_MS = 4_500L
        private const val MAX_GAP_SAMPLES = 900
        private const val MIN_CALIBRATION_SAMPLES = 10
        private const val MAX_VALID_GAP_MS = 500L
    }
}

