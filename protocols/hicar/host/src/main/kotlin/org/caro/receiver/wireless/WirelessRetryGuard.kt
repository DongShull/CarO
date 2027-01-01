package org.caro.receiver.wireless

import org.caro.receiver.core.auth.AuthFailure
import org.caro.receiver.core.session.WirelessEndReason
import org.caro.receiver.core.session.WirelessStep
import org.caro.receiver.diagnostics.RetryCounter

/**
 * 无线连接四路统一重试熔断守卫（纯 JVM 可测）：
 * 统一管理「自动回连」「认证失败」「热点开启」「蓝牙拨号」四组 [RetryCounter]，
 * 防止任意场景陷入无限重试，并在认证失败达上限时明确停掉自动回连并引导重新扫码。
 */
class WirelessRetryGuard(
    private val log: (String) -> Unit,
    authMaxRetries: Int = DEFAULT_AUTH_MAX_RETRIES,
    hotspotMaxRetries: Int = DEFAULT_HOTSPOT_MAX_RETRIES,
    dialMaxRetries: Int = DEFAULT_DIAL_MAX_RETRIES,
    autoReconnectMaxRetries: Int = DEFAULT_AUTO_RECONNECT_MAX_RETRIES,
) {
    val authCounter = RetryCounter(
        name = "认证失败",
        maxRetries = authMaxRetries,
        baseDelayMillis = 5_000L,
        maxDelayMillis = 20_000L,
    )
    val hotspotCounter = RetryCounter(
        name = "热点开启",
        maxRetries = hotspotMaxRetries,
        baseDelayMillis = 5_000L,
        maxDelayMillis = 20_000L,
    )
    val dialCounter = RetryCounter(
        name = "蓝牙拨号",
        maxRetries = dialMaxRetries,
        baseDelayMillis = 5_000L,
        maxDelayMillis = 30_000L,
    )
    val autoReconnectCounter = RetryCounter(
        name = "自动回连",
        maxRetries = autoReconnectMaxRetries,
        baseDelayMillis = 15_000L,
        maxDelayMillis = 60_000L,
    )

    sealed class CheckResult {
        object Allowed : CheckResult()
        data class Blocked(val hold: AutoHold?, val reason: String) : CheckResult()
    }

    /** 热点与拨号失败可能同时触发全局退避，避免任务提前执行后被门禁吞掉。 */
    fun retryDelay(decision: RetryCounter.Decision?, nowMillis: Long): Long? {
        if (decision !is RetryCounter.Decision.Retry || activeHold() != null) return null
        return listOf(authCounter, hotspotCounter, dialCounter, autoReconnectCounter).fold(decision.delayMillis) { delay, counter ->
            maxOf(delay, (counter.canAttempt(nowMillis) as? RetryCounter.Gate.Backoff)?.remainingMillis ?: 0L)
        }
    }

    /** 当前是否因某路重试耗尽需要停掉自动回连并在界面提示。 */
    fun requiresManualPairing(): Boolean = authCounter.exhausted

    fun activeHold(): AutoHold? = when {
        authCounter.exhausted -> AutoHold.AUTH_RETRY_EXHAUSTED
        hotspotCounter.exhausted -> AutoHold.HOTSPOT_RETRY_EXHAUSTED
        dialCounter.exhausted || autoReconnectCounter.exhausted -> AutoHold.RETRY_EXHAUSTED
        else -> null
    }

    /** 自动回连发起前的统一门禁：依次检查认证、热点、蓝牙拨号与自动回连计数器的上限与退避。 */
    fun canAutoReconnect(nowMillis: Long): CheckResult {
        val ordered = listOf(
            authCounter to AutoHold.AUTH_RETRY_EXHAUSTED,
            hotspotCounter to AutoHold.HOTSPOT_RETRY_EXHAUSTED,
            dialCounter to AutoHold.RETRY_EXHAUSTED,
            autoReconnectCounter to AutoHold.RETRY_EXHAUSTED,
        )
        for ((counter, hold) in ordered) {
            when (val gate = counter.canAttempt(nowMillis)) {
                is RetryCounter.Gate.Exhausted -> return CheckResult.Blocked(
                    hold = hold,
                    reason = "${counter.name}已达上限（累计失败 ${gate.failures} 次，最大重试 ${gate.maxRetries} 次）",
                )
                is RetryCounter.Gate.Backoff -> return CheckResult.Blocked(
                    hold = null,
                    reason = "${counter.name}处于退避期（剩余 ${gate.remainingMillis}ms，第 ${gate.failures}/${gate.maxRetries} 次）",
                )
                RetryCounter.Gate.Allowed -> Unit
            }
        }
        return CheckResult.Allowed
    }

    /** 蓝牙通道已连上手机：清零蓝牙拨号失败计数。 */
    fun onPhoneBluetoothConnected() {
        val prev = dialCounter.onSuccess()
        if (prev > 0) log("重试计数[蓝牙拨号]：蓝牙已连上手机，清零连续失败计数（原 $prev 次）")
    }

    /** 认证通过：清零认证失败计数。 */
    fun onAuthenticated() {
        val prev = authCounter.onSuccess()
        if (prev > 0) log("重试计数[认证失败]：认证通过，清零连续失败计数（原 $prev 次）")
    }

    /** 热点/Wi-Fi 网络已就绪：清零热点开启失败计数。 */
    fun onWifiNetworkReady() {
        val prev = hotspotCounter.onSuccess()
        if (prev > 0) log("重试计数[热点开启]：热点就绪，清零连续失败计数（原 $prev 次）")
    }

    /** 投屏成功启动：全部四路计数器清零。 */
    fun onProjectionStarted() {
        val cleared = listOf(authCounter, hotspotCounter, dialCounter, autoReconnectCounter)
            .mapNotNull { c -> c.onSuccess().takeIf { it > 0 }?.let { "${c.name}=$it" } }
        if (cleared.isNotEmpty()) {
            log("重试计数[总览]：投屏成功，已清零历史失败计数（${cleared.joinToString("、")}）")
        }
    }

    /** 用户手动点击「开始连接」（扫码或手动重连）：清零所有熔断状态，允许重新配对和自动回连。 */
    fun onManualStart() {
        val hadState = listOf(authCounter, hotspotCounter, dialCounter, autoReconnectCounter)
            .any { it.failures > 0 || it.exhausted }
        authCounter.reset()
        hotspotCounter.reset()
        dialCounter.reset()
        autoReconnectCounter.reset()
        if (hadState) log("重试计数[总览]：用户手动开始连接，已重置全部重试计数器")
    }

    /**
     * 手机经典蓝牙断开：开启新一轮上车周期，清零蓝牙拨号与自动回连计数器；
     * 认证失败耗尽（要求重新扫码）保持熔断，避免每次上车都反复认证失败！
     */
    fun onBluetoothDisconnected() {
        val cleared = listOf(dialCounter, autoReconnectCounter)
            .mapNotNull { c -> c.onSuccess().takeIf { it > 0 }?.let { "${c.name}=$it" } }
        if (cleared.isNotEmpty()) {
            log("重试计数[总览]：手机蓝牙断开，已重置本轮回连计数（${cleared.joinToString("、")}）")
        }
    }

    /**
     * 一次无线连接结束后根据结束原因更新对应计数器，并返回是否允许继续排下一次静默自动回连（及退避时长）。
     */
    fun onAttemptEnded(
        reason: WirelessEndReason?,
        projected: Boolean,
        stoppedByUser: Boolean,
        automatic: Boolean,
        nowMillis: Long,
    ): RetryCounter.Decision? {
        if (projected) {
            onProjectionStarted()
            return null
        }
        if (stoppedByUser || reason == null || reason is WirelessEndReason.LocalStop) return null

        when (reason) {
            is WirelessEndReason.AuthFailed -> {
                val retryable = reason.failure !is AuthFailure.NotTrusted
                val decision = authCounter.onFailure(reason.failure.toString(), nowMillis, retryable = retryable)
                logDecision(decision)
                if (decision is RetryCounter.Decision.Exhausted) {
                    log("认证失败达到上限或配对已失效，停止自动回连并提示重新扫码")
                }
                return decision
            }
            is WirelessEndReason.ReconnectFailed -> {
                if (reason.needsPairing) {
                    val decision = authCounter.onFailure(reason.detail, nowMillis, retryable = false)
                    logDecision(decision)
                    log("手机要求重新配对，停止自动回连并提示重新扫码")
                    return decision
                }
                val dialDecision = dialCounter.onFailure(reason.detail, nowMillis, retryable = true)
                logDecision(dialDecision)
                if (automatic) {
                    val autoDecision = autoReconnectCounter.onFailure(reason.detail, nowMillis, retryable = true)
                    logDecision(autoDecision)
                    return if (dialDecision is RetryCounter.Decision.Exhausted) dialDecision else autoDecision
                }
                return dialDecision
            }
            is WirelessEndReason.Failed -> when (reason.step) {
                WirelessStep.WIFI_NETWORK -> {
                    val decision = hotspotCounter.onFailure(reason.detail, nowMillis, retryable = true)
                    logDecision(decision)
                    if (automatic) {
                        logDecision(autoReconnectCounter.onFailure("热点开启失败：${reason.detail}", nowMillis, retryable = true))
                    }
                    return decision
                }
                WirelessStep.AUTH -> {
                    val decision = authCounter.onFailure(reason.detail, nowMillis, retryable = true)
                    logDecision(decision)
                    if (decision is RetryCounter.Decision.Exhausted) {
                        log("认证阶段连续失败达到上限，停止自动回连并提示重新扫码")
                    }
                    return decision
                }
                else -> if (automatic) {
                    val decision = autoReconnectCounter.onFailure("${reason.step.label}：${reason.detail}", nowMillis, retryable = true)
                    logDecision(decision)
                    return decision
                }
            }
            else -> if (automatic) {
                val decision = autoReconnectCounter.onFailure(reason.toString(), nowMillis, retryable = true)
                logDecision(decision)
                return decision
            }
        }
        return null
    }

    private fun logDecision(decision: RetryCounter.Decision) {
        when (decision) {
            is RetryCounter.Decision.Retry -> log(decision.describe())
            is RetryCounter.Decision.Exhausted -> log(decision.describe())
        }
    }

    companion object {
        const val DEFAULT_AUTH_MAX_RETRIES = 2
        const val DEFAULT_HOTSPOT_MAX_RETRIES = 2
        const val DEFAULT_DIAL_MAX_RETRIES = 2
        const val DEFAULT_AUTO_RECONNECT_MAX_RETRIES = 3
    }
}
