package io.github.dongshull.caro.input

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.log.UsbRequestWindow

/** DiPlay UsbAutoConfirmService identifies the system USB dialog by window, app and device.
 * CarO additionally requires an outstanding in-process request and never changes USB defaults. */
class UsbApprovalService : AccessibilityService() {
    private var window = -1

    override fun onInterrupt() { window = -1 }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!UsbRequestWindow.active()) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            window = if (event.className?.toString() in setOf(
                    "com.android.systemui.usb.UsbPermissionActivity",
                    "com.android.systemui.usb.UsbConfirmActivity", "android.app.Dialog",
                )) event.windowId else -1
        }
        if (window < 0 || event.windowId != window) return
        runCatching {
            val root = rootInActiveWindow ?: return
            if (root.windowId != window || root.packageName?.toString() !in setOf("android", "com.android.systemui")) return
            if (root.findAccessibilityNodeInfosByText("调试").isNotEmpty() || root.findAccessibilityNodeInfosByText("debugging").isNotEmpty()) return
            val label = applicationInfo.loadLabel(packageManager).toString()
            val app = Regex("(?<![a-zA-Z0-9_])${Regex.escape(label)}(?![a-zA-Z0-9_])")
            val messages = root.findAccessibilityNodeInfosByViewId("android:id/message")
            if (messages.none {
                    val text = it.text?.toString().orEmpty()
                    if (Regex("debug|调试|ADB|RSA", RegexOption.IGNORE_CASE).containsMatchIn(text)) return@none false
                    app.containsMatchIn(text) && Regex("USB|iPhone|iPad", RegexOption.IGNORE_CASE).containsMatchIn(text) &&
                        Regex("访问|access", RegexOption.IGNORE_CASE).containsMatchIn(text)
                }) {
                Log.i("CarO-USB", "未匹配本应用 USB 提示，保留手动确认")
                return
            }
            val button = root.findAccessibilityNodeInfosByViewId("android:id/button1").singleOrNull() ?: return
            if (!button.isEnabled || !button.isClickable || !UsbRequestWindow.active()) return
            UsbRequestWindow.end()
            window = -1
            Log.i("CarO-USB", "本次 USB 授权确认点击=${button.performAction(AccessibilityNodeInfo.ACTION_CLICK)}，等待系统回执")
        }.onFailure { Log.w("CarO-USB", "自动确认异常 ${it.javaClass.name}，请手动确认") }
    }
}
