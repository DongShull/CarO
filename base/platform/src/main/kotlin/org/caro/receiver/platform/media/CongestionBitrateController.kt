package org.caro.receiver.platform.media

/**
 * 拥塞时的**纯码率渐进自适应控制器**（纯 JVM 逻辑，不引用安卓类，方便单测）。
 *
 * 严格约束：
 * - **永不改变分辨率与帧率**，只输出新的目标码率（bit/s）；
 * - **默认保持满画质码率**，仅在实测发生断流/高抖动/积压时，
 *   按阶梯温和降码率（首降 30%，后续 20%，下限不低于满码率的 40% 且不低于 [MIN_FLOOR_BPS]）；
 * - **拥塞退出且流恢复健康后立刻恢复满码率**，避免持续糊画质。
 */
class CongestionBitrateController(
    fullBitrateBps: Int = DEFAULT_FULL_BITRATE_BPS,
    private val stepDownCooldownMs: Long = DEFAULT_STEP_DOWN_COOLDOWN_MS,
    private val restoreHoldMs: Long = DEFAULT_RESTORE_HOLD_MS,
    private val restoreCooldownMs: Long = DEFAULT_RESTORE_COOLDOWN_MS,
) {
    /** 满画质目标码率（bit/s）。 */
    val fullBitrateBps: Int = fullBitrateBps.coerceIn(MIN_FLOOR_BPS, MAX_BITRATE_BPS)

    /** 允许降到的最低码率（满码率的 40%，且不低于 2 Mbps，保证文字清晰可读）。 */
    val floorBitrateBps: Int = maxOf(MIN_FLOOR_BPS, ((this.fullBitrateBps.toLong() * 40L) / 100L).toInt())

    /** 当前生效的目标码率（bit/s）。 */
    var currentBitrateBps: Int = this.fullBitrateBps
        private set

    private var lastChangeAtMs: Long = Long.MIN_VALUE / 2
    private var lastRestoreAtMs: Long = Long.MIN_VALUE / 2
    private var healthySinceMs: Long = -1L
    private var startedAt: Long? = null
    private var graceUsed = false
    private var jitterWindows = 0

    /** 一次评估的结果。 */
    data class Decision(
        /** 需要通知手机切换的新目标码率；null 表示维持现状不发指令。 */
        val targetBitrateBps: Int?,
        /** 是否为恢复满码率。 */
        val restored: Boolean = false,
        /** 日志说明（仅在 [targetBitrateBps] 非空时有意义）。 */
        val reason: String = "",
    )

    /**
     * 每收到一条 [VideoStats]（约每秒一次）调用。
     *
     * @param inputFps 当前窗口视频输入帧率。
     * @param waitingForInput 解码器缓存里待送帧数（积压指标）。
     * @param maxArrivalJitterMs 本窗口最大到达抖动（ms，未知为 -1）。
     * @param nowMillis 当前单调时钟毫秒。
     */
    fun onStats(
        inputFps: Float,
        waitingForInput: Int,
        maxArrivalJitterMs: Float,
        nowMillis: Long,
        replaying: Boolean = false,
    ): Decision {
        val start = startedAt ?: nowMillis.also { startedAt = it }
        if (replaying || inputFps <= 0f) {
            healthySinceMs = -1L
            jitterWindows = 0
            return Decision(null, reason = if (replaying) "前台重放，跳过拥塞采样" else "无输入帧，跳过拥塞采样")
        }
        val still = inputFps in 0f..3f && waitingForInput == 0
        jitterWindows = if (!still && nowMillis - start >= 500 && maxArrivalJitterMs >= JITTER_THRESHOLD_MS) jitterWindows + 1 else 0
        val congested = (nowMillis - start >= 500 && waitingForInput >= 4) || jitterWindows >= JITTER_REQUIRED_WINDOWS

        if (congested) {
            healthySinceMs = -1L
            if (currentBitrateBps <= floorBitrateBps) {
                return Decision(null)
            }
            // 回滞后冷却：刚恢复过码率后一段时间内不再立刻降档，避免 20–40 秒一次的降档/恢复振荡。
            if (nowMillis - lastRestoreAtMs < restoreCooldownMs) {
                return Decision(null)
            }
            if (nowMillis - lastChangeAtMs < stepDownCooldownMs) {
                return Decision(null)
            }
            val next = maxOf(floorBitrateBps, ((currentBitrateBps.toLong() * (if (currentBitrateBps == fullBitrateBps) 70L else 80L)) / 100L).toInt())
            if (next >= currentBitrateBps) return Decision(null)
            currentBitrateBps = next
            lastChangeAtMs = nowMillis
            return Decision(
                targetBitrateBps = next,
                restored = false,
                reason = "视频链路拥塞/抖动（输入 ${"%.1f".format(java.util.Locale.ROOT, inputFps)} fps，待送 $waitingForInput，连续高抖动 ${jitterWindows} 窗，最大抖动 ${"%.0f".format(java.util.Locale.ROOT, maxArrivalJitterMs)} ms），温和降码率至 ${next / 1000} kbps（分辨率不变）",
            )
        }

        // 未拥塞：如果之前降过码率，且输入帧率健康无积压，尽快恢复满码率。
        if (currentBitrateBps < fullBitrateBps && inputFps >= 10f && maxArrivalJitterMs in 0f..150f && waitingForInput == 0) {
            graceUsed = false
            if (healthySinceMs < 0L) {
                healthySinceMs = nowMillis
            }
            if (nowMillis - healthySinceMs >= restoreHoldMs) {
                currentBitrateBps = (currentBitrateBps + fullBitrateBps / 4).coerceAtMost(fullBitrateBps)
                lastChangeAtMs = nowMillis
                lastRestoreAtMs = nowMillis
                jitterWindows = 0
                healthySinceMs = -1L
                return Decision(
                    targetBitrateBps = currentBitrateBps,
                    restored = true,
                    reason = "投屏流恢复稳定（输入 ${"%.1f".format(java.util.Locale.ROOT, inputFps)} fps），逐步恢复码率 ${currentBitrateBps / 1000} kbps",
                )
            }
        } else if (healthySinceMs >= 0 && inputFps >= 10f && maxArrivalJitterMs >= 0f && waitingForInput == 0 && !graceUsed) {
            graceUsed = true
        } else {
            healthySinceMs = -1L
        }
        return Decision(null)
    }

    /** 会话重置时恢复满码率状态。 */
    fun reset() {
        currentBitrateBps = fullBitrateBps
        lastChangeAtMs = Long.MIN_VALUE / 2
        lastRestoreAtMs = Long.MIN_VALUE / 2
        healthySinceMs = -1L
        startedAt = null
        jitterWindows = 0
    }

    companion object {
        /** 未显式声明清晰度时按 9 Mbps 作为满码率基准（与手机默认目标码率一致）。 */
        const val DEFAULT_FULL_BITRATE_BPS = 9_000_000
        const val MIN_FLOOR_BPS = 2_000_000
        const val MAX_BITRATE_BPS = 20_000_000
        const val DEFAULT_STEP_DOWN_COOLDOWN_MS = 1_000L
        const val DEFAULT_RESTORE_HOLD_MS = 2_000L
        const val DEFAULT_RESTORE_COOLDOWN_MS = 3_000L
        const val JITTER_THRESHOLD_MS = 200f
        const val JITTER_REQUIRED_WINDOWS = 2
    }
}
