package io.github.dongshull.caro.platform.media

import kotlin.math.roundToInt

/** 通话 PCM 的软件电平控制。HAL AGC 已开启时只保留峰值保护。 */
internal class CallMicGain(agcEnabled: Boolean, aecEnabled: Boolean) {
    // AEC 不可用时仍允许有限软件增益（1.6x），配合噪声门与峰值限幅；完全不给增益会让对方听不清。
    internal val maxGain = when {
        agcEnabled -> 1.0
        aecEnabled -> 2.5
        else -> 1.6
    }
    private val levels = MicPcmLevels()
    private var currentGain = 1.0

    internal val gain: Double get() = currentGain

    fun apply(samples: ShortArray, frames: Int) {
        levels.reset()
        if (!levels.add(samples, frames)) return
        val desired = gainFor(levels.peak, levels.rms, maxGain)
        // 上升与下降都限速：下降若瞬时归 1，句间停顿后下一句首字会被吞、听感忽大忽小；
        // 真正的瞬态峰值由下方 coerceIn(-PEAK_LIMIT, PEAK_LIMIT) 兜底。
        currentGain = if (desired < currentGain) {
            maxOf(desired, currentGain - GAIN_FALL_STEP)
        } else {
            minOf(desired, currentGain + GAIN_RISE_STEP)
        }
        // 对整块统一衰减，保留瞬态波形，避免只削掉峰顶造成硬限幅失真。
        val blockGain = if (levels.peak == 0) currentGain else minOf(currentGain, PEAK_LIMIT.toDouble() / levels.peak)
        for (index in 0 until frames) {
            samples[index] = (samples[index] * blockGain).roundToInt()
                .coerceIn(-PEAK_LIMIT, PEAK_LIMIT).toShort()
        }
    }

    companion object {
        private const val PEAK_LIMIT = 23_170 // 约 -3 dBFS
        private const val TARGET_RMS = 3_277.0 // 约 -20 dBFS
        private const val NOISE_FLOOR = 165.0 // 约 -46 dBFS
        private const val GAIN_RISE_STEP = 0.04
        private const val GAIN_FALL_STEP = 0.02

        internal fun gainFor(peak: Int, rms: Double, maxGain: Double): Double {
            if (peak == 0) return 1.0
            val levelGain = if (rms >= NOISE_FLOOR) (TARGET_RMS / rms).coerceIn(1.0, maxGain) else 1.0
            return minOf(levelGain, PEAK_LIMIT.toDouble() / peak)
        }
    }
}
