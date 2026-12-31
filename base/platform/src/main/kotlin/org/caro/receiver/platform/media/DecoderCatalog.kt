package org.caro.receiver.platform.media

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import java.util.Locale

/** 系统里的 H.264 解码器，按优先顺序排好，配置失败时依次换下一个。 */
internal object DecoderCatalog {
    const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

    class Candidate(
        val name: String,
        val hardware: Boolean,
        val size: Size,
        /** 支持安卓标准的低延迟模式（安卓 11 起）。 */
        val lowLatency: Boolean,
        /** 解码器声明的最高工作帧率（用于 KEY_OPERATING_RATE 上限），未知为 0。 */
        val maxOperatingRate: Int = 0,
        val swappedSupported: Boolean = size == Size.PORTRAIT_TRIAL,
    ) {
        /** 兼容按布尔能力构造的既有调用与测试。 */
        constructor(
            name: String,
            hardware: Boolean,
            sizeSupported: Boolean,
            lowLatency: Boolean,
            maxOperatingRate: Int = 0,
            swappedSupported: Boolean = false,
        ) : this(
            name = name,
            hardware = hardware,
            size = when {
                sizeSupported -> Size.SUPPORTED
                hardware && swappedSupported -> Size.PORTRAIT_TRIAL
                else -> Size.UNSUPPORTED
            },
            lowLatency = lowLatency,
            maxOperatingRate = maxOperatingRate,
            swappedSupported = swappedSupported,
        )

        /** 解码器声明支持这个尺寸。不支持的也会排在最后试一下：有的解码器报的能力偏保守。 */
        val sizeSupported: Boolean get() = size == Size.SUPPORTED
    }

    enum class Size { SUPPORTED, PORTRAIT_TRIAL, UNSUPPORTED }

    // 部分硬解只按横向尺寸声明能力，实际可直接接收同等大小的竖屏码流。只调整尝试顺序，绝不对调视频宽高。
    internal fun size(width: Int, height: Int, hardware: Boolean, supports: (Int, Int) -> Boolean): Size = when {
        supports(width, height) -> Size.SUPPORTED
        hardware && height > width && supports(height, width) -> Size.PORTRAIT_TRIAL
        else -> Size.UNSUPPORTED
    }

    private fun priority(candidate: Candidate) = when {
        candidate.size == Size.SUPPORTED && candidate.hardware -> 0
        candidate.size == Size.PORTRAIT_TRIAL -> 1
        candidate.size == Size.SUPPORTED -> 2
        candidate.hardware -> 3
        else -> 4
    }

    internal val order = compareBy<Candidate> { priority(it) }
        .thenByDescending { VendorLowLatency.isDedicated(it.name) }

    private class Entry(val info: MediaCodecInfo, val capabilities: MediaCodecInfo.CodecCapabilities)

    /** 解码器清单第一次查要几十毫秒，查一次缓存起来（运行中不会变）。 */
    private val decoders: List<Entry> by lazy {
        val infos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList()
        } catch (e: RuntimeException) {
            emptyList()
        }
        infos.mapNotNull { info ->
            if (info.isEncoder) return@mapNotNull null
            if (info.supportedTypes.none { it.equals(MIME, ignoreCase = true) }) return@mapNotNull null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isAlias) return@mapNotNull null
            // 加密内容专用的解码器要配 MediaCrypto，用不上。
            if (info.name.lowercase(Locale.ROOT).endsWith(".secure")) return@mapNotNull null
            val capabilities = try {
                info.getCapabilitiesForType(MIME)
            } catch (e: IllegalArgumentException) {
                return@mapNotNull null
            }
            Entry(info, capabilities)
        }
    }

    /**
     * 原生支持的硬解优先，其次尝试同尺寸横屏可用的硬解，再选软解；同档优先厂商专用低延迟解码器
     * （[VendorLowLatency.isDedicated]），其余保持系统清单顺序。
     * 清单查不到任何 H.264 解码器时返回空列表，调用方再按类型让系统挑。
     */
    fun candidates(width: Int, height: Int, @Suppress("UNUSED_PARAMETER") mirror: Boolean = false): List<Candidate> = decoders
        .map { entry ->
            val hardware = isHardware(entry.info)
            val size = try {
                val video = entry.capabilities.videoCapabilities
                size(width, height, hardware) { w, h -> video?.isSizeSupported(w, h) == true }
            } catch (e: RuntimeException) {
                Size.UNSUPPORTED
            }
            val maxOperatingRate = try {
                entry.capabilities.videoCapabilities?.supportedFrameRates?.upper ?: 0
            } catch (e: RuntimeException) {
                0
            }
            Candidate(
                name = entry.info.name,
                hardware = hardware,
                size = size,
                lowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    entry.capabilities.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency),
                maxOperatingRate = maxOperatingRate,
            )
        }
        .sortedWith(order)

    /** 安卓 10 起系统直接标明是否纯软件实现；更早只能按名字判断（系统自带的软件解码器有固定前缀）。 */
    private fun isHardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return !info.isSoftwareOnly
        val name = info.name.lowercase(Locale.ROOT)
        return !(name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.contains(".sw."))
    }
}
