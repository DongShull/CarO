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
}
