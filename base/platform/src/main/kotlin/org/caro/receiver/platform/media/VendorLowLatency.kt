package org.caro.receiver.platform.media

import java.util.Locale

/**
 * 各芯片厂商解码器私有的低延迟配置键，按解码器名字的前缀挑。纯逻辑，不引用安卓类。
 *
 * 这些键不在安卓标准里，不认识的解码器一般会忽略；万一因此配置失败，[VideoDecoder] 会去掉它们重试。
 * 联发科只有老的 OMX 解码器认私有键（`vdec-lowlatency`；不重排是 `vdec-no-record`，键名就是这么拼的）；新的 Codec2
 * 解码器不认，联发科另外提供名字以 `.lowlatency` 结尾的专用低延迟解码器，由 [DecoderCatalog] 排在前面。
 * 没列出的厂商（全志等）没有可靠的公开键，只用标准键。
 */
internal object VendorLowLatency {

    /**
     * [decodeOrderAllowed] 为 true 时才加「按解码顺序立即输出」一类的键：码流里有需要重排的 B 帧时，
     * 按解码顺序输出会让画面前后跳，所以只在确认没有 B 帧时打开。
     */
    fun keys(codecName: String, decodeOrderAllowed: Boolean): List<Pair<String, Int>> {
        val name = codecName.lowercase(Locale.ROOT)
        return when {
            name.startsWith("omx.qcom.") || name.startsWith("c2.qti.") -> buildList {
                add("vendor.qti-ext-dec-low-latency.enable" to 1)
                if (decodeOrderAllowed) add("vendor.qti-ext-dec-picture-order.enable" to 1)
            }
            name.startsWith("omx.hisi.") || name.startsWith("c2.hisi.") -> listOf(
                "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req" to 1,
                "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy" to -1,
            )
            name.startsWith("omx.exynos.") || name.startsWith("c2.exynos.") ->
                listOf("vendor.rtc-ext-dec-low-latency.enable" to 1)
            name.startsWith("omx.amlogic.") || name.startsWith("c2.amlogic.") ->
                listOf("vendor.low-latency.enable" to 1)
            name.startsWith("omx.mtk.") -> buildList {
                add("vdec-lowlatency" to 1)
                if (decodeOrderAllowed) add("vdec-no-record" to 1)
            }
            name.startsWith("omx.sprd.") || name.startsWith("c2.unisoc.") || name.startsWith("c2.sprd.") ->
                listOf("vendor.sprd-low-latency.enable" to 1)
            name.startsWith("omx.rk.") || name.startsWith("c2.rk.") ->
                listOf("vendor.rk-low-latency.enable" to 1)
            else -> emptyList()
        }
    }

    /** 厂商专门做的低延迟解码器（例如联发科名字以 `.lowlatency`、`.low_latency` 结尾的那个）：同一档里排在前面。 */
    fun isDedicated(codecName: String): Boolean {
        val name = codecName.lowercase(Locale.ROOT)
        return name.endsWith(".lowlatency") || name.endsWith(".low_latency")
    }
}
