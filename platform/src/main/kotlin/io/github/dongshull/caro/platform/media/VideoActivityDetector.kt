package io.github.dongshull.caro.platform.media

/**
 * 投屏视频活跃度滞回判定（纯 JVM 逻辑）：
 * 用于驱动音频出口在「音画同步模式（上限 2000ms）」与「纯听歌深缓冲模式（上限 9000ms）」间自动平滑切换。
 *
 * - 连续 [STATIC_TICKS_TO_AUDIO_ONLY] 次统计（约 5 秒）输入帧率 ≤ [STATIC_FPS_MAX]（如纯听歌静态封面/歌词界面）
 *   或收到投屏暂停信号 → 切到纯听歌深缓冲模式；
 * - 连续 [ACTIVE_TICKS_TO_VIDEO_SYNC] 次统计（约 2 秒）输入帧率 ≥ [ACTIVE_FPS_MIN]（如播放视频、地图高速拖动）
 *   → 切回音画同步模式；
 * - 带滞回防抖，避免车机导航偶尔刷新一帧导致缓冲模式频繁来回切换。
 */
class VideoActivityDetector(initialActive: Boolean = true) {
    var active: Boolean = initialActive
        private set

    private var lowStreak = 0
    private var highStreak = 0

    /** 收到一次周期视频统计（通常每 1 秒一次）；发生模式切换时返回新状态，未变化返回 null。 */
    fun onStats(inputFps: Float): Boolean? {
        if (inputFps >= ACTIVE_FPS_MIN) {
            highStreak++
            lowStreak = 0
            if (!active && highStreak >= ACTIVE_TICKS_TO_VIDEO_SYNC) {
                active = true
                return true
            }
        } else if (inputFps <= STATIC_FPS_MAX) {
            lowStreak++
            highStreak = 0
            if (active && lowStreak >= STATIC_TICKS_TO_AUDIO_ONLY) {
                active = false
                return false
            }
        } else {
            // 滞回区间 (3, 12) fps：保持现状并重置双边计数，防抖动。
            lowStreak = 0
            highStreak = 0
        }
        return null
    }

    /** 投屏画面暂停/退后台时立即进入纯听歌深缓冲模式；发生切换返回 false，否则 null。 */
    fun onPaused(): Boolean? {
        lowStreak = STATIC_TICKS_TO_AUDIO_ONLY
        highStreak = 0
        if (!active) return null
        active = false
        return false
    }

    companion object {
        const val STATIC_FPS_MAX = 3f
        const val ACTIVE_FPS_MIN = 12f
        const val STATIC_TICKS_TO_AUDIO_ONLY = 5
        const val ACTIVE_TICKS_TO_VIDEO_SYNC = 2
    }
}
