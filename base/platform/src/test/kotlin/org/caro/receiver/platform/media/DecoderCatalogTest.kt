package org.caro.receiver.platform.media

import org.caro.receiver.platform.media.DecoderCatalog.Candidate
import org.caro.receiver.platform.media.DecoderCatalog.Size
import kotlin.test.Test
import kotlin.test.assertEquals

/** DecoderCatalog 尺寸三级排序、竖屏硬解试用与专用低延迟解码器优先顺序回归测试。 */
class DecoderCatalogTest {

    @Test
    fun portraitHardwareTrialComesAfterNativeHardwareButBeforeSoftware() {
        val trial = DecoderCatalog.size(1200, 2560, true) { w, h -> w <= 3840 && h <= 2160 }
        assertEquals(Size.PORTRAIT_TRIAL, trial)
        val software = Candidate("c2.android.avc.decoder", false, Size.SUPPORTED, false)
        val native = Candidate("c2.mtk.avc.decoder", true, Size.SUPPORTED, false)
        val portrait = Candidate("OMX.qcom.video.decoder.avc", true, trial, false)
        val unsupported = Candidate("c2.small.avc.decoder", true, Size.UNSUPPORTED, false)
        assertEquals(
            listOf(native, portrait, software, unsupported),
            listOf(software, unsupported, portrait, native).sortedWith(DecoderCatalog.order),
        )
    }

    @Test
    fun noTrialForOversizeLandscapeOrSoftware() {
        val supports = { w: Int, h: Int -> w <= 3840 && h <= 2160 }
        assertEquals(Size.SUPPORTED, DecoderCatalog.size(1080, 1920, true, supports))
        assertEquals(Size.UNSUPPORTED, DecoderCatalog.size(1200, 4096, true, supports))
        assertEquals(Size.UNSUPPORTED, DecoderCatalog.size(1200, 2560, false, supports))
        assertEquals(Size.UNSUPPORTED, DecoderCatalog.size(2560, 1200, true) { w, h -> w < h })
    }

    @Test
    fun dedicatedLowLatencyDecodersSortFirstWithinEachTier() {
        // 回归：同档里 .lowlatency / .low_latency 专用低延迟解码器排在普通解码器前面，但不越级压过更高档位。
        val mtkNormal = Candidate("c2.mtk.avc.decoder", true, Size.SUPPORTED, false)
        val mtkLowLatency = Candidate("c2.mtk.avc.decoder.lowlatency", true, Size.SUPPORTED, true)
        val portraitNormal = Candidate("OMX.qcom.video.decoder.avc", true, Size.PORTRAIT_TRIAL, false)
        val portraitLowLatency = Candidate("c2.vendor.avc.decoder.low_latency", true, Size.PORTRAIT_TRIAL, true)
        val softwareLowLatency = Candidate("c2.sw.avc.decoder.lowlatency", false, Size.SUPPORTED, false)
        assertEquals(
            listOf(mtkLowLatency, mtkNormal, portraitLowLatency, portraitNormal, softwareLowLatency),
            listOf(softwareLowLatency, portraitNormal, mtkNormal, portraitLowLatency, mtkLowLatency)
                .sortedWith(DecoderCatalog.order),
        )
    }

    @Test
    fun legacySwappedSupportedCandidateParticipatesInPortraitTrialOrder() {
        // 回归：旧布尔构造带 swappedSupported=true 的硬解也进入竖屏试用档，排在原生硬解之后、软解之前。
        val native = Candidate("c2.hw.native", true, true, false)
        val swapped = Candidate("c2.hw.swapped", true, false, false, swappedSupported = true)
        val software = Candidate("c2.android.avc.decoder", false, true, false)
        assertEquals(Size.PORTRAIT_TRIAL, swapped.size)
        assertEquals(
            listOf(native, swapped, software),
            listOf(software, swapped, native).sortedWith(DecoderCatalog.order),
        )
    }
}
