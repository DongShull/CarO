package com.shilapi.xcertplay.airplay

import java.math.BigInteger
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Srp6aTest {
    @Test fun rejectsInvalidPublicKeyOrProofLengthsBeforeMath() {
        val validProof = ByteArray(64)
        val validA = ByteArray(384).apply { this[383] = 1 }

        for (badSize in listOf(0, 1, 383, 385, 64 * 1024)) {
            val session = Srp6a.start("Pair-Setup", "3939")
            assertFalse(
                "publicKeyA size $badSize must be rejected",
                session.verify(ByteArray(badSize) { 1 }, validProof).ok,
            )
        }

        for (badProofSize in listOf(0, 63, 65, 128)) {
            val session = Srp6a.start("Pair-Setup", "3939")
            assertFalse(
                "clientProof size $badProofSize must be rejected",
                session.verify(validA, ByteArray(badProofSize)).ok,
            )
        }
    }

    @Test fun verifyIsSingleUsePerSrpSession() {
        val session = Srp6a.start("Pair-Setup", "3939")
        val (validA, validProof) = computeValidClientCredentials(session)

        // First call with wrong proof consumes the session.
        assertFalse(session.verify(validA, ByteArray(64)).ok)

        // Even with exact valid credentials, a second verify call must fail.
        assertFalse(session.verify(validA, validProof).ok)

        // Fresh session accepts valid credentials once, then rejects replay.
        val fresh = Srp6a.start("Pair-Setup", "3939")
        val (freshA, freshProof) = computeValidClientCredentials(fresh)
        val ok = fresh.verify(freshA, freshProof)
        assertTrue(ok.ok)
        assertNotNull(ok.sessionKey)
        assertNotNull(ok.serverProof)
        assertFalse(fresh.verify(freshA, freshProof).ok)
    }

    private fun computeValidClientCredentials(session: Srp6aSession): Pair<ByteArray, ByteArray> {
        val n = Srp6a.modulus()
        val g = Srp6a.generator()
        val privateA = BigInteger.valueOf(42)
        val publicKeyA = Srp6a.pad(g.modPow(privateA, n))
        val publicKeyB = session.publicKey
        val salt = session.salt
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
            groupProof,
            AirPlayCrypto.sha512(username),
            salt,
            publicKeyA,
            publicKeyB,
            sessionKey,
        )
        return publicKeyA to proof
    }
}
