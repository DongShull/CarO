package com.shilapi.xcertplay.airplay

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CarPlayMediaEngineTest {
    @Test fun rejectsUnknownAndNonStringAudioTypes() {
        val engine = CarPlayMediaEngine(object : MediaSink {})
        val session = newVerifiedSession(engine)
        try {
            assertNull(engine.onAudio(session, 100, audioStream("attacker-0", 1L)))
            assertNull(engine.onAudio(session, 100, mapOf("audioType" to 123L, "streamConnectionID" to 2L)))
            assertNotNull(engine.onAudio(session, 100, audioStream("default", 3L)))
        } finally {
            session.close()
        }
    }

    @Test fun enforcesPerSessionAudioStreamLimitAndAllowsReplacement() {
        val engine = CarPlayMediaEngine(object : MediaSink {})
        val session = newVerifiedSession(engine)
        try {
            val validPairs = listOf(
                100 to "default",
                100 to "media",
                100 to "telephony",
                100 to "speechRecognition",
                100 to "alert",
                100 to "compatibility",
                101 to "default",
                102 to "media",
            )
            validPairs.forEachIndexed { index, (type, audioType) ->
                assertNotNull(
                    "pair $type/$audioType should succeed within cap",
                    engine.onAudio(session, type, audioStream(audioType, index + 1L)),
                )
            }

            // 9th distinct audio stream exceeds per-session cap.
            assertNull(engine.onAudio(session, 101, audioStream("compatibility", 99L)))

            // Replacing an already-active (type, audioType) stream still succeeds at cap.
            assertNotNull(engine.onAudio(session, 102, audioStream("media", 100L)))

            // After tearing down type 102, creating a new distinct audio stream succeeds again.
            engine.onTeardown(session, 102)
            assertNotNull(engine.onAudio(session, 101, audioStream("compatibility", 101L)))
        } finally {
            session.close()
        }
    }

    private fun audioStream(audioType: String, connectionId: Long): Map<String, Any?> = mapOf(
        "type" to 100L,
        "audioType" to audioType,
        "audioFormat" to 0x800L,
        "streamConnectionID" to connectionId,
    )

    private fun newVerifiedSession(
        media: AirPlayMediaHandler,
        videoInCar: Boolean = false,
    ): AirPlaySession {
        val loopback = InetAddress.getLoopbackAddress()
        val pairings = PairingStore()
        val session = AirPlaySession(
            object : Socket() {
                override fun getInetAddress(): InetAddress = loopback
                override fun getLocalAddress(): InetAddress = loopback
                override fun getRemoteSocketAddress(): SocketAddress = InetSocketAddress(loopback, 40001)
            },
            AirPlayConfig(
                "Test",
                "00:00:00:00:00:01",
                "00:00:00:00:00:02",
                "1",
                AirPlayDisplayConfig(800, 480),
                videoInCar = videoInCar,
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
        val start = session.handle(
            RtspMessage.Request("POST", "/pair-verify", "RTSP/1.0", emptyMap(), pairingTlv(1, Tlv8Item(3, ephemeral.publicKey))),
            encrypted = false,
        )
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
        session.handle(
            RtspMessage.Request("POST", "/pair-verify", "RTSP/1.0", emptyMap(), pairingTlv(3, Tlv8Item(5, sealed))),
            encrypted = false,
        )
        val keys = checkNotNull(session.pairVerify.controlKeys)
        session.cipher = ControlCipher(keys.readKey, keys.writeKey)
        return session
    }
}
