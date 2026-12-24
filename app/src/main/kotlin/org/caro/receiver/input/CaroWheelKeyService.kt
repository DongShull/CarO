package org.caro.receiver.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import org.caro.receiver.platform.log.Log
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
        lastConnectedAtWallMs = System.currentTimeMillis()
        Log.i(TAG, "全局方向盘按键无障碍服务已连接并绑定（HiCar / CarPlay 通用）")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        _connected.value = false
        lastUnboundAtWallMs = System.currentTimeMillis()
        Log.i(TAG, "全局方向盘按键无障碍服务已解绑")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        _connected.value = false
        lastUnboundAtWallMs = System.currentTimeMillis()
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

    companion object {
        private const val TAG = "CarO-WheelKeySvc"

        private val _connected = MutableStateFlow(false)

        /** 服务当前是否处于系统已绑定运行态（以实际 Bound 为准，Enabled 不代表 Bound）。 */
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        /** 当前进程内无障碍服务是否真实处于 Bound 运行态的同步读取入口。 */
        val isConnected: Boolean get() = _connected.value

        /** 最近一次真绑定（onServiceConnected）的墙钟时间，供无障碍自愈对账日志；从未绑过为 null。 */
        var lastConnectedAtWallMs: Long? = null
            private set

        /** 最近一次解绑/销毁的墙钟时间，供无障碍自愈对账日志；从未绑过为 null。 */
        var lastUnboundAtWallMs: Long? = null
            private set

        /** 返回符合 `enabled_accessibility_services` 格式的完整组件名。 */
        fun componentName(context: Context): String =
            ComponentName(context.packageName, CaroWheelKeyService::class.java.name).flattenToString()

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
         * 无障碍开关页面跳转候选列表（按实车验证优先级排序）：
         * 1. 当前车型契约给的专用入口（例如比亚迪专用 Action / 组件）；
         * 2. 标准 Android：`android.settings.ACCESSIBILITY_SETTINGS`。
         * 车型相关的入口数据全由车型适配提供，通用底座不内置任何车型常量。
         */
        fun accessibilitySettingsIntents(context: Context): List<Intent> {
            val vehicleEntries = org.caro.receiver.vehicle.VehicleBridge.accessibilityEntries(context).map { entry ->
                Intent().apply {
                    entry.action?.let { setAction(it) }
                    val pkg = entry.componentPackage
                    val cls = entry.componentClass
                    if (pkg != null && cls != null) setComponent(ComponentName(pkg, cls))
                    entry.dataUri?.let { setData(android.net.Uri.parse(it)) }
                }
            }
            return vehicleEntries + Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        }

        /** 按优先级尝试拉起无障碍开关页面，成功返回 true，全部不可解析返回 false。 */
        fun openAccessibilitySettings(context: Context): Boolean {
            for (intent in accessibilitySettingsIntents(context)) {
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
            Log.w(TAG, "无法拉起系统无障碍开关页（比亚迪专用入口与标准入口均不可解析）")
            return false
        }
    }
}
