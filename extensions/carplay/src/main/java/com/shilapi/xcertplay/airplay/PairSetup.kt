package com.shilapi.xcertplay.airplay

import android.util.Log
import java.net.InetAddress

/**
 * CarPlay pair-setup responder (accessory/server side).
 *
 * Uses unauthenticated SRP-6a with the fixed PIN "3939", then exchanges encrypted long-term
 * Ed25519 keys. The controller's key is persisted for later pair-verify. TLV8 over
 * "application/pairing+tlv8".
 */
class PairSetup(
    private val identity: AirPlayIdentity,
    private val pairings: PairingStore,
    private val peer: InetAddress?,
) {
    private enum class Stage {
        EXPECT_M1,
        EXPECT_M3,
        EXPECT_M5,
        COMPLETE,
        FAILED,
    }

    private var stage = Stage.EXPECT_M1
    private var srp: Srp6aSession? = null
    private var sessionKey: ByteArray? = null
    var complete: Boolean = false
        private set

    fun handle(body: ByteArray): ByteArray {
        var state: Int? = null
        return try {
            val tlv = Tlv8Codec.decode(body)
            state = tlv[TYPE_STATE]?.firstOrNull()?.toInt()?.and(0xff)
            if (stage == Stage.COMPLETE || stage == Stage.FAILED) {
                clearTransient()
                return err(errorStateFor(state))
            }
            if (!pairings.isEmpty()) {
                fail()
                return reject(errorStateFor(state), "pairing store is already populated")
            }
            when {
                stage == Stage.EXPECT_M1 && state == 1 -> m2()
                stage == Stage.EXPECT_M3 && state == 3 -> m4(tlv)
                stage == Stage.EXPECT_M5 && state == 5 -> m6(tlv)
                else -> {
                    fail()
                    err(errorStateFor(state))
                }
            }
        } catch (_: Exception) {
            if (stage != Stage.COMPLETE) fail() else clearTransient()
            err(errorStateFor(state))
        }
    }

    private fun m2(): ByteArray {
        clearTransient()
        complete = false
        if (peer == null || !pairings.allowSetupAttempt(peer)) {
            fail()
            return reject(2, "peer unavailable or attempt limit reached")
        }
        val session = Srp6a.start(SETUP_USERNAME, SETUP_CODE)
        srp = session
        stage = Stage.EXPECT_M3
        return Tlv8Codec.encode(
            listOf(
                Tlv8Item(TYPE_STATE, byteArrayOf(2)),
                Tlv8Item(TYPE_PUBLIC_KEY, session.publicKey),
                Tlv8Item(TYPE_SALT, session.salt),
            ),
        )
    }

    private fun m4(tlv: Map<Int, ByteArray>): ByteArray {
        val publicKeyA = tlv[TYPE_PUBLIC_KEY]
        val proof = tlv[TYPE_PROOF]
        val session = srp
        clearTransient()
        if (session == null || publicKeyA == null || publicKeyA.size != Srp6a.N_BYTES || proof?.size != Srp6a.PROOF_BYTES) {
            fail()
            return err(4)
        }
        val result = session.verify(publicKeyA, proof)
        if (!result.ok || result.sessionKey == null || result.serverProof == null) {
            fail()
            return err(4)
        }
        sessionKey = result.sessionKey
        stage = Stage.EXPECT_M5
        return Tlv8Codec.encode(
            listOf(
                Tlv8Item(TYPE_STATE, byteArrayOf(4)),
                Tlv8Item(TYPE_PROOF, result.serverProof),
            ),
        )
    }

    private fun m6(tlv: Map<Int, ByteArray>): ByteArray {
        val encrypted = tlv[TYPE_ENCRYPTED_DATA]
        val key = sessionKey
        clearTransient()
        if (key == null || encrypted == null) {
            fail()
            return err(6)
        }

        val encryptionKey = AirPlayCrypto.hkdfSha512(key, ENCRYPT_SALT.asciiBytes(), ENCRYPT_INFO.asciiBytes())
        val sub = Tlv8Codec.decode(AirPlayCrypto.chachaOpen(encryptionKey, AirPlayCrypto.nonceLabel(MSG05), encrypted))
        val controllerId = sub[TYPE_IDENTIFIER]
        val controllerLtpk = sub[TYPE_PUBLIC_KEY]
        val controllerSignature = sub[TYPE_SIGNATURE]
        if (controllerId == null || controllerLtpk == null || controllerSignature == null) {
            fail()
            return err(6)
        }

        val controllerSignKey = AirPlayCrypto.hkdfSha512(
            key,
            CONTROLLER_SIGN_SALT.asciiBytes(),
            CONTROLLER_SIGN_INFO.asciiBytes(),
        )
        val controllerSignData = concatBytes(controllerSignKey, controllerId, controllerLtpk)
        if (!AirPlayCrypto.ed25519Verify(controllerLtpk, controllerSignData, controllerSignature)) {
            fail()
            return err(6)
        }

        val accessoryId = identity.pairingId.toByteArray(Charsets.UTF_8)
        val accessorySignKey = AirPlayCrypto.hkdfSha512(
            key,
            ACCESSORY_SIGN_SALT.asciiBytes(),
            ACCESSORY_SIGN_INFO.asciiBytes(),
        )
        val accessorySignData = concatBytes(accessorySignKey, accessoryId, identity.publicKey)
        val accessorySignature = AirPlayCrypto.ed25519Sign(identity.privateKey, accessorySignData)
        val subResponse = Tlv8Codec.encode(
            listOf(
                Tlv8Item(TYPE_IDENTIFIER, accessoryId),
                Tlv8Item(TYPE_PUBLIC_KEY, identity.publicKey),
                Tlv8Item(TYPE_SIGNATURE, accessorySignature),
            ),
        )
        val sealed = AirPlayCrypto.chachaSeal(encryptionKey, AirPlayCrypto.nonceLabel(MSG06), subResponse)
        // Another session may have completed setup while this exchange was in flight.
        if (!pairings.saveFirstPairing(controllerId.toString(Charsets.UTF_8), controllerLtpk)) {
            fail()
            return reject(6, "another pairing completed first")
        }
        clearTransient()
        complete = true
        stage = Stage.COMPLETE
        return Tlv8Codec.encode(
            listOf(
                Tlv8Item(TYPE_STATE, byteArrayOf(6)),
                Tlv8Item(TYPE_ENCRYPTED_DATA, sealed),
            ),
        )
    }

    private fun clearTransient() {
        srp = null
        sessionKey = null
    }

    private fun fail() {
        clearTransient()
        complete = false
        stage = Stage.FAILED
    }

    private fun errorStateFor(state: Int?): Int = when (state) {
        1 -> 2
        3 -> 4
        5 -> 6
        else -> state ?: 0
    }

    private fun reject(state: Int, reason: String): ByteArray {
        Log.w("PairSetup", "CarPlay pair-setup rejected for ${peer?.hostAddress}: $reason")
        return err(state)
    }

    private fun err(state: Int): ByteArray = Tlv8Codec.encode(
        listOf(
            Tlv8Item(TYPE_STATE, byteArrayOf(state.toByte())),
            Tlv8Item(TYPE_ERROR, byteArrayOf(ERROR_AUTHENTICATION.toByte())),
        ),
    )

    private companion object {
        const val TYPE_METHOD = 0x00
        const val TYPE_IDENTIFIER = 0x01
        const val TYPE_SALT = 0x02
        const val TYPE_PUBLIC_KEY = 0x03
        const val TYPE_PROOF = 0x04
        const val TYPE_ENCRYPTED_DATA = 0x05
        const val TYPE_STATE = 0x06
        const val TYPE_ERROR = 0x07
        const val TYPE_SIGNATURE = 0x0a
        const val SETUP_USERNAME = "Pair-Setup"
        const val SETUP_CODE = "3939"
        const val ERROR_AUTHENTICATION = 2
        const val ENCRYPT_SALT = "Pair-Setup-Encrypt-Salt"
        const val ENCRYPT_INFO = "Pair-Setup-Encrypt-Info"
        const val CONTROLLER_SIGN_SALT = "Pair-Setup-Controller-Sign-Salt"
        const val CONTROLLER_SIGN_INFO = "Pair-Setup-Controller-Sign-Info"
        const val ACCESSORY_SIGN_SALT = "Pair-Setup-Accessory-Sign-Salt"
        const val ACCESSORY_SIGN_INFO = "Pair-Setup-Accessory-Sign-Info"
        const val MSG05 = "PS-Msg05"
        const val MSG06 = "PS-Msg06"
    }
}
