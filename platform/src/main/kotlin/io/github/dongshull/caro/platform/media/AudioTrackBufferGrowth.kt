package io.github.dongshull.caro.platform.media

/** 单条音轨的有效缓冲。按采样区间增长，达到容量或系统拒绝后停止尝试。 */
internal class AudioTrackBufferGrowth(
    initialFrames: Int,
    private val capacityFrames: Int,
    private val stepFrames: Int,
) {
    private var currentFrames = initialFrames
    private var lastUnderruns = 0
    private var resizeSupported = true

    fun onUnderruns(count: Int): Int? {
        if (count <= lastUnderruns) return null
        lastUnderruns = count
        if (!resizeSupported || currentFrames >= capacityFrames) return null
        return minOf(capacityFrames, currentFrames + stepFrames)
    }

    fun onResize(actualFrames: Int) {
        if (actualFrames <= currentFrames) {
            resizeSupported = false
        } else {
            currentFrames = actualFrames
        }
    }

    companion object {
        /**
         * 判断预留扩容音轨收缩到初始目标后的实际帧数是否可接受：
         * 系统 HAL 可能按硬件周期向上取整，因此允许 `actualFrames` 略高于 `initialFrames`，
         * 只要大于 0 且仍小于预留容量 `capacityFrames`（确实缩回了缓冲、保留扩容余量）即直接复用，避免二次建轨。
         */
        fun acceptsReservedInitial(actualFrames: Int, capacityFrames: Int): Boolean =
            actualFrames in 1 until capacityFrames
    }
}
