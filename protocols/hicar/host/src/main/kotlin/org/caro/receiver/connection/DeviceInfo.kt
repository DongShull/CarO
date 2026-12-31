package org.caro.receiver.connection

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import org.caro.receiver.platform.media.DisplayRefreshRate

/** 从系统读车机的蓝牙地址属性和屏幕参数。 */
object DeviceInfo {

    /** 各调用入口共用同一份探测和进程缓存。可能涉及文件或本机 ADB，须在后台调用。 */
    fun systemBluetoothAddress(context: Context): String? = HostBluetoothAddress.read(context)

    /**
     * 同 [systemBluetoothAddress]，但全部活路拿不到地址时允许向车机屏幕弹一次本机 ADB 授权框
     * （车主点「允许」后特权通道立即给出真实地址）。只在车主主动开始的无线连接路径使用，开车后台绝不调用。
     */
    fun systemBluetoothAddressUserAction(context: Context): String? =
        HostBluetoothAddress.read(context, mayAskLocalAdb = true)

    /** 各调用入口共用同一份 WiFi MAC 多路探测与进程缓存。可能涉及文件或本机 ADB，须在后台调用。 */
    fun systemWifiMac(context: Context): String? = HostWifiMac.read(context)

    /** 默认屏幕（车机主屏）的实际像素、DPI 和按刷新率算出的帧率。 */
    fun screen(context: Context): ScreenSpec {
        val display = (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        val size = Point()
        if (display != null) {
            // getRealSize/getRealMetrics 在安卓 12 被标为过时（新接口要界面 Context），但仍然返回整块屏幕的实际像素，
            // 应用 Context 上也能用。
            @Suppress("DEPRECATION")
            display.getRealSize(size)
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
        }
        if (size.x <= 0 || size.y <= 0) {
            val fallback = context.resources.displayMetrics
            size.set(fallback.widthPixels, fallback.heightPixels)
            metrics.densityDpi = fallback.densityDpi
        }
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else DisplayMetrics.DENSITY_DEFAULT
        return ScreenSpec(size.x, size.y, dpi, DisplayRefreshRate.declaredFps(context))
    }
}
