package com.hotspotbridge.network

import android.util.Log
import com.hotspotbridge.core.BridgeConstants
import com.hotspotbridge.core.DeviceSession
import com.hotspotbridge.core.ModuleRegistry
import com.hotspotbridge.core.PendingPairRequest
import com.hotspotbridge.security.AuthManager
import com.hotspotbridge.security.ControlCipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 128-bit AES-CTR + HMAC-SHA256 encrypted, line-delimited JSON control server over plain TCP.
 *
 * Protocol flow:
 * 1. Server sends `dh_hello` (server DH public key, 16-byte salt, persisted SHA-256 fingerprint).
 * 2. Client replies with `dh_client` (client DH public key). Both derive a 128-bit AES-CTR + HMAC key.
 * 3. Every subsequent line is `base64(iv16 || ciphertext || hmac32)` encrypted with AES-128-CTR.
 * 4. Client sends `pair_request`, Android prompts manual Accept/Reject, and issues `session_token`.
 */
class ControlServer(
    private val port: Int,
    private val audioUdpPort: Int,
    private val serverFingerprint: String,
    private val authManager: AuthManager,
    private val moduleRegistry: ModuleRegistry,
    private val scope: CoroutineScope,
    private val onPairRequestCreated: (PendingPairRequest) -> Unit,
    private val onPairRequestDismissed: (String) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private val clientSockets = CopyOnWriteArraySet<Socket>()

    fun start() {
        stop()
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port), 16)
        }
        serverSocket = socket

        acceptJob = scope.launch(Dispatchers.IO) {
            Log.i(TAG, "AES-128 control server listening on port $port")
            while (true) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                clientSockets.add(client)
                launch(Dispatchers.IO) {
                    try {
                        handleClient(client)
                    } catch (_: CancellationException) {
                        // Shutting down
                    } catch (e: Exception) {
                        Log.w(TAG, "Client handler error: ${e.message}")
                    } finally {
                        clientSockets.remove(client)
                        runCatching { client.close() }
                    }
                }
            }
            Log.i(TAG, "AES-128 control server stopped")
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        clientSockets.forEach { runCatching { it.close() } }
        clientSockets.clear()
    }

    private suspend fun handleClient(socket: Socket) {
        socket.soTimeout = HANDSHAKE_READ_TIMEOUT_MS
        socket.tcpNoDelay = true

        val remoteAddress = socket.inetAddress
        val remoteIp = remoteAddress.hostAddress ?: "unknown"
        val input = BufferedInputStream(socket.inputStream, 4096)
        val writerLock = Any()
        val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, StandardCharsets.UTF_8))

        fun writePlainLine(line: String): Boolean = synchronized(writerLock) {
            try {
                writer.write(line)
                writer.write("\n")
                writer.flush()
                true
            } catch (_: Exception) {
                false
            }
        }

        // Step 0: Plaintext DH key exchange (derives 128-bit AES-CTR + HMAC-SHA256 session cipher).
        val (dhPriv, dhPub) = ControlCipher.generateDhKeyPair()
        val salt = ControlCipher.randomSalt16()
        val saltHex = salt.joinToString("") { "%02x".format(it) }
        val dhHello = JSONObject()
            .put("type", "dh_hello")
            .put("pub", dhPub.toString(16))
            .put("salt", saltHex)
            .put("fingerprint", serverFingerprint)
        if (!writePlainLine(dhHello.toString())) return

        val clientDhLine = readBoundedLine(input, BridgeConstants.MAX_CONTROL_LINE_BYTES) ?: return
        val clientDhJson = runCatching { JSONObject(clientDhLine) }.getOrNull() ?: return
        if (clientDhJson.optString("type") != "dh_client") return
        val peerPubHex = clientDhJson.optString("pub")
        if (peerPubHex.isBlank()) return

        val sessionCipher = ControlCipher.deriveSessionCipher(dhPriv, peerPubHex, salt)

        fun sendRaw(line: String): Boolean = writePlainLine(sessionCipher.encryptLine(line))
        fun sendJson(obj: JSONObject): Boolean = sendRaw(obj.toString())
        fun readEncryptedLine(): String? {
            val encLine = readBoundedLine(input, BridgeConstants.MAX_CONTROL_LINE_BYTES * 2) ?: return null
            return sessionCipher.decryptLine(encLine)
        }
        fun closeSocket() {
            runCatching { socket.close() }
        }

        // Send encrypted server hello with metadata only (no secrets, no module access).
        sendJson(
            JSONObject()
                .put("type", "hello")
                .put("protocol_version", BridgeConstants.PROTOCOL_VERSION)
                .put("cert_fingerprint", serverFingerprint)
                .put("available_modules", JSONArray(moduleRegistry.registeredIds().sorted()))
        )

        // Step 1: Must receive pair_request before anything else.
        val firstLine = readEncryptedLine() ?: return
        val pairJson = runCatching { JSONObject(firstLine) }.getOrNull() ?: run {
            sendJson(errorMsg("invalid_json", "Expected JSON pair_request"))
            return
        }

        if (pairJson.optString("type") != "pair_request") {
            sendJson(errorMsg("auth_required", "Must authenticate with pair_request first"))
            return
        }

        val suppliedSecret = pairJson.optString("pin")
            .ifEmpty { pairJson.optString("password") }
        val deviceName = pairJson.optString("device_name", "Unknown Device")
        val requestedModules = mutableListOf<String>()
        val reqArr = pairJson.optJSONArray("requested_modules")
        if (reqArr != null) {
            for (i in 0 until reqArr.length()) {
                requestedModules.add(reqArr.optString(i))
            }
        }

        // Step 2: Verify PIN/password with constant-time comparison and rate limiting.
        when (val check = authManager.verifyCredential(remoteIp, suppliedSecret)) {
            is AuthManager.CredentialCheckResult.Valid -> Unit
            is AuthManager.CredentialCheckResult.Invalid -> {
                sendJson(errorMsg("invalid_credentials", "Invalid pairing PIN or password"))
                return
            }
            is AuthManager.CredentialCheckResult.NotConfigured -> {
                sendJson(errorMsg("password_not_configured", "Host password is not configured"))
                return
            }
            is AuthManager.CredentialCheckResult.RateLimited -> {
                sendJson(
                    errorMsg("rate_limited", "Too many failed attempts. Retry in ${check.retryAfterSeconds}s.")
                        .put("retry_after_seconds", check.retryAfterSeconds)
                )
                return
            }
        }

        val validModules = AuthManager.filterValidModules(requestedModules, moduleRegistry.registeredIds())
        if (validModules.isEmpty()) {
            sendJson(errorMsg("no_valid_modules", "No supported modules requested"))
            return
        }

        // Step 3: Mandatory on-device explicit Accept / Reject confirmation.
        val pending = authManager.enqueuePairRequest(
            deviceName = deviceName,
            remoteIp = remoteIp,
            requestedModules = validModules
        )
        sendJson(
            JSONObject()
                .put("type", "pair_pending")
                .put("request_id", pending.requestId)
                .put("verification_code", pending.verificationCode)
                .put("timeout_seconds", BridgeConstants.PAIR_TIMEOUT_MS / 1000)
        )
        onPairRequestCreated(pending)

        val decision = withTimeoutOrNull(BridgeConstants.PAIR_TIMEOUT_MS) {
            pending.decision.await()
        }
        onPairRequestDismissed(pending.requestId)

        if (decision == null) {
            authManager.cancelPendingRequest(pending.requestId)
            sendJson(errorMsg("pair_timeout", "Pairing approval timed out"))
            return
        }

        if (!decision.accepted) {
            sendJson(
                JSONObject()
                    .put("type", "pair_rejected")
                    .put("reason", decision.reason ?: "rejected_by_user")
            )
            return
        }

        // Step 4: Create authenticated session and issue CSPRNG session token.
        val session = authManager.createSession(
            deviceName = pending.deviceName,
            remoteAddress = remoteAddress,
            approvedModules = decision.approvedModules,
            sendMessage = ::sendRaw,
            closeTransport = ::closeSocket
        )

        val approvedMsg = JSONObject()
            .put("type", "pair_approved")
            .put("session_id", session.sessionId)
            .put("session_token", session.sessionToken)
            .put("approved_modules", JSONArray(session.approvedModules.sorted()))
            .put("audio_udp_port", audioUdpPort)
            .put("screen_tcp_port", BridgeConstants.DEFAULT_SCREEN_TCP_PORT)
            .put("audio_format", JSONObject(AuthManager.defaultPairFormatJson()))
            .put("cert_fingerprint", serverFingerprint)

        if (!sendJson(approvedMsg)) {
            authManager.removeSessionOnDisconnect(session.sessionId)
            return
        }

        // Step 5: Keep authenticated control channel open for lifecycle & module messages.
        socket.soTimeout = SESSION_READ_TIMEOUT_MS
        try {
            while (!socket.isClosed) {
                val line = readEncryptedLine() ?: break
                val msg = runCatching { JSONObject(line) }.getOrNull() ?: continue
                val currentSession = authManager.getSession(session.sessionId) ?: break

                when (msg.optString("type")) {
                    "ping" -> sendJson(
                        JSONObject()
                            .put("type", "pong")
                            .put("ts", msg.optLong("ts", System.currentTimeMillis()))
                    )

                    "disconnect" -> {
                        sendJson(JSONObject().put("type", "bye"))
                        break
                    }

                    "module_control" -> handleModuleControl(currentSession, msg, ::sendJson)

                    else -> sendJson(errorMsg("unknown_message", "Unsupported message type"))
                }
            }
        } finally {
            authManager.removeSessionOnDisconnect(session.sessionId)
        }
    }

    private fun handleModuleControl(
        session: DeviceSession,
        msg: JSONObject,
        sendJson: (JSONObject) -> Boolean
    ) {
        val suppliedToken = msg.optString("session_token")
        if (!AuthManager.constantTimeEquals(session.sessionToken, suppliedToken)) {
            sendJson(errorMsg("invalid_token", "Session token mismatch"))
            return
        }
        val moduleId = msg.optString("module_id")
        val payload = msg.optJSONObject("payload") ?: JSONObject()
        val response = moduleRegistry.dispatchControlMessage(moduleId, session, payload)
        if (response != null) {
            sendJson(
                JSONObject()
                    .put("type", "module_response")
                    .put("module_id", moduleId)
                    .put("payload", response)
            )
        }
    }

    private fun errorMsg(code: String, message: String): JSONObject =
        JSONObject()
            .put("type", "error")
            .put("code", code)
            .put("message", message)

    private fun readBoundedLine(input: BufferedInputStream, maxBytes: Int): String? {
        val buffer = ArrayList<Byte>(256)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buffer.isEmpty()) null else String(buffer.toByteArray(), StandardCharsets.UTF_8)
            }
            if (b == '\n'.code) {
                return String(buffer.toByteArray(), StandardCharsets.UTF_8).trimEnd('\r')
            }
            if (buffer.size >= maxBytes) {
                throw IllegalStateException("Control message exceeded max line size ($maxBytes bytes)")
            }
            buffer.add(b.toByte())
        }
    }

    companion object {
        private const val TAG = "ControlServer"
        private const val HANDSHAKE_READ_TIMEOUT_MS = 15_000
        private const val SESSION_READ_TIMEOUT_MS = 0
    }
}
