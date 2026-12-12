package io.github.dongshull.caro.platform.media

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import java.util.Locale

/** 系统里的 H.264 解码器，按优先顺序排好，配置失败时依次换下一个。 */
internal object DecoderCatalog {
    private const val TAG = "CarO-DecoderCatalog"
    const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

    class Candidate(
        val name: String,
        val hardware: Boolean,
        /** 解码器声明支持这个尺寸。不支持的也会排在最后试一下：有的解码器报的能力偏保守。 */
        val sizeSupported: Boolean,
        /** 支持安卓标准的低延迟模式（安卓 11 起）。 */
        val lowLatency: Boolean,
        /** 解码器声明的最高工作帧率（用于 KEY_OPERATING_RATE 上限），未知为 0。 */
        val maxOperatingRate: Int = 0,
    )

    private class Entry(val info: MediaCodecInfo, val capabilities: MediaCodecInfo.CodecCapabilities?)

    /** 解码器清单第一次查要几十毫秒，查一次缓存起来（运行中不会变）。 */
    private val decoders: List<Entry> by lazy {
        val infos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList()
        } catch (e: RuntimeException) {
            emptyList()
        }
        infos.mapNotNull { info ->
            try {
                if (info.isEncoder) return@mapNotNull null
                if (info.supportedTypes.none { it.equals(MIME, ignoreCase = true) }) return@mapNotNull null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isAlias) return@mapNotNull null
                // 加密内容专用的解码器要配 MediaCrypto，用不上。
                if (info.name.lowercase(Locale.ROOT).endsWith(".secure")) return@mapNotNull null
                val capabilities = try {
                    info.getCapabilitiesForType(MIME)
                } catch (e: RuntimeException) {
                    Log.w(TAG, "读取能力表失败，仍尝试配置解码器", e)
                    null
                }
                Entry(info, capabilities)
            } catch (e: RuntimeException) {
                Log.w(TAG, "跳过读取基本信息失败的解码器", e)
                null
            }
        }
    }

    /**
     * 能解 [width]×[height] 的解码器在前，硬件解码器在前；同一档里保持系统清单的顺序（一般是厂商推荐的顺序）。
     * 清单查不到任何 H.264 解码器时返回空列表，调用方再按类型让系统挑。
     */
    fun candidates(width: Int, height: Int): List<Candidate> = decoders
        .mapNotNull { entry ->
            try {
                val sizeSupported = try {
                    entry.capabilities?.videoCapabilities?.isSizeSupported(width, height) ?: false
                } catch (e: RuntimeException) {
                    false
                }
                val maxOperatingRate = try {
                    entry.capabilities?.videoCapabilities?.supportedFrameRates?.upper ?: 0
                } catch (e: RuntimeException) {
                    0
                }
                Candidate(
                    name = entry.info.name,
                    hardware = isHardware(entry.info),
                    sizeSupported = sizeSupported,
                    lowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && runCatching {
                        entry.capabilities?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) == true
                    }.getOrDefault(false),
                    maxOperatingRate = maxOperatingRate,
                )
            } catch (e: RuntimeException) {
                Log.w(TAG, "跳过读取基本信息失败的解码器", e)
                null
            }
        }
        .sortedWith(compareByDescending<Candidate> { it.sizeSupported }.thenByDescending { it.hardware })

    /** 安卓 10 起系统直接标明是否纯软件实现；更早只能按名字判断（系统自带的软件解码器有固定前缀）。 */
    private fun isHardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return !info.isSoftwareOnly
        val name = info.name.lowercase(Locale.ROOT)
        return !(name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.contains(".sw."))
    }
}
