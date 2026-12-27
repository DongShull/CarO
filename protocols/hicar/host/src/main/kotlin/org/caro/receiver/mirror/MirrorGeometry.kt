// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.mirror

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import org.caro.receiver.connection.DeviceInfo
import org.caro.receiver.connection.DisplayArea
import java.lang.ref.WeakReference

/** 连接时声明放大后的完整视频区域，小窗沿用同一画布。 */
internal fun mirrorVideoArea(context: Context, fullScreen: Boolean): MirrorBounds =
    MirrorGeometry(context).available(if (fullScreen) MirrorBars.FULL else MirrorBars.HIDE_STATUS, expanded = true)

/** 连接和布局都从主屏的悬浮窗口取尺寸。只复用上下文，每次重新读取系统栏和屏幕边界。 */
internal class MirrorGeometry(app: Context) {
    val context = overlayContext(app)
    val manager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density
    private val small = MirrorDecor(density)
    private val large = MirrorDecor(density, expanded = true)

    fun decor(expanded: Boolean) = if (expanded) large else small

    fun available(bars: MirrorBars = MirrorBars.VISIBLE, expanded: Boolean = false): MirrorBounds {
        val decor = decor(expanded)
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = manager.currentWindowMetrics
            val types = when (bars) {
                MirrorBars.VISIBLE -> WindowInsets.Type.systemBars()
                MirrorBars.HIDE_STATUS -> WindowInsets.Type.navigationBars() or WindowInsets.Type.captionBar()
                MirrorBars.FULL -> WindowInsets.Type.captionBar()
            }
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(types or WindowInsets.Type.displayCutout())
            return decor.videoArea(
                metrics.bounds.width(), metrics.bounds.height(),
                insets.left, insets.top, insets.right, insets.bottom,
            )
        }
        // 旧系统的应用显示尺寸已扣除导航栏，FLAG_LAYOUT_IN_SCREEN 的原点仍在状态栏后面。
        val metrics = context.resources.displayMetrics
        val real = if (bars == MirrorBars.FULL) DeviceInfo.screen(context) else null
        return decor.videoArea(
            real?.width ?: metrics.widthPixels, real?.height ?: metrics.heightPixels,
            top = if (bars == MirrorBars.VISIBLE) DisplayArea.statusBarHeight(context) else DisplayArea.measuredCutoutTop,
        )
    }

    private companion object {
        private var cached = WeakReference<Context>(null)

        @Synchronized
        fun overlayContext(app: Context): Context {
            if (Build.VERSION.SDK_INT < 30) return app
            cached.get()?.let { return it }
            val displays = app.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val display = displays.getDisplay(Display.DEFAULT_DISPLAY) ?: return app
            // Android 11 上先绑定显示器，再创建与 addView 类型相同的窗口上下文。
            val window = app.applicationContext.createDisplayContext(display)
                .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            cached = WeakReference(window)
            return window
        }
    }
}
