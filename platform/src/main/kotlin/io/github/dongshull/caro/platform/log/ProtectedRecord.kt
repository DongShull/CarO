package io.github.dongshull.caro.platform.log

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Protocol identities require raw bytes during authentication. Persist only authenticated ciphertext. */
object ProtectedRecord {
    private const val ALIAS = "caro.pairing.v1"
    private val header = "CarO-GCM1".toByteArray()

    @Synchronized
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    fun isSealed(data: ByteArray) = data.size >= header.size && data.copyOf(header.size).contentEquals(header)

    fun seal(label: String, data: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, key())
        updateAAD(label.toByteArray())
        check(iv.size == 12)
        header + iv + doFinal(data)
    }

    fun open(label: String, data: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        val offset = header.size + 12
        require(isSealed(data) && data.size >= offset + 16)
        init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, header.size, 12))
        updateAAD(label.toByteArray())
        doFinal(data, offset, data.size - offset)
    }
}
