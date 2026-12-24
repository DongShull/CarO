package org.caro.receiver.platform.identity

import java.security.MessageDigest
import java.util.Locale

/**
 * CarO 车机身份码纯函数算法（caro-id-v1）：
 * - 原料只来自通用底座能读到的安卓原料（序列号 / Android ID / Widevine 设备 ID / Build 主板·硬件·型号），
 *   车型层提供的车型标识与分类标签**绝不参与哈希**；
 * - 固定顺序、固定分隔符、统一小写与空白规范化，前缀 `caro-id-v1|` 后 SHA-256；
 * - 长 ID：哈希前 128 位，32 位小写十六进制；
 * - 短 ID：同一哈希后 5 字节（40 位）按 5 位一组映射到去掉 0/O/1/I 的 32 字符字母表，格式 `XXXX-XXXX`；
 * - 序列号 / Android ID / Widevine 全缺时使用持久化的随机降级 ID，并标记降级。
 *
 * 本对象 100% 纯 JVM，不引用安卓类；读取安卓原料与随机降级存储由同包 Android 侧封装。
 */
object CaroIdentityCode {
    const val VERSION_PREFIX = "caro-id-v1|"

    /** 去掉易混字符 0、O、1、I 后的 32 字符短 ID 字母表（固定常量，不随版本变化）。 */
    const val SHORT_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"

    private const val LONG_ID_HEX_CHARS = 32
    private const val SHORT_ID_BYTES = 5
    private const val SHORT_ID_CHARS = 8

    /** 身份原料层级（日志只记层级名称与是否降级，永不记原始值）。 */
    enum class Layer(val label: String) {
        SERIAL("序列号"),
        ANDROID_ID("AndroidID"),
        WIDEVINE("Widevine"),
        BOARD_HARDWARE_MODEL("主板/硬件/型号"),
        RANDOM_FALLBACK("随机降级"),
    }

    /** 通用底座从安卓侧读到的原料（缺项传 null / 空串即可，算法按固定顺序跳过）。 */
    data class Materials(
        val serial: String? = null,
        val androidId: String? = null,
        val widevineId: String? = null,
        val board: String? = null,
        val hardware: String? = null,
        val model: String? = null,
    )

    /** 计算结果：长/短 ID、实际用到的原料层级、是否随机降级。 */
    data class Result(
        val longId: String,
        val shortId: String,
        val layers: List<Layer>,
        val degraded: Boolean,
    ) {
        /** 日志用的原料层级摘要（只列层级，不含任何原始值）。 */
        val layersSummary: String get() = layers.joinToString("+") { it.label }
    }

    /**
     * 计算身份码。
     * [fallbackId] 只在序列号 / Android ID / Widevine 全缺时使用；调用方必须保证已持久化随机降级 ID，
     * 缺失时抛出 [IllegalArgumentException]（由上层记录失败原因并保证设备仍能拿到降级 ID）。
     */
    fun compute(materials: Materials, fallbackId: String = ""): Result {
        val serial = normalize(materials.serial)
        val androidId = normalize(materials.androidId)
        val widevineId = normalize(materials.widevineId)
        val board = normalize(materials.board)
        val hardware = normalize(materials.hardware)
        val model = normalize(materials.model)

        val layers = mutableListOf<Layer>()
        val tokens = mutableListOf<String>()
        var degraded = false

        if (serial.isNotEmpty()) {
            layers += Layer.SERIAL
            tokens += "serial=$serial"
        }
        if (androidId.isNotEmpty()) {
            layers += Layer.ANDROID_ID
            tokens += "android=$androidId"
        }
        if (widevineId.isNotEmpty()) {
            layers += Layer.WIDEVINE
            tokens += "widevine=$widevineId"
        }
        if (tokens.isNotEmpty()) {
            // 主板/硬件/型号是底座读到的安卓 Build 原料，只做辅助区分；车型契约给的分类标签不在这里。
            if (board.isNotEmpty() || hardware.isNotEmpty() || model.isNotEmpty()) {
                layers += Layer.BOARD_HARDWARE_MODEL
                tokens += "board=$board"
                tokens += "hardware=$hardware"
                tokens += "model=$model"
            }
        } else {
            val fallback = normalize(fallbackId)
            require(fallback.isNotEmpty()) { "主标识原料全缺且没有可用的随机降级 ID" }
            degraded = true
            layers += Layer.RANDOM_FALLBACK
            tokens += "fallback=$fallback"
        }

        val canonical = VERSION_PREFIX + tokens.joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        val longId = longIdOf(digest)
        val shortId = shortIdOf(digest)
        return Result(
            longId = longId,
            shortId = shortId,
            layers = layers.toList(),
            degraded = degraded,
        )
    }

    /** 固定分隔符与规范化：去首尾空白、转小写、连续空白折叠为一个空格、分隔符 `|` 归一为 `/`。 */
    internal fun normalize(raw: String?): String = raw.orEmpty()
        .trim()
        .lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), " ")
        .replace('|', '/')

    /** 哈希前 128 位 → 32 位小写十六进制。 */
    internal fun longIdOf(digest: ByteArray): String {
        val out = StringBuilder(LONG_ID_HEX_CHARS)
        for (i in 0 until 16) {
            val b = digest[i].toInt() and 0xFF
            out.append(HEX[b ushr 4])
            out.append(HEX[b and 0x0F])
        }
        return out.toString()
    }

    /** 同一哈希后 5 字节 → 8 字符字母表编码，格式 XXXX-XXXX。 */
    internal fun shortIdOf(digest: ByteArray): String {
        require(digest.size >= 16 + SHORT_ID_BYTES)
        var value = 0L
        for (i in 0 until SHORT_ID_BYTES) {
            value = (value shl 8) or (digest[16 + i].toLong() and 0xFF)
        }
        val out = StringBuilder(SHORT_ID_CHARS + 1)
        for (i in 0 until SHORT_ID_CHARS) {
            if (i == 4) out.append('-')
            val shift = 5 * (SHORT_ID_CHARS - 1 - i)
            out.append(SHORT_ALPHABET[((value ushr shift) and 0x1F).toInt()])
        }
        return out.toString()
    }

    private const val HEX = "0123456789abcdef"
}
