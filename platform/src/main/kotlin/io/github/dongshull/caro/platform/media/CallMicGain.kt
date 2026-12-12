package io.github.dongshull.caro.platform.media

import kotlin.math.roundToInt

/** 通话 PCM 的软件电平控制。HAL AGC 已开启时只保留峰值保护。 */
internal class CallMicGain(agcEnabled: Boolean, aecEnabled: Boolean) {
    private val maxGain = if (!agcEnabled && aecEnabled) 2.5 else 1.0
    private val levels = MicPcmLevels()
    private var currentGain = 1.0

    fun apply(samples: ShortArray, frames: Int) {
        levels.reset()
        if (!levels.add(samples, frames)) return
        val desired = gainFor(levels.peak, levels.rms, maxGain)
        // 增益下降立即执行，恢复与补偿在多个 20ms 块上逐步完成。
        currentGain = minOf(desired, currentGain + 0.04)
        for (index in 0 until frames) {
            samples[index] = (samples[index] * currentGain).roundToInt()
                .coerceIn(-PEAK_LIMIT, PEAK_LIMIT).toShort()
        }
    }

    companion object {
        private const val PEAK_LIMIT = 23_170 // 约 -3 dBFS
        private const val TARGET_RMS = 3_277.0 // 约 -20 dBFS
        private const val NOISE_FLOOR = 165.0 // 约 -46 dBFS

        internal fun gainFor(peak: Int, rms: Double, maxGain: Double): Double {
            if (peak == 0) return 1.0
            val levelGain = if (rms >= NOISE_FLOOR) (TARGET_RMS / rms).coerceIn(1.0, maxGain) else 1.0
            return minOf(levelGain, PEAK_LIMIT.toDouble() / peak)
        }
    }
}
