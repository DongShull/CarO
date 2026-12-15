package io.github.dongshull.caro.platform.media

/**
 * 拥塞 / 全景共存时的**纯码率渐进自适应控制器**（纯 JVM 逻辑，不引用安卓类，方便单测）。
 *
 * 严格约束：
 * - **永不改变分辨率与帧率**，只输出新的目标码率（bit/s）；
 * - **默认保持满画质码率**，仅在实测发生断流/高抖动/积压（或在 AVM 全景激活期间出现网络抖动）时，
 *   按阶梯温和降码率（每步降 20%，下限不低于满码率的 40% 且不低于 [MIN_FLOOR_BPS]）；
 * - **拥塞/全景退出且流恢复健康后立刻恢复满码率**，避免持续糊画质。
 */
class CongestionBitrateController(
    fullBitrateBps: Int = DEFAULT_FULL_BITRATE_BPS,
    private val stepDownCooldownMs: Long = DEFAULT_STEP_DOWN_COOLDOWN_MS,
    private val restoreHoldMs: Long = DEFAULT_RESTORE_HOLD_MS,
) {
    /** 满画质目标码率（bit/s）。 */
    val fullBitrateBps: Int = fullBitrateBps.coerceIn(MIN_FLOOR_BPS, MAX_BITRATE_BPS)

    /** 允许降到的最低码率（满码率的 40%，且不低于 2 Mbps，保证文字清晰可读）。 */
    val floorBitrateBps: Int = maxOf(MIN_FLOOR_BPS, ((this.fullBitrateBps.toLong() * 40L) / 100L).toInt())

    /** 当前生效的目标码率（bit/s）。 */
    var currentBitrateBps: Int = this.fullBitrateBps
        private set

    private var lastChangeAtMs: Long = Long.MIN_VALUE / 2
    private var healthySinceMs: Long = -1L
    private var startedAt: Long? = null
    private var jitterWindows = 0
    private var reducedByPanorama: Boolean = false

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
     * @param panoramaActive 车机 360 AVM 全景当前是否激活。
     * @param nowMillis 当前单调时钟毫秒。
     */
    fun onStats(
        inputFps: Float,
        waitingForInput: Int,
        maxArrivalJitterMs: Float,
        panoramaActive: Boolean,
        nowMillis: Long,
    ): Decision {
        val start = startedAt ?: nowMillis.also { startedAt = it }
        jitterWindows = if (nowMillis - start >= 2000 && maxArrivalJitterMs >= 150f) jitterWindows + 1 else 0
        val congested = waitingForInput >= 4 || jitterWindows >= 2

        if (congested) {
            healthySinceMs = -1L
            if (panoramaActive) reducedByPanorama = true
            if (currentBitrateBps <= floorBitrateBps) {
                return Decision(null)
            }
            if (nowMillis - lastChangeAtMs < stepDownCooldownMs) {
                return Decision(null)
            }
            val next = maxOf(floorBitrateBps, ((currentBitrateBps.toLong() * 80L) / 100L).toInt())
            if (next >= currentBitrateBps) return Decision(null)
            currentBitrateBps = next
            lastChangeAtMs = nowMillis
            val cause = if (panoramaActive) "AVM 全景并发高负载" else "视频链路拥塞/抖动"
            return Decision(
                targetBitrateBps = next,
                restored = false,
                reason = "$cause（输入 ${"%.1f".format(java.util.Locale.ROOT, inputFps)} fps，待送 $waitingForInput，连续高抖动 ${jitterWindows} 窗，最大抖动 ${"%.0f".format(java.util.Locale.ROOT, maxArrivalJitterMs)} ms），温和降码率至 ${next / 1000} kbps（分辨率不变）",
            )
        }

        // 未拥塞：如果之前降过码率，且全景已退出、输入帧率健康无积压，尽快恢复满码率。
        if (currentBitrateBps < fullBitrateBps && !panoramaActive && (inputFps >= 5f || inputFps < 1f) && maxArrivalJitterMs < 150f && waitingForInput == 0) {
            if (healthySinceMs < 0L) {
                healthySinceMs = nowMillis
            }
            if (nowMillis - healthySinceMs >= restoreHoldMs) {
                val fromPanorama = reducedByPanorama
                currentBitrateBps = fullBitrateBps
                lastChangeAtMs = nowMillis
                healthySinceMs = -1L
                reducedByPanorama = false
                val prefix = if (fromPanorama) "全景退出且投屏流稳定" else "投屏流恢复稳定"
                return Decision(
                    targetBitrateBps = fullBitrateBps,
                    restored = true,
                    reason = "$prefix（输入 ${"%.1f".format(java.util.Locale.ROOT, inputFps)} fps），立即恢复满码率 ${fullBitrateBps / 1000} kbps",
                )
            }
        } else {
            healthySinceMs = -1L
        }
        return Decision(null)
    }

    /** 会话重置时恢复满码率状态。 */
    fun reset() {
        currentBitrateBps = fullBitrateBps
        lastChangeAtMs = Long.MIN_VALUE / 2
        healthySinceMs = -1L
        startedAt = null
        jitterWindows = 0
        reducedByPanorama = false
    }

    companion object {
        /** 未显式声明清晰度时按 9 Mbps 作为满码率基准（与手机默认目标码率一致）。 */
        const val DEFAULT_FULL_BITRATE_BPS = 9_000_000
        const val MIN_FLOOR_BPS = 2_000_000
        const val MAX_BITRATE_BPS = 20_000_000
        const val DEFAULT_STEP_DOWN_COOLDOWN_MS = 2_000L
        const val DEFAULT_RESTORE_HOLD_MS = 1_000L
    }
}
