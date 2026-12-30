package com.hotspotbridge.modules.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import com.hotspotbridge.core.AudioOutputInfo
import com.hotspotbridge.core.AudioStats
import com.hotspotbridge.core.BridgeConstants
import com.hotspotbridge.core.BridgeModule
import com.hotspotbridge.core.DeviceSession
import com.hotspotbridge.core.ModuleContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Low-latency raw PCM audio receiver module (`audio_out`) tuned for smooth Bluetooth A2DP playback.
 *
 * Packet format (big-endian 16-byte header + raw PCM s16le stereo @ 48 kHz):
 * - bytes 0..7  : 8-byte session tag (first 8 bytes of SHA-256("hb-audio:" + session_token))
 * - bytes 8..11 : uint32 sequence number
 * - bytes 12..15: uint32 sender timestamp in milliseconds
 * - bytes 16..N : raw PCM frames (multiple of 4 bytes: 2 ch * 16-bit LE)
 *
 * Security:
 * - UDP socket is bound ONLY while at least one authenticated session has `audio_out` permission.
 * - Packets from unauthorized IPs or with invalid session tags are dropped immediately.
 *
 * Playback:
 * - Uses [AudioTrack] with `USAGE_MEDIA` and `CONTENT_TYPE_MUSIC` so Android automatically
 *   routes audio to connected Bluetooth A2DP headphones.
 * - Defaults to `PERFORMANCE_MODE_NONE` with a 4x `getMinBufferSize` buffer for glitch-free
 *   Bluetooth A2DP stability. Users can optionally enable Low Latency / Fast Track mode.
 * - Smooth linear fade-out/fade-in prevents audible clicks on brief underruns.
 */
class AudioOutModule : BridgeModule {
    override val id: String = BridgeConstants.MODULE_AUDIO_OUT
    override val displayName: String = "Low-Latency Audio Out"
    override val description: String = "Receives 48 kHz s16le stereo PCM over UDP and plays to Bluetooth/media output."

    private val _isRunning = MutableStateFlow(false)
    override val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _stats = MutableStateFlow(AudioStats())
    val stats: StateFlow<AudioStats> = _stats.asStateFlow()

    private val runningFlag = AtomicBoolean(false)
    private val authorizedPeers = AtomicReference<Map<InetAddress, List<ByteArray>>>(emptyMap())
    private val jitterBuffer = JitterBuffer(BridgeConstants.DEFAULT_JITTER_BUFFER_MS)
    private val autoJitterController = AutoJitterController(BridgeConstants.DEFAULT_JITTER_BUFFER_MS)

    private val rxPackets = AtomicLong(0L)
    private val droppedUnauthorized = AtomicLong(0L)
    private val droppedMalformed = AtomicLong(0L)
    private val underruns = AtomicLong(0L)
    private val bytesInWindow = AtomicLong(0L)

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var audioManager: AudioManager? = null
    @Volatile
    private var audioFocusRequest: AudioFocusRequest? = null
    @Volatile
    private var udpSocket: DatagramSocket? = null
    @Volatile
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var boundPort: Int = 0
    @Volatile
    private var lowLatencyMode: Boolean = false
    @Volatile
    private var autoJitterEnabled: Boolean = true
    @Volatile
    private var pendingTrackRebuild: Boolean = false

    private var rxThread: Thread? = null
    private var playThread: Thread? = null

    fun setJitterBufferMs(ms: Int) {
        jitterBuffer.setTargetBufferMs(ms)
        _stats.value = _stats.value.copy(targetJitterBufferMs = jitterBuffer.getTargetBufferMs())
    }

    fun setAutoJitterBuffer(enabled: Boolean) {
        autoJitterEnabled = enabled
        if (enabled) {
            autoJitterController.reset(jitterBuffer.getTargetBufferMs())
        }
        val autoSnap = autoJitterController.snapshot(enabled)
        _stats.value = _stats.value.copy(
            autoJitterBuffer = enabled,
            autoCalibrating = autoSnap.calibrating,
            smoothedJitterMs = autoSnap.smoothedJitterMs,
            recentP95GapMs = autoSnap.recentP95GapMs
        )
    }

    fun setLowLatencyMode(enabled: Boolean) {
        if (lowLatencyMode != enabled) {
            lowLatencyMode = enabled
            if (runningFlag.get()) {
                pendingTrackRebuild = true
            }
            _stats.value = _stats.value.copy(lowLatencyMode = enabled)
        }
    }

    override fun start(context: ModuleContext) {
        if (!runningFlag.compareAndSet(false, true)) return

        appContext = context.appContext.applicationContext
        boundPort = context.audioUdpPort
        jitterBuffer.reset()
        jitterBuffer.setTargetBufferMs(context.initialJitterBufferMs)
        autoJitterController.reset(context.initialJitterBufferMs)
        autoJitterController.setBluetoothOutput(AudioOutputInfo.isBluetoothOutput(context.appContext))
        rxPackets.set(0L)
        droppedUnauthorized.set(0L)
        droppedMalformed.set(0L)
        underruns.set(0L)
        bytesInWindow.set(0L)
        pendingTrackRebuild = false

        try {
            val socket = DatagramSocket(null).apply {
                reuseAddress = true
                receiveBufferSize = 256 * 1024
                soTimeout = 250
                bind(InetSocketAddress(boundPort))
            }
            udpSocket = socket

            requestAudioFocus(context.appContext)

            val track = createAudioTrack(lowLatencyMode)
            audioTrack = track
            track.play()
            val trackBufferMs = computeTrackBufferMs(track)

            _isRunning.value = true
            _stats.value = AudioStats(
                listening = true,
                boundPort = boundPort,
                targetJitterBufferMs = jitterBuffer.getTargetBufferMs(),
                audioTrackBufferMs = trackBufferMs,
                lowLatencyMode = lowLatencyMode,
                autoJitterBuffer = autoJitterEnabled,
                autoCalibrating = false,
                outputRouteLabel = AudioOutputInfo.describeOutput(context.appContext, track.routedDevice)
            )

            rxThread = Thread({ runReceiveLoop(socket) }, "HB-AudioRx").apply { start() }
            playThread = Thread({ runPlaybackLoop(context.appContext) }, "HB-AudioPlay").apply { start() }

            Log.i(
                TAG,
                "AudioOutModule listening on UDP $boundPort " +
                    "(jitter=${jitterBuffer.getTargetBufferMs()}ms, lowLatency=$lowLatencyMode)"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start AudioOutModule: ${e.message}", e)
            stop()
        }
    }

    override fun stop() {
        if (!runningFlag.compareAndSet(true, false) && !_isRunning.value) return

        runCatching { udpSocket?.close() }
        udpSocket = null

        rxThread?.interrupt()
        playThread?.interrupt()
        runCatching { rxThread?.join(500) }
        runCatching { playThread?.join(500) }
        rxThread = null
        playThread = null

        releaseTrack(audioTrack)
        audioTrack = null
        abandonAudioFocus()

        authorizedPeers.set(emptyMap())
        jitterBuffer.reset()
        autoJitterController.reset(jitterBuffer.getTargetBufferMs())
        _isRunning.value = false
        _stats.value = AudioStats(
            listening = false,
            boundPort = 0,
            targetJitterBufferMs = jitterBuffer.getTargetBufferMs(),
            lowLatencyMode = lowLatencyMode,
            autoJitterBuffer = autoJitterEnabled,
            autoCalibrating = false,
            outputRouteLabel = appContext?.let { AudioOutputInfo.describeOutput(it) } ?: "Default output"
        )
        Log.i(TAG, "AudioOutModule stopped (UDP socket closed)")
    }

    override fun onSessionsChanged(authorizedSessions: List<DeviceSession>) {
        val peerMap = HashMap<InetAddress, MutableList<ByteArray>>()
        for (session in authorizedSessions) {
            peerMap.getOrPut(session.remoteAddress) { mutableListOf() }.add(session.audioSessionTag)
        }
        authorizedPeers.set(peerMap)
    }

    override fun onControlMessage(session: DeviceSession, message: JSONObject): JSONObject {
        return when (message.optString("action")) {
            "get_status" -> JSONObject()
                .put("ok", true)
                .put("listening", _isRunning.value)
                .put("udp_port", boundPort)
                .put("jitter_buffer_ms", jitterBuffer.getTargetBufferMs())
                .put("buffered_ms", jitterBuffer.getBufferedMs())
                .put("low_latency_mode", lowLatencyMode)
                .put("underruns", underruns.get())
                .put("out_of_order", jitterBuffer.outOfOrderCount)

            "set_jitter_buffer_ms" -> {
                val ms = message.optInt("value", jitterBuffer.getTargetBufferMs())
                setJitterBufferMs(ms)
                JSONObject()
                    .put("ok", true)
                    .put("jitter_buffer_ms", jitterBuffer.getTargetBufferMs())
            }

            else -> JSONObject()
                .put("ok", false)
                .put("error", "unsupported_action")
        }
    }

    private fun runReceiveLoop(socket: DatagramSocket) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buffer = ByteArray(MAX_UDP_PACKET_BYTES)
        val packet = DatagramPacket(buffer, buffer.size)
        val tagBuffer = ByteArray(AUTH_TAG_LEN)

        while (runningFlag.get() && !socket.isClosed) {
            try {
                packet.length = buffer.size
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                if (!runningFlag.get()) break
                continue
            }

            val peerTags = authorizedPeers.get()[packet.address]
            if (peerTags.isNullOrEmpty()) {
                droppedUnauthorized.incrementAndGet()
                continue
            }

            val len = packet.length
            if (len <= BridgeConstants.AUDIO_HEADER_BYTES) {
                droppedMalformed.incrementAndGet()
                continue
            }

            val pcmLen = len - BridgeConstants.AUDIO_HEADER_BYTES
            if (pcmLen % BridgeConstants.AUDIO_FRAME_BYTES != 0) {
                droppedMalformed.incrementAndGet()
                continue
            }

            System.arraycopy(buffer, 0, tagBuffer, 0, AUTH_TAG_LEN)
            val tagAuthorized = peerTags.any { MessageDigest.isEqual(it, tagBuffer) }
            if (!tagAuthorized) {
                droppedUnauthorized.incrementAndGet()
                continue
            }

            val seq = ByteBuffer.wrap(buffer, 8, 4).order(ByteOrder.BIG_ENDIAN).int
            val senderTsMs = ByteBuffer.wrap(buffer, 12, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFF_FFFFL
            val pcmCopy = ByteArray(pcmLen)
            System.arraycopy(buffer, BridgeConstants.AUDIO_HEADER_BYTES, pcmCopy, 0, pcmLen)

            if (autoJitterEnabled) {
                val arrivalMs = System.nanoTime() / 1_000_000L
                val calibratedTarget = autoJitterController.onPacketArrived(arrivalMs, senderTsMs)
                if (calibratedTarget != null) {
                    jitterBuffer.setTargetBufferMs(calibratedTarget)
                    Log.i(TAG, "Auto jitter calibrated target=${calibratedTarget}ms")
                }
            }

            jitterBuffer.push(seq, pcmCopy)
            rxPackets.incrementAndGet()
            bytesInWindow.addAndGet(pcmLen.toLong())
        }
    }

    private fun runPlaybackLoop(context: Context) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val silenceChunk = ByteArray(5 * BridgeConstants.AUDIO_BYTES_PER_MS)
        val fadeOutChunk = ByteArray(5 * BridgeConstants.AUDIO_BYTES_PER_MS)

        var lastStatsAt = System.currentTimeMillis()
        var lastDataAt = 0L
        var lastUnderrunSnapshot = 0L
        var lastLateSnapshot = 0L
        var hadAudio = false
        var lastLeft: Short = 0
        var lastRight: Short = 0

        while (runningFlag.get()) {
            if (pendingTrackRebuild) {
                pendingTrackRebuild = false
                val old = audioTrack
                val replacement = runCatching { createAudioTrack(lowLatencyMode) }.getOrNull()
                if (replacement != null) {
                    audioTrack = replacement
                    replacement.play()
                    releaseTrack(old)
                    Log.i(TAG, "Rebuilt AudioTrack (lowLatency=$lowLatencyMode)")
                }
            }

            val track = audioTrack ?: break
            val chunk = jitterBuffer.pop()
            if (chunk != null) {
                lastDataAt = System.currentTimeMillis()
                if (!hadAudio) {
                    // Brief ~1 ms fade-in when resuming from silence to prevent clicks.
                    applyFadeIn(chunk, FADE_IN_FRAMES)
                }
                if (chunk.size >= BridgeConstants.AUDIO_FRAME_BYTES) {
                    val tail = chunk.size - BridgeConstants.AUDIO_FRAME_BYTES
                    lastLeft = readShortLE(chunk, tail)
                    lastRight = readShortLE(chunk, tail + 2)
                }
                hadAudio = true
                writeFully(track, chunk)
            } else {
                val now = System.currentTimeMillis()
                if (lastDataAt > 0L && now - lastDataAt < 1000L && hadAudio) {
                    underruns.incrementAndGet()
                }
                if (hadAudio) {
                    // Ramp down smoothly from last sample to zero so brief dropouts don't click.
                    fillFadeOut(fadeOutChunk, lastLeft, lastRight)
                    writeFully(track, fadeOutChunk)
                    lastLeft = 0
                    lastRight = 0
                    hadAudio = false
                } else {
                    writeFully(track, silenceChunk)
                }
            }

            val now = System.currentTimeMillis()
            val elapsed = now - lastStatsAt
            if (elapsed >= 500L) {
                val bytes = bytesInWindow.getAndSet(0L)
                val kbps = ((bytes * 8.0) / elapsed).toInt()
                val routed = track.routedDevice
                val route = AudioOutputInfo.describeOutput(context, routed)
                autoJitterController.setBluetoothOutput(AudioOutputInfo.isBluetoothOutput(context, routed))

                val curUnderruns = underruns.get()
                val curLate = jitterBuffer.droppedLateCount
                val newUnderruns = (curUnderruns - lastUnderrunSnapshot).coerceAtLeast(0L)
                val newLate = (curLate - lastLateSnapshot).coerceAtLeast(0L)
                lastUnderrunSnapshot = curUnderruns
                lastLateSnapshot = curLate

                if (autoJitterEnabled) {
                    val monoMs = System.nanoTime() / 1_000_000L
                    val adapted = autoJitterController.evaluateAdaptation(monoMs, newUnderruns, newLate)
                    if (adapted != null) {
                        jitterBuffer.setTargetBufferMs(adapted)
                        Log.i(TAG, "Auto jitter adapted target=${adapted}ms (underruns=+$newUnderruns, late=+$newLate)")
                    }
                }

                val autoSnap = autoJitterController.snapshot(autoJitterEnabled)
                _stats.value = AudioStats(
                    listening = runningFlag.get(),
                    boundPort = boundPort,
                    targetJitterBufferMs = jitterBuffer.getTargetBufferMs(),
                    bufferedMs = jitterBuffer.getBufferedMs(),
                    audioTrackBufferMs = computeTrackBufferMs(track),
                    packetsReceived = rxPackets.get(),
                    packetsDroppedUnauthorized = droppedUnauthorized.get(),
                    packetsDroppedMalformed = droppedMalformed.get(),
                    packetsDroppedLate = curLate,
                    outOfOrderPackets = jitterBuffer.outOfOrderCount,
                    underruns = curUnderruns,
                    kbps = kbps,
                    lowLatencyMode = lowLatencyMode,
                    autoJitterBuffer = autoJitterEnabled,
                    autoCalibrating = autoSnap.calibrating,
                    smoothedJitterMs = autoSnap.smoothedJitterMs,
                    recentP95GapMs = autoSnap.recentP95GapMs,
                    outputRouteLabel = route
                )
                lastStatsAt = now
            }
        }
    }

    private fun writeFully(track: AudioTrack, pcm: ByteArray) {
        var offset = 0
        while (offset < pcm.size && runningFlag.get()) {
            val written = track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) break
            offset += written
        }
    }

    private fun createAudioTrack(useLowLatency: Boolean): AudioTrack {
        val channelMask = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(BridgeConstants.AUDIO_SAMPLE_RATE, channelMask, encoding)
            .coerceAtLeast(10 * BridgeConstants.AUDIO_BYTES_PER_MS)

        // Avoid stacking a huge AudioTrack buffer on top of JitterBuffer:
        // - Low Latency ON : 1x getMinBufferSize + PERFORMANCE_MODE_LOW_LATENCY
        // - Low Latency OFF: ~2x getMinBufferSize (capped ~50 ms, never below minBuf) + PERFORMANCE_MODE_NONE
        val maxStableBytes = 50 * BridgeConstants.AUDIO_BYTES_PER_MS
        val bufferSize = if (useLowLatency) {
            minBuf
        } else {
            (minBuf * 2).coerceAtMost(maxStableBytes).coerceAtLeast(minBuf)
        }

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(BridgeConstants.AUDIO_SAMPLE_RATE)
            .setEncoding(encoding)
            .setChannelMask(channelMask)
            .build()

        val perfMode = if (useLowLatency) {
            AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
        } else {
            AudioTrack.PERFORMANCE_MODE_NONE
        }

        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(perfMode)
            .build()
    }

    private fun computeTrackBufferMs(track: AudioTrack): Int {
        return (track.bufferSizeInFrames * 1000L / BridgeConstants.AUDIO_SAMPLE_RATE).toInt()
    }

    private fun requestAudioFocus(context: Context) {
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager = am
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener { /* Keep streaming continuously across transient alerts */ }
                .build()
            audioFocusRequest = req
            am.requestAudioFocus(req)
        }
    }

    private fun abandonAudioFocus() {
        runCatching {
            val req = audioFocusRequest
            if (req != null) {
                audioManager?.abandonAudioFocusRequest(req)
            }
        }
        audioFocusRequest = null
    }

    private fun releaseTrack(track: AudioTrack?) {
        track ?: return
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.stop() }
        runCatching { track.release() }
    }

    private fun fillFadeOut(dest: ByteArray, startL: Short, startR: Short) {
        val frames = dest.size / BridgeConstants.AUDIO_FRAME_BYTES
        for (i in 0 until frames) {
            val gain = 1f - (i.toFloat() / frames.toFloat())
            val l = (startL * gain).toInt().toShort()
            val r = (startR * gain).toInt().toShort()
            val off = i * BridgeConstants.AUDIO_FRAME_BYTES
            writeShortLE(dest, off, l)
            writeShortLE(dest, off + 2, r)
        }
    }

    private fun applyFadeIn(pcm: ByteArray, maxFrames: Int) {
        val availableFrames = pcm.size / BridgeConstants.AUDIO_FRAME_BYTES
        val frames = minOf(availableFrames, maxFrames)
        for (i in 0 until frames) {
            val gain = i.toFloat() / frames.toFloat()
            val off = i * BridgeConstants.AUDIO_FRAME_BYTES
            val l = (readShortLE(pcm, off) * gain).toInt().toShort()
            val r = (readShortLE(pcm, off + 2) * gain).toInt().toShort()
            writeShortLE(pcm, off, l)
            writeShortLE(pcm, off + 2, r)
        }
    }

    private fun readShortLE(buf: ByteArray, offset: Int): Short {
        val lo = buf[offset].toInt() and 0xFF
        val hi = buf[offset + 1].toInt()
        return ((hi shl 8) or lo).toShort()
    }

    private fun writeShortLE(buf: ByteArray, offset: Int, value: Short) {
        buf[offset] = (value.toInt() and 0xFF).toByte()
        buf[offset + 1] = ((value.toInt() shr 8) and 0xFF).toByte()
    }

    companion object {
        private const val TAG = "AudioOutModule"
        private const val AUTH_TAG_LEN = 8
        private const val MAX_UDP_PACKET_BYTES = 2048
        private const val FADE_IN_FRAMES = 48 // ~1 ms at 48 kHz
    }
}
