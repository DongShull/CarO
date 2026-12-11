package com.shilapi.xcertplay.transport

import com.shilapi.xcertplay.compat.Base64Compat
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LockdownTlsEngineFactoryTest {
    private val bcProvider = BouncyCastleProvider()

    @Test fun trustManagerAcceptsPairedDeviceCertAndRejectsSpoofedOrWrongKeyCerts() {
        val deviceKeyPair = generateRsa2048()
        val attackerKeyPair = generateRsa2048()
        val devicePubPkcs1Pem = pkcs1PublicKeyPem(deviceKeyPair.public as RSAPublicKey)

        val pairRecord = LockdownPairRecordGenerator.generate(
            devicePublicKeyPkcs1Pem = devicePubPkcs1Pem,
            wifiAddress = "aa:bb:cc:dd:ee:ff",
            hostId = "11111111-1111-1111-1111-111111111111",
            systemBuid = "22222222-2222-2222-2222-222222222222",
        )
        val rootCert = parseCertBc(pairRecord.rootCertificatePem)
        val deviceCert = parseCertBc(pairRecord.deviceCertificatePem)
        val hostCert = parseCertBc(pairRecord.hostCertificatePem)

        val trustManager = LockdownTlsEngineFactory.createTrustManager(
            devicePublicKeyPem = pairRecord.devicePublicKeyPem,
            deviceCertificatePem = pairRecord.deviceCertificatePem,
            rootPublicKey = rootCert.publicKey,
        )

        // Paired DeviceCertificate must be accepted.
        trustManager.checkServerTrusted(arrayOf(deviceCert), "ECDHE_RSA")

        // Client auth is unsupported on this client-only engine.
        assertThrowsCertException("checkClientTrusted") {
            trustManager.checkClientTrusted(arrayOf(deviceCert), "RSA")
        }

        // Empty chain / blank authType rejected.
        assertThrowsCertException("empty chain") {
            trustManager.checkServerTrusted(emptyArray(), "ECDHE_RSA")
        }
        assertThrowsCertException("null chain") {
            trustManager.checkServerTrusted(null, "ECDHE_RSA")
        }
        assertThrowsCertException("blank authType") {
            trustManager.checkServerTrusted(arrayOf(deviceCert), "")
        }

        // HostCertificate is signed by our root, but has the wrong public key -> must be rejected.
        assertThrowsCertException("host cert wrong public key") {
            trustManager.checkServerTrusted(arrayOf(hostCert), "ECDHE_RSA")
        }

        // Attacker self-signed cert -> must be rejected.
        val attackerCert = parseCertStd(
            buildSignedCertDer("Attacker", "Attacker", attackerKeyPair.public as RSAPublicKey, attackerKeyPair.private, isCa = false),
        )
        assertThrowsCertException("attacker self-signed cert") {
            trustManager.checkServerTrusted(arrayOf(attackerCert), "ECDHE_RSA")
        }

        // Cert carrying the paired device's public key, but self-signed / signed by an attacker CA -> must be rejected.
        val forgedIssuerCert = parseCertStd(
            buildSignedCertDer("AttackerCA", "Device", deviceKeyPair.public as RSAPublicKey, attackerKeyPair.private, isCa = false),
        )
        assertThrowsCertException("device key under attacker issuer") {
            trustManager.checkServerTrusted(arrayOf(forgedIssuerCert), "ECDHE_RSA")
        }
    }

    @Test fun tlsHandshakeSucceedsOnlyWithPairedDeviceAndRejectsSpoofedServer() {
        val deviceKeyPair = generateRsa2048()
        val rootKeyPair = generateRsa2048()
        val hostKeyPair = generateRsa2048()
        val attackerKeyPair = generateRsa2048()

        val rootDer = buildSignedCertDer("LockdownRoot", "LockdownRoot", rootKeyPair.public as RSAPublicKey, rootKeyPair.private, isCa = true)
        val deviceDer = buildSignedCertDer("LockdownRoot", "LockdownDevice", deviceKeyPair.public as RSAPublicKey, rootKeyPair.private, isCa = false)
        val hostDer = buildSignedCertDer("LockdownRoot", "LockdownHost", hostKeyPair.public as RSAPublicKey, rootKeyPair.private, isCa = false)
        val attackerDer = buildSignedCertDer("SpoofedApple", "SpoofedApple", attackerKeyPair.public as RSAPublicKey, attackerKeyPair.private, isCa = false)

        val pairRecord = LockdownPairRecord.restore(
            hostId = "11111111-1111-1111-1111-111111111111",
            systemBuid = "22222222-2222-2222-2222-222222222222",
            wifiMacAddress = "aa:bb:cc:dd:ee:ff",
            devicePublicKeyPem = pkcs1PublicKeyPem(deviceKeyPair.public as RSAPublicKey),
            deviceCertificatePem = pem("CERTIFICATE", deviceDer),
            hostPrivateKeyPem = pem("PRIVATE KEY", hostKeyPair.private.encoded),
            hostCertificatePem = pem("CERTIFICATE", hostDer),
            rootPrivateKeyPem = pem("PRIVATE KEY", rootKeyPair.private.encoded),
            rootCertificatePem = pem("CERTIFICATE", rootDer),
        )

        // 1. Legitimate paired iPhone server presenting DeviceCertificate + device private key succeeds.
        val goodClient = LockdownTlsEngineFactory.create(pairRecord)
        val goodServer = createServerEngine(deviceKeyPair.private, parseCertStd(deviceDer))
        handshakeEngines(goodClient, goodServer)

        // Verify encrypted application data round-trip succeeds after handshake.
        val payload = "StartService".toByteArray(StandardCharsets.US_ASCII)
        val netBuf = ByteBuffer.allocate(goodClient.session.packetBufferSize)
        goodClient.wrap(ByteBuffer.wrap(payload), netBuf)
        netBuf.flip()
        val appBuf = ByteBuffer.allocate(goodServer.session.applicationBufferSize)
        goodServer.unwrap(netBuf, appBuf)
        appBuf.flip()
        val received = ByteArray(appBuf.remaining()).also(appBuf::get)
        assertArrayEquals(payload, received)

        // 2. Spoofed USB gadget presenting attacker's certificate must fail handshake.
        val clientAgainstAttacker = LockdownTlsEngineFactory.create(pairRecord)
        val attackerServer = createServerEngine(attackerKeyPair.private, parseCertStd(attackerDer))
        try {
            handshakeEngines(clientAgainstAttacker, attackerServer)
            fail("expected TLS handshake to fail against spoofed peer")
        } catch (error: Exception) {
            assertTrue(
                "expected SSLHandshakeException or CertificateException, got $error",
                error is SSLHandshakeException || hasCause(error, CertificateException::class.java),
            )
        }

        // 3. Peer presenting HostCertificate (signed by our root, wrong key) must also fail handshake.
        val clientAgainstHostCert = LockdownTlsEngineFactory.create(pairRecord)
        val wrongKeyServer = createServerEngine(hostKeyPair.private, parseCertStd(hostDer))
        try {
            handshakeEngines(clientAgainstHostCert, wrongKeyServer)
            fail("expected TLS handshake to fail when server presents wrong key even under our root")
        } catch (error: Exception) {
            assertTrue(
                "expected SSLHandshakeException or CertificateException, got $error",
                error is SSLHandshakeException || hasCause(error, CertificateException::class.java),
            )
        }
    }

    private fun handshakeEngines(client: SSLEngine, server: SSLEngine) {
        client.beginHandshake()
        server.beginHandshake()
        var cToS = ByteBuffer.allocate(64 * 1024)
        var sToC = ByteBuffer.allocate(64 * 1024)
        val clientApp = ByteBuffer.allocate(64 * 1024)
        val serverApp = ByteBuffer.allocate(64 * 1024)
        val empty = ByteBuffer.allocate(0)

        var steps = 0
        while (!isDone(client) || !isDone(server)) {
            if (++steps > 64) fail("TLS handshake did not converge")
            stepEngine(client, sToC, cToS, clientApp, empty)
            stepEngine(server, cToS, sToC, serverApp, empty)
        }
    }

    private fun stepEngine(
        engine: SSLEngine,
        inbound: ByteBuffer,
        outbound: ByteBuffer,
        appOut: ByteBuffer,
        empty: ByteBuffer,
    ) {
        while (true) {
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                    while (true) {
                        val task = engine.delegatedTask ?: break
                        task.run()
                    }
                }
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    val result = engine.wrap(empty, outbound)
                    if (result.status == SSLEngineResult.Status.CLOSED) return
                }
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                    inbound.flip()
                    val result = engine.unwrap(inbound, appOut)
                    inbound.compact()
                    if (result.status == SSLEngineResult.Status.BUFFER_UNDERFLOW ||
                        result.status == SSLEngineResult.Status.CLOSED
                    ) {
                        return
                    }
                }
                else -> return
            }
        }
    }

    private fun isDone(engine: SSLEngine): Boolean {
        val status = engine.handshakeStatus
        return status == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING ||
            status == SSLEngineResult.HandshakeStatus.FINISHED
    }

    private fun createServerEngine(privateKey: PrivateKey, cert: X509Certificate): SSLEngine {
        val password = charArrayOf('t', 'e', 's', 't')
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, password)
            setKeyEntry("server", privateKey, password, arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance("PKIX").apply { init(ks, password) }
        val acceptClient = arrayOf<TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            },
        )
        val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, acceptClient, null) }
        return ctx.createSSLEngine().apply {
            useClientMode = false
            wantClientAuth = true
        }
    }

    private fun parseCertBc(pem: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509", bcProvider)
            .generateCertificate(ByteArrayInputStream(pem)) as X509Certificate

    private fun parseCertStd(der: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    private fun assertThrowsCertException(label: String, block: () -> Unit) {
        try {
            block()
            fail("expected CertificateException for $label")
        } catch (_: CertificateException) {
            // expected
        }
    }

    private fun hasCause(error: Throwable, type: Class<out Throwable>): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (type.isInstance(current)) return true
            current = current.cause
        }
        return false
    }

    private fun generateRsa2048(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun pkcs1PublicKeyPem(key: RSAPublicKey): ByteArray {
        val der = sequence(integer(key.modulus), integer(key.publicExponent))
        return pem("RSA PUBLIC KEY", der)
    }

    private fun buildSignedCertDer(
        issuerCn: String,
        subjectCn: String,
        subjectKey: RSAPublicKey,
        signingKey: PrivateKey,
        isCa: Boolean,
    ): ByteArray {
        val sha256WithRsa = algorithmIdentifier("1.2.840.113549.1.1.11")
        val rsaEncryption = algorithmIdentifier("1.2.840.113549.1.1.1")
        val pubBits = sequence(integer(subjectKey.modulus), integer(subjectKey.publicExponent))
        val basicConstraints = if (isCa) {
            extension("2.5.29.19", critical = true, value = sequence(der(0x01, byteArrayOf(0xff.toByte()))))
        } else {
            extension("2.5.29.19", critical = true, value = sequence())
        }
        val tbs = sequence(
            der(0xa0, integer(BigInteger.valueOf(2))),
            integer(BigInteger.ONE),
            sha256WithRsa,
            dn(issuerCn),
            sequence(
                der(0x17, "250101000000Z".toByteArray(StandardCharsets.US_ASCII)),
                der(0x17, "350101000000Z".toByteArray(StandardCharsets.US_ASCII)),
            ),
            dn(subjectCn),
            sequence(rsaEncryption, bitString(pubBits)),
            der(0xa3, sequence(basicConstraints)),
        )
        val sig = Signature.getInstance("SHA256withRSA").apply {
            initSign(signingKey)
            update(tbs)
        }.sign()
        return sequence(tbs, sha256WithRsa, bitString(sig))
    }

    private fun dn(cn: String): ByteArray =
        sequence(der(0x31, sequence(objectIdentifier("2.5.4.3"), der(0x0c, cn.toByteArray(StandardCharsets.UTF_8)))))

    private fun extension(oid: String, critical: Boolean, value: ByteArray): ByteArray =
        if (critical) sequence(objectIdentifier(oid), der(0x01, byteArrayOf(0xff.toByte())), der(0x04, value))
        else sequence(objectIdentifier(oid), der(0x04, value))

    private fun pem(label: String, der: ByteArray): ByteArray =
        "-----BEGIN $label-----\n${Base64Compat.encodeLines(der, 64, "\n")}\n-----END $label-----\n"
            .toByteArray(StandardCharsets.US_ASCII)

    private fun algorithmIdentifier(oid: String): ByteArray = sequence(objectIdentifier(oid), der(0x05, ByteArray(0)))
    private fun sequence(vararg parts: ByteArray): ByteArray = der(0x30, concat(*parts))
    private fun integer(value: BigInteger): ByteArray = der(0x02, value.toByteArray())
    private fun bitString(value: ByteArray): ByteArray = der(0x03, byteArrayOf(0) + value)

    private fun objectIdentifier(oid: String): ByteArray {
        val arcs = oid.split('.').map(String::toLong)
        val out = ByteArrayOutputStream()
        writeBase128(out, arcs[0] * 40 + arcs[1])
        arcs.drop(2).forEach { writeBase128(out, it) }
        return der(0x06, out.toByteArray())
    }

    private fun writeBase128(out: ByteArrayOutputStream, value: Long) {
        var remaining = value
        val buf = ByteArray(10)
        var pos = buf.size
        buf[--pos] = (remaining and 0x7f).toByte()
        remaining = remaining ushr 7
        while (remaining != 0L) {
            buf[--pos] = ((remaining and 0x7f) or 0x80).toByte()
            remaining = remaining ushr 7
        }
        out.write(buf, pos, buf.size - pos)
    }

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        if (content.size < 0x80) {
            out.write(content.size)
        } else {
            var len = content.size
            val buf = ByteArray(4)
            var pos = buf.size
            while (len != 0) {
                buf[--pos] = len.toByte()
                len = len ushr 8
            }
            out.write(0x80 or (buf.size - pos))
            out.write(buf, pos, buf.size - pos)
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach(out::write)
        return out.toByteArray()
    }
}
