package io.github.dongshull.caro.ext.carplay

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import io.github.dongshull.caro.platform.log.ProtectedRecord
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.transport.LockdownPairRecord
import java.io.File
import java.security.MessageDigest

/**
 * CarPlay 扩展的独立持久化：
 * - 从安装包注入目录原子解压并校验运行所需连接凭证；
 * - 持久化 AirPlay Ed25519 长期身份、已配对 iPhone 公钥及有线 Lockdown 信任记录。
 */
internal object CarPlayStorage {
    private const val PREFS_IDENTITY = "caro-ext-carplay-identity"
    private const val PREFS_PAIRINGS = "caro-ext-carplay-pairings"
    private const val PREFS_LOCKDOWN = "caro-ext-carplay-lockdown"
    private const val KEY_PRIV = "ed25519_priv"
    private const val KEY_PUB = "ed25519_pub"
    private const val KEY_PAIRING_ID = "pairing_id"
    private const val KEY_LOCKDOWN_IDS = "record_ids"
    private const val MAX_LOCKDOWN_RECORDS = 8

    private val LOCKDOWN_FIELDS = listOf(
        "hostId",
        "systemBuid",
        "wifiMacAddress",
        "devicePublicKeyPem",
        "deviceCertificatePem",
        "hostPrivateKeyPem",
        "hostCertificatePem",
        "rootPrivateKeyPem",
        "rootCertificatePem",
    )

    @Volatile
    private var mfiVerified = false

    /** 检查运行所需扩展凭证文件是否就绪；若磁盘文件损坏/为空则自动从安装包重新展开恢复。 */
    @Synchronized
    fun ensureOfflineMfiReady(context: Context): Result<Unit> {
        if (mfiVerified) return Result.success(Unit)
        val app = context.applicationContext
        val target = File(app.noBackupFilesDir, LocalMfiAuthenticationClient.DIRECTORY)
        return runCatching {
            val hasInstalled = File(target, "identity.pk8").isFile && File(target, "certificate.p7b").isFile
            if (hasInstalled) {
                val loaded = runCatching { LocalMfiAuthenticationClient.load(target) }
                if (loaded.isSuccess) {
                    mfiVerified = true
                    return@runCatching
                }
            }
            unpackBundledMfi(app, target)
            LocalMfiAuthenticationClient.load(target)
            mfiVerified = true
        }
    }

    private fun unpackBundledMfi(app: Context, target: File) {
        val staging = File(app.noBackupFilesDir, "offline-mfi-staging")
        staging.deleteRecursively()
        check(staging.mkdirs()) { "无法创建 CarPlay 存储目录" }
        staging.setReadable(false, false)
        staging.setReadable(true, true)
        staging.setExecutable(false, false)
        staging.setExecutable(true, true)
        try {
            for (name in listOf("identity.pk8", "certificate.p7b")) {
                val outFile = File(staging, name)
                app.assets.open("offline-mfi/$name").use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
                outFile.setReadable(false, false)
                outFile.setReadable(true, true)
                outFile.setWritable(false, false)
                outFile.setWritable(true, true)
            }
            LocalMfiAuthenticationClient.load(staging)
            if (target.exists()) target.deleteRecursively()
            check(staging.renameTo(target)) { "无法写入 CarPlay 存储目录" }
        } finally {
            staging.deleteRecursively()
        }
    }

    fun loadOrCreateIdentity(context: Context): AirPlayIdentity {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_IDENTITY, Context.MODE_PRIVATE)
        val priv = readSecret(prefs, KEY_PRIV)
        val pubB64 = prefs.getString(KEY_PUB, null)
        val pairingId = prefs.getString(KEY_PAIRING_ID, null)
        if (priv != null && !pubB64.isNullOrBlank() && !pairingId.isNullOrBlank()) {
            val pub = runCatching { Base64.decode(pubB64, Base64.NO_WRAP) }.getOrNull()
            if (priv != null && pub != null && priv.size == 32 && pub.size == 32) {
                return AirPlayIdentity(priv, pub, pairingId)
            }
        }
        val created = AirPlayIdentity.generate()
        prefs.edit()
            .putString(KEY_PRIV, b64(ProtectedRecord.seal(KEY_PRIV, created.privateKey)))
            .putString(KEY_PUB, Base64.encodeToString(created.publicKey, Base64.NO_WRAP))
            .putString(KEY_PAIRING_ID, created.pairingId)
            .apply()
        return created
    }

    fun deviceId(identity: AirPlayIdentity): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(identity.publicKey).take(6).toByteArray()
        bytes[0] = ((bytes[0].toInt() and 0xfc) or 0x02).toByte()
        return bytes.joinToString(":") { "%02X".format(it.toInt() and 0xff) }
    }

    fun loadPairingStore(context: Context): PairingStore {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_PAIRINGS, Context.MODE_PRIVATE)
        val store = PairingStore { id, key ->
            prefs.edit().putString(id, Base64.encodeToString(key, Base64.NO_WRAP)).apply()
        }
        for ((id, raw) in prefs.all) {
            val encoded = raw as? String ?: continue
            val bytes = runCatching { Base64.decode(encoded, Base64.NO_WRAP) }.getOrNull() ?: continue
            if (bytes.isNotEmpty()) store.save(id, bytes)
        }
        return store
    }

    fun loadLockdownRecord(context: Context, devicePublicKeyPem: ByteArray): LockdownPairRecord? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_LOCKDOWN, Context.MODE_PRIVATE)
        val id = lockdownId(devicePublicKeyPem)
        if (id !in lockdownIds(prefs)) return null
        return readLockdownRecord(prefs, id)
    }

    fun loadNewestLockdownRecord(context: Context): LockdownPairRecord? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_LOCKDOWN, Context.MODE_PRIVATE)
        val id = lockdownIds(prefs).firstOrNull() ?: return null
        return readLockdownRecord(prefs, id)
    }

    fun saveLockdownRecord(context: Context, record: LockdownPairRecord) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_LOCKDOWN, Context.MODE_PRIVATE)
        val id = lockdownId(record.devicePublicKeyPem)
        val ids = listOf(id) + (lockdownIds(prefs) - id)
        val editor = prefs.edit()
        ids.drop(MAX_LOCKDOWN_RECORDS).forEach { stale -> removeLockdownRecord(editor, stale) }
        editor.putString("r.$id.hostId", record.hostId)
        editor.putString("r.$id.systemBuid", record.systemBuid)
        editor.putString("r.$id.wifiMacAddress", record.wifiMacAddress)
        editor.putString("r.$id.devicePublicKeyPem", b64(record.devicePublicKeyPem))
        editor.putString("r.$id.deviceCertificatePem", b64(record.deviceCertificatePem))
        editor.putString("r.$id.hostPrivateKeyPem", b64(ProtectedRecord.seal("r.$id.hostPrivateKeyPem", record.hostPrivateKeyPem)))
        editor.putString("r.$id.hostCertificatePem", b64(record.hostCertificatePem))
        editor.putString("r.$id.rootPrivateKeyPem", b64(ProtectedRecord.seal("r.$id.rootPrivateKeyPem", record.rootPrivateKeyPem)))
        editor.putString("r.$id.rootCertificatePem", b64(record.rootCertificatePem))
        editor.putString(KEY_LOCKDOWN_IDS, ids.take(MAX_LOCKDOWN_RECORDS).joinToString(","))
        editor.apply()
    }

    fun clearLockdownRecord(context: Context, devicePublicKeyPem: ByteArray) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_LOCKDOWN, Context.MODE_PRIVATE)
        val id = lockdownId(devicePublicKeyPem)
        val editor = prefs.edit()
        removeLockdownRecord(editor, id)
        editor.putString(KEY_LOCKDOWN_IDS, (lockdownIds(prefs) - id).joinToString(","))
        editor.apply()
    }

    private fun readLockdownRecord(prefs: SharedPreferences, id: String): LockdownPairRecord? = runCatching {
        val hostId = prefs.getString("r.$id.hostId", null) ?: return null
        val systemBuid = prefs.getString("r.$id.systemBuid", null) ?: return null
        val wifiMac = prefs.getString("r.$id.wifiMacAddress", null) ?: return null
        val devPub = unb64(prefs.getString("r.$id.devicePublicKeyPem", null)) ?: return null
        val devCert = unb64(prefs.getString("r.$id.deviceCertificatePem", null)) ?: return null
        val hostPriv = readSecret(prefs, "r.$id.hostPrivateKeyPem") ?: return null
        val hostCert = unb64(prefs.getString("r.$id.hostCertificatePem", null)) ?: return null
        val rootPriv = readSecret(prefs, "r.$id.rootPrivateKeyPem") ?: return null
        val rootCert = unb64(prefs.getString("r.$id.rootCertificatePem", null)) ?: return null
        LockdownPairRecord.restore(
            hostId = hostId,
            systemBuid = systemBuid,
            wifiMacAddress = wifiMac,
            devicePublicKeyPem = devPub,
            deviceCertificatePem = devCert,
            hostPrivateKeyPem = hostPriv,
            hostCertificatePem = hostCert,
            rootPrivateKeyPem = rootPriv,
            rootCertificatePem = rootCert,
        )
    }.getOrNull()

    private fun removeLockdownRecord(editor: SharedPreferences.Editor, id: String) {
        for (field in LOCKDOWN_FIELDS) editor.remove("r.$id.$field")
    }

    private fun lockdownIds(prefs: SharedPreferences): List<String> =
        prefs.getString(KEY_LOCKDOWN_IDS, null)
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()

    private fun lockdownId(devicePublicKeyPem: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(devicePublicKeyPem).take(8).joinToString("") { "%02x".format(it) }

    private fun readSecret(prefs: SharedPreferences, field: String): ByteArray? {
        val bytes = unb64(prefs.getString(field, null)) ?: return null
        if (ProtectedRecord.isSealed(bytes)) return ProtectedRecord.open(field, bytes)
        check(prefs.edit().putString(field, b64(ProtectedRecord.seal(field, bytes))).commit())
        return bytes
    }

    private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun unb64(raw: String?): ByteArray? =
        raw?.takeIf { it.isNotBlank() }?.let { Base64.decode(it, Base64.NO_WRAP) }
}
