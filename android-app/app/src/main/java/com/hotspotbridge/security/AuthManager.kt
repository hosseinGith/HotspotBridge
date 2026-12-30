package com.hotspotbridge.security

import com.hotspotbridge.core.AuthMode
import com.hotspotbridge.core.BridgeConstants
import com.hotspotbridge.core.ConnectedDeviceSnapshot
import com.hotspotbridge.core.DeviceSession
import com.hotspotbridge.core.PairDecision
import com.hotspotbridge.core.PendingPairRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Handles pairing credentials (6-digit CSPRNG PIN or custom password), constant-time
 * verification, brute-force rate limiting, manual on-device approval queue, CSPRNG session
 * tokens, per-session UDP authentication tags, and live device session management.
 */
class AuthManager(
    initialMode: AuthMode,
    initialPassword: String,
    private val onSessionsChanged: (List<DeviceSession>) -> Unit
) {
    private val secureRandom = SecureRandom()

    private val _authMode = MutableStateFlow(initialMode)
    val authMode: StateFlow<AuthMode> = _authMode.asStateFlow()

    private val _currentPin = MutableStateFlow(generatePin())
    val currentPin: StateFlow<String> = _currentPin.asStateFlow()

    private val _customPassword = MutableStateFlow(initialPassword)
    val customPassword: StateFlow<String> = _customPassword.asStateFlow()

    private val _pendingRequests = MutableStateFlow<List<PendingPairRequest>>(emptyList())
    val pendingRequests: StateFlow<List<PendingPairRequest>> = _pendingRequests.asStateFlow()

    private val _connectedSnapshots = MutableStateFlow<List<ConnectedDeviceSnapshot>>(emptyList())
    val connectedSnapshots: StateFlow<List<ConnectedDeviceSnapshot>> = _connectedSnapshots.asStateFlow()

    private val activeSessions = ConcurrentHashMap<String, DeviceSession>()
    private val pendingMap = ConcurrentHashMap<String, PendingPairRequest>()
    private val failedAttempts = ConcurrentHashMap<String, AttemptTracker>()

    fun setAuthMode(mode: AuthMode) {
        _authMode.value = mode
    }

    fun regeneratePin(): String {
        val pin = generatePin()
        _currentPin.value = pin
        return pin
    }

    fun setCustomPassword(password: String) {
        _customPassword.value = password
    }

    fun verifyCredential(remoteIp: String, suppliedSecret: String): CredentialCheckResult {
        val now = System.currentTimeMillis()
        val tracker = failedAttempts[remoteIp]
        if (tracker != null && tracker.lockedUntilMs > now) {
            val remainingSec = ((tracker.lockedUntilMs - now) + 999) / 1000
            return CredentialCheckResult.RateLimited(remainingSec)
        }

        val expected = when (_authMode.value) {
            AuthMode.PIN -> _currentPin.value
            AuthMode.PASSWORD -> _customPassword.value
        }

        if (expected.isEmpty()) {
            return CredentialCheckResult.NotConfigured
        }

        val matches = constantTimeEquals(expected, suppliedSecret.trim())
        if (!matches) {
            val updated = failedAttempts.compute(remoteIp) { _, prev ->
                val count = (prev?.failures ?: 0) + 1
                if (count >= MAX_FAILED_ATTEMPTS) {
                    AttemptTracker(failures = 0, lockedUntilMs = now + LOCKOUT_DURATION_MS)
                } else {
                    AttemptTracker(failures = count, lockedUntilMs = 0L)
                }
            }
            return if (updated != null && updated.lockedUntilMs > now) {
                CredentialCheckResult.RateLimited(LOCKOUT_DURATION_MS / 1000)
            } else {
                CredentialCheckResult.Invalid
            }
        }

        failedAttempts.remove(remoteIp)
        return CredentialCheckResult.Valid
    }

    fun enqueuePairRequest(
        deviceName: String,
        remoteIp: String,
        requestedModules: List<String>
    ): PendingPairRequest {
        val requestId = UUID.randomUUID().toString()
        val code = "%04d".format(secureRandom.nextInt(10_000))
        val request = PendingPairRequest(
            requestId = requestId,
            deviceName = deviceName.ifBlank { "Unknown Device" }.take(64),
            remoteIp = remoteIp,
            requestedModules = requestedModules.distinct(),
            verificationCode = code,
            createdAtEpochMs = System.currentTimeMillis(),
            decision = CompletableDeferred()
        )
        pendingMap[requestId] = request
        publishPending()
        return request
    }

    fun resolvePairRequest(requestId: String, accept: Boolean) {
        val request = pendingMap.remove(requestId) ?: return
        publishPending()
        if (accept) {
            request.decision.complete(
                PairDecision(
                    accepted = true,
                    approvedModules = request.requestedModules.toSet()
                )
            )
        } else {
            request.decision.complete(
                PairDecision(
                    accepted = false,
                    reason = "rejected_by_user"
                )
            )
        }
    }

    fun cancelPendingRequest(requestId: String) {
        val request = pendingMap.remove(requestId) ?: return
        publishPending()
        if (!request.decision.isCompleted) {
            request.decision.complete(PairDecision(accepted = false, reason = "cancelled"))
        }
    }

    fun createSession(
        deviceName: String,
        remoteAddress: InetAddress,
        approvedModules: Set<String>,
        sendMessage: (String) -> Boolean,
        closeTransport: () -> Unit
    ): DeviceSession {
        val sessionId = UUID.randomUUID().toString()
        val token = generateSessionToken()
        val audioTag = deriveAudioSessionTag(token)
        val session = DeviceSession(
            sessionId = sessionId,
            sessionToken = token,
            audioSessionTag = audioTag,
            deviceName = deviceName,
            remoteAddress = remoteAddress,
            remoteIp = remoteAddress.hostAddress ?: "unknown",
            approvedModules = approvedModules,
            connectedAtEpochMs = System.currentTimeMillis(),
            sendMessage = sendMessage,
            closeTransport = closeTransport
        )
        activeSessions[sessionId] = session
        publishSessions()
        return session
    }

    fun toggleModulePermission(sessionId: String, moduleId: String, enabled: Boolean): DeviceSession? {
        val updated = activeSessions.computeIfPresent(sessionId) { _, existing ->
            val modules = if (enabled) {
                existing.approvedModules + moduleId
            } else {
                existing.approvedModules - moduleId
            }
            existing.copy(approvedModules = modules)
        }
        if (updated != null) {
            publishSessions()
        }
        return updated
    }

    fun getSession(sessionId: String): DeviceSession? = activeSessions[sessionId]

    fun getActiveSessions(): List<DeviceSession> = activeSessions.values.toList()

    fun getAuthorizedSessions(moduleId: String): List<DeviceSession> =
        activeSessions.values.filter { moduleId in it.approvedModules }

    fun revokeSession(sessionId: String, notifyPeer: Boolean = true) {
        val session = activeSessions.remove(sessionId) ?: return
        publishSessions()
        if (notifyPeer) {
            runCatching {
                session.sendMessage(
                    """{"type":"session_revoked","session_id":"${session.sessionId}","reason":"revoked_by_user"}"""
                )
            }
        }
        runCatching { session.closeTransport() }
    }

    fun removeSessionOnDisconnect(sessionId: String) {
        if (activeSessions.remove(sessionId) != null) {
            publishSessions()
        }
    }

    fun revokeAll() {
        val pendingIds = pendingMap.keys.toList()
        pendingIds.forEach { cancelPendingRequest(it) }

        val sessions = activeSessions.values.toList()
        activeSessions.clear()
        publishSessions()

        sessions.forEach { session ->
            runCatching {
                session.sendMessage(
                    """{"type":"session_revoked","session_id":"${session.sessionId}","reason":"server_stopping"}"""
                )
            }
            runCatching { session.closeTransport() }
        }
    }

    private fun publishPending() {
        _pendingRequests.value = pendingMap.values.sortedBy { it.createdAtEpochMs }
    }

    private fun publishSessions() {
        val list = activeSessions.values.sortedBy { it.connectedAtEpochMs }
        _connectedSnapshots.value = list.map { it.toSnapshot() }
        onSessionsChanged(list)
    }

    private fun generatePin(): String = "%06d".format(secureRandom.nextInt(1_000_000))

    private fun generateSessionToken(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private data class AttemptTracker(
        val failures: Int,
        val lockedUntilMs: Long
    )

    sealed class CredentialCheckResult {
        data object Valid : CredentialCheckResult()
        data object Invalid : CredentialCheckResult()
        data object NotConfigured : CredentialCheckResult()
        data class RateLimited(val retryAfterSeconds: Long) : CredentialCheckResult()
    }

    companion object {
        private const val MAX_FAILED_ATTEMPTS = 5
        private const val LOCKOUT_DURATION_MS = 30_000L
        const val AUDIO_TAG_LENGTH = 8

        /**
         * Derives an 8-byte UDP session tag from the CSPRNG session token so the raw
         * session token is never placed in plaintext UDP headers.
         */
        fun deriveAudioSessionTag(sessionToken: String): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("hb-audio:$sessionToken".toByteArray(StandardCharsets.UTF_8))
            return digest.copyOfRange(0, AUDIO_TAG_LENGTH)
        }

        fun constantTimeEquals(a: String, b: String): Boolean {
            val aHash = MessageDigest.getInstance("SHA-256").digest(a.toByteArray(StandardCharsets.UTF_8))
            val bHash = MessageDigest.getInstance("SHA-256").digest(b.toByteArray(StandardCharsets.UTF_8))
            return MessageDigest.isEqual(aHash, bHash)
        }

        fun filterValidModules(requested: List<String>, registered: Set<String>): List<String> =
            requested.map { it.trim() }.filter { it in registered }.distinct()

        fun defaultPairFormatJson(): String =
            """{"codec":"pcm_s16le","sample_rate":${BridgeConstants.AUDIO_SAMPLE_RATE},"channels":${BridgeConstants.AUDIO_CHANNELS},"frame_ms":5}"""
    }
}

