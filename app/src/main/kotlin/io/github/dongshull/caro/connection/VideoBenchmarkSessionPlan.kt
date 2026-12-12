package io.github.dongshull.caro.connection

import io.github.dongshull.caro.core.hisight.VideoFormatTarget
import io.github.dongshull.caro.core.session.DisplaySettings
import io.github.dongshull.caro.device.DeviceProfileSnapshot
import io.github.dongshull.caro.platform.device.PerformanceTier
import io.github.dongshull.caro.platform.media.CongestionBitrateController

/** 将后台测量的结果推给已经开始的视频会话，保留本次连接开始时的屏幕与缩放设置。 */
internal class VideoBenchmarkSessionPlan(private val raw: DisplaySettings, initial: DisplaySettings) {
    private var lastBenchmark: PerformanceTier? = null
    private var lastTier: PerformanceTier? = null
    private var lastCanTry60 = false
    private var lastFormat = initial.toTarget()
    private var lastBitrate = initial.bitrate
    var targetFormat: VideoFormatTarget? = null
        private set

    fun applyBenchmark(profile: DeviceProfileSnapshot, bitrate: CongestionBitrateController): Boolean {
        val measured = profile.sample.benchmarkTier ?: return false
        // 30fps 保护由运行期帧率提示叠加，保留同一会话恢复 60fps 的能力。
        val canTry60 = measured == PerformanceTier.HIGH && profile.hardwareTier != PerformanceTier.LOW &&
            profile.sample.refreshRateHz >= 58f
        if (measured == lastBenchmark && profile.hardwareTier == lastTier && canTry60 == lastCanTry60) return false
        lastBenchmark = measured
        lastTier = profile.hardwareTier
        lastCanTry60 = canTry60
        val next = DisplayPlan.capByTier(raw, profile.hardwareTier, canTry60, benchmarkLimits = true)
        val format = next.toTarget()
        val changed = format != lastFormat || lastBitrate != next.bitrate
        if (!changed) return false
        lastFormat = format
        lastBitrate = next.bitrate
        targetFormat = format
        next.bitrate?.let(bitrate::updateFullBitrate)
        return true
    }

    private fun DisplaySettings.toTarget() = VideoFormatTarget(width, height, fps, dpi, gop)
}
