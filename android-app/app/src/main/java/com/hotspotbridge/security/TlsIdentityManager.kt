package com.hotspotbridge.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Calendar
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.SSLEngine
import javax.security.auth.x500.X500Principal

/**
 * Manages a device-bound self-signed EC P-256 X.509 certificate stored inside AndroidKeyStore
 * for the TLS-encrypted control plane. No external crypto dependencies required.
 *
 * The SHA-256 certificate fingerprint is displayed on-device and pinned/verified by the
 * Linux client during pairing.
 */
class TlsIdentityManager {
    private val keyStore: KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    @Synchronized
    fun ensureIdentity(): TlsIdentity {
        if (!keyStore.containsAlias(KEY_ALIAS)) {
            generateKeyPair()
        }
        val entry = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.PrivateKeyEntry
            ?: run {
                keyStore.deleteEntry(KEY_ALIAS)
                generateKeyPair()
                keyStore.getEntry(KEY_ALIAS, null) as KeyStore.PrivateKeyEntry
            }

        val certificate = entry.certificate as X509Certificate
        val chain = entry.certificateChain.mapNotNull { it as? X509Certificate }.toTypedArray()
        val fingerprint = sha256Fingerprint(certificate)
        val serverSocketFactory = buildServerSocketFactory(entry.privateKey, chain)

        return TlsIdentity(
            certificate = certificate,
            fingerprintSha256 = fingerprint,
            serverSocketFactory = serverSocketFactory
        )
    }

    @Synchronized
    fun regenerateIdentity(): TlsIdentity {
        if (keyStore.containsAlias(KEY_ALIAS)) {
            keyStore.deleteEntry(KEY_ALIAS)
        }
        return ensureIdentity()
    }

    private fun generateKeyPair() {
        val now = Calendar.getInstance()
        val expiry = Calendar.getInstance().apply { add(Calendar.YEAR, 10) }
        val serial = BigInteger(63, SecureRandom()).abs().max(BigInteger.ONE)

        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(
                KeyProperties.DIGEST_NONE,
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384,
                KeyProperties.DIGEST_SHA512
            )
            .setCertificateSubject(X500Principal("CN=HotspotBridge, O=HotspotBridge Local"))
            .setCertificateSerialNumber(serial)
            .setCertificateNotBefore(now.time)
            .setCertificateNotAfter(expiry.time)
            .setUserAuthenticationRequired(false)
            .build()

        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE).apply {
            initialize(spec)
            generateKeyPair()
        }
    }

    private fun buildServerSocketFactory(
        privateKey: PrivateKey,
        chain: Array<X509Certificate>
    ): SSLServerSocketFactory {
        val keyManager = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?
            ): String? = null

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                if (isEcKeyType(keyType)) arrayOf(KEY_ALIAS) else emptyArray()

            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                socket: Socket?
            ): String? = if (isEcKeyType(keyType)) KEY_ALIAS else null

            override fun chooseEngineServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?
            ): String? = if (isEcKeyType(keyType)) KEY_ALIAS else null

            private fun isEcKeyType(keyType: String?): Boolean {
                val kt = keyType?.uppercase() ?: return false
                return kt == "EC" || kt == "EC_EC" || kt == "EC_RSA"
            }

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == KEY_ALIAS) chain else null

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == KEY_ALIAS) privateKey else null
        }

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(arrayOf(keyManager), null, SecureRandom())
        return sslContext.serverSocketFactory
    }

    data class TlsIdentity(
        val certificate: X509Certificate,
        val fingerprintSha256: String,
        val serverSocketFactory: SSLServerSocketFactory
    )

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "hotspotbridge_tls_identity_v2"

        fun sha256Fingerprint(cert: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            return digest.joinToString(":") { "%02X".format(it) }
        }
    }
}
