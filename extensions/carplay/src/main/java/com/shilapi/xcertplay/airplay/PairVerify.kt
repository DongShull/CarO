package com.shilapi.xcertplay.airplay

/**
 * CarPlay pair-verify responder (accessory/server side).
 *
 * Uses ephemeral X25519 plus Ed25519 signatures against the controller's stored long-term key,
 * then derives the ChaCha20-Poly1305 control-channel keys.
 */
class PairVerify(
    private val identity: AirPlayIdentity,
    private val pairings: PairingStore,
) {
    data class ControlKeys(val readKey: ByteArray, val writeKey: ByteArray)

    private enum class Stage {
        EXPECT_M1,
        EXPECT_M3,
        VERIFIED,
    }

    private var stage = Stage.EXPECT_M1
    private var ephemeralPublicKey: ByteArray? = null
    private var clientEphemeralPublicKey: ByteArray? = null
    private var sharedSecret: ByteArray? = null
    private var encryptionKey: ByteArray? = null
    private var keys: ControlKeys? = null
    private var verified = false
    private var controllerId: String? = null

    val isVerified: Boolean get() = stage == Stage.VERIFIED && verified
    val verifiedControllerId: String? get() = if (stage == Stage.VERIFIED) controllerId else null
    val controlKeys: ControlKeys? get() = if (stage == Stage.VERIFIED) keys else null
    val shared: ByteArray? get() = if (stage == Stage.VERIFIED && verified) sharedSecret else null

    fun handle(body: ByteArray): ByteArray {
        var state: Int? = null
        return try {
            val tlv = Tlv8Codec.decode(body)
            state = tlv[TYPE_STATE]?.firstOrNull()?.toInt()?.and(0xff)
            if (stage == Stage.VERIFIED) {
                return err(errorStateFor(state))
            }
            when {
                stage == Stage.EXPECT_M1 && state == 1 -> m2(tlv)
                stage == Stage.EXPECT_M3 && state == 3 -> m4(tlv)
                else -> {
                    resetAll()
                    err(errorStateFor(state))
                }
            }
        } catch (_: Exception) {
            if (stage != Stage.VERIFIED) resetAll()
            err(errorStateFor(state))
        }
    }

    private fun m2(tlv: Map<Int, ByteArray>): ByteArray {
        resetAll()
        val clientEphemeralPublicKey = tlv[TYPE_PUBLIC_KEY]
        if (clientEphemeralPublicKey == null || clientEphemeralPublicKey.size != X25519_PUBLIC_KEY_SIZE) {
            return err(2)
        }
        val pair = AirPlayCrypto.x25519Generate()
        val shared = AirPlayCrypto.x25519Shared(pair.privateKey, clientEphemeralPublicKey)
        val encryptionKey = AirPlayCrypto.hkdfSha512(
            shared,
            VERIFY_ENCRYPT_SALT.asciiBytes(),
            VERIFY_ENCRYPT_INFO.asciiBytes(),
        )

        val accessoryId = identity.pairingId.toByteArray(Charsets.UTF_8)
        val signature = AirPlayCrypto.ed25519Sign(
            identity.privateKey,
            concatBytes(pair.publicKey, accessoryId, clientEphemeralPublicKey),
        )
        val sub = Tlv8Codec.encode(
            listOf(
                Tlv8Item(TYPE_IDENTIFIER, accessoryId),
                Tlv8Item(TYPE_SIGNATURE, signature),
            ),
        )
        val sealed = AirPlayCrypto.chachaSeal(encryptionKey, AirPlayCrypto.nonceLabel(MSG02), sub)
        ephemeralPublicKey = pair.publicKey
        this.clientEphemeralPublicKey = clientEphemeralPublicKey.copyOf()
        sharedSecret = shared
        this.encryptionKey = encryptionKey
        stage = Stage.EXPECT_M3
        return Tlv8Codec.encode(
            listOf(
                Tlv8Item(TYPE_STATE, byteArrayOf(2)),
                Tlv8Item(TYPE_PUBLIC_KEY, pair.publicKey),
                Tlv8Item(TYPE_ENCRYPTED_DATA, sealed),
            ),
        )
    }

    private fun m4(tlv: Map<Int, ByteArray>): ByteArray {
        val encrypted = tlv[TYPE_ENCRYPTED_DATA]
        val encryptionKey = this.encryptionKey
        val shared = sharedSecret
        val ownEphemeralPublicKey = ephemeralPublicKey
        val clientEphemeralPublicKey = this.clientEphemeralPublicKey
        clearTransient()
        if (
            encryptionKey == null || shared == null || ownEphemeralPublicKey == null ||
            clientEphemeralPublicKey == null || encrypted == null
        ) {
            resetAll()
            return err(4)
        }

        val sub = Tlv8Codec.decode(AirPlayCrypto.chachaOpen(encryptionKey, AirPlayCrypto.nonceLabel(MSG03), encrypted))
        val controllerId = sub[TYPE_IDENTIFIER]
        val controllerSignature = sub[TYPE_SIGNATURE]
        if (controllerId == null || controllerSignature == null) {
            resetAll()
            return err(4)
        }

        val controllerIdText = controllerId.toString(Charsets.UTF_8)
        val controllerLtpk = pairings.get(controllerIdText)
        if (controllerLtpk == null) {
            resetAll()
            return err(4)
        }
        val signatureData = concatBytes(clientEphemeralPublicKey, controllerId, ownEphemeralPublicKey)
        if (!AirPlayCrypto.ed25519Verify(controllerLtpk, signatureData, controllerSignature)) {
            resetAll()
            return err(4)
        }

        val readKey = AirPlayCrypto.hkdfSha512(shared, CONTROL_SALT.asciiBytes(), CONTROL_WRITE_KEY_INFO.asciiBytes())
        val writeKey = AirPlayCrypto.hkdfSha512(shared, CONTROL_SALT.asciiBytes(), CONTROL_READ_KEY_INFO.asciiBytes())
        keys = ControlKeys(readKey, writeKey)
        verified = true
        this.controllerId = controllerIdText
        sharedSecret = shared
        stage = Stage.VERIFIED
        return Tlv8Codec.encode(listOf(Tlv8Item(TYPE_STATE, byteArrayOf(4))))
    }

    private fun clearTransient() {
        ephemeralPublicKey = null
        clientEphemeralPublicKey = null
        encryptionKey = null
    }

    private fun resetAll() {
        clearTransient()
        sharedSecret = null
        keys = null
        verified = false
        controllerId = null
        stage = Stage.EXPECT_M1
    }

    private fun errorStateFor(state: Int?): Int = when (state) {
        1 -> 2
        3 -> 4
        else -> state ?: 0
    }

    private fun err(state: Int): ByteArray = Tlv8Codec.encode(
        listOf(
            Tlv8Item(TYPE_STATE, byteArrayOf(state.toByte())),
            Tlv8Item(TYPE_ERROR, byteArrayOf(ERROR_AUTHENTICATION.toByte())),
        ),
    )

    private companion object {
        const val X25519_PUBLIC_KEY_SIZE = 32
        const val TYPE_IDENTIFIER = 0x01
        const val TYPE_PUBLIC_KEY = 0x03
        const val TYPE_ENCRYPTED_DATA = 0x05
        const val TYPE_STATE = 0x06
        const val TYPE_ERROR = 0x07
        const val TYPE_SIGNATURE = 0x0a
        const val ERROR_AUTHENTICATION = 2
        const val VERIFY_ENCRYPT_SALT = "Pair-Verify-Encrypt-Salt"
        const val VERIFY_ENCRYPT_INFO = "Pair-Verify-Encrypt-Info"
        const val CONTROL_SALT = "Control-Salt"
        const val CONTROL_READ_KEY_INFO = "Control-Read-Encryption-Key"
        const val CONTROL_WRITE_KEY_INFO = "Control-Write-Encryption-Key"
        const val MSG02 = "PV-Msg02"
        const val MSG03 = "PV-Msg03"
    }
}
