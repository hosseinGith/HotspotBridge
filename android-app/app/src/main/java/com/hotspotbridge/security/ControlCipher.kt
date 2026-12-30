package com.hotspotbridge.security

import android.content.Context
import java.io.File
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Dependency-free 128-bit authenticated encryption (`AES-128-CTR` + `HMAC-SHA256`)
 * with RFC 3526 2048-bit Diffie-Hellman key exchange and a persisted software identity
 * fingerprint stored in app-private `filesDir` (completely avoids AndroidKeyStore/TLS bugs).
 */
object ControlCipher {

    // RFC 3526 2048-bit MODP Group 14 prime
    private val DH_P = BigInteger(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1" +
            "29024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
            "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245" +
            "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
            "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D" +
            "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
            "83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
            "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
            "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9" +
            "DE2BCBF6955817183995497CEA956AE515D2261898FA0510" +
            "15728E5A8AACAA68FFFFFFFFFFFFFFFF",
        16
    )
    private val DH_G = BigInteger.valueOf(2)
    private val random = SecureRandom()

    fun loadOrCreateFingerprint(context: Context): String {
        val file = File(context.filesDir, "bridge_identity_id.txt")
        if (file.exists()) {
            val existing = runCatching { file.readText(StandardCharsets.UTF_8).trim() }.getOrNull()
            if (!existing.isNullOrBlank() && existing.length >= 64) {
                return existing
            }
        }
        val secret = ByteArray(32).also { random.nextBytes(it) }
        val digest = MessageDigest.getInstance("SHA-256").digest(secret)
        val fp = digest.joinToString(":") { "%02X".format(it) }
        runCatching { file.writeText(fp, StandardCharsets.UTF_8) }
        return fp
    }

    fun generateDhKeyPair(): Pair<BigInteger, BigInteger> {
        val priv = BigInteger(256, random).max(BigInteger.valueOf(2))
        val pub = DH_G.modPow(priv, DH_P)
        return priv to pub
    }

    fun randomSalt16(): ByteArray = ByteArray(16).also { random.nextBytes(it) }

    fun deriveSessionCipher(
        myPrivateKey: BigInteger,
        peerPublicHex: String,
        salt: ByteArray
    ): SessionCipher {
        val peerPub = BigInteger(peerPublicHex, 16)
        require(peerPub > BigInteger.ONE && peerPub < DH_P.subtract(BigInteger.ONE)) {
            "Invalid peer DH public key"
        }
        val shared = peerPub.modPow(myPrivateKey, DH_P)
        val sharedBytes = toUnsignedBytes(shared)

        val masterDigest = MessageDigest.getInstance("SHA-256").apply {
            update(sharedBytes)
            update(salt)
            update("HotspotBridge-128".toByteArray(StandardCharsets.UTF_8))
        }.digest()

        val aesKeyBytes = masterDigest.copyOfRange(0, 16) // 128-bit AES key
        val macKeyBytes = MessageDigest.getInstance("SHA-256").apply {
            update(masterDigest)
            update("mac".toByteArray(StandardCharsets.UTF_8))
        }.digest()

        return SessionCipher(aesKeyBytes, macKeyBytes)
    }

    private fun toUnsignedBytes(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
    }

    class SessionCipher(
        private val aesKeyBytes: ByteArray,
        private val macKeyBytes: ByteArray
    ) {
        private val aesSpec = SecretKeySpec(aesKeyBytes, "AES")
        private val macSpec = SecretKeySpec(macKeyBytes, "HmacSHA256")
        private val encLock = Any()

        fun encryptLine(plaintextJson: String): String = synchronized(encLock) {
            val iv = ByteArray(16).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, aesSpec, IvParameterSpec(iv))
            val ct = cipher.doFinal(plaintextJson.toByteArray(StandardCharsets.UTF_8))

            val mac = Mac.getInstance("HmacSHA256").apply {
                init(macSpec)
                update(iv)
                update(ct)
            }.doFinal()

            val packet = ByteArray(16 + ct.size + 32)
            System.arraycopy(iv, 0, packet, 0, 16)
            System.arraycopy(ct, 0, packet, 16, ct.size)
            System.arraycopy(mac, 0, packet, 16 + ct.size, 32)
            Base64.getEncoder().encodeToString(packet)
        }

        fun decryptLine(encodedBase64: String): String? {
            val packet = runCatching { Base64.getDecoder().decode(encodedBase64.trim()) }.getOrNull()
                ?: return null
            if (packet.size < 16 + 32) return null

            val iv = packet.copyOfRange(0, 16)
            val ct = packet.copyOfRange(16, packet.size - 32)
            val receivedMac = packet.copyOfRange(packet.size - 32, packet.size)

            val expectedMac = Mac.getInstance("HmacSHA256").apply {
                init(macSpec)
                update(iv)
                update(ct)
            }.doFinal()

            if (!MessageDigest.isEqual(receivedMac, expectedMac)) return null

            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, aesSpec, IvParameterSpec(iv))
            val pt = cipher.doFinal(ct)
            return String(pt, StandardCharsets.UTF_8)
        }
    }
}

