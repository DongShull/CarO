package io.github.dongshull.caro.connection

/**
 * 手动停止抑制自动重连的纯 JVM 状态规则（0.3.54 改进 1）：
 * - 车主手动「停止」（首页/投屏页/通知栏/小组件/设置页）置位后，所有自动重连触发器一律跳过；
 * - 持久化跨熄火/断电，不因蓝牙断开重连、屏幕亮起、开机广播或蓝牙哨兵拉活而清除；
 * - **解除条件有且仅有两个**：
 *   1. 车主手动点「连接」/「恢复投屏」/ 设置页「恢复自动连接」；
 *   2. 车主手动重启 CarO App（新进程冷启动且非哨兵拉活/非开机广播/非自动弹屏）。
 */
internal object ManualStopPolicy {
    const val EXTRA_FROM_SENTINEL = "from_sentinel"
    const val EXTRA_CARO_SENTINEL_WAKE = "caro_sentinel_wake"
    const val EXTRA_WIDGET_CONNECT = "caro_widget_connect"

    enum class LaunchSource {
        /** 车主主动点击桌面图标冷启动 App。 */
        USER_COLD_START,
        /** 同一进程内再次回到前台或触发 onNewIntent（不算重启 App）。 */
        SAME_PROCESS_RESUME,
        /** ADB 蓝牙唤醒哨兵 `am start` 拉活 App（恢复活性但不清除抑制）。 */
        SENTINEL_WAKE,
        /** 开机自启广播自动拉起（跨点火周期不清除抑制）。 */
        BOOT_LAUNCH,
        /** 后台静默连接成功弹前台画面。 */
        SHOW_PROJECTION,
        /** USB 设备接入广播拉起。 */
        USB_ATTACH,
    }

    /** 兼容哨兵历史键 `caro_sentinel_wake` 与新标准键 `from_sentinel`。 */
    fun isSentinelIntent(caroSentinelWake: Boolean, fromSentinel: Boolean): Boolean =
        caroSentinelWake || fromSentinel

    /**
     * 判定本次 Activity 启动是否应当清除手动停止抑制标记：
     * 仅在「处于抑制态」且「进程已重启（非当前置位进程）」且「车主主动冷启动」时返回 true。
     */
    fun shouldClearOnLaunch(
        userStopped: Boolean,
        isNewProcess: Boolean,
        source: LaunchSource,
    ): Boolean = userStopped && isNewProcess && source == LaunchSource.USER_COLD_START
}
