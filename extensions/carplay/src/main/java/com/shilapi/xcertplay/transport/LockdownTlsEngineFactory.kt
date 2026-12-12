package com.shilapi.xcertplay.transport

import android.annotation.SuppressLint
import com.shilapi.xcertplay.compat.Base64Compat
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PublicKey
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509TrustManager

/**
 * Builds an unstarted client TLS engine for the dedicated USB Lockdown channel.
 *
 * The peer certificate is pinned to the paired device's public key and certificate/root from the
 * [LockdownPairRecord]; hostname endpoint identification is disabled because Lockdown certificates
 * carry no hostname. It must not be reused for internet or general-purpose TLS connections.
 */
object LockdownTlsEngineFactory {
    @Throws(GeneralSecurityException::class)
    fun create(pairRecord: LockdownPairRecord): SSLEngine {
        val password = charArrayOf('l', 'o', 'c', 'k', 'd', 'o', 'w', 'n')
        // Lockdown presents the root identity from the pair record for both the session and
        // service TLS channels. HostCertificate is part of pairing, not this TLS identity.
        val privateKeyPem = pairRecord.rootPrivateKeyPem
        val certificatePem = pairRecord.rootCertificatePem
        val devicePublicKeyPem = pairRecord.devicePublicKeyPem
        val deviceCertificatePem = pairRecord.deviceCertificatePem
        var privateKeyDer: ByteArray? = null
        try {
            privateKeyDer = decodePemBlock(privateKeyPem, BEGIN_PRIVATE_KEY, END_PRIVATE_KEY, "PKCS#8 private key")
            val privateKey = KeyFactory.getInstance("RSA")
                .generatePrivate(PKCS8EncodedKeySpec(privateKeyDer))
            val certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certificatePem)) as X509Certificate
            val trustManager = createTrustManager(
                devicePublicKeyPem = devicePublicKeyPem,
                deviceCertificatePem = deviceCertificatePem,
                rootPublicKey = certificate.publicKey,
            )
            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, password)
                setKeyEntry(KEY_ALIAS, privateKey, password, arrayOf(certificate))
            }
            val keyManagers = KeyManagerFactory.getInstance("PKIX").apply {
                init(keyStore, password)
            }.keyManagers
            val context = SSLContext.getInstance("TLS").apply {
                init(keyManagers, arrayOf(trustManager), null)
            }
            return context.createSSLEngine(PEER_HOST, PEER_PORT).apply {
                useClientMode = true
                // Raw Lockdown sessions use their dedicated trust manager and the engine defaults.
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                    sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = null }
                }
            }
        } finally {
            password.fill('\u0000')
            privateKeyPem.fill(0)
            certificatePem.fill(0)
            devicePublicKeyPem.fill(0)
            deviceCertificatePem.fill(0)
            privateKeyDer?.fill(0)
        }
    }

    @Throws(GeneralSecurityException::class)
    internal fun createTrustManager(
        devicePublicKeyPem: ByteArray,
        deviceCertificatePem: ByteArray,
        rootPublicKey: PublicKey,
    ): X509TrustManager {
        val expectedDevicePublicKey = parseDevicePublicKey(devicePublicKeyPem)
        val expectedDeviceCertificateDer = decodePemBlock(
            deviceCertificatePem,
            BEGIN_CERTIFICATE,
            END_CERTIFICATE,
            "X.509 device certificate",
        )
        return PinnedLockdownTrustManager(
            expectedDevicePublicKey = expectedDevicePublicKey,
            expectedDeviceCertificateDer = expectedDeviceCertificateDer,
            rootPublicKey = rootPublicKey,
        )
    }

    @Throws(GeneralSecurityException::class)
    private fun parseDevicePublicKey(pem: ByteArray): PublicKey {
        if (pem.indexOf(BEGIN_RSA_PUBLIC_KEY) >= 0) {
            return try {
                LockdownPairRecordGenerator.parseDevicePublicKey(pem)
            } catch (error: IllegalArgumentException) {
                throw GeneralSecurityException("Invalid PKCS#1 RSA device public key PEM", error)
            }
        }
        val spkiDer = decodePemBlock(pem, BEGIN_PUBLIC_KEY, END_PUBLIC_KEY, "X.509 device public key")
        return KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(spkiDer))
    }

    private fun decodePemBlock(
        pem: ByteArray,
        beginMarker: ByteArray,
        endMarker: ByteArray,
        label: String,
    ): ByteArray {
        val begin = pem.indexOf(beginMarker)
        val end = if (begin < 0) -1 else pem.indexOf(endMarker, begin + beginMarker.size)
        if (begin < 0 || end < 0) throw GeneralSecurityException("Invalid $label PEM")
        val encoded = pem.copyOfRange(begin + beginMarker.size, end)
        return try {
            Base64Compat.decodeMime(encoded)
        } catch (error: IllegalArgumentException) {
            throw GeneralSecurityException("Invalid $label PEM", error)
        } finally {
            encoded.fill(0)
        }
    }

    private fun ByteArray.indexOf(needle: ByteArray, startIndex: Int = 0): Int {
        if (needle.isEmpty()) return startIndex.coerceIn(0, size)
        for (offset in startIndex.coerceAtLeast(0)..size - needle.size) {
            var matches = true
            for (index in needle.indices) {
                if (this[offset + index] != needle[index]) {
                    matches = false
                    break
                }
            }
            if (matches) return offset
        }
        return -1
    }

    /**
     * Pins the USB Lockdown TLS server leaf certificate to the paired iPhone's public key and
     * either the exact paired DeviceCertificate or a signature chain rooted at the pair record's
     * RootCertificate. Certificate validity dates are intentionally not checked because car head
     * units can boot with an unsynchronized RTC clock before GPS/NTP sync.
     */
    @SuppressLint("CustomX509TrustManager")
    internal class PinnedLockdownTrustManager(
        private val expectedDevicePublicKey: PublicKey,
        private val expectedDeviceCertificateDer: ByteArray,
        private val rootPublicKey: PublicKey,
    ) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("USB Lockdown TLS client does not authenticate client certificates")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            if (chain == null || chain.isEmpty()) {
                throw CertificateException("Lockdown peer presented an empty certificate chain")
            }
            if (authType.isNullOrBlank()) {
                throw CertificateException("Lockdown TLS authType must not be blank")
            }
            val leaf = chain[0]
            if (!publicKeysEqual(leaf.publicKey, expectedDevicePublicKey)) {
                throw CertificateException("Lockdown peer public key does not match paired DevicePublicKey")
            }
            val matchesExactDeviceCert = runCatching {
                MessageDigest.isEqual(leaf.encoded, expectedDeviceCertificateDer)
            }.getOrDefault(false)
            if (!matchesExactDeviceCert && !verifiesToRoot(chain, rootPublicKey)) {
                throw CertificateException(
                    "Lockdown peer certificate does not match paired DeviceCertificate or RootCertificate",
                )
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

        private fun publicKeysEqual(actual: PublicKey?, expected: PublicKey): Boolean {
            if (actual == null) return false
            val actualEncoded = actual.encoded
            val expectedEncoded = expected.encoded
            if (actualEncoded != null && expectedEncoded != null) {
                return MessageDigest.isEqual(actualEncoded, expectedEncoded)
            }
            if (actual is RSAPublicKey && expected is RSAPublicKey) {
                return actual.modulus == expected.modulus && actual.publicExponent == expected.publicExponent
            }
            return false
        }

        private fun verifiesToRoot(chain: Array<out X509Certificate>, rootKey: PublicKey): Boolean {
            if (runCatching { chain[0].verify(rootKey) }.isSuccess) return true
            if (chain.size < 2) return false
            for (index in 0 until chain.size - 1) {
                val issuer = chain[index + 1]
                if (issuer.basicConstraints < 0) return false
                if (runCatching { chain[index].verify(issuer.publicKey) }.isFailure) return false
            }
            return runCatching { chain.last().verify(rootKey) }.isSuccess
        }
    }

    private const val KEY_ALIAS = "lockdown-host"
    private const val PEER_HOST = "Device"
    private const val PEER_PORT = 0
    private val BEGIN_PRIVATE_KEY = ("-----BEGIN " + "PRIVATE KEY-----").toByteArray(StandardCharsets.US_ASCII)
    private val END_PRIVATE_KEY = ("-----END " + "PRIVATE KEY-----").toByteArray(StandardCharsets.US_ASCII)
    private val BEGIN_CERTIFICATE = "-----BEGIN CERTIFICATE-----".toByteArray(StandardCharsets.US_ASCII)
    private val END_CERTIFICATE = "-----END CERTIFICATE-----".toByteArray(StandardCharsets.US_ASCII)
    private val BEGIN_RSA_PUBLIC_KEY = "-----BEGIN RSA PUBLIC KEY-----".toByteArray(StandardCharsets.US_ASCII)
    private val BEGIN_PUBLIC_KEY = "-----BEGIN PUBLIC KEY-----".toByteArray(StandardCharsets.US_ASCII)
    private val END_PUBLIC_KEY = "-----END PUBLIC KEY-----".toByteArray(StandardCharsets.US_ASCII)
}
