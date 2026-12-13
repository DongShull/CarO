package io.github.dongshull.caro.ui

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import io.github.dongshull.caro.MainActivity
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.startup.RootLogoStatus

/** 开机或退回桌面时同步入口别名，先打开新别名，再关闭旧别名。 */
internal object LauncherIconController {
    private const val DEFAULT_ALIAS = ".LauncherLight"
    private val aliases = listOf(DEFAULT_ALIAS, ".LauncherDark", ".LauncherLightRoot", ".LauncherDarkRoot")
    private var pendingTheme: Boolean? = null

    @Synchronized
    fun syncForTheme(context: Context, isDark: Boolean) {
        val root = RootLogoStatus.detected.value
        if (root == null) {
            pendingTheme = isDark
            return
        }
        pendingTheme = null
        val app = context.applicationContext ?: context
        val dark = AppSettings(app).dynamicLauncherIcon && isDark
        val themeAlias = if (dark) ".LauncherDark" else DEFAULT_ALIAS
        val target = if (root) themeAlias + "Root" else themeAlias
        val pm = app.packageManager
        val basePkg = MainActivity::class.java.name.substringBeforeLast('.')

        fun setEnabled(alias: String, enabled: Boolean) {
            val component = ComponentName(app.packageName, basePkg + alias)
            val current = pm.getComponentEnabledSetting(component)
            val currentEnabled = current == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                (current == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && alias == DEFAULT_ALIAS)
            if (currentEnabled == enabled) return
            pm.setComponentEnabledSetting(
                component,
                if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }

        runCatching {
            setEnabled(target, true)
            aliases.filter { it != target }.forEach { setEnabled(it, false) }
        }.onFailure { e ->
            Log.w("CarO-Icon", "同步桌面图标失败：${e.message}")
        }
    }

    @Synchronized
    fun onRootChecked(context: Context) {
        pendingTheme?.let { syncForTheme(context, it) }
    }
}
