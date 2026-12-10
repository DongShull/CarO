package io.github.dongshull.caro.startup

/**
 * 全权限授权看门狗纯 JVM 策略与台账规则（0.3.51 改进 1 & 改进 2）：
 * - 第一层（App 内自检自愈）：`WRITE_SECURE_SETTINGS` 写回无障碍列表（保留其他应用条目）、静默 ADB 修复后台/悬浮/VPN/白名单；
 * - 第二层（ADB 哨兵代执行）：由 `AdbBluetoothSentinelPolicy` 在划掉进程拉活时同步补授 `pm grant WRITE_SECURE_SETTINGS` 与后台 appops；
 * - 第三层（安全边界内检测 + 自动弹窗）：运行时权限/悬浮窗被撤销或无障碍连续 3 次写回仍未绑定时，按冷却防抖触发系统授权弹窗或 BYD 无障碍页引导；
 * - 持久型权限（安装即授）：台账显式标记无需监控。
 */
internal object PermissionWatchdogPolicy {

    const val SWEEP_INTERVAL_MINUTES = 5L
    const val MAX_CONSECUTIVE_A11Y_WRITE_FAILURES = 3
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
        LedgerEntry("accessibility_service", "方向盘无障碍服务", WatchdogLayer.LAYER1_SELF_HEAL),
        LedgerEntry("write_secure_settings", "WRITE_SECURE_SETTINGS", WatchdogLayer.LAYER1_SELF_HEAL),
        LedgerEntry("byd_yield_consistency", "车机高德让路/恢复一致性", WatchdogLayer.LAYER1_SELF_HEAL),
        LedgerEntry("appops_background", "后台运行 appops", WatchdogLayer.LAYER1_SELF_HEAL),
        LedgerEntry("appops_write_settings", "WRITE_SETTINGS appops", WatchdogLayer.LAYER1_SELF_HEAL),
        LedgerEntry("appops_activate_vpn", "VPN 激活 appops", WatchdogLayer.LAYER1_SELF_HEAL),
        LedgerEntry("battery_whitelist", "电池优化白名单", WatchdogLayer.LAYER1_SELF_HEAL),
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

    private val SAFE_PKG_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

    /**
     * 将本应用无障碍组件安全并入 `enabled_accessibility_services` 列表：
     * - 严格保留其他全部已启用无障碍服务条目（不覆盖第三方 App，如智能守卫等）；
     * - 对本服务全名/短名去重后追加，保证幂等与规范格式。
     */
    fun mergeAccessibilityServices(
        existingRaw: String?,
        selfFullComponent: String,
        selfShortComponent: String = selfFullComponent,
    ): String {
        val cleanSelfFull = selfFullComponent.trim()
        val cleanSelfShort = selfShortComponent.trim()
        val kept = LinkedHashSet<String>()
        existingRaw.orEmpty()
            .split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { item ->
                if (!item.equals(cleanSelfFull, ignoreCase = true) &&
                    !item.equals(cleanSelfShort, ignoreCase = true)
                ) {
                    kept += item
                }
            }
        if (cleanSelfFull.isNotEmpty()) {
            kept += cleanSelfFull
        }
        return kept.joinToString(":")
    }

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

    /**
     * 构造第一层静默 ADB 批量自愈 shell 命令（单次 socket 往返，幂等且兼容旧版 `appops` 与新版 `cmd appops`）。
     * 包名做严格白名单字符校验，杜绝命令注入。
     */
    fun buildLayer1AdbHealCommand(
        packageName: String,
        grantWriteSecureSettings: Boolean,
        grantOverlayAppOp: Boolean = false,
    ): String {
        val pkg = packageName.trim()
        require(SAFE_PKG_REGEX.matches(pkg)) { "非法包名：$pkg" }
        val cmds = mutableListOf<String>()
        if (grantWriteSecureSettings) {
            cmds += "pm grant $pkg android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1 || true"
        }
        cmds += "(cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null || appops set $pkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true)"
        cmds += "(cmd appops set $pkg RUN_IN_BACKGROUND allow 2>/dev/null || appops set $pkg RUN_IN_BACKGROUND allow 2>/dev/null || true)"
        cmds += "(cmd appops set $pkg WRITE_SETTINGS allow 2>/dev/null || appops set $pkg WRITE_SETTINGS allow 2>/dev/null || true)"
        cmds += "(cmd appops set $pkg ACTIVATE_VPN allow 2>/dev/null || appops set $pkg ACTIVATE_VPN allow 2>/dev/null || true)"
        if (grantOverlayAppOp) {
            cmds += "(cmd appops set $pkg SYSTEM_ALERT_WINDOW allow 2>/dev/null || appops set $pkg SYSTEM_ALERT_WINDOW allow 2>/dev/null || true)"
        }
        cmds += "(cmd deviceidle whitelist +$pkg >/dev/null 2>&1 || dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1 || true)"
        cmds += "echo CARO_WATCHDOG_OK"
        return cmds.joinToString("; ")
    }

    /** 比亚迪须经系统界面绑定；其他固件已启用但未绑定时也不改写其开关。 */
    fun requiresManualAccessibilityBinding(isByd: Boolean, listedEnabled: Boolean): Boolean =
        isByd || listedEnabled

    /** 无障碍看门狗本点火周期状态（0.3.54 改进 2b：连续 3 次写回不绑定则停止循环写回，转为待人工确认）。 */
    enum class A11yWatchdogState {
        HEALTHY,
        RETRYING,
        AWAITING_MANUAL,
    }

    data class A11yEscalationDecision(
        val nextFailureCount: Int,
        val shouldEscalateToGuide: Boolean,
        val enterAwaitingManual: Boolean = shouldEscalateToGuide,
    )

    /** 评估无障碍自写后绑定状态：成功即清零计数；连续失败达 3 次升级为人工引导并在本点火周期停止继续写回刷屏。 */
    fun evaluateAccessibilityOutcome(
        previousFailureCount: Int,
        boundAfterWrite: Boolean,
    ): A11yEscalationDecision {
        if (boundAfterWrite) return A11yEscalationDecision(0, false, false)
        val next = previousFailureCount.coerceAtLeast(0) + 1
        val reached = next >= MAX_CONSECUTIVE_A11Y_WRITE_FAILURES
        return A11yEscalationDecision(
            nextFailureCount = next,
            shouldEscalateToGuide = reached,
            enterAwaitingManual = reached,
        )
    }

    /** 判定当前点火周期是否已进入「无障碍待人工确认」收敛态（同一点火周期不再循环写回；下次重启自动重置）。 */
    fun isAwaitingManualInCurrentBoot(
        pausedBootId: String?,
        currentBootId: String,
    ): Boolean = !pausedBootId.isNullOrBlank() && pausedBootId == currentBootId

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
