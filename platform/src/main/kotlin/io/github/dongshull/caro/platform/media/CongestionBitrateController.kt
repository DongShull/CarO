package io.github.dongshull.caro.platform.media

/** 连续拥塞时降低发送负载，持续恢复后回到协商档位。 */
class CongestionBitrateController(
    fullBitrateBps: Int = DEFAULT_FULL_BITRATE_BPS,
    private val stepDownCooldownMs: Long = DEFAULT_STEP_DOWN_COOLDOWN_MS,
    private val restoreHoldMs: Long = DEFAULT_RESTORE_HOLD_MS,
) {
    /** 满画质目标码率（bit/s）。 */
    var fullBitrateBps: Int = fullBitrateBps.coerceIn(MIN_FLOOR_BPS, MAX_BITRATE_BPS)
        private set

    /** 允许降到的最低码率（满码率的 40%，且不低于 2 Mbps，保证文字清晰可读）。 */
    val floorBitrateBps: Int get() = maxOf(MIN_FLOOR_BPS, ((this.fullBitrateBps.toLong() * 40L) / 100L).toInt())

    /** 当前生效的目标码率（bit/s）。 */
    var currentBitrateBps: Int = this.fullBitrateBps
        private set

    private var lastChangeAtMs: Long = Long.MIN_VALUE / 2
    private var healthySinceMs: Long = -1L
    private var consecutiveLowInput: Int = 0
    private var consecutiveHighDrop: Int = 0
    private var consecutivePressure = 0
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
     * @param wirelessSignalWeak 投屏对应的 Wi-Fi 网络信号较弱。
     * @param suspended 解码因没有视图而主动暂停。
     */
    fun onStats(
        inputFps: Float,
        waitingForInput: Int,
        maxArrivalJitterMs: Float,
        panoramaActive: Boolean,
        nowMillis: Long,
        droppedInWindow: Int = 0,
        decodedFps: Float = 0f,
        tierParams: io.github.dongshull.caro.platform.device.DeviceTierParams = io.github.dongshull.caro.platform.device.ActiveDeviceTier.effectiveParams(),
        suspended: Boolean = false,
        waitingForKeyFrame: Boolean = false,
        wirelessSignalWeak: Boolean = false,
    ): Decision {
        if (suspended || waitingForKeyFrame || inputFps <= 0f || maxArrivalJitterMs < 0f) {
            healthySinceMs = -1L
            consecutiveLowInput = 0
            consecutiveHighDrop = 0
            consecutivePressure = 0
            return Decision(null)
        }
        val lowInputThreshold = if (panoramaActive) 12f else 1f
        consecutiveLowInput = if (inputFps < lowInputThreshold) {
            (consecutiveLowInput + 1).coerceAtMost(LOW_INPUT_WINDOWS)
        } else {
            0
        }
        // 丢帧率判定（沿用首帧/静止画面保护：仅在有持续视频帧输入 >=3fps 且总帧数>=4 时才计算丢帧率）。
        val windowTotal = droppedInWindow + decodedFps.toInt().coerceAtLeast(0)
        val dropRate = if (inputFps >= 3.0f && droppedInWindow > 0 && windowTotal >= 4) {
            droppedInWindow.toFloat() / windowTotal.toFloat()
        } else {
            0f
        }
        if (dropRate >= tierParams.dropRateDowngradeThreshold) {
            consecutiveHighDrop++
        } else {
            consecutiveHighDrop = 0
        }
        val sustainedDropPressure = consecutiveHighDrop >= tierParams.dropRateSustainSeconds

        val sustainedLowInput = consecutiveLowInput >= LOW_INPUT_WINDOWS
        val pressure = wirelessSignalWeak || waitingForInput >= 4 || maxArrivalJitterMs >= 150f ||
            (panoramaActive && (waitingForInput >= 2 || maxArrivalJitterMs >= 80f))
        consecutivePressure = if (pressure) minOf(consecutivePressure + 1, 2) else 0
        val congested = sustainedLowInput || consecutivePressure >= 2 || sustainedDropPressure
        if (pressure) healthySinceMs = -1L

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
            val highDropWindows = consecutiveHighDrop
            consecutiveHighDrop = 0
            consecutivePressure = 0
            val cause = when {
                panoramaActive -> "AVM 全景并发高负载"
                sustainedDropPressure -> "解码连续 ${highDropWindows}s 丢帧率过高（${"%.0f".format(java.util.Locale.ROOT, dropRate * 100f)}%）"
                wirelessSignalWeak -> "投屏 Wi-Fi 信号较弱"
                else -> "视频链路拥塞/抖动"
            }
            return Decision(
                targetBitrateBps = next,
                restored = false,
                reason = "$cause（输入 ${"%.1f".format(java.util.Locale.ROOT, inputFps)} fps，待送 $waitingForInput，最大抖动 ${"%.0f".format(java.util.Locale.ROOT, maxArrivalJitterMs)} ms），温和降码率至 ${next / 1000} kbps",
            )
        }

        // 未拥塞：如果之前降过码率，且全景已退出、输入帧率健康无积压，尽快恢复满码率。
        if (currentBitrateBps < fullBitrateBps && !pressure && !panoramaActive && inputFps >= 5.0f && waitingForInput == 0) {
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

    fun updateFullBitrate(bitrateBps: Int) {
        val next = bitrateBps.coerceIn(MIN_FLOOR_BPS, MAX_BITRATE_BPS)
        val scaled = (currentBitrateBps.toLong() * next / fullBitrateBps).toInt()
        fullBitrateBps = next
        currentBitrateBps = scaled.coerceIn(floorBitrateBps, fullBitrateBps)
    }

    /** 首次降码率同步降帧率，深度降档再收紧分辨率。 */
    val fpsCap: Int? get() = 30.takeIf { currentBitrateBps < fullBitrateBps }
    val reduceResolution: Boolean get() = currentBitrateBps.toLong() * 100 <= fullBitrateBps.toLong() * 65 &&
        currentBitrateBps < fullBitrateBps

    /** 会话重置时恢复满码率状态。 */
    fun reset() {
        currentBitrateBps = fullBitrateBps
        lastChangeAtMs = Long.MIN_VALUE / 2
        healthySinceMs = -1L
        consecutiveLowInput = 0
        consecutiveHighDrop = 0
        consecutivePressure = 0
        reducedByPanorama = false
    }

    companion object {
        private const val LOW_INPUT_WINDOWS = 2

        /** 未显式声明清晰度时按 9 Mbps 作为满码率基准（与手机默认目标码率一致）。 */
        const val DEFAULT_FULL_BITRATE_BPS = 9_000_000
        const val MIN_FLOOR_BPS = 2_000_000
        const val MAX_BITRATE_BPS = 20_000_000
        const val DEFAULT_STEP_DOWN_COOLDOWN_MS = 5_000L
        const val DEFAULT_RESTORE_HOLD_MS = 20_000L
    }
}
