package com.hotspotbridge.modules.screen

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import com.hotspotbridge.core.BridgeConstants
import com.hotspotbridge.security.AuthManager
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware H.264 screen encoder + token-gated TCP streaming server for Standalone mode.
 *
 * Protocol on dedicated TCP port (default 5006):
 * 1. Client MUST send one JSON auth line within 5 seconds:
 *    `{"type":"screen_auth","session_token":"<token>"}`
 * 2. Server checks source IP + constant-time `session_token` match against active sessions
 *    permitted to use `screen_control`. Unauthorized connections are closed immediately.
 * 3. Server streams length-prefixed Annex-B H.264 access units:
 *    `[uint32 len][uint32 flags][uint64 pts_us][payload bytes]`
 *    (flags: 1 = codec config SPS/PPS, 2 = IDR keyframe).
 */
class H264StreamServer(
    private val port: Int,
    private val width: Int,
    private val height: Int,
    private val densityDpi: Int,
    private val fps: Int = BridgeConstants.SCREEN_DEFAULT_FPS,
    private val bitrateBps: Int = BridgeConstants.SCREEN_DEFAULT_BITRATE,
    private val projection: MediaProjection,
    private val authorizeClient: (remoteIp: String, token: String) -> Boolean,
    private val onStatsUpdate: (streaming: Boolean, kbps: Int, fps: Int, width: Int, height: Int) -> Unit
) {
    private val running = AtomicBoolean(false)

    private var serverSocket: ServerSocket? = null
    @Volatile
    private var clientSocket: Socket? = null
    @Volatile
    private var clientOutput: BufferedOutputStream? = null
    @Volatile
    private var cachedConfig: ByteArray? = null

    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null

    private var acceptThread: Thread? = null
    private var encodeThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val evenWidth = (width and 1.inv()).coerceAtLeast(320)
        val evenHeight = (height and 1.inv()).coerceAtLeast(320)

        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, evenWidth, evenHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1) // IDR keyframe every 1 s
                setInteger(
                    MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
                )
                setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time priority
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LATENCY, 0)
                }
            }

            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()

            val display = projection.createVirtualDisplay(
                "HotspotBridgeScreen",
                evenWidth,
                evenHeight,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )

            encoder = codec
            inputSurface = surface
            virtualDisplay = display

            val ss = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port), 4)
            }
            serverSocket = ss

            onStatsUpdate(false, 0, 0, evenWidth, evenHeight)

            acceptThread = Thread({ runAcceptLoop(ss, evenWidth, evenHeight) }, "HB-ScreenAccept").apply { start() }
            encodeThread = Thread({ runEncodeLoop(codec, evenWidth, evenHeight) }, "HB-ScreenEncode").apply { start() }

            Log.i(TAG, "H264StreamServer listening on TCP :$port (${evenWidth}x${evenHeight} @ ${fps}fps)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start H264StreamServer: ${e.message}", e)
            stop()
            throw e
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return

        closeClient()
        runCatching { serverSocket?.close() }
        serverSocket = null

        acceptThread?.interrupt()
        encodeThread?.interrupt()
        runCatching { acceptThread?.join(500) }
        runCatching { encodeThread?.join(500) }
        acceptThread = null
        encodeThread = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        cachedConfig = null

        onStatsUpdate(false, 0, 0, 0, 0)
        Log.i(TAG, "H264StreamServer stopped")
    }

    private fun runAcceptLoop(ss: ServerSocket, encW: Int, encH: Int) {
        while (running.get() && !ss.isClosed) {
            val socket = try {
                ss.accept()
            } catch (_: Exception) {
                break
            }

            try {
                socket.soTimeout = AUTH_TIMEOUT_MS
                socket.tcpNoDelay = true
                val remoteIp = socket.inetAddress.hostAddress ?: ""
                val line = readBoundedLine(BufferedInputStream(socket.inputStream), 4096)
                val json = line?.let { runCatching { JSONObject(it) }.getOrNull() }

                val isAuth = json != null &&
                    json.optString("type") == "screen_auth" &&
                    authorizeClient(remoteIp, json.optString("session_token"))

                if (!isAuth) {
                    Log.w(TAG, "Rejected unauthorized screen stream connection from $remoteIp")
                    runCatching { socket.close() }
                    continue
                }

                // Replace any previous viewer cleanly.
                closeClient()
                socket.soTimeout = 0
                val out = BufferedOutputStream(socket.outputStream, 64 * 1024)
                clientSocket = socket
                clientOutput = out

                // Send cached SPS/PPS immediately and ask encoder for an IDR keyframe.
                cachedConfig?.let { cfg ->
                    writeFrame(out, ScreenControlProtocol.FLAG_CONFIG, 0L, cfg)
                }
                requestSyncFrame()
                onStatsUpdate(true, 0, 0, encW, encH)
                Log.i(TAG, "Authorized screen viewer connected from $remoteIp")
            } catch (e: Exception) {
                Log.w(TAG, "Screen client auth error: ${e.message}")
                runCatching { socket.close() }
            }
        }
    }

    private fun runEncodeLoop(codec: MediaCodec, encW: Int, encH: Int) {
        val bufferInfo = MediaCodec.BufferInfo()
        var windowStart = System.currentTimeMillis()
        var windowBytes = 0L
        var windowFrames = 0

        while (running.get()) {
            val outputIndex = try {
                codec.dequeueOutputBuffer(bufferInfo, 20_000L)
            } catch (_: Exception) {
                if (!running.get()) break
                continue
            }

            if (outputIndex >= 0) {
                try {
                    val outBuf = codec.getOutputBuffer(outputIndex)
                    if (outBuf != null && bufferInfo.size > 0) {
                        val bytes = ByteArray(bufferInfo.size)
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        outBuf.get(bytes)

                        val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        if (isConfig) {
                            cachedConfig = bytes
                        }

                        val flags = when {
                            isConfig -> ScreenControlProtocol.FLAG_CONFIG
                            isKey -> ScreenControlProtocol.FLAG_KEYFRAME
                            else -> 0
                        }

                        val out = clientOutput
                        if (out != null) {
                            if (!writeFrame(out, flags, bufferInfo.presentationTimeUs, bytes)) {
                                closeClient()
                                onStatsUpdate(false, 0, 0, encW, encH)
                            } else if (!isConfig) {
                                windowBytes += bytes.size
                                windowFrames++
                            }
                        }
                    }
                } finally {
                    runCatching { codec.releaseOutputBuffer(outputIndex, false) }
                }
            }

            val now = System.currentTimeMillis()
            val elapsed = now - windowStart
            if (elapsed >= 500L) {
                val streaming = clientOutput != null
                val kbps = if (streaming) ((windowBytes * 8.0) / elapsed).toInt() else 0
                val fpsMeasured = if (streaming) ((windowFrames * 1000.0) / elapsed).toInt() else 0
                onStatsUpdate(streaming, kbps, fpsMeasured, encW, encH)
                windowBytes = 0L
                windowFrames = 0
                windowStart = now
            }
        }
    }

    private fun writeFrame(out: BufferedOutputStream, flags: Int, ptsUs: Long, payload: ByteArray): Boolean {
        return synchronized(this) {
            try {
                out.write(ScreenControlProtocol.buildStreamFrameHeader(flags, ptsUs, payload.size))
                out.write(payload)
                out.flush()
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun requestSyncFrame() {
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            encoder?.setParameters(params)
        }
    }

    private fun closeClient() {
        val out = clientOutput
        val sock = clientSocket
        clientOutput = null
        clientSocket = null
        runCatching { out?.close() }
        runCatching { sock?.close() }
    }

    private fun readBoundedLine(input: BufferedInputStream, maxBytes: Int): String? {
        val bytes = ArrayList<Byte>(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (bytes.isEmpty()) null else String(bytes.toByteArray(), StandardCharsets.UTF_8)
            if (b == '\n'.code) return String(bytes.toByteArray(), StandardCharsets.UTF_8).trimEnd('\r')
            if (bytes.size >= maxBytes) return null
            bytes.add(b.toByte())
        }
    }

    companion object {
        private const val TAG = "H264StreamServer"
        private const val AUTH_TIMEOUT_MS = 5_000
    }
}

