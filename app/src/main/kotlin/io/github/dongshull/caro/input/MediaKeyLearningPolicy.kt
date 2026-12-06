package io.github.dongshull.caro.input

import io.github.dongshull.caro.common.CaroTimings
import io.github.dongshull.caro.platform.media.WheelKey

/**
 * 方向盘按键学习会话与多入口屏蔽/转发协调的纯 JVM 规则层（改进 2，便于单元测试直接验证）：
 * - 管理按键学习超时、重复键去重与学习回调消费；
 * - 决定当前按键事件是否应优先交给学习模式消费，而非下发给投屏会话。
 */
internal class MediaKeyLearningPolicy(
    private val defaultTimeoutMs: Long = CaroTimings.Timeouts.KEY_LEARNING_TIMEOUT_MS,
) {
    private var activeDeadlineMs: Long = 0L
    private var learningActive: Boolean = false

    fun begin(nowMs: Long, timeoutMs: Long = defaultTimeoutMs) {
        learningActive = true
        activeDeadlineMs = nowMs + timeoutMs.coerceAtLeast(1_000L)
    }

    fun cancel() {
        learningActive = false
        activeDeadlineMs = 0L
    }

    fun isActive(nowMs: Long): Boolean {
        if (!learningActive) return false
        if (nowMs >= activeDeadlineMs) {
            cancel()
            return false
        }
        return true
    }

    /**
     * 尝试在学习模式下捕获一次按键按下事件。
     * 仅捕获有效的物理方向盘键（`key.keyCode > 0`）并在捕获后自动结束本次学习。
     */
    fun tryCapture(nowMs: Long, key: WheelKey, isDown: Boolean): WheelKey? {
        if (!isActive(nowMs)) return null
        if (!isDown || key.keyCode <= 0) return null
        cancel()
        return key
    }
}
