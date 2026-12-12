package io.github.dongshull.caro.platform.media

/** 映射手机 PTS 到本机解码时间。基础余量覆盖无线扫网，附加余量随迟到量缓慢回落。 */
internal class VideoPlayoutClock {
    private var originPtsUs = -1L
    private var originMs = 0L
    private var lastPtsUs = -1L
    private var lastDueMs = 0L
    private var extraMs = 0L

    fun dueAt(nowMs: Long, ptsUs: Long): Long {
        if (ptsUs < 0) return maxOf(nowMs, lastDueMs)
        if (originPtsUs < 0 || ptsUs - lastPtsUs !in -100_000L..1_000_000L) {
            originPtsUs = ptsUs
            originMs = nowMs
            extraMs = 0L
        }
        var expectedMs = originMs + (ptsUs - originPtsUs) / 1000L
        // PLL 漂移或长断流后重新锚定，避免无限追积压。
        if (nowMs - expectedMs !in -MAX_DELAY_MS..MAX_DELAY_MS) {
            originPtsUs = ptsUs
            originMs = nowMs
            expectedMs = nowMs
        }
        extraMs = maxOf(extraMs - 1, nowMs - expectedMs - BASE_DELAY_MS + 20)
            .coerceIn(0, MAX_DELAY_MS - BASE_DELAY_MS)
        lastPtsUs = ptsUs
        lastDueMs = maxOf(nowMs, lastDueMs, expectedMs + BASE_DELAY_MS + extraMs)
        return lastDueMs
    }

    fun reset() {
        originPtsUs = -1
        lastDueMs = 0
    }

    companion object {
        // 音画模式音频目标为 420ms 或以上，给解码、合成留出至少 80ms。
        const val BASE_DELAY_MS = 310L
        const val MAX_DELAY_MS = 340L
    }
}
