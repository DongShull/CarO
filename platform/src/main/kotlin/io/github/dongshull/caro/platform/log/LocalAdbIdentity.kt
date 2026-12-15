package io.github.dongshull.caro.platform.log

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey

/** ADB authorization is granted by adbd. Only the system holds the signing key. */
object LocalAdbIdentity {
    private var temporary: KeyPair? = null
    private const val ALIAS = "caro.local.adb"
    private const val PROVIDER = "AndroidKeyStore"

    @Synchronized
    fun load(context: Context, create: Boolean = true): KeyPair? {
        if (io.github.dongshull.caro.platform.BuildConfig.DEBUG) {
            if (create && temporary == null) {
                temporary = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            }
            return temporary
        }
        File(context.noBackupFilesDir, "adb").listFiles()?.filter {
            it.name == "key" || it.name == "key.pub" || it.name.startsWith("key.tmp.") || it.name.startsWith("key.pub.tmp.")
        }?.forEach { if (!it.delete()) Log.w("CarO-Adb", "旧版 ADB 文件清理失败") }
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val key = store.getKey(ALIAS, null) as? PrivateKey
        if (key != null) return KeyPair(store.getCertificate(ALIAS).publicKey, key)
        if (!create) return null
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setKeySize(2048)
            .setDigests(KeyProperties.DIGEST_NONE)
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
            .build()
        return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, PROVIDER).run {
            initialize(spec)
            generateKeyPair()
        }
    }
}
