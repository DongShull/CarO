package io.github.dongshull.caro.root

import android.content.Context
import android.os.PowerManager
import java.util.concurrent.Executors

internal object RootBattery {
    const val OPTION = "battery_whitelist"
    private const val OWNED = "battery_whitelist_added"
    private val worker = Executors.newSingleThreadExecutor()

    fun hasPendingRestore(context: Context): Boolean =
        RootOptions.preferences(context).getBoolean(OWNED, false)

    fun reconcile(context: Context) {
        val app = context.applicationContext
        worker.execute { reconcileOnWorker(app) }
    }

    private fun reconcileOnWorker(app: Context) {
        if (RootAccess.available.value != true) return
        val packageName = app.packageName.takeIf { it.matches(Regex("[A-Za-z0-9_.]+")) } ?: return
        val power = app.getSystemService(PowerManager::class.java) ?: return
        val prefs = RootOptions.preferences(app)
        val owned = prefs.getBoolean(OWNED, false)
        val listed = runCatching { power.isIgnoringBatteryOptimizations(packageName) }.getOrNull() ?: return
        if (RootOptions.enabled(app, OPTION)) {
            if (!listed && prefs.edit().putBoolean(OWNED, true).commit()) {
                RootAccess.run("cmd deviceidle whitelist +$packageName")
                // 添加后读回验证；命令被 ROM 拒绝时回滚所有权标记，下次启动/拨开关会重试。
                if (runCatching { power.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false).not()) {
                    prefs.edit().remove(OWNED).apply()
                }
            }
        } else if (owned) {
            if (listed) RootAccess.run("cmd deviceidle whitelist -$packageName")
            if (runCatching { !power.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)) {
                prefs.edit().remove(OWNED).apply()
            }
        }
    }
}
