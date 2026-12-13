package io.github.dongshull.caro.input

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import io.github.dongshull.caro.platform.log.Log

/**
 * 车机整机重启后无障碍授权丢失的自动检测与防打扰策略（改进 4，纯 JVM 逻辑）：
 * - 比亚迪车机整机断电重启后，系统安全策略可能清除 `enabled_accessibility_services` 中 CarO 条目，
 *   或保留条目但处于 `ENABLED_NOT_BOUND` 假启用态，必须人工在无障碍页开关一次才能恢复方向盘按键；
 * - 用 `(wallMs - elapsedRealtimeMs) / 60_000L` 量化本次车机启动周期（开机时间桶），确保每次点火/重启周期
 *   最多自动弹出 1 次引导，手动关闭后本周期不再打扰。
 */
internal object AccessibilityRecoveryPolicy {
    /** 将当前开机时间量化到分钟级桶，容忍 NTP 对时小幅漂移（同一开机周期内保持稳定）。 */
    fun bootCycleId(nowWallMs: Long, elapsedRealtimeMs: Long): Long {
        val bootEpochMs = (nowWallMs - elapsedRealtimeMs).coerceAtLeast(0L)
        return bootEpochMs / (5L * 60_000L)
    }

    /**
     * 判断当前是否应触发「车机重启后重新激活方向盘按键」引导：
     * - 已真实绑定（[CaroWheelKeyService.BindState.BOUND]）绝不弹；
     * - 处于 `ENABLED_NOT_BOUND`（假启用）或「此前曾绑定过且现已 `DISABLED`（重启被系统清除）」且本开机周期未弹/未关时触发。
     */
    fun shouldPrompt(
        everBound: Boolean,
        bindState: CaroWheelKeyService.BindState,
        currentBootCycle: Long,
        lastPromptedBootCycle: Long,
        lastDismissedBootCycle: Long,
    ): Boolean {
        if (bindState == CaroWheelKeyService.BindState.BOUND) return false
        val lostAfterReboot = bindState == CaroWheelKeyService.BindState.ENABLED_NOT_BOUND ||
            (everBound && bindState == CaroWheelKeyService.BindState.DISABLED)
        if (!lostAfterReboot) return false
        if (lastPromptedBootCycle == currentBootCycle) return false
        if (lastDismissedBootCycle == currentBootCycle) return false
        return true
    }
}

/** 持久化无障碍历史绑定记录与本开机周期防打扰标记的轻量存储壳。 */
internal object AccessibilityRecoveryStore {
    private const val PREFS_NAME = "caro-a11y-recovery"
    private const val KEY_EVER_BOUND = "ever_bound"
    private const val KEY_LAST_PROMPTED_BOOT = "last_prompted_boot"
    private const val KEY_LAST_DISMISSED_BOOT = "last_dismissed_boot"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun currentBootCycle(context: Context): Long {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val bootCount = runCatching {
                Settings.Global.getInt(context.applicationContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
            }.onFailure { Log.w("AccessibilityGuide", "无法读取开机计数", it) }.getOrDefault(-1)
            if (bootCount >= 0) return bootCount.toLong()
        }
        return AccessibilityRecoveryPolicy.bootCycleId(System.currentTimeMillis(), SystemClock.elapsedRealtime())
    }

    fun markBound(context: Context) {
        prefs(context).edit().putBoolean(KEY_EVER_BOUND, true).apply()
    }

    fun shouldPromptThisBoot(context: Context, bindState: CaroWheelKeyService.BindState): Boolean {
        val p = prefs(context)
        val bootCycle = currentBootCycle(context)
        return AccessibilityRecoveryPolicy.shouldPrompt(
            everBound = p.getBoolean(KEY_EVER_BOUND, false),
            bindState = bindState,
            currentBootCycle = bootCycle,
            lastPromptedBootCycle = p.getLong(KEY_LAST_PROMPTED_BOOT, -1L),
            lastDismissedBootCycle = p.getLong(KEY_LAST_DISMISSED_BOOT, -1L),
        )
    }

    fun markPromptedThisBoot(context: Context) {
        prefs(context).edit().putLong(KEY_LAST_PROMPTED_BOOT, currentBootCycle(context)).apply()
    }

    fun markDismissedThisBoot(context: Context) {
        prefs(context).edit().putLong(KEY_LAST_DISMISSED_BOOT, currentBootCycle(context)).apply()
    }
}
