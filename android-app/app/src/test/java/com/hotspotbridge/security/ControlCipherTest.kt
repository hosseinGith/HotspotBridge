package com.hotspotbridge.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlCipherTest {

    @Test
    fun `dh key exchange derives matching 128-bit aes-ctr hmac ciphers`() {
        val (privA, pubA) = ControlCipher.generateDhKeyPair()
        val (privB, pubB) = ControlCipher.generateDhKeyPair()
        val salt = ControlCipher.randomSalt16()

        val cipherA = ControlCipher.deriveSessionCipher(privA, pubB.toString(16), salt)
        val cipherB = ControlCipher.deriveSessionCipher(privB, pubA.toString(16), salt)

        val payload = """{"type":"pair_request","pin":"123456","device_name":"omarchy"}"""
        val encrypted = cipherA.encryptLine(payload)
        assertTrue(encrypted.isNotBlank())
        assertEquals(payload, cipherB.decryptLine(encrypted))
    }

    @Test
    fun `tampered ciphertext is rejected by hmac`() {
        val (privA, pubA) = ControlCipher.generateDhKeyPair()
        val (privB, pubB) = ControlCipher.generateDhKeyPair()
        val salt = ControlCipher.randomSalt16()

        val cipherA = ControlCipher.deriveSessionCipher(privA, pubB.toString(16), salt)
        val cipherB = ControlCipher.deriveSessionCipher(privB, pubA.toString(16), salt)

        val encrypted = cipherA.encryptLine("""{"type":"ping"}""")
        val tampered = encrypted.dropLast(2) + (if (encrypted.takeLast(2).startsWith("A")) "B" else "A") + encrypted.last()
        assertNull(cipherB.decryptLine(tampered))
    }
}

