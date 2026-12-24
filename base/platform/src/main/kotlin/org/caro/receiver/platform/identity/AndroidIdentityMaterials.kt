package org.caro.receiver.platform.identity

import android.content.Context
import android.media.MediaDrm
import android.os.Build
import android.provider.Settings
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * 通用安卓原料读取与随机降级 ID 的双份持久化（全部为通用底座能力，不依赖车型层）：
 * - 原料缺失只返回 null/空，不抛异常、不编造；
 * - 原始序列号 / Android ID / Widevine ID 只在本机内存里交给 [CaroIdentityCode.compute] 做哈希，
 *   **不写日志、不上传、不落盘**；
 * - 随机降级 ID 在首次启动生成，双份存储（应用 files 与 noBackupFiles 各一份），
 *   覆盖升级不变、清数据/重装会变；只有主标识原料全缺时才进入哈希。
 */
data class ResolvedIdentityMaterials(
    val materials: CaroIdentityCode.Materials,
    val fallbackId: String,
)

object AndroidIdentityMaterials {
    private const val FALLBACK_FILE_DIR = "identity"
    private const val FALLBACK_FILE_NAME = "fallback-id.txt"
    private const val FALLBACK_PREFS = "caro-device-identity"
    private const val FALLBACK_PREF_KEY = "fallback_id"
    private val FALLBACK_PATTERN = Regex("^[A-Za-z0-9-]{8,80}$")
    private val WIDEVINE_UUID: UUID = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")

    fun read(context: Context): ResolvedIdentityMaterials {
        val app = context.applicationContext ?: context
        val materials = CaroIdentityCode.Materials(
            serial = readSerial(),
            androidId = readAndroidId(app),
            widevineId = readWidevineId(),
            board = runCatching { Build.BOARD }.getOrNull(),
            hardware = runCatching { Build.HARDWARE }.getOrNull(),
            model = runCatching { Build.MODEL }.getOrNull(),
        )
        return ResolvedIdentityMaterials(materials, ensureFallbackId(app))
    }

    /** 读取硬件序列号：安卓 10+ 多数无权限拿不到，拿不到返回 null；不申请新权限。 */
    internal fun readSerial(): String? {
        val candidates = mutableListOf<String?>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            candidates += runCatching { Build.getSerial() }.getOrNull()
        }
        @Suppress("DEPRECATION")
        candidates += runCatching { Build.SERIAL }.getOrNull()
        return candidates.firstOrNull { validRaw(it) }
    }

    internal fun readAndroidId(context: Context): String? = runCatching {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
    }.getOrNull()?.takeIf { validRaw(it) }

    /** 读取 Widevine / MediaDrm 设备唯一 ID（多数设备有；失败或超时静默返回 null，不写原始值）。 */
    internal fun readWidevineId(): String? {
        var drm: MediaDrm? = null
        return try {
            drm = MediaDrm(WIDEVINE_UUID)
            val bytes = drm.getPropertyByteArray(MediaDrm.PROPERTY_DEVICE_UNIQUE_ID)
            if (bytes == null || bytes.isEmpty()) null else hexLower(bytes)
        } catch (_: Throwable) {
            null
        } finally {
            if (drm != null) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) drm.close()
                    else {
                        @Suppress("DEPRECATION")
                        drm.release()
                    }
                }
            }
        }
    }

    /**
     * 随机降级 ID 双份存储：SharedPreferences + noBackupFiles 文件。
     * 任一份有效就沿用并补齐另一份；两份都缺才首次生成随机 UUID。
     */
    fun ensureFallbackId(context: Context): String {
        val app = context.applicationContext ?: context
        val prefs = runCatching {
            app.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE)
        }.getOrNull()
        val fromPrefs = runCatching { prefs?.getString(FALLBACK_PREF_KEY, null) }.getOrNull()
            ?.takeIf { FALLBACK_PATTERN.matches(it) }
        val file = fallbackFile(app)
        val fromFile = runCatching { file?.takeIf { it.isFile }?.readText()?.trim() }.getOrNull()
            ?.takeIf { FALLBACK_PATTERN.matches(it) }
        val chosen = fromFile ?: fromPrefs ?: UUID.randomUUID().toString()
        if (fromPrefs != chosen) {
            runCatching { prefs?.edit()?.putString(FALLBACK_PREF_KEY, chosen)?.commit() }
        }
        if (fromFile != chosen) {
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(chosen)
            }
        }
        return chosen
    }

    private fun fallbackFile(context: Context): File =
        File(File(context.noBackupFilesDir, FALLBACK_FILE_DIR), FALLBACK_FILE_NAME)

    private fun validRaw(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase(Locale.ROOT)
        return lower != "unknown" && lower != "null" && lower != "0"
    }

    private fun hexLower(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append("0123456789abcdef"[v ushr 4])
            out.append("0123456789abcdef"[v and 0x0F])
        }
        return out.toString()
    }
}
