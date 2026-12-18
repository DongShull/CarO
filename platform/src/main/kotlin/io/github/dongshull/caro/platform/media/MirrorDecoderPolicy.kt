package io.github.dongshull.caro.platform.media

import io.github.dongshull.caro.platform.media.DecoderCatalog.Candidate

/** 仅在本次投屏、本个 SPS 尺寸内记失败。横屏能力只决定试用顺序，始终按原始竖屏流配置。 */
internal class MirrorDecoderPolicy {
    private data class Failure(val name: String, val width: Int, val height: Int)
    private val failures = mutableSetOf<Failure>()

    fun isTrial(c: Candidate) = c.hardware && !c.sizeSupported && c.swappedSupported &&
        c.name.startsWith("OMX.qcom.video.decoder.avc", ignoreCase = true)

    @Synchronized
    fun reject(c: Candidate, width: Int, height: Int) {
        failures.add(Failure(c.name, width, height))
    }

    @Synchronized
    fun order(catalog: List<Candidate>, width: Int, height: Int): List<Candidate> {
        val remaining = catalog.filterNot { Failure(it.name, width, height) in failures }
        return remaining.ifEmpty { catalog }.sortedBy {
            when {
                it.hardware && it.sizeSupported -> 0
                height > width && isTrial(it) -> 1
                it.sizeSupported -> 2
                else -> 3
            }
        }
    }

    private var lastRefreshMs: Long? = null

    /** 参考链继续解码直到真正收到同步帧。恢复提示按会话层既有冷却间隔限流。 */
    fun requestRefresh(nowMs: Long, pending: Int, oldestMs: Long): Boolean {
        if (pending < 6 || oldestMs < 150) return false
        if (lastRefreshMs?.let { nowMs - it < 3500 } == true) return false
        lastRefreshMs = nowMs
        return true
    }
}
