package io.github.dongshull.caro.startup

/**
 * 蓝牙触发静默运行（免开机自启）与模式互斥的纯规则层，无 Android 依赖，便于单元测试覆盖。
 *
 * 规则闭环：
 * 1. 「蓝牙触发静默运行」与「开机自动打开 OpenHC」严格互斥：开启其一自动关闭另一项；
 * 2. 当用户主动打开 CarO 界面进入前台（[appInForeground] == true）时，静默模式自动让出给前台交互路径，绝不冲突；
 * 3. 当「只用数据线连接」开启时，蓝牙静默不生效；
 * 4. 触发静默运行前必须核验方向盘按键无障碍服务是否真实处于 Bound 状态，未绑定时明确拦截并提示，绝不静默失效。
 */
internal object BluetoothSilentPolicy {
    const val EXTRA_SILENT_SOURCE = "io.github.dongshull.caro.extra.SILENT_SOURCE"
    const val EXTRA_SILENT_AUTO_FULLSCREEN = "io.github.dongshull.caro.extra.SILENT_AUTO_FULLSCREEN"
    const val SOURCE_BLUETOOTH_SILENT = "bluetooth_silent"

    enum class TriggerDecision {
        /** 允许进入后台静默认证与拉起投屏链路。 */
        RUN_SILENT,

        /** 前置依赖未满足：无障碍服务未真实绑定（DISABLED 或假启用 ENABLED_NOT_BOUND）。 */
        BLOCKED_ACCESSIBILITY_UNBOUND,

        /** 已开启开机自启，静默模式互斥让出。 */
        INHIBITED_BY_BOOT_START,

        /** 应用已在前台运行（用户手动打开），静默模式让出给前台路径。 */
        INHIBITED_BY_FOREGROUND,

        /** 开关未开或处于只用数据线模式。 */
        DISABLED,
    }

    /** 蓝牙触发静默运行当前是否处于有效待命状态（不含无障碍绑定检测）。 */
    fun isEffective(
        silentEnabled: Boolean,
        bootStartEnabled: Boolean,
        appInForeground: Boolean,
        wiredOnly: Boolean,
    ): Boolean = silentEnabled && !bootStartEnabled && !appInForeground && !wiredOnly

    /** 收到手机经典蓝牙 ACL_CONNECTED 时，判定是否走蓝牙触发静默链路。 */
    fun evaluateTrigger(
        silentEnabled: Boolean,
        bootStartEnabled: Boolean,
        appInForeground: Boolean,
        wiredOnly: Boolean,
        accessibilityBound: Boolean,
    ): TriggerDecision = when {
        !silentEnabled || wiredOnly -> TriggerDecision.DISABLED
        bootStartEnabled -> TriggerDecision.INHIBITED_BY_BOOT_START
        appInForeground -> TriggerDecision.INHIBITED_BY_FOREGROUND
        !accessibilityBound -> TriggerDecision.BLOCKED_ACCESSIBILITY_UNBOUND
        else -> TriggerDecision.RUN_SILENT
    }
}
