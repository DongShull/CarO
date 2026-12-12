package io.github.dongshull.caro.platform.media

import kotlin.math.abs
import kotlin.math.sqrt

/** 直接统计 AudioRecord 的采样值，保留两个 PCM 满刻度端点。 */
internal class MicPcmLevels {
    private var count = 0L
    private var total = 0L
    private var squares = 0L
    var min = Int.MAX_VALUE
        private set
    var max = Int.MIN_VALUE
        private set

    val peak: Int get() = if (count == 0L) 0 else maxOf(abs(min), abs(max))
    val dc: Double get() = if (count == 0L) 0.0 else total.toDouble() / count
    val rms: Double get() = if (count == 0L) 0.0 else sqrt(squares.toDouble() / count)

    fun add(samples: ShortArray, size: Int): Boolean {
        var signal = 0
        for (index in 0 until size) {
            val sample = samples[index].toInt()
            total += sample
            squares += sample.toLong() * sample
            min = minOf(min, sample)
            max = maxOf(max, sample)
            signal = signal or sample
        }
        count += size
        return signal != 0
    }

    fun reset() {
        count = 0
        total = 0
        squares = 0
        min = Int.MAX_VALUE
        max = Int.MIN_VALUE
    }
}
