package org.caro.receiver.hicar

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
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
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.caro.receiver.MainActivity
import org.caro.receiver.core.hisight.HiSightInput
import org.caro.receiver.platform.log.Log
import org.caro.receiver.platform.media.VideoDecoder
import org.caro.receiver.projection.ProjectionView
import org.caro.receiver.startup.BootStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.hypot
import kotlin.math.roundToInt
import org.caro.receiver.platform.display.MirrorFrameGeometry
import org.caro.receiver.platform.display.MirrorOverlayPhysics
import org.caro.receiver.vehicle.VehicleBridge
import org.caro.receiver.vehicle.api.MirrorFrameSpec

/**
 * 镜像模式系统悬浮窗承载器（照原厂 PhoneCarWindow 与边框数值）：
 * - 使用 [WindowManager] `TYPE_APPLICATION_OVERLAY` 承载小窗内容（复用 [ProjectionView] 60Hz 平滑触摸与 546 同步）；
 * - 退回车机桌面或切到其他应用时小窗悬浮保留、投屏流不断、小窗内手机画面照常可点；
 * - 边框几何默认值来自当前车型契约（比亚迪为左右 38dp / 上 32dp / 下 22dp，圆角 20dp，阴影 3dp）；去掉黑方框与 44dp 常驻标题栏；
 * - 菜单条（拖动把手/全屏/关闭）操作后按车型默认时长（3 秒）自动隐藏，点击边框唤出；
 * - 边框支持直接拖动、贴边吸附（默认贴左上）与 fling 惯性落位；无权限自动回退页内面板并提示引导。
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
    private var frameCard: FrameLayout? = null
    private var videoWrapper: FrameLayout? = null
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
    private var menuVisible: Boolean = false
    private val autoHideMenuTask = Runnable { setMenuVisible(false, "自动隐藏(${frameSpec().menuAutoHideMillis}ms)") }

    private fun frameSpec(): MirrorFrameSpec = VehicleBridge.mirrorFrame(app)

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
        val spec = frameSpec()
        val insets = MirrorFrameGeometry.insetsPx(spec, density)
        val shadowPad = (spec.shadowElevationDp * 2f * density).roundToInt().coerceAtLeast(4)
        val cornerPx = spec.cornerRadiusDp * density
        val innerCornerPx = spec.innerCornerRadiusDp * density
        val safeBounds = computeSafeBounds()
        val cardW = p.display.width.coerceAtMost((safeBounds.right - safeBounds.left - shadowPad * 2).coerceAtLeast(64))
        val cardH = p.display.height.coerceAtMost((safeBounds.bottom - safeBounds.top - shadowPad * 2).coerceAtLeast(64))
        val winW = cardW + shadowPad * 2
        val winH = cardH + shadowPad * 2
        val (initX, initY) = if (resetPosition || layoutParams == null) {
            MirrorOverlayPhysics.initialPosition(safeBounds)
        } else {
            MirrorOverlayPhysics.clampPosition(layoutParams!!.x, layoutParams!!.y, winW, winH, safeBounds)
        }

        // 外层透明容器预留阴影空间，内层圆角边框卡片负责 3dp 阴影、20dp 圆角和 38/32/22dp 边框。
        val root = FrameLayout(app).apply {
            setBackgroundColor(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
        }

        val card = FrameLayout(app).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerPx
                setColor(Color.argb(236, 22, 27, 36))
                setStroke((1f * density).roundToInt().coerceAtLeast(1), Color.argb(48, 255, 255, 255))
            }
            elevation = spec.shadowElevationDp * density
            outlineProvider = roundedOutline(cornerPx)
            clipToOutline = true
        }
        attachFrameGesture(card)

        val innerW = (cardW - insets.leftPx - insets.rightPx).coerceAtLeast(2)
        val innerH = (cardH - insets.topPx - insets.bottomPx).coerceAtLeast(2)
        val innerHost = FrameLayout(app).apply {
            outlineProvider = roundedOutline(innerCornerPx)
            clipToOutline = true
        }
        val videoHost = ProjectionView(app).apply {
            immersive = false
            fullScreen = false
            mirrorSmallWindow = true
            unbufferedTouch = false
            onInput = { input -> currentBinding?.onInput?.invoke(input) }
        }
        innerHost.addView(videoHost, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val mask = TextView(app).apply {
            text = "手机正在显示受保护内容"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            visibility = if (p.secure) View.VISIBLE else View.GONE
            setOnTouchListener { _, _ -> true }
        }
        innerHost.addView(mask, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val innerLp = FrameLayout.LayoutParams(innerW, innerH, Gravity.TOP or Gravity.START).apply {
            leftMargin = insets.leftPx
            topMargin = insets.topPx
        }
        card.addView(innerHost, innerLp)

        val menu = buildFloatingMenu(density)
        val menuLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            (30 * density).roundToInt(),
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply {
            topMargin = (2 * density).roundToInt()
        }
        card.addView(menu, menuLp)

        val cardLp = FrameLayout.LayoutParams(cardW, cardH, Gravity.TOP or Gravity.START).apply {
            leftMargin = shadowPad
            topMargin = shadowPad
        }
        root.addView(card, cardLp)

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
            windowManager.addView(root, lp)
        } catch (t: Throwable) {
            Log.e(TAG, "系统悬浮窗建窗失败（回退页内面板）：${t.javaClass.simpleName}: ${t.message}")
            mutablePermissionMissing.value = true
            mutableOverlayActive.value = false
            return
        }

        rootView = root
        frameCard = card
        videoWrapper = innerHost
        projectionView = videoHost
        secureMaskView = mask
        menuBar = menu
        layoutParams = lp
        hasPlacedWindow = true
        lastTouchResetKey = binding.touchResets
        mutableOverlayActive.value = true

        videoHost.setVideoSize(binding.videoWidth, binding.videoHeight)
        videoHost.applyMirrorSurfaceSize(p.targetSurface, "overlay_create:$reason")
        if (!p.secure) videoHost.attachDecoder(binding.decoder)
        updateMenuState(p)
        if (!p.secure) setMenuVisible(true, "首次建窗")

        Log.i(
            TAG,
            "悬浮窗建窗成功：原因=$reason 坐标=($initX,$initY) 卡片=${cardW}x${cardH} 内屏=${innerW}x${innerH} " +
                "边框(dp)=L/R:${spec.horizontalBorderDp},T:${spec.topBorderDp},B:${spec.bottomBorderDp} " +
                "圆角=${spec.cornerRadiusDp}dp 阴影=${spec.shadowElevationDp}dp Surface=${p.targetSurface}",
        )
    }

    private fun updateOnMain(binding: Binding, reason: String) {
        val p = binding.presentation
        val root = rootView ?: return
        val card = frameCard ?: return
        val innerHost = videoWrapper ?: return
        val videoHost = projectionView ?: return
        val lp = layoutParams ?: return
        val density = app.resources.displayMetrics.density
        val spec = frameSpec()
        val insets = MirrorFrameGeometry.insetsPx(spec, density)
        val shadowPad = (spec.shadowElevationDp * 2f * density).roundToInt().coerceAtLeast(4)
        val safeBounds = computeSafeBounds()
        val cardW = p.display.width.coerceAtMost((safeBounds.right - safeBounds.left - shadowPad * 2).coerceAtLeast(64))
        val cardH = p.display.height.coerceAtMost((safeBounds.bottom - safeBounds.top - shadowPad * 2).coerceAtLeast(64))
        val newW = cardW + shadowPad * 2
        val newH = cardH + shadowPad * 2

        if (lp.width != newW || lp.height != newH) {
            val (clampedX, clampedY) = MirrorOverlayPhysics.clampPosition(lp.x, lp.y, newW, newH, safeBounds)
            lp.width = newW
            lp.height = newH
            lp.x = clampedX
            lp.y = clampedY
            card.layoutParams = FrameLayout.LayoutParams(cardW, cardH, Gravity.TOP or Gravity.START).apply {
                leftMargin = shadowPad
                topMargin = shadowPad
            }
            val innerW = (cardW - insets.leftPx - insets.rightPx).coerceAtLeast(2)
            val innerH = (cardH - insets.topPx - insets.bottomPx).coerceAtLeast(2)
            innerHost.layoutParams = FrameLayout.LayoutParams(innerW, innerH, Gravity.TOP or Gravity.START).apply {
                leftMargin = insets.leftPx
                topMargin = insets.topPx
            }
            runCatching { windowManager.updateViewLayout(root, lp) }
            Log.i(TAG, "悬浮窗尺寸更新：原因=$reason 坐标=(${lp.x},${lp.y}) 卡片=${cardW}x${cardH} 内屏=${innerW}x${innerH}")
        }

        secureMaskView?.visibility = if (p.secure) View.VISIBLE else View.GONE
        videoHost.setVideoSize(binding.videoWidth, binding.videoHeight)
        videoHost.applyMirrorSurfaceSize(p.targetSurface, "overlay_update:$reason")
        if (p.secure) {
            videoHost.attachDecoder(null)
            setMenuVisible(false, "受保护内容遮蔽")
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
        mainHandler.removeCallbacks(autoHideMenuTask)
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
        frameCard = null
        videoWrapper = null
        projectionView = null
        secureMaskView = null
        menuBar = null
        fullscreenBtn = null
        menuVisible = false
        mutableOverlayActive.value = false
        Log.i(
            TAG,
            "悬浮窗收窗完成：原因=$reason 收窗前坐标=${lp?.let { "(${it.x},${it.y}) ${it.width}x${it.height}" } ?: "无"}",
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildFloatingMenu(density: Float): LinearLayout {
        val pill = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(Color.argb(215, 28, 34, 44))
            }
            setPadding((10 * density).roundToInt(), 0, (10 * density).roundToInt(), 0)
            visibility = View.GONE
        }
        val dragHandle = TextView(app).apply {
            text = "⠿"
            setTextColor(Color.argb(210, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding((4 * density).roundToInt(), 0, (8 * density).roundToInt(), 0)
        }
        attachFrameGesture(dragHandle)
        pill.addView(dragHandle)

        val fsBtn = TextView(app).apply {
            text = "全屏"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding((8 * density).roundToInt(), 0, (8 * density).roundToInt(), 0)
            setOnClickListener { requestReturnFullscreen("点击悬浮窗全屏按钮") }
        }
        fullscreenBtn = fsBtn
        pill.addView(fsBtn)

        val closeBtn = TextView(app).apply {
            text = "关闭"
            setTextColor(Color.argb(225, 255, 130, 130))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding((8 * density).roundToInt(), 0, (4 * density).roundToInt(), 0)
            setOnClickListener {
                Log.i(TAG, "点击悬浮窗关闭按钮，收起镜像悬浮窗")
                val close = currentBinding?.onRequestClose
                hideOnMain("用户点击悬浮窗关闭")
                close?.invoke()
            }
        }
        pill.addView(closeBtn)
        return pill
    }

    private fun setMenuVisible(visible: Boolean, reason: String) {
        mainHandler.removeCallbacks(autoHideMenuTask)
        val bar = menuBar ?: return
        val secure = currentBinding?.presentation?.secure == true
        val target = visible && !secure
        if (menuVisible != target) {
            menuVisible = target
            bar.visibility = if (target) View.VISIBLE else View.GONE
            Log.i(TAG, "镜像悬浮窗菜单显隐：visible=$target reason=$reason")
        }
        if (target) {
            mainHandler.postDelayed(autoHideMenuTask, frameSpec().menuAutoHideMillis)
        }
    }

    private fun updateMenuState(p: MirrorPresentation) {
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

    /** 边框及把手共用手势：轻点唤出/重置 3s 自动隐藏菜单，拖动移动并松手吸附/fling。 */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachFrameGesture(target: View) {
        val touchSlop = ViewConfiguration.get(app).scaledTouchSlop
        var startRawX = 0f
        var startRawY = 0f
        var startWinX = 0
        var startWinY = 0
        var dragging = false
        var tracker: VelocityTracker? = null

        target.setOnTouchListener { _, event ->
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
                        setMenuVisible(true, "拖动边框")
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
                        setMenuVisible(true, "拖动结束重置3s隐藏")
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        setMenuVisible(!menuVisible, "点击边框切换菜单")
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
        val statusBar = MirrorFrameGeometry.readSystemBarPx(app, "status_bar_height")
        val navBar = MirrorFrameGeometry.readSystemBarPx(app, "navigation_bar_height")
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val left = margin
        val top = (statusBar + margin / 2).coerceAtLeast(margin)
        val right = (screenW - margin).coerceAtLeast(left + 100)
        val bottom = (screenH - navBar - margin / 2).coerceAtLeast(top + 100)
        return MirrorOverlayPhysics.Bounds(left, top, right, bottom)
    }

    private fun roundedOutline(radiusPx: Float) = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
        }
    }

    companion object {
        private const val TAG = "CarO-MirrorOverlay"
    }
}
