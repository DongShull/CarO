package io.github.dongshull.caro.startup

/** 权限巡检策略与诊断台账。 */
internal object PermissionWatchdogPolicy {

    const val SWEEP_INTERVAL_MINUTES = 5L
    const val LAYER3_PROMPT_COOLDOWN_MS = 5 * 60_000L

    enum class WatchdogLayer(val label: String) {
        LAYER1_SELF_HEAL("第一层·静默自愈"),
        LAYER2_ADB_SENTINEL("第二层·ADB哨兵代执行"),
        LAYER3_USER_PROMPT("第三层·检测并自动弹窗"),
        PERSISTENT_NO_MONITOR("持久安装即授·无需监控"),
    }

    data class LedgerEntry(
        val key: String,
        val title: String,
        val layer: WatchdogLayer,
    )

    /** 完整权限分级台账（用于诊断摘要与看门狗职责划分）。 */
    val LEDGER: List<LedgerEntry> = listOf(
        LedgerEntry("accessibility_service", "方向盘无障碍服务", WatchdogLayer.LAYER3_USER_PROMPT),
        LedgerEntry("write_secure_settings", "WRITE_SECURE_SETTINGS", WatchdogLayer.LAYER3_USER_PROMPT),
        LedgerEntry("byd_yield_consistency", "车机高德让路/恢复一致性", WatchdogLayer.LAYER1_SELF_HEAL),
        LedgerEntry("appops_background", "后台运行 appops", WatchdogLayer.LAYER3_USER_PROMPT),
        LedgerEntry("appops_write_settings", "WRITE_SETTINGS appops", WatchdogLayer.LAYER3_USER_PROMPT),
        LedgerEntry("appops_activate_vpn", "VPN 激活 appops", WatchdogLayer.LAYER3_USER_PROMPT),
        LedgerEntry("battery_whitelist", "电池优化白名单", WatchdogLayer.LAYER3_USER_PROMPT),
        LedgerEntry("sentinel_wake_regrant", "划掉拉活+shell补授", WatchdogLayer.LAYER2_ADB_SENTINEL),
        LedgerEntry("runtime_location", "精确定位", WatchdogLayer.LAYER3_USER_PROMPT),
        LedgerEntry("runtime_microphone", "车机麦克风录音", WatchdogLayer.LAYER3_USER_PROMPT),
        LedgerEntry("runtime_notification", "系统通知（Android 13+）", WatchdogLayer.LAYER3_USER_PROMPT),
        LedgerEntry("overlay_window", "悬浮窗（后台弹出）", WatchdogLayer.LAYER3_USER_PROMPT),
        LedgerEntry(
            "persistent_install_time",
            "网络/Wi-Fi/唤醒锁/前台服务/音频/开机广播/旧蓝牙",
            WatchdogLayer.PERSISTENT_NO_MONITOR,
        ),
    )

    /** 检查原始 `enabled_accessibility_services` 列表是否已包含本组件。 */
    fun containsAccessibilityComponent(
        existingRaw: String?,
        selfFullComponent: String,
        selfShortComponent: String = selfFullComponent,
    ): Boolean {
        val cleanFull = selfFullComponent.trim()
        val cleanShort = selfShortComponent.trim()
        return existingRaw.orEmpty().split(':').any { raw ->
            val item = raw.trim()
            item.equals(cleanFull, ignoreCase = true) || item.equals(cleanShort, ignoreCase = true)
        }
    }

    /** 比亚迪须经系统界面绑定；其他固件已启用但未绑定时也不改写其开关。 */
    fun requiresManualAccessibilityBinding(isByd: Boolean, listedEnabled: Boolean): Boolean =
        isByd || listedEnabled

    /** 无障碍看门狗本点火周期状态（0.3.54 改进 2b：连续 3 次写回不绑定则停止循环写回，转为待人工确认）。 */
    enum class A11yWatchdogState {
        HEALTHY,
        AWAITING_MANUAL,
    }

    /** 评估第三层（运行时权限/悬浮窗）是否应弹出系统授权提示（尊重首次向导状态与防抖冷却窗口）。 */
    fun shouldEmitLayer3Prompt(
        wizardCompleted: Boolean,
        hasMissingLayer3Item: Boolean,
        lastPromptElapsedMs: Long,
        nowElapsedMs: Long,
        cooldownMs: Long = LAYER3_PROMPT_COOLDOWN_MS,
    ): Boolean {
        if (!wizardCompleted || !hasMissingLayer3Item) return false
        if (lastPromptElapsedMs <= 0L) return true
        return nowElapsedMs - lastPromptElapsedMs >= cooldownMs
    }
}
