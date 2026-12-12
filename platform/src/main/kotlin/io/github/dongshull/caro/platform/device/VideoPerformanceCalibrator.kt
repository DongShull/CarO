package io.github.dongshull.caro.platform.device

import io.github.dongshull.caro.platform.media.VideoStats

/** 按连续有效采样判断实际呈现能力。30fps 恢复结论仅允许试跑，HIGH 仍须通过 60fps 实测。 */
class VideoPerformanceCalibrator(
    private val verifySustainSeconds: Int = 8,
    private val demoteSustainSeconds: Int = 10,
    private val recoveryCooldownMs: Long = 60_000,
) {
    data class Verdict(val calibration: DeviceProfilePolicy.RuntimeCalibration, val reason: String)

    private var healthy60 = 0
    private var healthy30 = 0
    private var overloaded = 0
    private var lastDemotionMs: Long? = null
    private var demotionCount = 0
    private var emitted: DeviceProfilePolicy.RuntimeCalibration? = null

    fun onStats(
        stats: VideoStats,
        targetFps: Int,
        panoramaActive: Boolean,
        automatic: Boolean,
        nowMs: Long,
        previous: DeviceProfilePolicy.RuntimeCalibration,
    ): Verdict? {
        val active = automatic && !panoramaActive && !stats.waitingForKeyFrame && stats.inputFps >= 20f
        val frames = stats.decodedFps * stats.windowMs / 1000f
        val replacementRate = stats.replaced / maxOf(1f, frames)
        val budgetOk = stats.avgDecodeToLatchMs in 0.1f..13f && stats.maxDecodeToLatchMs in 0.1f..16.71f
        val clean = active && stats.dropped == 0 && stats.replaced == 0 && stats.waitingForInput == 0 &&
            stats.maxArrivalJitterMs in 0f..40f && budgetOk
        val at60 = targetFps >= 55 && stats.inputFps >= 45f
        val bad = active && at60 && ((stats.renderedFps >= 0f && stats.renderedFps < 55f) ||
            replacementRate >= 0.10f || stats.dropped >= 8)
        overloaded = if (bad) overloaded + 1 else 0
        if (overloaded >= demoteSustainSeconds && emitted != DeviceProfilePolicy.RuntimeCalibration.DEMOTED_30FPS) {
            lastDemotionMs = nowMs
            demotionCount++
            healthy60 = 0
            healthy30 = 0
            return verdict(DeviceProfilePolicy.RuntimeCalibration.DEMOTED_30FPS, "持续上屏不足或顶替过多：${stats.renderedFps}fps，顶替率 ${replacementRate}")
        }

        val demoted = (emitted ?: previous) == DeviceProfilePolicy.RuntimeCalibration.DEMOTED_30FPS
        if (demoted && lastDemotionMs == null) lastDemotionMs = nowMs
        // 反复降档的设备拉长冷却，避免“降档→试跑→再降档”每 78 秒振荡一次。
        val cooldown = recoveryCooldownMs * (1L shl (demotionCount - 1).coerceIn(0, 2))
        val cooldownPassed = lastDemotionMs?.let { nowMs - it >= cooldown } ?: true
        val stable60 = clean && at60 && stats.inputFps >= 58f && stats.renderedFps >= 57f
        val headroom30 = clean && stats.inputFps in 28f..32f && stats.renderedFps >= 28f
        healthy60 = if (cooldownPassed && stable60) healthy60 + 1 else 0
        healthy30 = if (cooldownPassed && demoted && headroom30) healthy30 + 1 else 0
        return when {
            healthy60 >= verifySustainSeconds -> {
                demotionCount = 0
                verdict(DeviceProfilePolicy.RuntimeCalibration.VERIFIED_60FPS, "60fps 上屏与解码合成预算连续达标")
            }
            healthy30 >= verifySustainSeconds -> verdict(DeviceProfilePolicy.RuntimeCalibration.NONE, "30fps 连续稳定且冷却结束，允许重新试跑")
            else -> null
        }
    }

    private fun verdict(value: DeviceProfilePolicy.RuntimeCalibration, reason: String): Verdict? {
        if (emitted == value) return null
        emitted = value
        return Verdict(value, reason)
    }
}
