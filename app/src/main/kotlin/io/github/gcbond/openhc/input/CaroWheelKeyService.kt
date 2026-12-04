package io.github.gcbond.openhc.input

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import io.github.gcbond.openhc.platform.log.Log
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
        Log.i(TAG, "全局方向盘按键无障碍服务已连接（HiCar / CarPlay 通用）")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        _connected.value = false
        Log.i(TAG, "全局方向盘按键无障碍服务已断开")
        return super.onUnbind(intent)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        return MediaKeys.onAccessibilityKey(event)
    }

    companion object {
        private const val TAG = "OpenHC-WheelKeySvc"
        private val _connected = MutableStateFlow(false)

        /** 服务当前是否处于系统已绑定运行态（供设置页实时展示徽章）。 */
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        /** 返回符合 `enabled_accessibility_services` 格式的完整组件名。 */
        fun componentName(context: Context): String =
            ComponentName(context.packageName, CaroWheelKeyService::class.java.name).flattenToString()
    }
}
