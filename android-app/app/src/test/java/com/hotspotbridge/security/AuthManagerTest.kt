package com.hotspotbridge.security

import com.hotspotbridge.core.AuthMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthManagerTest {

    @Test
    fun verifiesPinAndRateLimitsAfterFiveFailures() {
        val auth = AuthManager(AuthMode.PIN, "") {}
        val pin = auth.currentPin.value
        assertEquals(6, pin.length)

        assertTrue(auth.verifyCredential("192.168.43.10", pin) is AuthManager.CredentialCheckResult.Valid)

        repeat(4) {
            assertTrue(
                auth.verifyCredential("192.168.43.10", "000000".takeIf { it != pin } ?: "999999")
                    is AuthManager.CredentialCheckResult.Invalid
            )
        }
        val fifth = auth.verifyCredential("192.168.43.10", "000000".takeIf { it != pin } ?: "999999")
        assertTrue("5th bad attempt should trigger rate limit", fifth is AuthManager.CredentialCheckResult.RateLimited)

        // Different IP is unaffected
        assertTrue(auth.verifyCredential("192.168.43.20", pin) is AuthManager.CredentialCheckResult.Valid)
    }

    @Test
    fun derivesDeterministicEightByteAudioTag() {
        val t1 = AuthManager.deriveAudioSessionTag("token-a")
        val t2 = AuthManager.deriveAudioSessionTag("token-a")
        val t3 = AuthManager.deriveAudioSessionTag("token-b")
        assertEquals(8, t1.size)
        assertTrue(t1.contentEquals(t2))
        assertFalse(t1.contentEquals(t3))
        assertNotEquals(t1.toList(), t3.toList())
    }

    @Test
    fun filtersUnknownRequestedModules() {
        val allowed = AuthManager.filterValidModules(
            requested = listOf("audio_out", "evil_module", "audio_out", " clipboard "),
            registered = setOf("audio_out", "clipboard")
        )
        assertEquals(listOf("audio_out", "clipboard"), allowed)
    }
}

