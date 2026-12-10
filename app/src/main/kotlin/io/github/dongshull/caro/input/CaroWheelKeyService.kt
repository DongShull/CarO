package io.github.dongshull.caro.input

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.startup.PermissionWatchdogPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 方向盘物理按键全局监听服务（HiCar + CarPlay 通用，可选开启）：
 * - 仅申请 `flagRequestFilterKeyEvents` 拦截硬件按键，**绝不读取任何屏幕窗口内容**；
 * - 解决部分车机（如比亚迪 DiLink）在系统层拦截方向盘特殊键（如 305/289/327/353）或后台投屏时窗口收不到按键的问题；
 * - 未开启时零影响，前台窗口 `MainActivity.dispatchKeyEvent` 与 `MediaKeySession` 仍作为免无障碍兜底照常工作。
 */
class CaroWheelKeyService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        _connected.value = true
        AccessibilityRecoveryStore.markBound(this)
        Log.i(TAG, "全局方向盘按键无障碍服务已连接并绑定（HiCar / CarPlay 通用）")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        _connected.value = false
        Log.i(TAG, "全局方向盘按键无障碍服务已解绑")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        _connected.value = false
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        return MediaKeys.onAccessibilityKey(event)
    }

    /** 区分「真正绑定」「系统列表假启用（更新后常见）」「未开启」三种真实状态。 */
    enum class BindState {
        /** 系统已完成 bindService，onServiceConnected 已回调，可正常拦截方向盘按键。 */
        BOUND,
        /** 系统 Enabled 列表存在本服务但尚未绑定（应用覆盖更新后常见「假启用」，需在系统设置页手动重开关）。 */
        ENABLED_NOT_BOUND,
        /** 系统未启用本无障碍服务。 */
        DISABLED,
    }

    /** 持 `WRITE_SECURE_SETTINGS` 静默写回无障碍启用列表的结果。 */
    enum class SelfWriteResult {
        NO_PERMISSION,
        ALREADY_BOUND,
        WRITTEN,
        FAILED,
    }

    companion object {
        private const val TAG = "CarO-WheelKeySvc"
        const val ACTION_BYD_ACCESSIBILITY = "android.intent.action.BYD_ACCESSIBILITY"
        private const val BYD_SETTINGS_PACKAGE = "com.byd.systemsettings"
        private const val BYD_ACCESSIBILITY_ACTIVITY = "com.byd.systemsettings.accessibility.AccessibilityMainActivity"

        private val settingsWriteLock = Any()
        private val _connected = MutableStateFlow(false)

        /** 服务当前是否处于系统已绑定运行态（以实际 Bound 为准，Enabled 不代表 Bound）。 */
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        /** 当前进程内无障碍服务是否真实处于 Bound 运行态的同步读取入口。 */
        val isConnected: Boolean get() = _connected.value

        fun requiresManualBinding(context: Context): Boolean =
            PermissionWatchdogPolicy.requiresManualAccessibilityBinding(
                isByd = io.github.dongshull.caro.update.AppUpdater.isBydHeadUnit(context) ||
                    io.github.dongshull.caro.byd.BydCallPopupController.isDeviceCandidate(context),
                listedEnabled = isListedEnabled(context),
            )

        /** 返回符合 `enabled_accessibility_services` 格式的完整组件名。 */
        fun componentName(context: Context): String =
            ComponentName(context.packageName, CaroWheelKeyService::class.java.name).flattenToString()

        /** 返回短格式组件名（兼容部分 ROM 写入形式）。 */
        fun shortComponentName(context: Context): String =
            ComponentName(context.packageName, CaroWheelKeyService::class.java.name).flattenToShortString()

        /**
         * 使用已授予的 `WRITE_SECURE_SETTINGS` 静默将本服务写回 `enabled_accessibility_services`（保留其他 App 条目不覆盖），
         * 并确保 `accessibility_enabled=1`，触发系统绑定本无障碍服务（0.3.51 改进 1 & 2）。
         */
        fun trySelfWriteEnabledList(context: Context, reason: String = "自动恢复"): SelfWriteResult = synchronized(settingsWriteLock) {
            val app = context.applicationContext
            if (_connected.value) return SelfWriteResult.ALREADY_BOUND
            if (requiresManualBinding(app)) return SelfWriteResult.FAILED
            val granted = ContextCompat.checkSelfPermission(
                app,
                Manifest.permission.WRITE_SECURE_SETTINGS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return SelfWriteResult.NO_PERMISSION
            try {
                val cr = app.contentResolver
                val existing = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                val full = componentName(app)
                val short = shortComponentName(app)
                val merged = PermissionWatchdogPolicy.mergeAccessibilityServices(existing, full, short)
                val wasEnabled = Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
                // 不改写其他服务，也不循环写入相同值。列表已开启而服务未绑定时由系统设置页重绑。
                if (existing == merged && wasEnabled) return SelfWriteResult.FAILED
                val okServices = existing == merged ||
                    Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, merged)
                val okMaster = okServices && (wasEnabled ||
                    Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1))
                if (okServices && okMaster && isListedEnabled(app)) {
                    Log.i(TAG, "无障碍列表自写成功（$reason）：已保留原有服务并写入 $full")
                    SelfWriteResult.WRITTEN
                } else {
                    Log.w(TAG, "无障碍列表自写返回 false（$reason）：okServices=$okServices okMaster=$okMaster")
                    SelfWriteResult.FAILED
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "无障碍列表自写被系统拒绝（$reason）：${e.message}")
                SelfWriteResult.FAILED
            } catch (t: Throwable) {
                Log.w(TAG, "无障碍列表自写异常（$reason）：${t.javaClass.simpleName}: ${t.message}")
                SelfWriteResult.FAILED
            }
        }

        /**
         * 综合本进程真实绑定标志与系统 `AccessibilityManager` 启用列表，判定当前绑定状态。
         * 仅当 [connected] 为 true 时才判定为 [BindState.BOUND]，避免应用更新后的「假启用」误判。
         */
        fun queryBindState(context: Context): BindState {
            if (_connected.value) return BindState.BOUND
            return if (isListedEnabled(context)) BindState.ENABLED_NOT_BOUND else BindState.DISABLED
        }

        /** 系统已启用列表里是否包含本服务（Enabled 状态，不等于真正 Bound）。 */
        fun isListedEnabled(context: Context): Boolean {
            val targetFull = componentName(context)
            val targetShort = ComponentName(context.packageName, CaroWheelKeyService::class.java.name).flattenToShortString()
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            if (am != null) {
                val listed = runCatching {
                    am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                }.getOrDefault(emptyList())
                if (listed.any { info ->
                        val id = info.id.orEmpty()
                        id.equals(targetFull, ignoreCase = true) ||
                            id.equals(targetShort, ignoreCase = true) ||
                            (info.resolveInfo?.serviceInfo?.let {
                                it.packageName == context.packageName && it.name == CaroWheelKeyService::class.java.name
                            } == true)
                    }
                ) {
                    return true
                }
            }
            val raw = runCatching {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            }.getOrNull().orEmpty()
            return raw.split(':').any { item ->
                val trimmed = item.trim()
                trimmed.equals(targetFull, ignoreCase = true) || trimmed.equals(targetShort, ignoreCase = true)
            }
        }

        /**
         * 无障碍开关页面跳转候选列表（0.3.52 改进 3 按设备能力分流）：
         * - 比亚迪车机：优先 `BYD_ACCESSIBILITY` 与 `com.byd.systemsettings`，最后回退标准入口；
         * - 非比亚迪设备：直接使用标准 `Settings.ACTION_ACCESSIBILITY_SETTINGS`，避免尝试无效的比亚迪专用入口。
         */
        fun accessibilitySettingsIntents(context: Context? = null): List<Intent> {
            val includeByd = context == null || io.github.dongshull.caro.update.AppUpdater.isBydHeadUnit(context) ||
                io.github.dongshull.caro.byd.BydCallPopupController.isDeviceCandidate(context)
            return buildList {
                if (includeByd) {
                    add(Intent(ACTION_BYD_ACCESSIBILITY).setPackage(BYD_SETTINGS_PACKAGE))
                    add(Intent().setComponent(ComponentName(BYD_SETTINGS_PACKAGE, BYD_ACCESSIBILITY_ACTIVITY)))
                }
                add(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                if (includeByd) add(Intent(ACTION_BYD_ACCESSIBILITY))
            }
        }

        /** 设备上是否存在可解析的无障碍设置页面入口（XGIMI 等精简固件可能彻底裁掉了无障碍页）。 */
        fun hasResolvableAccessibilitySettings(context: Context): Boolean {
            val pm = context.applicationContext.packageManager
            return accessibilitySettingsIntents(context).any { intent ->
                runCatching { pm.resolveActivity(intent, 0) != null }.getOrDefault(false)
            }
        }

        /** 按优先级尝试拉起无障碍开关页面，成功返回 true，全部不可解析返回 false（仅在非 BYD 时如实记标准入口不可解析）。 */
        fun openAccessibilitySettings(context: Context): Boolean {
            val candidates = accessibilitySettingsIntents(context)
            for (intent in candidates) {
                try {
                    val launch = Intent(intent).apply {
                        if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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
            val isByd = io.github.dongshull.caro.update.AppUpdater.isBydHeadUnit(context)
            Log.w(
                TAG,
                if (isByd) {
                    "无法拉起系统无障碍开关页（比亚迪专用入口与标准入口均不可解析）"
                } else {
                    "本设备未提供标准无障碍设置页面入口，已降级为手动文字指引"
                },
            )
            return false
        }
    }
}
