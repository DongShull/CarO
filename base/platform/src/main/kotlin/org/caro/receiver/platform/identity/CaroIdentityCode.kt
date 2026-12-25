package org.caro.receiver.platform.identity

import java.security.MessageDigest
import java.util.Locale

/**
 * CarO 车机身份码纯函数算法（caro-id-v2）：
 * - **层级择一**：按固定优先级只取一层主原料进哈希——序列号 → Widevine 设备 ID → Android ID；
 *   三层都读不到或都是坏值时，才用持久化的随机降级 ID 并标记降级。同一台车只要选中的那一层读得到，
 *   ID 就不变；其它层这次读得到、下次读不到，都不影响 ID。
 * - 层级记忆：上层把选中的层持久化，之后经 [resolve] 优先沿用，比它靠前的层后来读得到了也不换层；
 *   记住的层读不到才回到默认优先级，并在结果里标出来供记日志。
 * - 排序理由：序列号、Widevine 按硬件级对待（设计上假定恢复出厂、重装都不变；具体车机上的实际表现
 *   以实车为准）；Android ID 恢复出厂、换签名都会变，排最后。
 * - 坏原料（空、unknown、null、全 0、全 f、已知坏 Android ID、过短）视为该层缺失，跳到下一层，
 *   多台车读到同一个坏值也不会撞号。
 * - 原料只来自通用底座能读到的安卓原料。车型标识、车型分类标签**绝不参与哈希**；Build 主板/硬件/型号
 *   同型号的车全一样，同样不进哈希（[Materials] 里保留这几个字段只供归类）。
 * - 固定前缀 `caro-id-v2|` + 单条 `层名=规范化值` 后 SHA-256。长 ID 取哈希前 128 位，32 位小写十六进制；
 *   短 ID 取同一哈希后 5 字节（40 位）按 5 位一组映射到去掉 0/O/1/I 的 32 字符字母表，格式 `XXXX-XXXX`。
 * - 版本：v1 把全部原料拼在一起，任一原料抖动，长短 ID 整体都变；v2 改成层级择一。BYD10 尚未发布，
 *   没有存量 ID 要兼容，前缀直接升级，不做 v1→v2 迁移。
 *
 * 本对象 100% 纯 JVM，不引用安卓类；读取安卓原料与随机降级存储由同包 Android 侧封装。
 */
object CaroIdentityCode {
    const val VERSION_PREFIX = "caro-id-v2|"

    /** 去掉易混字符 0、O、1、I 后的 32 字符短 ID 字母表（固定常量，不随版本变化）。 */
    const val SHORT_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"

    private const val LONG_ID_HEX_CHARS = 32
    private const val SHORT_ID_BYTES = 5
    private const val SHORT_ID_CHARS = 8

    /** 主原料去空白后的最短长度：更短的值没有区分度，按坏值处理。 */
    private const val MIN_MATERIAL_LENGTH = 4

    /** 已知坏值（规范化后小写、去空白）：ROM 常见占位串，以及部分老设备会共同返回的那一个坏 Android ID。 */
    private val KNOWN_BAD_VALUES = setOf("unknown", "null", "9774d56d682e549c")

    private val WHITESPACE = Regex("\\s+")

    /**
     * 身份层级（日志只记层级名称与是否降级，永不记原始值）。[key] 是进哈希的键名，v1 起没变。
     * 择一优先级不看这里的声明顺序，只看 [PRIMARY_LAYERS]。
     */
    enum class Layer(val label: String, val key: String) {
        SERIAL("序列号", "serial"),
        WIDEVINE("Widevine", "widevine"),
        ANDROID_ID("AndroidID", "android"),
        RANDOM_FALLBACK("随机降级", "fallback"),
    }

    /**
     * 通用底座从安卓侧读到的原料（缺项传 null / 空串即可）。
     * [serial] / [widevineId] / [androidId] 是主原料，[compute] 按序列号 → Widevine → Android ID 只取一层；
     * [board] / [hardware] / [model] 只供车型归类，**不进哈希**。
     */
    data class Materials(
        val serial: String? = null,
        val androidId: String? = null,
        val widevineId: String? = null,
        val board: String? = null,
        val hardware: String? = null,
        val model: String? = null,
    )

    /** 计算结果：长/短 ID、实际选中的原料层级（[layers] 只有一层）、是否随机降级。 */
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
     * 主原料的择一顺序，全项目只有这一处：序列号 → Widevine → Android ID。
     * 调顺序等于换掉所有车的 ID，不要动。
     */
    private val PRIMARY_LAYERS: List<Pair<Layer, (Materials) -> String?>> = listOf(
        Layer.SERIAL to { it.serial },
        Layer.WIDEVINE to { it.widevineId },
        Layer.ANDROID_ID to { it.androidId },
    )

    /**
     * 计算身份码，按默认优先级择一：序列号 → Widevine → Android ID，只用第一层读得到、且不是坏值的原料，
     * 其余原料（包括主板/硬件/型号）一律不参与。
     * 要「优先沿用上次选中的层」用 [resolve]，它只是多传一个记忆层。
     * [fallbackId] 只在三层都不可用时使用；调用方必须传**已持久化**的随机降级 ID，缺失或是坏值时抛出
     * [IllegalArgumentException]（由上层记录失败原因并保证设备仍能拿到降级 ID）。
     */
    fun compute(materials: Materials, fallbackId: String = "", remembered: Layer? = null): Result {
        // 记住的层读得到就沿用它；读不到（或是坏值）才回到默认优先级，从最高的可用层重新择一。
        val chosen = primaryValueOf(remembered, materials)
            ?: PRIMARY_LAYERS.firstNotNullOfOrNull { (layer, rawOf) ->
                normalize(rawOf(materials)).takeIf { isUsableMaterial(it) }?.let { layer to it }
            }

        val layer: Layer
        val materialToken: String
        if (chosen != null) {
            layer = chosen.first
            materialToken = "${layer.key}=${chosen.second}"
        } else {
            val fallback = normalize(fallbackId)
            require(isUsableMaterial(fallback)) { "主标识原料全缺且没有可用的随机降级 ID" }
            layer = Layer.RANDOM_FALLBACK
            materialToken = "${layer.key}=$fallback"
        }

        val canonical = VERSION_PREFIX + materialToken
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return Result(
            longId = longIdOf(digest),
            shortId = shortIdOf(digest),
            layers = listOf(layer),
            degraded = layer == Layer.RANDOM_FALLBACK,
        )
    }

    /**
     * 带层级记忆的择一：[remembered] 是上次选中的主原料层，这次读得到就沿用它，身份码不变；
     * 哪怕比它更靠前的层这次突然读得到了也不换层。它读不到才回到默认优先级，并在
     * [Resolution.rememberedMissed] 里标出来，由上层记日志并按 [Resolution.selected] 更新记忆。
     * 没有记忆（传 null）就是 [compute] 的默认择一。
     *
     * 记忆随实际选中的层走：记住的层失效后，下次优先用的是新层，身份码只在换层的那一次变，
     * 不会在两层之间来回跳。
     */
    fun resolve(materials: Materials, fallbackId: String = "", remembered: Layer? = null): Resolution {
        val wanted = remembered?.takeIf { it != Layer.RANDOM_FALLBACK }
        val code = compute(materials, fallbackId, wanted)
        return Resolution(code, wanted, wanted != null && code.layers.single() != wanted)
    }

    /** [layer] 是主原料层且这次读得到可用值时返回它；其余情况（含没有记忆）返回 null。 */
    private fun primaryValueOf(layer: Layer?, materials: Materials): Pair<Layer, String>? {
        if (layer == null) return null
        val rawOf = PRIMARY_LAYERS.firstOrNull { it.first == layer }?.second ?: return null
        val value = normalize(rawOf(materials))
        return if (isUsableMaterial(value)) layer to value else null
    }

    /** 带层级记忆的择一结果：身份码 + 这一次和记忆层的关系。只含层级名，不含任何原始值。 */
    data class Resolution(
        val code: Result,
        /** 上次记住的层；没有记忆时为 null。 */
        val remembered: Layer?,
        /** 记住的层这一次读不到（或是坏值），没沿用上。 */
        val rememberedMissed: Boolean,
    ) {
        /** 这次实际选中的层；上层以它为准更新记忆。 */
        val selected: Layer get() = code.layers.single()
    }

    /** 固定分隔符与规范化：去首尾空白、转小写、连续空白折叠为一个空格、分隔符 `|` 归一为 `/`。 */
    internal fun normalize(raw: String?): String = raw.orEmpty()
        .trim()
        .lowercase(Locale.ROOT)
        .replace(WHITESPACE, " ")
        .replace('|', '/')

    /**
     * 坏原料判定，入参必须是 [normalize] 之后的值。命中任意一条即视为该层缺失、跳到下一层：
     * 空、`unknown`、`null`、全 0（如 `00000000`、`0000000000000000`）、全 `f`、
     * 已知坏 Android ID `9774d56d682e549c`、去掉空白后长度小于 4。
     * 读原料的 [AndroidIdentityMaterials] 用的是同一个函数，两处口径不会漂移。
     */
    internal fun isUsableMaterial(normalized: String): Boolean {
        val compact = normalized.replace(WHITESPACE, "")
        if (compact.length < MIN_MATERIAL_LENGTH) return false
        if (compact in KNOWN_BAD_VALUES) return false
        if (compact.all { it == '0' }) return false
        if (compact.all { it == 'f' }) return false
        return true
    }

    /**
     * 把持久化里存的层级名还原成层级：空、不认识的名字（比如以后删了某个层）都返回 null，当作没有记忆，
     * 绝不因为存了个旧名字就抛异常或算不出身份码。
     */
    fun layerOf(name: String?): Layer? = Layer.entries.firstOrNull { it.name == name?.trim() }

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
