// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.mirror

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.connection.ConnectionUiState
import org.caro.receiver.connection.DisplayArea
import org.caro.receiver.core.dmsdp.MirrorCommand
import org.caro.receiver.core.dmsdp.MirrorState
import org.caro.receiver.projection.api.ProjectionInput
import org.caro.receiver.platform.log.Log
import org.caro.receiver.platform.media.VideoDecoder
import org.caro.receiver.projection.ProjectionView
import org.caro.receiver.settings.AppSettings
import org.caro.receiver.startup.BootStart
import kotlin.math.abs
import kotlin.math.roundToInt

@Suppress("DEPRECATION")
private fun overlayType() = if (Build.VERSION.SDK_INT >= 26) {
    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
} else {
    WindowManager.LayoutParams.TYPE_PHONE
}

/** 只占画面附近的一块区域，外面的触摸和按键仍由下层应用处理。 */
internal class MirrorWindow(
    app: Context,
    input: (ProjectionInput) -> Unit,
    private val command: (MirrorCommand) -> Unit,
    private val stop: () -> Unit,
    private val failed: () -> Unit,
) {
    private val geometry = MirrorGeometry(app)
    private val context = geometry.context
    private val manager = geometry.manager
    private val params = WindowManager.LayoutParams(
        1, 1, overlayType(),
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        title = "CarO"
    }
    private val root: FrameLayout = object : FrameLayout(context) {
        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            post { if (attached) layoutWindow() }
        }
    }
    private val panel = FrameLayout(context)
    private val expansion = MirrorExpansion(AppSettings(context).expandIndependent)
    private val expanded get() = expansion.expanded
    private val decor get() = geometry.decor(expanded)
    private val chrome get() = decor.title + decor.grip
    private val side = geometry.decor(false).side
    private val grip = MirrorButton(context, R.string.mirror_resize).apply {
        setOnClickListener { hint(R.string.mirror_resize) }
    }
    private val projection = ProjectionView(context).apply {
        immersive = false
        floating = true
        onInput = input
    }
    private val mask = text(14).apply {
        setBackgroundColor(0xff10151e.toInt())
        isSingleLine = false
        isClickable = true
        visibility = View.GONE
    }
    private val bubble = MirrorButton(context, R.string.mirror_restore)
    private val bar = MirrorToolbar(
        context,
        toggle = ::toggleMode,
        expand = {
            expansion.toggle()
            layoutWindow()
        },
        minimize = {
            minimized = true
            layoutWindow()
        },
        stop = stop,
    )
    private var blocked = true
    private var attached = false
    private var minimized = false
    private var state: MirrorState? = null
    private var area = geometry.available()
    private var bounds: MirrorBounds? = null
    private val placement = MirrorPlacement(context)
    private val fullScreen = DisplayArea.activeFullScreen
    private var compact: MirrorBounds? = null
    private val independent get() = state?.independent == true
    private var lastReset = -1
    private var aspect = 1f
    private var phoneAspect = 0f
    private var frameWidth = 0
    private var frameHeight = 0
    private var centeredWidth = 0
    private var centered = false
    private val pillarbox = MirrorPillarbox({ projection.mirrorSurface }) { portrait ->
        centered = portrait
        updateAspect()
        layoutWindow()
    }
    private var waitingExit = false
    private var activeDecoder: VideoDecoder? = null
    private val restoreSize = Runnable {
        if (waitingExit && state?.independent == true && state?.canSwitch == true &&
            (activeDecoder?.frameSilenceMs ?: 0L) >= 650L
        ) {
            command(MirrorCommand.RESTORE_SIZE)
        }
    }
    private val timeout = Runnable {
        if (!waitingExit) return@Runnable
        waitingExit = false
        command(MirrorCommand.CANCEL_EXIT)
        if (state?.independent == true) {
            state?.let { bar.update(it, blocked, waitingExit) }
            hint(R.string.mirror_exit_hint)
        }
    }
    init {
        root.isMotionEventSplittingEnabled = false
        panel.isMotionEventSplittingEnabled = false
        // 根视图不画外阴影。否则系统会给窗口四周扩出透明区域，
        // 横流内嵌竖屏时，超宽的 SurfaceView 会从这片区域露出黑边。
        root.elevation = 0f
        // 留给手机的矩形不包含窗口控制键，触摸换算和视频走同一个视图。
        fun videoSlot() = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
            leftMargin = side
            rightMargin = side
            topMargin = decor.title
            bottomMargin = decor.grip
        }
        panel.setBackgroundColor(FRAME)
        projection.background = rounded(Color.BLACK, 12)
        projection.clipToOutline = true
        panel.addView(projection, videoSlot())
        panel.addView(mask, videoSlot())
        panel.addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, decor.title, Gravity.TOP))
        drag(bar.dragArea, resize = false)
        drag(grip, resize = true)
        panel.addView(grip, FrameLayout.LayoutParams(dp(40), decor.grip, Gravity.BOTTOM or Gravity.END))
        bubble.setOnClickListener { restore() }
        drag(bubble, resize = false)
    }

    fun render(next: MirrorState, decoder: VideoDecoder?, ui: ConnectionUiState, reset: Int) {
        val previous = state
        state = next
        if (previous?.independent != next.independent) {
            waitingExit = false
            root.removeCallbacks(restoreSize)
            root.removeCallbacks(timeout)
        }
        if (!next.canSwitch && waitingExit) {
            waitingExit = false
            root.removeCallbacks(restoreSize)
            root.removeCallbacks(timeout)
        }
        if (lastReset != reset || next.secure) {
            projection.resetTouches()
            lastReset = reset
        }
        frameWidth = ui.videoWidth.takeIf { it > 0 } ?: next.width
        frameHeight = ui.videoHeight.takeIf { it > 0 } ?: next.height
        if (!next.independent && next.width < next.height) phoneAspect = next.width.toFloat() / next.height
        blocked = next.secure || ui.decoderProblem != null || !ui.firstFrame
        val width = if (next.independent || next.width <= next.height) frameWidth else {
            PhoneEdges.centeredWidth(frameWidth, frameHeight, phoneAspect)
        }
        // 同比例换分辨率时，旧检测任务也必须停止，避免沿用上一幅画面的识别状态。
        if (centeredWidth != width) pillarbox.watch(0f)
        if (width == frameWidth || centeredWidth != width) centered = false
        centeredWidth = width
        updateAspect(previous?.independent != next.independent)
        if (blocked) {
            mask.text = when {
                next.secure -> context.getString(R.string.mirror_private)
                ui.decoderProblem != null -> context.getString(R.string.projection_decoder_problem, ui.decoderProblem)
                else -> context.getString(R.string.projection_waiting_frame)
            }
            mask.visibility = View.VISIBLE
            projection.visibility = View.INVISIBLE
        } else {
            mask.visibility = View.GONE
            projection.visibility = View.VISIBLE
        }
        activeDecoder = decoder
        projection.attachDecoder(decoder)
        bar.update(next, blocked, waitingExit)
        if (previous != next || bounds == null) {
            Log.i(TAG, "独立显示=${next.independent} 可切换=${next.canSwitch} 窗口请求=${next.width}x${next.height} 画面=${frameWidth}x$frameHeight")
        }
        layoutWindow()
    }

    private fun updateAspect(modeChanged: Boolean = false) {
        val next = state ?: return
        // 转屏通知早于新画面。先按通知布置窗口，只有确定横流内嵌竖屏后才按有效区域换算触摸。
        val ratio = if (centered) phoneAspect else next.width.toFloat() / next.height
        if (modeChanged || !independent && (ratio > 1f) != (aspect > 1f)) {
            expansion.enter(independent, ratio > 1f)
            compact = null
        }
        aspect = ratio
        projection.setVideoSize(frameWidth, frameHeight, if (centered) centeredWidth else frameWidth)
    }

    private fun toggleMode() {
        val current = state ?: return
        if (blocked || waitingExit || current.secure || !current.canSwitch) return
        if (current.independent) {
            waitingExit = true
            bar.update(current, blocked, waitingExit)
            command(MirrorCommand.EXIT)
            root.postDelayed(restoreSize, 1350)
            root.postDelayed(timeout, 2400)
        } else {
            command(MirrorCommand.ENTER)
        }
    }

    private fun hint(message: Int) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    fun restore() {
        minimized = false
        layoutWindow()
    }

    fun onSystemBarsChanged() {
        root.post { if (attached) layoutWindow() }
    }

    fun close() {
        pillarbox.watch(0f)
        MirrorSystemBars.sync(this, MirrorBars.VISIBLE)
        root.removeCallbacks(restoreSize)
        root.removeCallbacks(timeout)
        activeDecoder = null
        projection.attachDecoder(null)
        if (attached) {
            attached = false
            try {
                manager.removeViewImmediate(root)
            } catch (_: IllegalArgumentException) {
                // 系统撤销权限时可能已拆除。
            }
        }
    }

    private fun layoutWindow() {
        if (!BootStart.canDrawOverlays(context)) return fail()
        val requested = expansion.requestedBars(minimized, fullScreen)
        val current = geometry.available(MirrorSystemBars.sync(this, requested), expanded && !minimized)
        // 放大时只允许用顶栏缩小。画面、隐私遮挡层和协商尺寸必须一起收回底部占位。
        val gripVisibility = if (expanded) View.GONE else View.VISIBLE
        if (grip.visibility != gripVisibility) {
            grip.visibility = gripVisibility
            for (slot in listOf(projection, mask)) {
                val layout = slot.layoutParams as FrameLayout.LayoutParams
                layout.bottomMargin = decor.grip
                slot.layoutParams = layout
            }
        }
        if (area != current) compact = null
        area = current
        // SurfaceView 有独立的合成层，只隐藏父视图可能在悬浮球的透明角露出视频。
        // 两种内容互斥，移除整个面板让 surfaceDestroyed 解绑解码输出。
        val content = if (minimized) bubble else panel
        if (content.parent !== root) {
            root.removeAllViews()
            root.addView(content, MATCH_PARENT, MATCH_PARENT)
        }
        root.background = rounded(if (minimized) 0xff2456b4.toInt() else FRAME, if (minimized) 32 else 15)
        root.clipToOutline = true
        val frame = if (minimized) {
            val side = minOf(dp(56), area.width, area.height)
            val at = bounds ?: area
            MirrorBounds(0, 0, side, side).move(at.x, at.y, area)
        } else {
            if (expanded) area else compact ?: placement.load(area, independent, aspect, dp(MIN_SIZE))
        }
        if (!minimized) bar.resize(frame.width + side * 2, expanded)
        place(frame)
        if (attached) {
            val check = !minimized && !blocked && !independent && centeredWidth < frameWidth
            pillarbox.watch(if (check) centeredWidth.toFloat() / frameWidth else 0f, centered)
        }
    }

    private fun place(frame: MirrorBounds) {
        val width = if (minimized) frame.width else frame.width + side * 2
        val height = if (minimized) frame.height else frame.height + chrome
        if (attached && bounds == frame && params.width == width && params.height == height) return
        bounds = frame
        if (!minimized && !expanded) compact = frame
        params.width = width
        params.height = height
        params.x = frame.x
        params.y = frame.y
        try {
            if (attached) {
                manager.updateViewLayout(root, params)
            } else {
                manager.addView(root, params)
                attached = true
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "悬浮窗不可用：${e.javaClass.simpleName}")
            fail()
        }
    }

    private fun fail() {
        close()
        failed()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun drag(view: View, resize: Boolean) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var start: MirrorBounds? = null
        var x = 0f
        var y = 0f
        var moved = false
        view.setOnTouchListener { v, event ->
            if (event.pointerCount != 1) {
                start = null
                return@setOnTouchListener true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    start = bounds
                    x = event.rawX
                    y = event.rawY
                    moved = false
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    val origin = start ?: return@setOnTouchListener true
                    val dx = (event.rawX - x).roundToInt()
                    val dy = (event.rawY - y).roundToInt()
                    if (abs(dx) > slop || abs(dy) > slop) moved = true
                    if (moved && resize) {
                        if (expanded || minimized) return@setOnTouchListener true
                        val next = origin.resize(origin.width + dx, origin.height + dy, area, dp(MIN_SIZE))
                        bar.resize(next.width + side * 2, expanded)
                        place(next)
                    } else if (moved) {
                        place(origin.move(origin.x + dx, origin.y + dy, area))
                    }
                    if (event.actionMasked != MotionEvent.ACTION_UP) return@setOnTouchListener true
                    if (!moved) {
                        v.performClick()
                    } else if (!minimized && !expanded) {
                        bounds?.let { placement.save(area, independent, aspect, it) }
                    }
                    start = null
                }
                MotionEvent.ACTION_CANCEL -> start = null
            }
            true
        }
    }

    private fun text(size: Int) = TextView(context).apply {
        gravity = Gravity.CENTER
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(Color.WHITE)
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, size.toFloat())
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()

    private companion object {
        val FRAME = 0xff0c1c26.toInt()
        const val MIN_SIZE = 148
        const val TAG = "CarO-Mirror"
    }
}
