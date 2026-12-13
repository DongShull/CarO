package io.github.dongshull.caro.diagnostics

/**
 * 统一重试计数器（纯 JVM 可测）：
 * 统一管理失败计数、指数/固定退避、次数上限与成功清零，供自动回连、认证失败、热点开启/关闭、蓝牙拨号、更新下载、日志上报共用。
 *
 * 约定：
 * - [maxRetries] 表示首次失败后允许再重试的次数（总执行次数上限 = 1 + maxRetries；0 表示失败即耗尽）；
 * - 连续失败达到 `maxRetries + 1` 次或收到 `retryable = false` 时进入 [exhausted] 状态，阻止无限重试；
 * - [onSuccess] 或 [reset] 清零失败计数并解除耗尽/退避状态。
 */
internal class RetryCounter(
    val name: String,
    val maxRetries: Int,
    val baseDelayMillis: Long = 0L,
    val maxDelayMillis: Long = baseDelayMillis,
    val backoffMultiplier: Int = 2,
) {
    init {
        require(maxRetries >= 0) { "maxRetries 不能为负数：$maxRetries" }
        require(baseDelayMillis >= 0L) { "baseDelayMillis 不能为负数：$baseDelayMillis" }
        require(maxDelayMillis >= baseDelayMillis) { "maxDelayMillis($maxDelayMillis) 不能小于 baseDelayMillis($baseDelayMillis)" }
        require(backoffMultiplier >= 1) { "backoffMultiplier 必须 >= 1：$backoffMultiplier" }
    }

    /** 单次失败后的决策结果。 */
    sealed class Decision {
        /** 允许继续重试（[retryNumber] 从 1 开始，至多 [maxRetries]）。 */
        data class Retry(
            val name: String,
            val retryNumber: Int,
            val maxRetries: Int,
            val delayMillis: Long,
            val reason: String,
        ) : Decision() {
            fun describe(): String =
                "重试计数[$name]：第 $retryNumber/$maxRetries 次重试，退避 ${delayMillis}ms（原因：$reason）"
        }

        /** 已达上限或不可重试，停止继续重试。 */
        data class Exhausted(
            val name: String,
            val failures: Int,
            val maxRetries: Int,
            val nonRetryable: Boolean,
            val reason: String,
        ) : Decision() {
            fun describe(): String = if (nonRetryable) {
                "重试计数[$name]：不可重试错误（累计失败 $failures 次），停止重试（原因：$reason）"
            } else {
                "重试计数[$name]：达到上限（累计失败 $failures 次，最大重试 $maxRetries 次），停止重试（原因：$reason）"
            }
        }
    }

    /** 触发前门禁检查结果（事件驱动场景用）。 */
    sealed class Gate {
        object Allowed : Gate()
        data class Backoff(val remainingMillis: Long, val failures: Int, val maxRetries: Int) : Gate()
        data class Exhausted(val failures: Int, val maxRetries: Int, val lastReason: String) : Gate()
    }

    var failures: Int = 0
        private set

    var exhausted: Boolean = false
        private set

    var nextAllowedAtMillis: Long = Long.MIN_VALUE
        private set

    var lastReason: String = ""
        private set

    /** 检查在 [nowMillis] 时刻是否允许继续尝试。 */
    fun canAttempt(nowMillis: Long): Gate {
        if (exhausted) return Gate.Exhausted(failures, maxRetries, lastReason)
        if (nextAllowedAtMillis != Long.MIN_VALUE && nowMillis < nextAllowedAtMillis) {
            return Gate.Backoff(nextAllowedAtMillis - nowMillis, failures, maxRetries)
        }
        return Gate.Allowed
    }

    /** 记录一次失败并返回本次决策（退避毫秒数按失败次数递增封顶 [maxDelayMillis]）。 */
    fun onFailure(
        reason: String,
        nowMillis: Long = 0L,
        retryable: Boolean = true,
    ): Decision {
        failures++
        lastReason = reason
        if (!retryable || failures > maxRetries) {
            exhausted = true
            nextAllowedAtMillis = Long.MAX_VALUE
            return Decision.Exhausted(
                name = name,
                failures = failures,
                maxRetries = maxRetries,
                nonRetryable = !retryable,
                reason = reason,
            )
        }
        val delay = computeDelay(failures)
        nextAllowedAtMillis = if (delay > 0L) nowMillis + delay else Long.MIN_VALUE
        return Decision.Retry(
            name = name,
            retryNumber = failures,
            maxRetries = maxRetries,
            delayMillis = delay,
            reason = reason,
        )
    }

    /** 成功时清零计数；返回清零前的连续失败次数（大于 0 时便于打一条恢复日志）。 */
    fun onSuccess(): Int {
        val prev = failures
        reset()
        return prev
    }

    /** 重置全部状态。 */
    fun reset() {
        failures = 0
        exhausted = false
        nextAllowedAtMillis = Long.MIN_VALUE
        lastReason = ""
    }

    /** 计算第 [retryNumber] 次重试的退避时长（毫秒），防乘法溢出。 */
    fun computeDelay(retryNumber: Int): Long {
        if (baseDelayMillis == 0L || retryNumber <= 1 || backoffMultiplier == 1) return baseDelayMillis
        var delay = baseDelayMillis
        repeat(retryNumber - 1) {
            if (delay >= maxDelayMillis) return maxDelayMillis
            delay = if (delay > maxDelayMillis / backoffMultiplier) maxDelayMillis else delay * backoffMultiplier
        }
        return delay.coerceAtMost(maxDelayMillis)
    }
}
