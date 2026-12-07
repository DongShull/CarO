package io.github.dongshull.caro.platform.media

import kotlin.math.roundToInt

/**
 * 微信语音 / 通话四层动态双基线音量管理与双向渐进爬升纯 JVM 规则层（0.3.54 改进 5）：
 * - 严格作用域：仅覆盖 **媒体（音乐）↔ 通话（微信语音/电话）** 两路切换，**绝不触碰导航播报分路**；
 * - 层 1 等响度补偿：会话建立时若通话音量档明显偏低，做一次温和补偿至用户通话基线，不持续干预手动调节；
 * - 层 2 双基线设置与学习：音乐基线（默认 13）/ 通话基线（默认 24）按车机实际最大格数动态校准；
 * - 层 3 双向渐进爬升（严禁音量瞬跳）：
 *   - **来电/通话进入**：通话播放器前快后缓（ease-out）800ms~1.5s 渐亮爬升（默认 1000ms），音乐轻微压低让位；
 *   - **挂断回音乐**：先立即将流音量落到「音乐基线 − 3」（最低 0）杜绝 24→13 音爆，保持音频连续无静音断感，
 *     约 450ms 平滑爬升至音乐基线维持；爬升期间检测到用户按键立即中止并交还控制权。
 */
object CallVolumePolicy {
    const val DEFAULT_MUSIC_BASELINE = 13
    const val DEFAULT_CALL_BASELINE = 24
    const val HANGUP_LOW_START_DROP = 3
    const val CALL_ENTRY_RAMP_MS = 1_000L
    const val HANGUP_RAMP_MS = 450L
    const val STEP_INTERVAL_MS = 50L
    const val CALL_ENTRY_INITIAL_GAIN = 0.28f
    const val MEDIA_DUCK_GAIN = 0.25f
    const val HANGUP_INITIAL_GAIN = 0.72f
    const val INITIAL_COMPENSATION_GAP_THRESHOLD = 4

    /** 按车机该流实际最大格数钳位基线值（防止跨机型迁移越界）。 */
    fun clampBaseline(value: Int, streamMax: Int): Int {
        val safeMax = streamMax.coerceAtLeast(1)
        return value.coerceIn(0, safeMax)
    }

    /** 挂断瞬间的低起点音量：基线 − 3（不低于 0），从数学上杜绝回到音乐时的过冲音爆。 */
    fun hangupLowStartVolume(musicBaseline: Int, musicMax: Int): Int {
        val clamped = clampBaseline(musicBaseline, musicMax)
        return (clamped - HANGUP_LOW_START_DROP).coerceAtLeast(0)
    }

    /** 前快后缓（二次 ease-out）曲线：先快速到达清晰可听区间，再平滑逼近目标值。 */
    fun easeOutCurve(progress: Float): Float {
        val t = progress.coerceIn(0f, 1f)
        val inv = 1f - t
        return 1f - inv * inv
    }

    /** 来电/通话进入方向的播放器增益曲线（从 [CALL_ENTRY_INITIAL_GAIN] 前快后缓升至 1.0）。 */
    fun callEntryGain(progress: Float): Float =
        CALL_ENTRY_INITIAL_GAIN + (1f - CALL_ENTRY_INITIAL_GAIN) * easeOutCurve(progress)

    /** 挂断回音乐方向的播放器连续增益微升曲线（从 [HANGUP_INITIAL_GAIN] 升至 1.0，全程不断声）。 */
    fun hangupMediaGain(progress: Float): Float =
        HANGUP_INITIAL_GAIN + (1f - HANGUP_INITIAL_GAIN) * easeOutCurve(progress)

    /**
     * 生成从 [startVolume] 到 [targetVolume] 的单调平滑整数台阶（前快后缓分布，绝不越过目标值）：
     * - 挂断场景：如 `10 -> 13` 产出 `[11, 12, 13]`（配合低起点先落 10）；
     * - 来电场景：如 `13 -> 24` 产出前快后缓台阶（如 `16 -> 19 -> 21 -> 23 -> 24`）。
     */
    fun buildRampSteps(
        startVolume: Int,
        targetVolume: Int,
        stepCount: Int,
        maxVolume: Int,
    ): List<Int> {
        val safeMax = maxVolume.coerceAtLeast(1)
        val from = startVolume.coerceIn(0, safeMax)
        val to = targetVolume.coerceIn(0, safeMax)
        if (from == to) return emptyList()
        val count = stepCount.coerceAtLeast(1)
        val steps = ArrayList<Int>(count)
        for (i in 1..count) {
            val eased = easeOutCurve(i.toFloat() / count.toFloat())
            val raw = (from + (to - from) * eased).roundToInt()
            val bounded = if (to > from) raw.coerceIn(from, to) else raw.coerceIn(to, from)
            steps += bounded
        }
        if (steps.last() != to) {
            steps[steps.lastIndex] = to
        }
        return steps
    }

    /**
     * 层 1 一次性等响度补偿判定：
     * 仅在通话档明显低于用户通话基线（差值 ≥ 4 格，或占比比媒体档低 15% 以上）时返回目标补偿值；否则返回 null 不干预。
     */
    fun computeInitialCallCompensation(
        musicVolume: Int,
        musicMax: Int,
        callVolume: Int,
        callMax: Int,
        configuredCallBaseline: Int,
    ): Int? {
        if (callMax <= 0) return null
        val target = clampBaseline(configuredCallBaseline, callMax).coerceAtLeast(1)
        if (callVolume >= target) return null
        val gap = target - callVolume
        val ratioGap = if (musicMax > 0) {
            (musicVolume.toFloat() / musicMax.toFloat()) - (callVolume.toFloat() / callMax.toFloat())
        } else {
            0f
        }
        return if (gap >= INITIAL_COMPENSATION_GAP_THRESHOLD || ratioGap >= 0.15f) target else null
    }

    /** 爬升期间检测用户是否手动按了音量键（当前系统值与上次写入值不一致即立即交还控制权）。 */
    fun isManualIntervention(actualVolume: Int, lastWrittenVolume: Int): Boolean =
        actualVolume != lastWrittenVolume
}
