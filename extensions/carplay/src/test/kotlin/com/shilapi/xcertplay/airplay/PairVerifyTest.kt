package com.shilapi.xcertplay.airplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairVerifyTest {
    private val identity = AirPlayIdentity.generate()

    @Test fun verifiedSessionRejectsSecondState1AndPreservesSharedSecret() {
        val pairings = PairingStore()
        val controller = AirPlayCrypto.ed25519Generate()
        assertTrue(pairings.save("controller", controller.publicKey))
        val verify = PairVerify(identity, pairings)

        val originalShared = completeVerify(verify, "controller", controller)
        val originalKeys = checkNotNull(verify.controlKeys)
        assertTrue(verify.isVerified)
        assertArrayEquals(originalShared, verify.shared)

        val attackerEphemeral = AirPlayCrypto.x25519Generate()
        val replayM2 = decode(verify.handle(pairingTlv(1, Tlv8Item(3, attackerEphemeral.publicKey))))
        assertArrayEquals(byteArrayOf(2), replayM2[6])
        assertNotNull(replayM2[7])
        assertNull(replayM2[3])
        assertNull(replayM2[5])

        assertTrue(verify.isVerified)
        assertEquals("controller", verify.verifiedControllerId)
        assertArrayEquals(originalShared, verify.shared)
        assertArrayEquals(originalKeys.readKey, verify.controlKeys?.readKey)
        assertArrayEquals(originalKeys.writeKey, verify.controlKeys?.writeKey)
    }

    @Test fun verifiedSessionRejectsRepeatedState3() {
        val pairings = PairingStore()
        val controller = AirPlayCrypto.ed25519Generate()
        assertTrue(pairings.save("controller", controller.publicKey))
        val verify = PairVerify(identity, pairings)

        completeVerify(verify, "controller", controller)
        val replayM4 = decode(verify.handle(pairingTlv(3, Tlv8Item(5, ByteArray(32)))))
        assertArrayEquals(byteArrayOf(4), replayM4[6])
        assertNotNull(replayM4[7])
        assertTrue(verify.isVerified)
    }

    @Test fun rejectsOutOfOrderAndDuplicateStatesBeforeVerification() {
        val pairings = PairingStore()
        val verify = PairVerify(identity, pairings)

        // M3 before M1
        val earlyM4 = decode(verify.handle(pairingTlv(3, Tlv8Item(5, ByteArray(32)))))
        assertArrayEquals(byteArrayOf(4), earlyM4[6])
        assertNotNull(earlyM4[7])
        assertFalse(verify.isVerified)
        assertNull(verify.shared)

        // M1 -> duplicate M1 resets and rejects
        val ephemeral = AirPlayCrypto.x25519Generate()
        val m2 = decode(verify.handle(pairingTlv(1, Tlv8Item(3, ephemeral.publicKey))))
        assertNull(m2[7])
        assertNull(verify.shared)

        val dupM2 = decode(verify.handle(pairingTlv(1, Tlv8Item(3, AirPlayCrypto.x25519Generate().publicKey))))
        assertArrayEquals(byteArrayOf(2), dupM2[6])
        assertNotNull(dupM2[7])
        assertNull(dupM2[3])

        // Following M3 must fail because duplicate M1 reset state to EXPECT_M1
        val lateM4 = decode(verify.handle(pairingTlv(3, Tlv8Item(5, ByteArray(32)))))
        assertArrayEquals(byteArrayOf(4), lateM4[6])
        assertNotNull(lateM4[7])
    }

    @Test fun failedM4ClearsStateAndAllowsFreshVerifyAfterPairing() {
        val pairings = PairingStore()
        val controller = AirPlayCrypto.ed25519Generate()
        val verify = PairVerify(identity, pairings)

        // First attempt fails because controller is not paired yet (standard iPhone flow).
        val firstEphemeral = AirPlayCrypto.x25519Generate()
        val firstM2 = decode(verify.handle(pairingTlv(1, Tlv8Item(3, firstEphemeral.publicKey))))
        val firstServerPub = checkNotNull(firstM2[3])
        val firstM3 = buildM3("controller", controller, firstEphemeral, firstServerPub)
        val failedM4 = decode(verify.handle(firstM3))
        assertArrayEquals(byteArrayOf(4), failedM4[6])
        assertNotNull(failedM4[7])
        assertFalse(verify.isVerified)
        assertNull(verify.shared)

        // Replaying M3 against the failed handshake must fail even after pairing is added.
        assertTrue(pairings.save("controller", controller.publicKey))
        val retriedM4 = decode(verify.handle(firstM3))
        assertArrayEquals(byteArrayOf(4), retriedM4[6])
        assertNotNull(retriedM4[7])
        assertFalse(verify.isVerified)

        // Fresh M1 -> M3 succeeds once paired.
        val shared = completeVerify(verify, "controller", controller)
        assertTrue(verify.isVerified)
        assertArrayEquals(shared, verify.shared)
    }

    @Test fun rejectsInvalidClientPublicKeyLengthInM1() {
        val verify = PairVerify(identity, PairingStore())
        val reply = decode(verify.handle(pairingTlv(1, Tlv8Item(3, ByteArray(31)))))
        assertArrayEquals(byteArrayOf(2), reply[6])
        assertNotNull(reply[7])
        assertNull(reply[3])
    }

    private fun completeVerify(
        verify: PairVerify,
        controllerId: String,
        controller: AirPlayCrypto.Ed25519KeyPair,
    ): ByteArray {
        val ephemeral = AirPlayCrypto.x25519Generate()
        val m2 = decode(verify.handle(pairingTlv(1, Tlv8Item(3, ephemeral.publicKey))))
        assertNull(m2[7])
        val serverPub = checkNotNull(m2[3])
        val shared = AirPlayCrypto.x25519Shared(ephemeral.privateKey, serverPub)
        val m4 = decode(verify.handle(buildM3(controllerId, controller, ephemeral, serverPub)))
        assertArrayEquals(byteArrayOf(4), m4[6])
        assertNull(m4[7])
        return shared
    }

    private fun buildM3(
        controllerId: String,
        controller: AirPlayCrypto.Ed25519KeyPair,
        ephemeral: AirPlayCrypto.X25519KeyPair,
        serverPub: ByteArray,
    ): ByteArray {
        val id = controllerId.asciiBytes()
        val shared = AirPlayCrypto.x25519Shared(ephemeral.privateKey, serverPub)
        val encKey = AirPlayCrypto.hkdfSha512(
            shared,
            "Pair-Verify-Encrypt-Salt".asciiBytes(),
            "Pair-Verify-Encrypt-Info".asciiBytes(),
        )
        val sig = AirPlayCrypto.ed25519Sign(controller.privateKey, ephemeral.publicKey + id + serverPub)
        val sub = Tlv8Codec.encode(listOf(Tlv8Item(1, id), Tlv8Item(10, sig)))
        val sealed = AirPlayCrypto.chachaSeal(encKey, AirPlayCrypto.nonceLabel("PV-Msg03"), sub)
        return pairingTlv(3, Tlv8Item(5, sealed))
    }

    private fun decode(body: ByteArray) = Tlv8Codec.decode(body)
}
