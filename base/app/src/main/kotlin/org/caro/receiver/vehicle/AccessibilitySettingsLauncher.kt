package org.caro.receiver.vehicle

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import org.caro.receiver.platform.log.Log

/**
 * 无障碍开关页面跳转（底座宿主侧）：车型契约给的专用入口优先，最后回退标准 Android 无障碍设置页。
 * 原 CaroWheelKeyService 里的车型/入口常量已全部迁到车型适配，这里只做中性 Intent 还原与拉起。
 */
internal object AccessibilitySettingsLauncher {
    private const val TAG = "CarO-WheelKeySvc"

    fun intents(context: Context): List<Intent> =
        VehicleBridge.accessibilityEntries(context).map { it.toIntent() } +
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    fun open(context: Context): Boolean {
        for (intent in intents(context)) {
            try {
                val launch = Intent(intent).apply {
                    if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(launch)
                Log.i(TAG, "已拉起系统无障碍开关页：action=${intent.action} component=${intent.component?.flattenToShortString()}")
                return true
            } catch (_: ActivityNotFoundException) {
                // 尝试下一个降级入口
            } catch (_: SecurityException) {
                // 尝试下一个降级入口
            }
        }
        Log.w(TAG, "无法拉起系统无障碍开关页（车型专用入口与标准入口均不可解析）")
        return false
    }
}
