package io.github.dongshull.caro.byd

import io.github.dongshull.caro.common.CaroTimings

/**
 * 比亚迪 360 全景（AVM）状态查询的纯 JVM 节流与解析逻辑（供 [BydPanoramaMonitor] 委托并由单测直接覆盖）。
 */
internal class BydPanoramaPolicy(
    private val minIntervalMs: Long = CaroTimings.Polls.PANORAMA_QUERY_INTERVAL_MS,
) {
    private var initialized = false
    private var lastQueryAtMs = 0L
    private var lastActive = false
    private var hasLoggedOnce = false

    data class Update(
        val active: Boolean,
        val stateChanged: Boolean,
    )

    /** 若已初始化且在节流窗口内，直接返回缓存值避免频繁跨进程反射。 */
    fun cachedIfThrottled(nowMs: Long): Boolean? {
        if (initialized && (nowMs - lastQueryAtMs) < minIntervalMs) {
            return lastActive
        }
        return null
    }

    fun recordQueryResult(nowMs: Long, rawValue: Any?): Update {
        initialized = true
        lastQueryAtMs = nowMs
        val active = parseActive(rawValue)
        val changed = hasLoggedOnce && active != lastActive
        hasLoggedOnce = true
        lastActive = active
        return Update(active = active, stateChanged = changed)
    }

    companion object {
        /** 解析 `BYDAutoPanoramaDevice.getPanoWorkState()` 返回值（正整数或 true 均视为全景激活）。 */
        fun parseActive(raw: Any?): Boolean = when (raw) {
            is Int -> raw > 0
            is Boolean -> raw
            else -> false
        }
    }
}
