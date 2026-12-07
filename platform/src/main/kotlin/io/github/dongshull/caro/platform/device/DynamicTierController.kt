package io.github.dongshull.caro.platform.device

/**
 * 运行时动态降档与滞回恢复控制器（0.3.50 第二层，纯 JVM 可单测）：
 * - 响应 `onTrimMemory` / `lowMemory` 内存压力信号，**快速降档**（立即丢动效、缩缓冲）；
 * - 内存压力消除后带严格滞回窗口（默认连续 [recoveryHoldMs] = 30 秒无新压力）才**逐级缓升**回档，
 *   贯彻「只降缓升」原则，彻底避免高/低档来回横跳造成的界面闪变与音频缓冲震荡；
 * - 绝不超过硬件基线档位 [hardwareTier]，也不触发投屏中途解码器重建。
 */
class DynamicTierController(
    hardwareTier: PerformanceTier = PerformanceTier.MID,
    private val recoveryHoldMs: Long = DEFAULT_RECOVERY_HOLD_MS,
) {
    @Volatile
    var hardwareTier: PerformanceTier = hardwareTier
        private set
    @Volatile
    var effectiveTier: PerformanceTier = hardwareTier
        private set
    @Volatile
    var memoryPressureTrimmed: Boolean = false
        private set

    private var lastPressureAtMs: Long = 0L
    private var healthySinceMs: Long = 0L

    data class Transition(
        val previousTier: PerformanceTier,
        val currentTier: PerformanceTier,
        val memoryPressureTrimmed: Boolean,
        val changed: Boolean,
        val reason: String,
    )

    /** 异步硬件画像采样完成后注入真实基线档位。 */
    @Synchronized
    fun updateHardwareTier(tier: PerformanceTier): Transition {
        val prev = effectiveTier
        hardwareTier = tier
        if (!memoryPressureTrimmed) {
            effectiveTier = tier
        } else if (effectiveTier.rank > tier.rank) {
            effectiveTier = tier
        }
        return Transition(
            previousTier = prev,
            currentTier = effectiveTier,
            memoryPressureTrimmed = memoryPressureTrimmed,
            changed = prev != effectiveTier,
            reason = "硬件基线档位更新为 ${tier.label}",
        )
    }

    /**
     * 处理 Android `ComponentCallbacks2.onTrimMemory(level)` 或 `MemoryInfo.lowMemory` 回调：
     * - `TRIM_MEMORY_RUNNING_CRITICAL (15)` / `TRIM_MEMORY_COMPLETE (80)` / `lowMemory=true`：立即直降到 [PerformanceTier.LOW]；
     * - `TRIM_MEMORY_RUNNING_LOW (10)` / `TRIM_MEMORY_MODERATE (60)`：立即下调 1 档；
     * - `TRIM_MEMORY_RUNNING_MODERATE (5)`：仅标记内存略紧，不急于降档。
     */
    @Synchronized
    fun onMemoryTrim(level: Int, nowMs: Long, lowMemory: Boolean = false): Transition {
        val prev = effectiveTier
        val prevTrimmed = memoryPressureTrimmed
        val severe = lowMemory || level >= TRIM_RUNNING_CRITICAL
        val moderate = !severe && level >= TRIM_RUNNING_LOW

        if (severe) {
            lastPressureAtMs = nowMs
            healthySinceMs = 0L
            memoryPressureTrimmed = true
            effectiveTier = PerformanceTier.LOW
            return Transition(
                previousTier = prev,
                currentTier = effectiveTier,
                memoryPressureTrimmed = true,
                changed = prev != effectiveTier || !prevTrimmed,
                reason = "严重内存压力（level=$level, lowMem=$lowMemory），立即降档至 LOW 并收缩缓冲/动效",
            )
        }
        if (moderate) {
            lastPressureAtMs = nowMs
            healthySinceMs = 0L
            memoryPressureTrimmed = true
            effectiveTier = effectiveTier.stepDown(1)
            return Transition(
                previousTier = prev,
                currentTier = effectiveTier,
                memoryPressureTrimmed = true,
                changed = prev != effectiveTier || !prevTrimmed,
                reason = "中度内存压力（level=$level），临时降档至 ${effectiveTier.label}",
            )
        }
        return Transition(
            previousTier = prev,
            currentTier = effectiveTier,
            memoryPressureTrimmed = memoryPressureTrimmed,
            changed = false,
            reason = "轻微内存通知（level=$level），维持当前档位 ${effectiveTier.label}",
        )
    }

    /**
     * 周期性或前台恢复时上报内存健康，满足滞回时长 [recoveryHoldMs] 后逐级回升 1 档（绝不瞬间跳升）。
     */
    @Synchronized
    fun onMemoryHealthy(nowMs: Long): Transition {
        val prev = effectiveTier
        val prevTrimmed = memoryPressureTrimmed
        if (effectiveTier == hardwareTier && !memoryPressureTrimmed) {
            healthySinceMs = 0L
            return Transition(prev, effectiveTier, false, false, "已处于硬件基线档位")
        }
        if (lastPressureAtMs > 0L && (nowMs - lastPressureAtMs) < recoveryHoldMs) {
            return Transition(prev, effectiveTier, memoryPressureTrimmed, false, "处于内存压力滞回冷却期")
        }
        if (healthySinceMs == 0L) {
            healthySinceMs = nowMs
            return Transition(prev, effectiveTier, memoryPressureTrimmed, false, "开始累计内存恢复观测窗口")
        }
        if ((nowMs - healthySinceMs) < recoveryHoldMs) {
            return Transition(prev, effectiveTier, memoryPressureTrimmed, false, "等待内存恢复稳定窗口")
        }
        // 逐级缓升 1 档，并重置观测窗口以便继续向上一级回档。
        val next = effectiveTier.stepUp(1, maxTier = hardwareTier)
        effectiveTier = next
        healthySinceMs = nowMs
        if (effectiveTier == hardwareTier) {
            memoryPressureTrimmed = false
            healthySinceMs = 0L
        }
        return Transition(
            previousTier = prev,
            currentTier = effectiveTier,
            memoryPressureTrimmed = memoryPressureTrimmed,
            changed = prev != effectiveTier || prevTrimmed != memoryPressureTrimmed,
            reason = "内存恢复稳定，缓升回档至 ${effectiveTier.label}",
        )
    }

    companion object {
        const val TRIM_RUNNING_MODERATE = 5
        const val TRIM_RUNNING_LOW = 10
        const val TRIM_RUNNING_CRITICAL = 15
        const val DEFAULT_RECOVERY_HOLD_MS = 30_000L
    }
}
