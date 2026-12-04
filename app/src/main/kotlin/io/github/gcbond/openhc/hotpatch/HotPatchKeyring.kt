package io.github.gcbond.openhc.hotpatch

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.core.hotpatch.HotPatchCrypto
import java.util.LinkedHashMap

/**
 * 热更信任公钥环与多因子车机硬件指纹：
 * - 支持多公钥并存与轮换（通过 `BuildConfig.HOTPATCH_PUBKEYS` 按 `keyId:base64;keyId2:base64` 注入）；
 * - 车机指纹混合 `ANDROID_ID` + `Build.BOARD` + `Build.HARDWARE` + `Build.DEVICE` 后取 SHA-256，
 *   避免单一 ID 恢复出厂变化导致静默失效，且绝不明文打印原始硬件标识。
 */
internal object HotPatchKeyring {

    /** 当前壳支持加载的最高模块协议契约版本（对应 `HotPatchManifest.moduleProtoVersion`）。 */
    const val SHELL_MAX_MODULE_PROTO = 1

    /** 解析内置信任的 Ed25519 公钥表（`keyId -> 32 字节原始公钥`）。 */
    fun trustedPublicKeys(): Map<String, ByteArray> = parsePublicKeys(BuildConfig.HOTPATCH_PUBKEYS)

    fun parsePublicKeys(spec: String): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        if (spec.isBlank()) return out
        for (entry in spec.split(';', ',')) {
            val trimmed = entry.trim()
            val idx = trimmed.indexOf(':')
            if (idx <= 0 || idx >= trimmed.lastIndex) continue
            val keyId = trimmed.substring(0, idx).trim()
            val b64 = trimmed.substring(idx + 1).trim()
            val bytes = runCatching { HotPatchCrypto.decodeBase64(b64) }.getOrNull() ?: continue
            if (bytes.size == 32) out[keyId] = bytes
        }
        return out
    }

    /** 壳内置可选 AES 密钥片段（仅在启用加密补丁时与发布盐拼接派生 32 字节密钥）。 */
    fun shellAesSecretFragment(): ByteArray? =
        BuildConfig.HOTPATCH_AES_SECRET.takeIf { it.isNotBlank() }?.toByteArray(Charsets.UTF_8)

    /** 多因子车机硬件指纹哈希（用于灰度稳定分桶与可选设备绑定校验）。 */
    @SuppressLint("HardwareIds")
    fun deviceFingerprintHash(context: Context): String {
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val raw = listOf(
            androidId,
            Build.MANUFACTURER.orEmpty(),
            Build.BOARD.orEmpty(),
            Build.HARDWARE.orEmpty(),
            Build.DEVICE.orEmpty(),
        ).joinToString("|")
        return HotPatchCrypto.sha256Hex(raw.toByteArray(Charsets.UTF_8))
    }

    /** 车型硬件 Board 标识（用于灰度白名单与车型适配匹配）。 */
    fun boardIdentifier(): String =
        listOf(Build.BOARD, Build.DEVICE, Build.MODEL)
            .firstOrNull { !it.isNullOrBlank() && !it.equals("unknown", ignoreCase = true) }
            .orEmpty()
}
