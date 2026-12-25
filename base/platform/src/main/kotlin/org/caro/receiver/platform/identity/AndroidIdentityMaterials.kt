package org.caro.receiver.platform.identity

import android.content.Context
import android.content.SharedPreferences
import android.media.MediaDrm
import android.os.Build
import android.provider.Settings
import org.caro.receiver.platform.log.Log
import java.io.File
import java.util.UUID

/**
 * 通用安卓原料读取与随机降级 ID 的双份持久化（全部为通用底座能力，不依赖车型层）：
 * - 原料缺失只返回 null/空，不抛异常、不编造；读到坏值（空、unknown、全 0、全 f、已知坏 Android ID、过短）
 *   同样返回 null，判断用的是 [CaroIdentityCode.isUsableMaterial] 这一个函数，与算法跳层不会两套口径；
 * - 原始序列号 / Android ID / Widevine ID 只在本机内存里交给 [CaroIdentityCode.compute] 做哈希，
 *   **不写日志、不上传、不落盘**；
 * - 随机降级 ID 在首次启动生成，双份存储（应用 files 与 noBackupFiles 各一份），
 *   覆盖升级不变、清数据/重装会变；只有主标识原料全缺时才进入哈希；
 * - 上次选中的主原料层也记在同一份偏好文件里，下次启动优先沿用（[rememberedLayer] / [rememberLayer]），
 *   记不住只是按默认优先级重选，不影响本次身份码。
 */
data class ResolvedIdentityMaterials(
    val materials: CaroIdentityCode.Materials,
    val fallbackId: String,
)

object AndroidIdentityMaterials {
    /** 身份码日志 tag：底座 DeviceIdentity 与本对象共用同一个值，按 tag 捞身份码日志时不会被拆散。 */
    const val LOG_TAG = "CarO-Identity"

    private const val FALLBACK_FILE_DIR = "identity"
    private const val FALLBACK_FILE_NAME = "fallback-id.txt"
    private const val FALLBACK_PREFS = "caro-device-identity"
    private const val FALLBACK_PREF_KEY = "fallback_id"

    /** 层级记忆：上次选中的主原料层名，与降级 ID 存在同一份偏好文件里。 */
    private const val REMEMBERED_PREF_KEY = "primary_layer"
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
        // 降级 ID 的存储出问题不能连累已经读到的主原料：这里失败只把降级 ID 留空并记一条日志，
        // 主原料有效时身份码照常算得出；主原料也全缺时由上层再取一次，还取不到才现生成。
        val fallbackId = runCatching { ensureFallbackId(app) }.getOrElse { e ->
            Log.w(
                LOG_TAG,
                "读取已持久化的随机降级 ID 失败（${e.javaClass.simpleName}），本次降级 ID 留空；主原料可用时身份码不受影响",
            )
            ""
        }
        return ResolvedIdentityMaterials(materials, fallbackId)
    }

    /** 读取硬件序列号：安卓 10+ 多数无权限拿不到，拿不到返回 null；不申请新权限。 */
    internal fun readSerial(): String? {
        val candidates = mutableListOf<String?>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            candidates += runCatching { Build.getSerial() }.getOrNull()
        }
        @Suppress("DEPRECATION")
        candidates += runCatching { Build.SERIAL }.getOrNull()
        return candidates.firstOrNull { isUsableRaw(it) }
    }

    internal fun readAndroidId(context: Context): String? = runCatching {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
    }.getOrNull()?.takeIf { isUsableRaw(it) }

    /** 读取 Widevine / MediaDrm 设备唯一 ID（多数设备有）；失败、超时或读到坏值静默返回 null，不写原始值。 */
    internal fun readWidevineId(): String? {
        var drm: MediaDrm? = null
        return try {
            drm = MediaDrm(WIDEVINE_UUID)
            widevineIdOf(drm.getPropertyByteArray(MediaDrm.PROPERTY_DEVICE_UNIQUE_ID))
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
     * Widevine 设备 ID 的原始字节 → 小写十六进制（保留前导 0）。没有字节、或算出来是坏值（全 0、全 f、过短）
     * 一律返回 null，当没读到。纯函数，不碰 MediaDrm，坏值过滤放在这里就是为了能用合成字节单测。
     */
    internal fun widevineIdOf(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        return hexLower(bytes).takeIf { isUsableRaw(it) }
    }

    /**
     * 随机降级 ID 双份存储：SharedPreferences + noBackupFiles 文件。
     * 任一份有效就沿用并补齐另一份；两份都缺才首次生成随机 UUID。
     * 本函数不抛异常：存储读写失败都静默处理；只有「首次生成却一份都没存下」会记一条警告（见函数体）。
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
        val prefsWritten = fromPrefs == chosen ||
            runCatching { prefs?.edit()?.putString(FALLBACK_PREF_KEY, chosen)?.commit() == true }.getOrDefault(false)
        val fileWritten = fromFile == chosen ||
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(chosen)
            }.isSuccess
        // 两份存储原本一份都没有、这次又一份都没写进去（磁盘满、存储只读）：返回的是刚现生成的随机 ID，
        // 下次启动会变成另一个。这种情况不抛异常，所以必须留一条日志（不记值），否则每次启动 ID 都变却查不到原因。
        if (fromFile == null && fromPrefs == null && !(prefsWritten && fileWritten)) {
            Log.w(LOG_TAG, "随机降级 ID 首次生成但两份存储都没有写入成功：本次的降级身份不保证跨启动一致")
        }
        return chosen
    }

    /**
     * 上次选中的主原料层（交给 [CaroIdentityCode.resolve] 优先沿用）。没有、读不出来、或存的是不认识的名字
     * 都返回 null。存储出问题只记一条日志、不抛异常：读不到记忆无非是按默认优先级重新选一次。
     */
    fun rememberedLayer(context: Context): CaroIdentityCode.Layer? {
        val name = runCatching { identityPrefs(context)?.getString(REMEMBERED_PREF_KEY, null) }
            .onFailure { Log.w(LOG_TAG, "读取身份码层级记忆失败（${it.javaClass.simpleName}），按首次启动处理") }
            .getOrNull()
        return CaroIdentityCode.layerOf(name)
    }

    /**
     * 记下这次选中的主原料层，下次启动优先沿用。写不进去只记一条日志、不抛异常：
     * 没记上无非是下次按默认优先级再选一次，不该影响本次身份码。日志只带层级名，不带任何原始值。
     */
    fun rememberLayer(context: Context, layer: CaroIdentityCode.Layer) {
        var failure: String? = null
        val written = runCatching {
            identityPrefs(context)?.edit()?.putString(REMEMBERED_PREF_KEY, layer.name)?.commit() == true
        }.getOrElse {
            failure = it.javaClass.simpleName
            false
        }
        if (!written) {
            Log.w(
                LOG_TAG,
                "写入身份码层级记忆失败（${failure ?: "存储不可用"}；本次选中层级=${layer.label}），下次启动按默认优先级重新选层",
            )
        }
    }

    /** 身份码自己的偏好文件（与降级 ID 同一份）。拿不到返回 null，由调用方决定怎么降级。 */
    private fun identityPrefs(context: Context): SharedPreferences? {
        val app = context.applicationContext ?: context
        return runCatching { app.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE) }.getOrNull()
    }

    private fun fallbackFile(context: Context): File =
        File(File(context.noBackupFilesDir, FALLBACK_FILE_DIR), FALLBACK_FILE_NAME)

    /**
     * 读到的原料是不是可用值：直接复用 [CaroIdentityCode] 的坏原料判定（同一个函数），坏值一律当没读到。
     * 入参可以是原始值，规范化在这里做；只返回真假，不产生日志。
     */
    internal fun isUsableRaw(raw: String?): Boolean =
        CaroIdentityCode.isUsableMaterial(CaroIdentityCode.normalize(raw))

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
