// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.mirror

import android.graphics.Rect
import android.os.Build
import android.view.ViewTreeObserver
import android.view.Window
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.caro.receiver.projection.SystemBars
import java.lang.ref.WeakReference

/** 悬浮窗不拿焦点。只在自己的主窗口处于前台时申请沉浸，实际位置以系统返回的可见性为准。 */
internal object MirrorSystemBars : ViewTreeObserver.OnGlobalLayoutListener, ViewTreeObserver.OnWindowFocusChangeListener {
    private val visibleFrame = Rect()
    private var host = WeakReference<Window>(null)
    // 悬浮窗由 MirrorHost 管理，系统栏监听只负责通知，不延长窗口及其解码器的生命周期。
    private var ownerRef = WeakReference<MirrorWindow>(null)
    private val owner get() = ownerRef.get()
    private var requested = MirrorBars.VISIBLE
    private var applied = MirrorBars.VISIBLE

    fun attach(window: Window) {
        if (host.get() === window) return
        host.get()?.let(::detach)
        host = WeakReference(window)
        if (owner != null) start(window)
    }

    fun detach(window: Window) {
        if (host.get() !== window) return
        host.clear()
        if (owner != null) {
            stop(window)
            update(MirrorBars.VISIBLE)
        }
    }

    fun sync(source: MirrorWindow, mode: MirrorBars): MirrorBars {
        if (mode == MirrorBars.VISIBLE) {
            if (owner === source) {
                ownerRef.clear()
                host.get()?.let(::stop)
                requested = MirrorBars.VISIBLE
                applied = MirrorBars.VISIBLE
            }
            return MirrorBars.VISIBLE
        }
        if (owner !== source || requested != mode) {
            if (owner != null) host.get()?.let(::stop)
            ownerRef = WeakReference(source)
            requested = mode
            applied = MirrorBars.VISIBLE
            host.get()?.let(::start)
        }
        return applied
    }

    private fun start(window: Window) {
        val decor = window.decorView
        decor.viewTreeObserver.addOnGlobalLayoutListener(this)
        decor.viewTreeObserver.addOnWindowFocusChangeListener(this)
        if (decor.hasWindowFocus()) onWindowFocusChanged(true)
    }

    private fun stop(window: Window) {
        val decor = window.decorView
        decor.viewTreeObserver.removeOnGlobalLayoutListener(this)
        decor.viewTreeObserver.removeOnWindowFocusChangeListener(this)
        SystemBars.show(window, decor)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        val window = host.get() ?: return
        if (owner == null) return
        if (!hasFocus) return update(MirrorBars.VISIBLE)
        SystemBars.hide(window, window.decorView, fullScreen = requested == MirrorBars.FULL)
        window.decorView.post { onGlobalLayout() }
    }

    override fun onGlobalLayout() {
        val decor = host.get()?.decorView ?: return
        if (owner == null || !decor.hasWindowFocus()) return
        // 安卓 10 及以下全屏时布局会保留稳定插入量，isVisible 由它推算，可能在两栏隐藏后仍返回 true。
        // 主窗口可见矩形会随系统栏实际收放，不能用只与部分屏幕相交的悬浮窗来量。
        if (Build.VERSION.SDK_INT < 30 && requested == MirrorBars.FULL) {
            decor.getWindowVisibleDisplayFrame(visibleFrame)
            val bounds = MirrorBounds(visibleFrame.left, visibleFrame.top, visibleFrame.width(), visibleFrame.height())
            update(requested.confirmedFromFrame(bounds, decor.width, decor.height))
            return
        }
        val insets = ViewCompat.getRootWindowInsets(decor) ?: return
        update(
            requested.confirmed(
                statusVisible = insets.isVisible(WindowInsetsCompat.Type.statusBars()),
                navigationVisible = insets.isVisible(WindowInsetsCompat.Type.navigationBars()),
            ),
        )
    }

    private fun update(next: MirrorBars) {
        if (applied == next) return
        applied = next
        owner?.onSystemBarsChanged()
    }
}
