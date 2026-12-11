package com.shilapi.xcertplay.airplay

import java.math.BigInteger
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairSetupTest {
    private val identity = AirPlayIdentity.generate()
    private val peer = InetAddress.getLoopbackAddress()

    @Test fun populatedStoreRejectsPairSetupFromNewPeer() {
        val pairings = PairingStore()
        assertTrue(pairings.save("existing", AirPlayCrypto.ed25519Generate().publicKey))
        val reply = decode(PairSetup(identity, pairings, peer).handle(pairingTlv(1)))
        assertArrayEquals(byteArrayOf(2), reply[6])
        assertNotNull(reply[7])
        assertNull(reply[3])
    }

    @Test fun storeRejectsKeyReplacementWithoutPersistingIt() {
        val saved = mutableListOf<ByteArray>()
        val pairings = PairingStore { _, key -> saved.add(key) }
        val original = AirPlayCrypto.ed25519Generate().publicKey
        val replacement = AirPlayCrypto.ed25519Generate().publicKey
        assertTrue(pairings.save("existing", original))
        assertTrue(pairings.contains("existing"))
        assertFalse(pairings.save("existing", replacement))
        assertArrayEquals(original, pairings.get("existing"))
        assertEquals(1, saved.size)
        assertArrayEquals(original, saved.single())
    }

    @Test fun firstPairingCompletesAndOtherInFlightPairingCannotBeSaved() {
        val saved = mutableListOf<String>()
        val pairings = PairingStore { id, _ -> saved.add(id) }
        assertTrue(pairings.isEmpty())
        val setup = PairSetup(identity, pairings, peer)
        val otherSetup = PairSetup(identity, pairings, InetAddress.getByName("192.0.2.2"))
        val controller = AirPlayCrypto.ed25519Generate()
        val m5 = completeSrp(setup, "first", controller)
        val otherM5 = completeSrp(otherSetup, "second", AirPlayCrypto.ed25519Generate())

        val reply = decode(setup.handle(m5))
        assertArrayEquals(byteArrayOf(6), reply[6])
        assertNull(reply[7])
        assertNotNull(reply[5])
        assertTrue(setup.complete)
        assertArrayEquals(controller.publicKey, pairings.get("first"))

        assertNotNull(decode(otherSetup.handle(otherM5))[7])
        assertFalse(pairings.contains("second"))
        assertEquals(listOf("first"), saved)
    }

    @Test fun failedSrpAttemptsAreLimitedAcrossConnectionsFromSamePeer() {
        val pairings = PairingStore()
        repeat(5) {
            val setup = PairSetup(identity, pairings, peer)
            assertNotNull(decode(setup.handle(pairingTlv(1)))[3])
            val badProof = pairingTlv(3, Tlv8Item(3, byteArrayOf(1)), Tlv8Item(4, ByteArray(64)))
            assertNotNull(decode(setup.handle(badProof))[7])
        }
        val limited = PairSetup(identity, pairings, peer)
        assertNotNull(decode(limited.handle(pairingTlv(1)))[7])
        val other = PairSetup(identity, pairings, InetAddress.getByName("192.0.2.2"))
        assertNotNull(decode(other.handle(pairingTlv(1)))[3])
    }

    @Test fun attemptBudgetRenewsAfterOneMinute() {
        val pairings = PairingStore()
        repeat(5) { assertTrue(pairings.allowSetupAttempt(peer, now = 0)) }
        val window = TimeUnit.MINUTES.toNanos(1)
        assertFalse(pairings.allowSetupAttempt(peer, now = window - 1))
        assertTrue(pairings.allowSetupAttempt(peer, now = window))
    }

    @Test fun state1AfterSrpClearsSessionKeyAndRejectsState5() {
        val pairings = PairingStore()
        val setup = PairSetup(identity, pairings, peer)
        val m5 = completeSrp(setup, "first", AirPlayCrypto.ed25519Generate())

        val outOfOrderM2 = decode(setup.handle(pairingTlv(1)))
        assertArrayEquals(byteArrayOf(2), outOfOrderM2[6])
        assertNotNull(outOfOrderM2[7])
        assertNull(outOfOrderM2[3])

        val rejectedM6 = decode(setup.handle(m5))
        assertArrayEquals(byteArrayOf(6), rejectedM6[6])
        assertNotNull(rejectedM6[7])
        assertFalse(setup.complete)
        assertTrue(pairings.isEmpty())
    }

    @Test fun completedSetupRejectsState5ReplayEvenAfterStoreClear() {
        val pairings = PairingStore()
        val setup = PairSetup(identity, pairings, peer)
        val m5 = completeSrp(setup, "first", AirPlayCrypto.ed25519Generate())

        val m6 = decode(setup.handle(m5))
        assertNull(m6[7])
        assertTrue(setup.complete)

        pairings.clear()
        val replay = decode(setup.handle(m5))
        assertArrayEquals(byteArrayOf(6), replay[6])
        assertNotNull(replay[7])
        assertTrue(pairings.isEmpty())
    }

    @Test fun failedOrUnexpectedStateInvalidatesSetupInstance() {
        val pairings = PairingStore()
        val setup = PairSetup(identity, pairings, peer)
        assertNotNull(decode(setup.handle(pairingTlv(1)))[3])

        // Unexpected state must clear SRP and fail the instance.
        val badState = decode(setup.handle(pairingTlv(99)))
        assertNotNull(badState[7])

        // Subsequent M3 or M1 on the failed instance is rejected.
        assertNotNull(decode(setup.handle(pairingTlv(3, Tlv8Item(3, ByteArray(384)), Tlv8Item(4, ByteArray(64)))))[7])
        assertNotNull(decode(setup.handle(pairingTlv(1)))[7])
    }

    private fun completeSrp(setup: PairSetup, id: String, controller: AirPlayCrypto.Ed25519KeyPair): ByteArray {
        val reply = decode(setup.handle(pairingTlv(1)))
        val salt = checkNotNull(reply[2])
        val publicKeyB = checkNotNull(reply[3])
        val n = Srp6a.modulus()
        val g = Srp6a.generator()
        val privateA = BigInteger.valueOf(42)
        val publicKeyA = Srp6a.pad(g.modPow(privateA, n))
        val username = "Pair-Setup".asciiBytes()
        val x = Srp6a.toBigInt(AirPlayCrypto.sha512(salt, AirPlayCrypto.sha512("Pair-Setup:3939".asciiBytes())))
        val k = Srp6a.toBigInt(AirPlayCrypto.sha512(Srp6a.toBytes(n), Srp6a.pad(g)))
        val u = Srp6a.toBigInt(AirPlayCrypto.sha512(publicKeyA, publicKeyB))
        val shared = (Srp6a.toBigInt(publicKeyB) - k * g.modPow(x, n)).mod(n).modPow(privateA + u * x, n)
        val sessionKey = AirPlayCrypto.sha512(Srp6a.toBytes(shared))
        val hashN = AirPlayCrypto.sha512(Srp6a.toBytes(n))
        val hashG = AirPlayCrypto.sha512(Srp6a.toBytes(g))
        val groupProof = ByteArray(hashN.size) { (hashN[it].toInt() xor hashG[it].toInt()).toByte() }
        val proof = AirPlayCrypto.sha512(
            groupProof, AirPlayCrypto.sha512(username), salt, publicKeyA, publicKeyB, sessionKey,
        )
        val m4 = decode(setup.handle(pairingTlv(3, Tlv8Item(3, publicKeyA), Tlv8Item(4, proof))))
        assertArrayEquals(AirPlayCrypto.sha512(publicKeyA, proof, sessionKey), m4[4])

        val signer = AirPlayCrypto.hkdfSha512(
            sessionKey, "Pair-Setup-Controller-Sign-Salt".asciiBytes(), "Pair-Setup-Controller-Sign-Info".asciiBytes(),
        )
        val idBytes = id.asciiBytes()
        val signature = AirPlayCrypto.ed25519Sign(controller.privateKey, signer + idBytes + controller.publicKey)
        val key = AirPlayCrypto.hkdfSha512(
            sessionKey, "Pair-Setup-Encrypt-Salt".asciiBytes(), "Pair-Setup-Encrypt-Info".asciiBytes(),
        )
        val credentials = Tlv8Codec.encode(listOf(Tlv8Item(1, idBytes), Tlv8Item(3, controller.publicKey), Tlv8Item(10, signature)))
        val sealed = AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonceLabel("PS-Msg05"), credentials)
        return pairingTlv(5, Tlv8Item(5, sealed))
    }

    private fun decode(body: ByteArray) = Tlv8Codec.decode(body)
}
