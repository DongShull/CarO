package io.github.gcbond.openhc.ui

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import io.github.gcbond.openhc.host.CarOHostLocator
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.settings.AppSettings

/**
 * 车机桌面图标随昼夜主题自动切换器：
 * - 通过清单中指向 [MainActivity] 的 `.LauncherLight` / `.LauncherDark` 两个 `<activity-alias>` 实现；
 * - 严格采用「先启用目标别名、再停用旧别名」顺序并携带 `DONT_KILL_APP`，杜绝任一瞬间桌面无图标；
 * - 仅在退回桌面（`onStop` 且未在投屏中）或开机广播时应用变更，避免部分车机桌面在应用前台切换别名时误杀界面。
 */
object LauncherIconController {
    private const val TAG = "OpenHC-Icon"
    private const val ALIAS_LIGHT = ".LauncherLight"
    private const val ALIAS_DARK = ".LauncherDark"

    fun syncForTheme(context: Context, isDark: Boolean) {
        val app = context.applicationContext ?: context
        val settings = AppSettings(app)
        val wantDark = settings.dynamicLauncherIcon && isDark
        applyAlias(app, wantDark)
    }

    private fun applyAlias(context: Context, wantDark: Boolean) {
        val pm = context.packageManager
        val basePkg = CarOHostLocator.hostOrNull(context)?.mainActivityClass?.name?.substringBeforeLast('.')
            ?: "io.github.gcbond.openhc"
        val lightComp = ComponentName(context.packageName, basePkg + ALIAS_LIGHT)
        val darkComp = ComponentName(context.packageName, basePkg + ALIAS_DARK)

        val enableTarget = if (wantDark) darkComp else lightComp
        val disableTarget = if (wantDark) lightComp else darkComp

        val enableState = runCatching { pm.getComponentEnabledSetting(enableTarget) }.getOrNull() ?: return
        val disableState = runCatching { pm.getComponentEnabledSetting(disableTarget) }.getOrNull() ?: return

        val alreadyEnabled = enableState == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
            (!wantDark && enableState == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
        val alreadyDisabled = disableState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
            (!wantDark && disableState == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)

        if (alreadyEnabled && alreadyDisabled) return

        runCatching {
            // 先启用新图标别名，再禁用旧图标别名，确保系统桌面任何时刻都至少存在一个入口图标。
            if (!alreadyEnabled) {
                pm.setComponentEnabledSetting(
                    enableTarget,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }
            if (!alreadyDisabled) {
                pm.setComponentEnabledSetting(
                    disableTarget,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }
            Log.i(TAG, "桌面图标已切换为：${if (wantDark) "深色夜行图标" else "浅色标准图标"}")
        }.onFailure { e ->
            Log.w(TAG, "切换桌面图标失败（车机桌面可能不支持动态别名，已忽略）：${e.message}")
        }
    }
}
