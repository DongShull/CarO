package io.github.dongshull.caro.adb

/**
 * 本机网络 ADB（127.0.0.1:5555）授权状态机与 7 天有效期保活策略（纯 JVM 逻辑，单元测试全覆盖）：
 * - 维护 [AdbAuthState] 状态流转（APPROVED / NOT_APPROVED / WAITING_APPROVAL / KEY_STALE / ADB_OFF）；
 * - 检测换包名/重装（安装指纹或签名指纹变化）后标记 [AdbAuthState.KEY_STALE]，主动触发重新配钥匙；
 * - 等待授权超时（默认 60 秒）时按防抖规则（单次会话最多重发 2 次、最小间隔 30 秒）决定是否重配钥匙并重发弹窗；
 * - 跟踪 7 天复核期保活心跳（每 24 小时发送轻量 `echo keepalive` 续期，第 6 天提前预告，连续 3 次心跳失败触发重配）。
 */
internal enum class AdbAuthState {
    UNKNOWN,
    APPROVED,
    NOT_APPROVED,
    WAITING_APPROVAL,
    KEY_STALE,
    ADB_OFF,
}

internal data class AdbAuthSnapshot(
    val state: AdbAuthState = AdbAuthState.UNKNOWN,
    val waitingRemainingSec: Int = 0,
    val rekeyAttemptsInSession: Int = 0,
    val maxRekeyAttempts: Int = AdbAuthStateMachine.MAX_REKEY_ATTEMPTS_PER_SESSION,
    val lastApprovedAtMs: Long = 0L,
    val firstApprovedAtMs: Long = 0L,
    val lastKeepaliveAtMs: Long = 0L,
    val lastKeepaliveOk: Boolean? = null,
    val consecutiveKeepaliveFailures: Int = 0,
    val expiryWarning: Boolean = false,
    val daysSinceFirstApproval: Int = 0,
    val keyFingerprint: String = "",
    val statusMessage: String = "",
) {
    val isWaiting: Boolean get() = state == AdbAuthState.WAITING_APPROVAL && waitingRemainingSec > 0
    val needsAttention: Boolean get() = state == AdbAuthState.WAITING_APPROVAL || state == AdbAuthState.KEY_STALE || expiryWarning
}

internal sealed class AdbRekeyDecision {
    data class RekeyAndRetry(val attempt: Int) : AdbRekeyDecision()
    data class Cooldown(val waitMs: Long) : AdbRekeyDecision()
    data object Exhausted : AdbRekeyDecision()
}

internal class AdbAuthStateMachine(
    initialFirstApprovedAtMs: Long = 0L,
    initialLastApprovedAtMs: Long = 0L,
    initialLastKeepaliveAtMs: Long = 0L,
    initialKeyFingerprint: String = "",
) {
    private var state: AdbAuthState = if (initialLastApprovedAtMs > 0L) AdbAuthState.UNKNOWN else AdbAuthState.UNKNOWN
    private var waitingRemainingSec: Int = 0
    private var rekeyAttemptsInSession: Int = 0
    private var lastRekeyAtMs: Long = 0L
    private var firstApprovedAtMs: Long = initialFirstApprovedAtMs
    private var lastApprovedAtMs: Long = initialLastApprovedAtMs
    private var lastKeepaliveAtMs: Long = initialLastKeepaliveAtMs
    private var lastKeepaliveOk: Boolean? = null
    private var consecutiveKeepaliveFailures: Int = 0
    private var keyFingerprint: String = initialKeyFingerprint
    private var statusMessage: String = ""

    /**
     * 校验当前应用安装指纹（包名 + 签名证书 SHA-256 + 首次安装时间）是否与钥匙生成时一致。
     * 若发生变化（如换包名、覆盖重装或签名变更），且曾存在旧钥匙指纹，则标记为 [AdbAuthState.KEY_STALE]。
     */
    fun evaluateInstallFingerprint(savedStamp: String?, currentStamp: String, nowMs: Long): Boolean {
        if (savedStamp.isNullOrBlank()) return false
        if (savedStamp == currentStamp) return false
        state = AdbAuthState.KEY_STALE
        waitingRemainingSec = 0
        statusMessage = "检测到重装或包名/签名变更，旧 ADB 钥匙已失效，需要重新配钥匙"
        return true
    }

    /** 开始一轮新的连接会话时重置单次会话内的自动重发计数。 */
    fun resetSessionRekeyBudget() {
        rekeyAttemptsInSession = 0
        lastRekeyAtMs = 0L
    }

    fun onWaitingStarted(remainingSec: Int = WAITING_TIMEOUT_SEC, message: String = "车机屏幕正在等待 ADB 授权确认") {
        state = AdbAuthState.WAITING_APPROVAL
        waitingRemainingSec = remainingSec.coerceAtLeast(0)
        statusMessage = message
    }

    fun onWaitingTick(remainingSec: Int) {
        if (state == AdbAuthState.WAITING_APPROVAL) {
            waitingRemainingSec = remainingSec.coerceAtLeast(0)
        }
    }

    /**
     * 授权状态变为 APPROVED。返回 `true` 表示这是从非授权态跃迁到已授权态（调用方应自动重试因未授权跳过的待执行操作并注入哨兵）。
     */
    fun onApproved(nowMs: Long, newKeyFingerprint: String? = null, message: String = "本机网络 ADB 已授权"): Boolean {
        val wasNotApproved = state != AdbAuthState.APPROVED
        state = AdbAuthState.APPROVED
        waitingRemainingSec = 0
        if (firstApprovedAtMs <= 0L) firstApprovedAtMs = nowMs
        lastApprovedAtMs = nowMs
        consecutiveKeepaliveFailures = 0
        if (!newKeyFingerprint.isNullOrBlank()) {
            if (keyFingerprint.isNotEmpty() && keyFingerprint != newKeyFingerprint) {
                firstApprovedAtMs = nowMs
            }
            keyFingerprint = newKeyFingerprint
        }
        statusMessage = message
        return wasNotApproved
    }

    fun onNotApproved(message: String = "本机网络 ADB 尚未授权，请在车机弹窗点「一律允许」") {
        state = AdbAuthState.NOT_APPROVED
        waitingRemainingSec = 0
        statusMessage = message
    }

    fun onAdbOff(message: String = "本机网络 ADB（127.0.0.1:5555）未开启") {
        state = AdbAuthState.ADB_OFF
        waitingRemainingSec = 0
        statusMessage = message
    }

    /** 判断当前是否允许触发一次「重配 RSA 钥匙并重新弹窗」（单次会话最多 2 次，防抖间隔 30 秒）。 */
    fun decideAutoRekey(nowMs: Long): AdbRekeyDecision {
        if (rekeyAttemptsInSession >= MAX_REKEY_ATTEMPTS_PER_SESSION) {
            return AdbRekeyDecision.Exhausted
        }
        if (lastRekeyAtMs > 0L) {
            val elapsed = nowMs - lastRekeyAtMs
            if (elapsed in 0 until REKEY_COOLDOWN_MS) {
                return AdbRekeyDecision.Cooldown(REKEY_COOLDOWN_MS - elapsed)
            }
        }
        rekeyAttemptsInSession++
        lastRekeyAtMs = nowMs
        return AdbRekeyDecision.RekeyAndRetry(rekeyAttemptsInSession)
    }

    /** 记录一次人工或自动重配新钥匙完成，清空旧授权时间戳。 */
    fun onKeyRegenerated(nowMs: Long, newKeyFingerprint: String) {
        keyFingerprint = newKeyFingerprint
        firstApprovedAtMs = 0L
        lastApprovedAtMs = 0L
        lastKeepaliveAtMs = 0L
        lastKeepaliveOk = null
        consecutiveKeepaliveFailures = 0
        state = AdbAuthState.NOT_APPROVED
        waitingRemainingSec = 0
        statusMessage = "已重新生成 ADB 钥匙，等待车机授权确认"
    }

    /** 判断当前是否到了执行 7 天保活心跳的时间（每 24 小时至少一次）。 */
    fun shouldRunKeepalive(nowMs: Long): Boolean {
        if (state == AdbAuthState.ADB_OFF || state == AdbAuthState.WAITING_APPROVAL) return false
        if (lastKeepaliveAtMs <= 0L) return true
        return (nowMs - lastKeepaliveAtMs) >= KEEPALIVE_INTERVAL_MS
    }

    /**
     * 记录一次保活心跳结果。返回 `true` 表示连续心跳失败已达到阈值（需要触发钥匙重配或重新授权提示）。
     */
    fun onKeepaliveResult(ok: Boolean, adbOff: Boolean, nowMs: Long): Boolean {
        lastKeepaliveAtMs = nowMs
        lastKeepaliveOk = ok
        if (ok) {
            consecutiveKeepaliveFailures = 0
            if (firstApprovedAtMs <= 0L) firstApprovedAtMs = nowMs
            lastApprovedAtMs = nowMs
            state = AdbAuthState.APPROVED
            statusMessage = "本机网络 ADB 已授权（保活心跳正常）"
            return false
        }
        if (adbOff) {
            state = AdbAuthState.ADB_OFF
            statusMessage = "本机网络 ADB 未开启，跳过保活心跳"
            return false
        }
        consecutiveKeepaliveFailures++
        state = AdbAuthState.NOT_APPROVED
        val shouldRekey = consecutiveKeepaliveFailures >= KEEPALIVE_FAILURE_THRESHOLD
        statusMessage = if (shouldRekey) {
            "ADB 保活心跳连续失败 ${consecutiveKeepaliveFailures} 次，钥匙可能已过期，建议重新授权"
        } else {
            "ADB 保活心跳未通过（第 ${consecutiveKeepaliveFailures} 次）"
        }
        return shouldRekey
    }

    fun snapshot(nowMs: Long): AdbAuthSnapshot {
        val daysSinceFirst = if (firstApprovedAtMs > 0L && nowMs >= firstApprovedAtMs) {
            ((nowMs - firstApprovedAtMs) / ONE_DAY_MS).toInt()
        } else {
            0
        }
        val expiryWarning = state == AdbAuthState.APPROVED &&
            firstApprovedAtMs > 0L &&
            (nowMs - firstApprovedAtMs) >= EXPIRY_WARNING_THRESHOLD_MS &&
            (lastKeepaliveAtMs <= 0L || (nowMs - lastKeepaliveAtMs) >= EXPIRY_WARNING_THRESHOLD_MS)
        return AdbAuthSnapshot(
            state = state,
            waitingRemainingSec = waitingRemainingSec,
            rekeyAttemptsInSession = rekeyAttemptsInSession,
            maxRekeyAttempts = MAX_REKEY_ATTEMPTS_PER_SESSION,
            lastApprovedAtMs = lastApprovedAtMs,
            firstApprovedAtMs = firstApprovedAtMs,
            lastKeepaliveAtMs = lastKeepaliveAtMs,
            lastKeepaliveOk = lastKeepaliveOk,
            consecutiveKeepaliveFailures = consecutiveKeepaliveFailures,
            expiryWarning = expiryWarning,
            daysSinceFirstApproval = daysSinceFirst,
            keyFingerprint = keyFingerprint,
            statusMessage = statusMessage,
        )
    }

    companion object {
        const val WAITING_TIMEOUT_SEC = 60
        const val MAX_REKEY_ATTEMPTS_PER_SESSION = 2
        const val REKEY_COOLDOWN_MS = 30_000L
        const val ONE_DAY_MS = 24L * 60 * 60 * 1000
        const val KEEPALIVE_INTERVAL_MS = ONE_DAY_MS
        const val AUTH_WINDOW_MS = 7L * ONE_DAY_MS
        const val EXPIRY_WARNING_THRESHOLD_MS = 6L * ONE_DAY_MS
        const val KEEPALIVE_FAILURE_THRESHOLD = 3
    }
}
