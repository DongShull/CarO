package io.github.dongshull.caro.ui

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import io.github.dongshull.caro.MainActivity
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.AppSettings

/**
 * 车机桌面图标随昼夜主题自动切换器：
 * - 通过清单中指向 [MainActivity] 的浅色、深色及对应 Root 桌面别名实现；
 * - 严格采用「先启用目标别名、再停用旧别名」顺序并携带 `DONT_KILL_APP`，杜绝任一瞬间桌面无图标；
 * - 仅在退回桌面（`onStop` 且未在投屏中）或开机广播时应用变更，避免部分车机桌面在应用前台切换别名时误杀界面。
 */
internal object LauncherIconController {
    private const val TAG = "CarO-Icon"
    @Synchronized
    fun syncForTheme(context: Context, isDark: Boolean) {
        val app = context.applicationContext ?: context
        val wantDark = AppSettings(app).dynamicLauncherIcon && isDark
        val pm = app.packageManager
        val basePkg = MainActivity::class.java.name.substringBeforeLast('.')
        val aliases = listOf(".LauncherLight", ".LauncherDark", ".LauncherRootLight", ".LauncherRootDark")
            .map { ComponentName(app.packageName, basePkg + it) }

        runCatching {
            fun enabled(index: Int): Boolean = when (pm.getComponentEnabledSetting(aliases[index])) {
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> index == 0
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                else -> false
            }

            val root = io.github.dongshull.caro.root.RootAccess.available.value
                ?: (enabled(2) || enabled(3))
            val target = (if (root) 2 else 0) + (if (wantDark) 1 else 0)
            if (!enabled(target)) {
                pm.setComponentEnabledSetting(
                    aliases[target], PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP,
                )
            }
            for (index in aliases.indices) {
                if (index != target && enabled(index)) {
                    pm.setComponentEnabledSetting(
                        aliases[index], PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP,
                    )
                }
            }
        }.onFailure { e ->
            Log.w(TAG, "切换桌面图标失败：${e.message}")
        }
    }
}
