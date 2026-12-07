package io.github.dongshull.caro.platform.device

import java.util.Locale

/**
 * 真实投屏解码性能自校准器（0.3.53 改进 1，纯 JVM 可单测）：
 * 复用现网每秒 `VideoStats` 遥测（零额外解码器开销、绝不与倒车影像抢 OMX 实例、绝不中途重建解码器）：
 * - **60fps 能力实测确认**：连续 5 秒 1080p 级画面在 60fps 零丢帧稳定解码，或在 30fps 下平均解码延迟 ≤12.5ms、
 *   最大解码延迟 ≤22ms、零丢帧零积压（明确具备 60fps 16.6ms 预算余量）→ 产出 [DeviceProfilePolicy.RuntimeCalibration.VERIFIED_60FPS]；
 * - **60fps 真机过载保护**：在链路无明显网络抖动（到达抖动 ≤60ms）且非 AVM 全景激活时，60fps 输入下连续 10 秒解码丢帧率 ≥15%
 *   → 产出 [DeviceProfilePolicy.RuntimeCalibration.DEMOTED_30FPS]，后续会话保守回到 30fps，避免真老中配车机持续掉帧。
 */
class VideoPerformanceCalibrator(
    private val verifySustainSeconds: Int = DEFAULT_VERIFY_SUSTAIN_SECONDS,
    private val demoteSustainSeconds: Int = DEFAULT_DEMOTE_SUSTAIN_SECONDS,
) {
    data class Verdict(
        val calibration: DeviceProfilePolicy.RuntimeCalibration,
        val reason: String,
    )

    private var consecutiveHealthyFor60: Int = 0
    private var consecutiveOverloadAt60: Int = 0
    private var emittedCalibration: DeviceProfilePolicy.RuntimeCalibration? = null

    /**
     * 每收到一条 1 秒窗口解码统计调用。仅在首次达成结论或结论发生翻转时返回非空 [Verdict]。
     */
    fun onStats(
        width: Int,
        height: Int,
        inputFps: Float,
        decodedFps: Float,
        droppedInWindow: Int,
        avgDecodeLatencyMs: Float,
        maxDecodeLatencyMs: Float,
        waitingForInput: Int,
        maxArrivalJitterMs: Float,
        panoramaActive: Boolean,
    ): Verdict? {
        if (panoramaActive) {
            consecutiveHealthyFor60 = 0
            consecutiveOverloadAt60 = 0
            return null
        }
        val longSide = maxOf(width, height)
        if (longSide < MIN_LONG_SIDE_PX || inputFps < 20f) {
            // 低分辨率或静止画面不作为 1080p60 实测样本
            consecutiveHealthyFor60 = 0
            consecutiveOverloadAt60 = 0
            return null
        }

        // 1. 实测 60fps 达标路径：
        //    路径 A：当前已跑 60fps（输入>=48、解码>=48、0 丢帧、无积压）；
        //    路径 B：当前跑 30fps（输入>=24、解码>=24、0 丢帧、0 待送），且真实硬件解码延迟 <=12.5ms（远低于 16.6ms 60fps 帧间隔）。
        val clean60Active = inputFps >= 48f &&
            decodedFps >= 48f &&
            droppedInWindow == 0 &&
            waitingForInput <= 1
        val clean30With60Headroom = inputFps >= 24f &&
            decodedFps >= 24f &&
            droppedInWindow == 0 &&
            waitingForInput == 0 &&
            avgDecodeLatencyMs in 0.1f..MAX_AVG_DECODE_MS_FOR_60 &&
            (maxDecodeLatencyMs < 0f || maxDecodeLatencyMs <= MAX_PEAK_DECODE_MS_FOR_60)

        if (clean60Active || clean30With60Headroom) {
            consecutiveHealthyFor60++
            consecutiveOverloadAt60 = 0
            if (consecutiveHealthyFor60 >= verifySustainSeconds &&
                emittedCalibration != DeviceProfilePolicy.RuntimeCalibration.VERIFIED_60FPS
            ) {
                emittedCalibration = DeviceProfilePolicy.RuntimeCalibration.VERIFIED_60FPS
                val summary = if (clean60Active) {
                    String.format(
                        Locale.ROOT,
                        "投屏实测连续 %ds 满帧稳定（%dx%d，输入 %.1f / 解码 %.1f fps，丢 0）",
                        consecutiveHealthyFor60,
                        width,
                        height,
                        inputFps,
                        decodedFps,
                    )
                } else {
                    String.format(
                        Locale.ROOT,
                        "投屏实测连续 %ds 解码余量充沛（%dx%d，解码 %.1f fps，均延迟 %.1fms / 最大 %.1fms，丢 0）",
                        consecutiveHealthyFor60,
                        width,
                        height,
                        decodedFps,
                        avgDecodeLatencyMs,
                        maxDecodeLatencyMs,
                    )
                }
                return Verdict(DeviceProfilePolicy.RuntimeCalibration.VERIFIED_60FPS, summary)
            }
            return null
        }

        // 2. 实测 60fps 过载降级路径：仅在 60fps 流 + 网络抖动低（排除 Wi-Fi 丢包干扰）+ 解码持续高丢帧时触发。
        val windowTotal = droppedInWindow + decodedFps.toInt().coerceAtLeast(0)
        val dropRate = if (droppedInWindow > 0 && windowTotal >= 8) {
            droppedInWindow.toFloat() / windowTotal.toFloat()
        } else {
            0f
        }
        val cleanNetwork = maxArrivalJitterMs < 0f || maxArrivalJitterMs <= MAX_CLEAN_NETWORK_JITTER_MS
        val decodeOverloadedAt60 = inputFps >= 40f &&
            cleanNetwork &&
            (dropRate >= OVERLOAD_DROP_RATE_THRESHOLD || (avgDecodeLatencyMs >= OVERLOAD_DECODE_LATENCY_MS && waitingForInput >= 2))

        if (decodeOverloadedAt60) {
            consecutiveOverloadAt60++
            consecutiveHealthyFor60 = 0
            if (consecutiveOverloadAt60 >= demoteSustainSeconds &&
                emittedCalibration != DeviceProfilePolicy.RuntimeCalibration.DEMOTED_30FPS
            ) {
                emittedCalibration = DeviceProfilePolicy.RuntimeCalibration.DEMOTED_30FPS
                return Verdict(
                    DeviceProfilePolicy.RuntimeCalibration.DEMOTED_30FPS,
                    String.format(
                        Locale.ROOT,
                        "投屏实测 60fps 连续 %ds 解码过载（%dx%d，输入 %.1f / 解码 %.1f fps，丢帧率 %.0f%%，均延迟 %.1fms），后续会话自动保护上限 30fps",
                        consecutiveOverloadAt60,
                        width,
                        height,
                        inputFps,
                        decodedFps,
                        dropRate * 100f,
                        avgDecodeLatencyMs,
                    ),
                )
            }
        } else {
            consecutiveHealthyFor60 = 0
            consecutiveOverloadAt60 = 0
        }
        return null
    }

    fun reset() {
        consecutiveHealthyFor60 = 0
        consecutiveOverloadAt60 = 0
        emittedCalibration = null
    }

    companion object {
        const val DEFAULT_VERIFY_SUSTAIN_SECONDS = 5
        const val DEFAULT_DEMOTE_SUSTAIN_SECONDS = 10
        const val MIN_LONG_SIDE_PX = 900
        const val MAX_AVG_DECODE_MS_FOR_60 = 12.5f
        const val MAX_PEAK_DECODE_MS_FOR_60 = 22.0f
        const val MAX_CLEAN_NETWORK_JITTER_MS = 60.0f
        const val OVERLOAD_DROP_RATE_THRESHOLD = 0.15f
        const val OVERLOAD_DECODE_LATENCY_MS = 30.0f
    }
}
