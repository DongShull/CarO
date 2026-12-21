package io.github.dongshull.caro.byd

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.dongshull.caro.MainActivity
import io.github.dongshull.caro.core.hisight.HiSightInput
import io.github.dongshull.caro.core.session.MirrorSize
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.media.VideoDecoder
import io.github.dongshull.caro.projection.ProjectionView
import io.github.dongshull.caro.startup.BootStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 镜像模式系统悬浮窗承载器（照原厂 PhoneCarWindow 思路）：
 * - 使用 [WindowManager] `TYPE_APPLICATION_OVERLAY` 承载小窗内容（复用 [ProjectionView] 60Hz 平滑触摸与 546 状态）；
 * - 退回车机桌面或切到其他应用时小窗悬浮保留、投屏流不断、小窗内手机画面照常可点；
 * - 支持顶部把手拖动、贴边吸附（默认贴左上）与 fling 惯性落位；点「全屏」唤起 [MainActivity] 回全屏投屏；
 * - 无悬浮窗权限时不假装成功，保持 [overlayActive] 为 false，由页内 [MirrorPanel] 兜底并提示去系统设置授权；
 * - 切经典/融合、断开连接或收到 546 stateCode=10 时立即收窗并解绑解码器，不留僵尸窗。
 */
internal class MirrorOverlayWindow(
    private val app: Context,
) {
    data class Binding(
        val wireless: Boolean,
        val presentation: MirrorPresentation,
        val decoder: VideoDecoder?,
        val videoWidth: Int,
        val videoHeight: Int,
        val touchResets: Int,
        val onInput: (HiSightInput) -> Unit,
        val onRequestFullscreen: (Int) -> Unit,
        val onRequestClose: () -> Unit,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val mutableOverlayActive = MutableStateFlow(false)
    val overlayActive: StateFlow<Boolean> = mutableOverlayActive.asStateFlow()

    private val mutablePermissionMissing = MutableStateFlow(false)
    val permissionMissing: StateFlow<Boolean> = mutablePermissionMissing.asStateFlow()

    private var rootView: FrameLayout? = null
    private var projectionView: ProjectionView? = null
    private var secureMaskView: TextView? = null
    private var menuBar: LinearLayout? = null
    private var fullscreenBtn: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var snapAnimator: ValueAnimator? = null

    private var currentBinding: Binding? = null
    private var lastAttemptId: Int = -1
    private var lastTouchResetKey: Int = 0
    private var lastPermissionLogged: Boolean? = null
    private var hasPlacedWindow: Boolean = false

    /** 任意线程调用：根据当前镜像状态与悬浮窗权限，决定建窗、更新或收窗。 */
    fun sync(binding: Binding?, reason: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            syncOnMain(binding, reason)
        } else {
            mainHandler.post { syncOnMain(binding, reason) }
        }
    }

    /** 切到经典/融合、断开连接或退出时强制收窗。 */
    fun dismiss(reason: String) {
        sync(null, reason)
    }

    private fun syncOnMain(binding: Binding?, reason: String) {
        val presentation = binding?.presentation
        val wantFloating = presentation != null && !presentation.fullscreen && !presentation.needsResolution
        if (!wantFloating) {
            mutablePermissionMissing.value = false
            val closeWhy = when {
                presentation == null -> reason
                presentation.fullscreen -> "切入全屏投屏($reason)"
                else -> "等待手填分辨率回退页内($reason)"
            }
            if (rootView != null) hideOnMain(closeWhy)
            currentBinding = null
            return
        }
        val granted = BootStart.canDrawOverlays(app)
        if (lastPermissionLogged != granted) {
            lastPermissionLogged = granted
            Log.i(TAG, "悬浮窗权限检测：granted=$granted（原因=$reason）")
        }
        if (!granted) {
            mutablePermissionMissing.value = true
            if (rootView != null) hideOnMain("悬浮窗权限丢失")
            if (currentBinding?.presentation?.attempt != presentation!!.attempt) {
                Log.w(TAG, "系统悬浮窗权限未授予，回退页内 MirrorPanel 承载（提示用户前往系统设置授权）")
            }
            currentBinding = binding
            return
        }
        mutablePermissionMissing.value = false
        val safeBinding = binding!!
        val safePresentation = presentation!!
        val isNewAttempt = lastAttemptId != safePresentation.attempt
        currentBinding = safeBinding
        if (rootView == null) {
            showOnMain(safeBinding, reason, resetPosition = isNewAttempt || !hasPlacedWindow)
        } else {
            updateOnMain(safeBinding, reason)
        }
        lastAttemptId = safePresentation.attempt
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOnMain(binding: Binding, reason: String, resetPosition: Boolean) {
        val p = binding.presentation
        val density = app.resources.displayMetrics.density
        val barPx = (TITLE_BAR_DP * density).roundToInt()
        val safeBounds = computeSafeBounds()
        val winW = p.display.width.coerceAtMost((safeBounds.right - safeBounds.left).coerceAtLeast(1))
        val winH = (p.display.height + barPx).coerceAtMost((safeBounds.bottom - safeBounds.top).coerceAtLeast(1))
        val (initX, initY) = if (resetPosition || layoutParams == null) {
            MirrorOverlayPhysics.initialPosition(safeBounds)
        } else {
            MirrorOverlayPhysics.clampPosition(layoutParams!!.x, layoutParams!!.y, winW, winH, safeBounds)
        }

        val container = FrameLayout(app).apply {
            setBackgroundColor(Color.BLACK)
        }

        val videoHost = ProjectionView(app).apply {
            immersive = false
            fullScreen = false
            mirrorSmallWindow = true
            unbufferedTouch = false
            onInput = { input -> currentBinding?.onInput?.invoke(input) }
        }
        val videoLp = FrameLayout.LayoutParams(winW, (winH - barPx).coerceAtLeast(1), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        container.addView(videoHost, videoLp)

        val mask = TextView(app).apply {
            text = "手机正在显示受保护内容"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            visibility = if (p.secure) View.VISIBLE else View.GONE
            setOnTouchListener { _, _ -> true }
        }
        container.addView(mask, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val bar = buildMenuBar(density, barPx)
        container.addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, barPx, Gravity.TOP))

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val lp = WindowManager.LayoutParams(
            winW,
            winH,
            initX,
            initY,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        try {
            windowManager.addView(container, lp)
        } catch (t: Throwable) {
            Log.e(TAG, "系统悬浮窗建窗失败（回退页内面板）：${t.javaClass.simpleName}: ${t.message}")
            mutablePermissionMissing.value = true
            mutableOverlayActive.value = false
            return
        }

        rootView = container
        projectionView = videoHost
        secureMaskView = mask
        menuBar = bar
        layoutParams = lp
        hasPlacedWindow = true
        lastTouchResetKey = binding.touchResets
        mutableOverlayActive.value = true

        videoHost.setVideoSize(binding.videoWidth, binding.videoHeight)
        videoHost.applyMirrorSurfaceSize(p.targetSurface, "overlay_create:$reason")
        if (!p.secure) videoHost.attachDecoder(binding.decoder)
        updateMenuState(p)

        Log.i(
            TAG,
            "悬浮窗建窗成功：原因=$reason 坐标=($initX,$initY) 尺寸=${winW}x${winH} " +
                "画面=${p.display} Surface=${p.targetSurface} 无线=${binding.wireless} attempt=${p.attempt}",
        )
    }

    private fun updateOnMain(binding: Binding, reason: String) {
        val p = binding.presentation
        val container = rootView ?: return
        val videoHost = projectionView ?: return
        val lp = layoutParams ?: return
        val density = app.resources.displayMetrics.density
        val barPx = (TITLE_BAR_DP * density).roundToInt()
        val safeBounds = computeSafeBounds()
        val newW = p.display.width.coerceAtMost((safeBounds.right - safeBounds.left).coerceAtLeast(1))
        val newH = (p.display.height + barPx).coerceAtMost((safeBounds.bottom - safeBounds.top).coerceAtLeast(1))

        if (lp.width != newW || lp.height != newH) {
            val (clampedX, clampedY) = MirrorOverlayPhysics.clampPosition(lp.x, lp.y, newW, newH, safeBounds)
            lp.width = newW
            lp.height = newH
            lp.x = clampedX
            lp.y = clampedY
            videoHost.layoutParams = FrameLayout.LayoutParams(
                newW,
                (newH - barPx).coerceAtLeast(1),
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            )
            runCatching { windowManager.updateViewLayout(container, lp) }
            Log.i(TAG, "悬浮窗尺寸更新：原因=$reason 坐标=(${lp.x},${lp.y}) 尺寸=${newW}x${newH} 画面=${p.display}")
        }

        secureMaskView?.visibility = if (p.secure) View.VISIBLE else View.GONE
        videoHost.setVideoSize(binding.videoWidth, binding.videoHeight)
        videoHost.applyMirrorSurfaceSize(p.targetSurface, "overlay_update:$reason")
        if (p.secure) {
            videoHost.attachDecoder(null)
        } else {
            videoHost.attachDecoder(binding.decoder)
        }
        if (binding.touchResets != lastTouchResetKey) {
            lastTouchResetKey = binding.touchResets
            videoHost.resetTouches()
        }
        updateMenuState(p)
    }

    private fun hideOnMain(reason: String) {
        snapAnimator?.cancel()
        snapAnimator = null
        val lp = layoutParams
        projectionView?.applyMirrorSurfaceSize(null, "overlay_hide:$reason")
        projectionView?.attachDecoder(null)
        projectionView?.onInput = null
        rootView?.let { view ->
            runCatching { windowManager.removeViewImmediate(view) }
                .onFailure { runCatching { windowManager.removeView(view) } }
        }
        rootView = null
        projectionView = null
        secureMaskView = null
        menuBar = null
        fullscreenBtn = null
        mutableOverlayActive.value = false
        Log.i(
            TAG,
            "悬浮窗收窗完成：原因=$reason 收窗前坐标=${lp?.let { "(${it.x},${it.y}) ${it.width}x${it.height}" } ?: "无"}",
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildMenuBar(density: Float, barPx: Int): LinearLayout {
        val bar = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(237, 32, 38, 49))
            setPadding((10 * density).roundToInt(), 0, (6 * density).roundToInt(), 0)
        }
        val dragHandle = TextView(app).apply {
            text = "⠿  镜像"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER_VERTICAL
        }
        attachDragTouch(dragHandle)
        bar.addView(dragHandle, LinearLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT, 1f))

        val fsBtn = TextView(app).apply {
            text = "全屏"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding((10 * density).roundToInt(), 0, (10 * density).roundToInt(), 0)
            setOnClickListener { requestReturnFullscreen("点击悬浮窗全屏按钮") }
        }
        fullscreenBtn = fsBtn
        bar.addView(fsBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, barPx))

        val closeBtn = TextView(app).apply {
            text = "关闭"
            setTextColor(Color.argb(220, 255, 130, 130))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding((8 * density).roundToInt(), 0, (8 * density).roundToInt(), 0)
            setOnClickListener {
                Log.i(TAG, "点击悬浮窗关闭按钮，收起镜像悬浮窗")
                val close = currentBinding?.onRequestClose
                hideOnMain("用户点击悬浮窗关闭")
                close?.invoke()
            }
        }
        bar.addView(closeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, barPx))
        return bar
    }

    private fun updateMenuState(p: MirrorPresentation) {
        val visible = !p.secure
        menuBar?.visibility = if (visible) View.VISIBLE else View.GONE
        fullscreenBtn?.apply {
            isEnabled = p.canToggle
            setTextColor(if (p.canToggle) Color.WHITE else Color.GRAY)
        }
    }

    private fun requestReturnFullscreen(source: String) {
        val binding = currentBinding ?: return
        if (!binding.presentation.canToggle) {
            Log.i(TAG, "回投屏全屏被拒（手机禁止切换全屏）：来源=$source")
            return
        }
        val attemptId = binding.presentation.attempt
        Log.i(TAG, "悬浮窗切回全屏投屏：来源=$source attempt=$attemptId 无线=${binding.wireless}")
        // 先收悬浮窗并释放解码器 Surface，再拉起 MainActivity 接管全屏投屏，防止双 Surface 抢占。
        hideOnMain("切回全屏投屏")
        runCatching {
            val intent = Intent(app, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                )
            }
            app.startActivity(intent)
        }.onFailure { Log.w(TAG, "拉起主界面回全屏投屏失败：${it.message}") }
        binding.onRequestFullscreen(attemptId)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragTouch(handle: View) {
        val touchSlop = ViewConfiguration.get(app).scaledTouchSlop
        var startRawX = 0f
        var startRawY = 0f
        var startWinX = 0
        var startWinY = 0
        var dragging = false
        var tracker: VelocityTracker? = null

        handle.setOnTouchListener { _, event ->
            val lp = layoutParams ?: return@setOnTouchListener false
            val view = rootView ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startWinX = lp.x
                    startWinY = lp.y
                    dragging = false
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(event)
                    val dx = event.rawX - startRawX
                    val dy = event.rawY - startRawY
                    if (!dragging && hypot(dx.toDouble(), dy.toDouble()) >= touchSlop) {
                        dragging = true
                    }
                    if (dragging) {
                        val safe = computeSafeBounds()
                        val (nx, ny) = MirrorOverlayPhysics.clampPosition(
                            startWinX + dx.roundToInt(),
                            startWinY + dy.roundToInt(),
                            lp.width,
                            lp.height,
                            safe,
                        )
                        lp.x = nx
                        lp.y = ny
                        runCatching { windowManager.updateViewLayout(view, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tracker?.addMovement(event)
                    tracker?.computeCurrentVelocity(1000)
                    val vx = tracker?.xVelocity ?: 0f
                    val vy = tracker?.yVelocity ?: 0f
                    tracker?.recycle()
                    tracker = null
                    if (dragging) {
                        animateSnapToEdge(lp, view, vx, vy)
                    }
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }

    private fun animateSnapToEdge(
        lp: WindowManager.LayoutParams,
        view: View,
        vx: Float,
        vy: Float,
    ) {
        val fromX = lp.x
        val fromY = lp.y
        val safe = computeSafeBounds()
        val target = MirrorOverlayPhysics.computeSnapTarget(fromX, fromY, vx, vy, lp.width, lp.height, safe)
        Log.i(
            TAG,
            "悬浮窗吸附：from=($fromX,$fromY) velocity=(${vx.roundToInt()},${vy.roundToInt()}) " +
                "fling=${target.isFling} edge=${target.edge} target=(${target.x},${target.y}) size=${lp.width}x${lp.height}",
        )
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MirrorOverlayPhysics.SNAP_ANIMATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (rootView !== view) return@addUpdateListener
                val f = anim.animatedValue as Float
                lp.x = (fromX + (target.x - fromX) * f).roundToInt()
                lp.y = (fromY + (target.y - fromY) * f).roundToInt()
                runCatching { windowManager.updateViewLayout(view, lp) }
            }
            start()
        }
    }

    private fun computeSafeBounds(): MirrorOverlayPhysics.Bounds {
        val dm = app.resources.displayMetrics
        val margin = (MirrorOverlayPhysics.EDGE_MARGIN_DP * dm.density).roundToInt()
        val statusBar = readSystemBarPx("status_bar_height")
        val navBar = readSystemBarPx("navigation_bar_height")
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val left = margin
        val top = (statusBar + margin / 2).coerceAtLeast(margin)
        val right = (screenW - margin).coerceAtLeast(left + 100)
        val bottom = (screenH - navBar - margin / 2).coerceAtLeast(top + 100)
        return MirrorOverlayPhysics.Bounds(left, top, right, bottom)
    }

    @SuppressLint("DiscouragedApi")
    private fun readSystemBarPx(name: String): Int {
        val resId = app.resources.getIdentifier(name, "dimen", "android")
        return if (resId > 0) app.resources.getDimensionPixelSize(resId) else 0
    }

    companion object {
        private const val TAG = "CarO-MirrorOverlay"
        private const val TITLE_BAR_DP = 44f
    }
}
