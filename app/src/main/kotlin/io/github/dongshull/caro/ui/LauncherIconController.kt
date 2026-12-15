package io.github.dongshull.caro.ui

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import io.github.dongshull.caro.MainActivity
import io.github.dongshull.caro.platform.log.Log

/** The package manager retains the selected alias across reboots and updates. */
internal object LauncherIconController {
    enum class Icon(val alias: String, val label: String) {
        LIGHT("LauncherLight", "炫彩蓝"),
        DARK("LauncherDark", "深邃蓝"),
        LIGHT_ROOT("LauncherLightRoot", "炫彩蓝 Root"),
        DARK_ROOT("LauncherDarkRoot", "深邃蓝 Root"),
    }

    private fun Icon.component(context: Context) =
        ComponentName(context.packageName, MainActivity::class.java.name.substringBeforeLast('.') + "." + alias)

    private fun Icon.enabled(context: Context) = when (context.packageManager.getComponentEnabledSetting(component(context))) {
        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> this == Icon.LIGHT
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
        else -> false
    }

    fun selected(context: Context) = Icon.entries.firstOrNull { it.enabled(context) } ?: Icon.LIGHT

    @Synchronized
    fun select(context: Context, target: Icon): Boolean = runCatching {
        fun set(icon: Icon, enabled: Boolean) {
            if (icon.enabled(context) == enabled) return
            context.packageManager.setComponentEnabledSetting(
                icon.component(context),
                if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
        set(target, true)
        check(target.enabled(context))
        Icon.entries.filter { it != target }.forEach { set(it, false) }
        check(Icon.entries.single { it.enabled(context) } == target)
        Log.i("CarO-Icon", "手动选择桌面图标 $target")
    }.onFailure { Log.w("CarO-Icon", "切换失败 $target ${it.javaClass.name}") }.isSuccess
}
