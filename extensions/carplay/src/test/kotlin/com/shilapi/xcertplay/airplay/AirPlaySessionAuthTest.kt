package com.shilapi.xcertplay.airplay

import com.shilapi.xcertplay.mfi.MfiAuthenticator
import java.net.InetAddress
import java.net.Socket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AirPlaySessionAuthTest {
    private val pairings = PairingStore()
    private val streams = BplistCodec.encode(mapOf("streams" to emptyList<Any>()))

    @Test fun rejectsPrivilegedMethodsBeforeVerificationRegardlessOfPath() {
        val session = session()
        for ((method, path) in listOf(
            "SETUP" to "/info",
            "RECORD" to "/pair-setup",
            "SET_PARAMETER" to "/info",
            "TEARDOWN" to "/info",
            "GETANCHOR" to "/info",
            "GET" to "/pair-setup",
            "POST" to "/info",
        )) {
            assertEquals("$method $path", 403, request(session, method, path, streams).status)
        }
    }

    @Test fun allowsDiscoveryAndPairingRoutesBeforeVerification() {
        val session = session()
        assertTrue(request(session, "GET", "/info").body.isNotEmpty())
        assertEquals(200, request(session, "OPTIONS", "*").status ?: 200)
        val setup = request(session, "POST", "/pair-setup", pairingTlv(1))
        assertNotNull(Tlv8Codec.decode(setup.body)[3])
        verify(session)
    }

    @Test fun requiresVerifiedSessionAndEncryptedRequestForSetup() {
        val session = session()
        verify(session, installCipher = false)
        assertEquals(403, request(session, "SETUP", "/stream", streams, encrypted = true).status)
        installCipher(session)
        assertEquals(403, request(session, "SETUP", "/stream", streams).status)
        val response = request(session, "SETUP", "/stream", streams, encrypted = true)
        assertEquals(emptyList<Any>(), (BplistCodec.decode(response.body) as Map<*, *>)["streams"])
    }

    @Test fun authSetupRequiresEncryptionAndSucceedsOnlyOnce() {
        var certificateReads = 0
        var signatures = 0
        val mfi = object : MfiAuthenticator {
            override fun protocolMajor() = 3
            override fun readCertificate(maximumOutputLength: Int): ByteArray {
                certificateReads++
                return byteArrayOf(1)
            }
            override fun signChallenge(challenge: ByteArray): ByteArray {
                signatures++
                return byteArrayOf(2)
            }
        }
        val session = session(mfi)
        val body = byteArrayOf(1) + AirPlayCrypto.x25519Generate().publicKey
        assertEquals(403, request(session, "POST", "/auth-setup", body).status)
        assertEquals(0, certificateReads)
        assertEquals(0, signatures)

        verify(session)
        assertEquals(403, request(session, "POST", "/auth-setup", body).status)
        assertEquals(0, certificateReads)
        assertEquals(0, signatures)
        assertEquals(400, request(session, "POST", "/auth-setup", encrypted = true).status)
        val first = request(session, "POST", "/auth-setup", body, encrypted = true)
        assertEquals("application/octet-stream", first.headers["Content-Type"])
        assertTrue(first.body.isNotEmpty())
        assertEquals(403, request(session, "POST", "/auth-setup", body, encrypted = true).status)
        assertEquals(1, certificateReads)
        assertEquals(1, signatures)
    }

    @Test fun rateLimitsPairSetupRequestsPerSessionAndRejectsOversizedA() {
        val session = session()
        val m2 = request(session, "POST", "/pair-setup", pairingTlv(1))
        assertEquals(200, m2.status ?: 200)
        assertNotNull(Tlv8Codec.decode(m2.body)[3])

        val oversizedM3 = pairingTlv(3, Tlv8Item(3, ByteArray(64 * 1024) { 1 }), Tlv8Item(4, ByteArray(64)))
        val m4 = request(session, "POST", "/pair-setup", oversizedM3)
        assertNotNull(Tlv8Codec.decode(m4.body)[7])

        // 3rd and 4th requests still handled, 5th hits per-session rate limit with 429.
        assertEquals(200, request(session, "POST", "/pair-setup", pairingTlv(1)).status ?: 200)
        assertEquals(200, request(session, "POST", "/pair-setup", pairingTlv(1)).status ?: 200)
        assertEquals(429, request(session, "POST", "/pair-setup", pairingTlv(1)).status)
    }

    private fun session(mfi: MfiAuthenticator? = null) = AirPlaySession(
        object : Socket() {
            override fun getInetAddress(): InetAddress = InetAddress.getLoopbackAddress()
        },
        AirPlayConfig("Test", "00:00:00:00:00:01", "00:00:00:00:00:02", "1", AirPlayDisplayConfig(800, 480),
            mainBufferedAudio = true),
        AirPlayIdentity.generate(),
        pairings,
        mfi,
        object : AirPlaySessionListener {},
        object : AirPlayMediaHandler {},
    )

    private fun verify(session: AirPlaySession, installCipher: Boolean = true) {
        val id = "controller".asciiBytes()
        val controller = AirPlayCrypto.ed25519Generate()
        pairings.save("controller", controller.publicKey)
        val ephemeral = AirPlayCrypto.x25519Generate()
        val start = request(session, "POST", "/pair-verify", pairingTlv(1, Tlv8Item(3, ephemeral.publicKey)))
        val serverPublicKey = checkNotNull(Tlv8Codec.decode(start.body)[3])
        val shared = AirPlayCrypto.x25519Shared(ephemeral.privateKey, serverPublicKey)
        val key = AirPlayCrypto.hkdfSha512(
            shared, "Pair-Verify-Encrypt-Salt".asciiBytes(), "Pair-Verify-Encrypt-Info".asciiBytes(),
        )
        val signature = AirPlayCrypto.ed25519Sign(controller.privateKey, ephemeral.publicKey + id + serverPublicKey)
        val proof = Tlv8Codec.encode(listOf(Tlv8Item(1, id), Tlv8Item(10, signature)))
        val sealed = AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonceLabel("PV-Msg03"), proof)
        val finish = request(session, "POST", "/pair-verify", pairingTlv(3, Tlv8Item(5, sealed)))
        assertNull(Tlv8Codec.decode(finish.body)[7])
        assertTrue(session.pairVerify.isVerified)
        if (installCipher) installCipher(session)
    }

    private fun installCipher(session: AirPlaySession) {
        val keys = checkNotNull(session.pairVerify.controlKeys)
        session.cipher = ControlCipher(keys.readKey, keys.writeKey)
    }

    private fun request(
        session: AirPlaySession,
        method: String,
        path: String,
        body: ByteArray = byteArrayOf(),
        encrypted: Boolean = false,
    ) = session.handle(RtspMessage.Request(method, path, "RTSP/1.0", emptyMap(), body), encrypted)
}

internal fun pairingTlv(state: Byte, vararg fields: Tlv8Item): ByteArray =
    Tlv8Codec.encode(listOf(Tlv8Item(6, byteArrayOf(state))) + fields)
