package com.shilapi.xcertplay.airplay

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AirPlaySessionSetupTest {
    @Test fun invalidTimingPortDoesNotFailSessionSetup() {
        val pairings = PairingStore()
        val session = newVerifiedSession(pairings)
        try {
            val body = BplistCodec.encode(
                mapOf(
                    "deviceID" to "AA:BB:CC:DD:EE:FF",
                    "timingPort" to 70000L,
                    "keepAliveLowPower" to true,
                ),
            )
            val response = request(session, "SETUP", "/session", body, encrypted = true)
            assertEquals(200, response.status ?: 200)
            val reply = BplistCodec.decode(response.body) as Map<*, *>
            val timingPort = (reply["timingPort"] as Number).toInt()
            val eventPort = (reply["eventPort"] as Number).toInt()
            val keepAlivePort = (reply["keepAlivePort"] as Number).toInt()
            assertTrue(timingPort in 1..65535)
            assertTrue(eventPort in 1..65535)
            assertTrue(keepAlivePort in 1..65535)
            assertFalse(session.isClosed)
        } finally {
            session.close()
        }
    }

    @Test fun duplicateSessionSetupIsRejectedWithoutClosingSession() {
        val pairings = PairingStore()
        val session = newVerifiedSession(pairings)
        try {
            val sessionSetup = BplistCodec.encode(mapOf("deviceID" to "AA:BB:CC:DD:EE:FF", "timingPort" to 12345L))
            val first = request(session, "SETUP", "/session", sessionSetup, encrypted = true)
            assertEquals(200, first.status ?: 200)

            val second = request(session, "SETUP", "/session", sessionSetup, encrypted = true)
            assertEquals(403, second.status)
            assertFalse(session.isClosed)

            // Stream-level SETUP must still work on the active session.
            val streamSetup = BplistCodec.encode(mapOf("streams" to emptyList<Any>()))
            val third = request(session, "SETUP", "/stream", streamSetup, encrypted = true)
            assertEquals(200, third.status ?: 200)
        } finally {
            session.close()
        }
    }

    @Test fun eventPortAcceptsOnlySingleConnection() {
        val pairings = PairingStore()
        val session = newVerifiedSession(pairings)
        try {
            val body = BplistCodec.encode(mapOf("deviceID" to "AA:BB:CC:DD:EE:FF"))
            val response = request(session, "SETUP", "/session", body, encrypted = true)
            assertEquals(200, response.status ?: 200)
            val eventPort = ((BplistCodec.decode(response.body) as Map<*, *>)["eventPort"] as Number).toInt()

            Socket(InetAddress.getLoopbackAddress(), eventPort).use { firstClient ->
                assertTrue(firstClient.isConnected)
                // Wait briefly for acceptEvent to close the listening ServerSocket.
                var secondRefused = false
                val deadline = System.nanoTime() + 2_000_000_000L
                while (System.nanoTime() < deadline) {
                    try {
                        Socket().use { probe ->
                            probe.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), eventPort), 200)
                        }
                        Thread.sleep(20)
                    } catch (_: Exception) {
                        secondRefused = true
                        break
                    }
                }
                assertTrue("eventPort should stop accepting after first peer", secondRefused)
            }
        } finally {
            session.close()
        }
    }

    @Test fun rejectsSetupWithTooManyStreamEntries() {
        val pairings = PairingStore()
        var audioCallbacks = 0
        val media = object : AirPlayMediaHandler {
            override fun onAudio(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Map<String, Any?>? {
                audioCallbacks++
                return null
            }
        }
        val session = newVerifiedSession(pairings, media)
        try {
            val oversized = List(17) { index ->
                mapOf(
                    "type" to 100L,
                    "audioType" to "default",
                    "streamConnectionID" to (index + 1L),
                )
            }
            val response = request(
                session,
                "SETUP",
                "/stream",
                BplistCodec.encode(mapOf("streams" to oversized)),
                encrypted = true,
            )
            assertEquals(400, response.status)
            assertEquals(0, audioCallbacks)
        } finally {
            session.close()
        }
    }

    private fun newVerifiedSession(
        pairings: PairingStore,
        media: AirPlayMediaHandler = object : AirPlayMediaHandler {},
    ): AirPlaySession {
        val loopback = InetAddress.getLoopbackAddress()
        val session = AirPlaySession(
            object : Socket() {
                override fun getInetAddress(): InetAddress = loopback
                override fun getLocalAddress(): InetAddress = loopback
                override fun getRemoteSocketAddress(): SocketAddress = InetSocketAddress(loopback, 40000)
            },
            AirPlayConfig(
                "Test",
                "00:00:00:00:00:01",
                "00:00:00:00:00:02",
                "1",
                AirPlayDisplayConfig(800, 480),
            ),
            AirPlayIdentity.generate(),
            pairings,
            null,
            object : AirPlaySessionListener {},
            media,
        )
        val id = "controller".asciiBytes()
        val controller = AirPlayCrypto.ed25519Generate()
        pairings.save("controller", controller.publicKey)
        val ephemeral = AirPlayCrypto.x25519Generate()
        val start = request(session, "POST", "/pair-verify", pairingTlv(1, Tlv8Item(3, ephemeral.publicKey)))
        val serverPublicKey = checkNotNull(Tlv8Codec.decode(start.body)[3])
        val shared = AirPlayCrypto.x25519Shared(ephemeral.privateKey, serverPublicKey)
        val key = AirPlayCrypto.hkdfSha512(
            shared,
            "Pair-Verify-Encrypt-Salt".asciiBytes(),
            "Pair-Verify-Encrypt-Info".asciiBytes(),
        )
        val signature = AirPlayCrypto.ed25519Sign(controller.privateKey, ephemeral.publicKey + id + serverPublicKey)
        val proof = Tlv8Codec.encode(listOf(Tlv8Item(1, id), Tlv8Item(10, signature)))
        val sealed = AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonceLabel("PV-Msg03"), proof)
        val finish = request(session, "POST", "/pair-verify", pairingTlv(3, Tlv8Item(5, sealed)))
        assertNull(Tlv8Codec.decode(finish.body)[7])
        assertNotNull(session.pairVerify.controlKeys)
        val keys = checkNotNull(session.pairVerify.controlKeys)
        session.cipher = ControlCipher(keys.readKey, keys.writeKey)
        return session
    }

    private fun request(
        session: AirPlaySession,
        method: String,
        path: String,
        body: ByteArray = byteArrayOf(),
        encrypted: Boolean = false,
    ) = session.handle(RtspMessage.Request(method, path, "RTSP/1.0", emptyMap(), body), encrypted)
}
