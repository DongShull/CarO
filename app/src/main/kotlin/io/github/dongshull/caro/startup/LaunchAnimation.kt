package io.github.dongshull.caro.startup

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.ActivityManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import androidx.core.graphics.toColorInt
import io.github.dongshull.caro.R
import io.github.dongshull.caro.device.DeviceProfile
import kotlin.math.cos
import kotlin.math.exp
import io.github.dongshull.caro.root.RootAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** 系统启动屏退出后，在已经开始初始化的界面上播放双弧动画。 */
internal class LaunchAnimation(context: Context, dark: Boolean) : View(context) {
    private val backgroundColor = (if (dark) "#0B0D11" else "#EFF1F6").toColorInt()
    private val titleColor = (if (dark) "#F3F4F6" else "#111318").toColorInt()
    private val subtitleColor = (if (dark) "#AEB8CA" else "#4F5665").toColorInt()
    private val blue = "#4D6BFE".toColorInt()
    private val rootGreen = "#30D158".toColorInt()
    private val innerBlue = "#2E54D4".toColorInt()
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            0f, 0f, 270f,
            intArrayOf((if (dark) "#484D6BFE" else "#254D6BFE").toColorInt(), blue and 0x00FFFFFF),
            null,
            Shader.TileMode.CLAMP,
        )
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val outer = arc(116f, -50f, -260f)
    private val inner = arc(64f, -48f, -264f)
    private val segment = Path()
    private val title = context.getString(R.string.app_name)
    private val subtitle = context.getString(R.string.splash_subtitle)
    private val flowColor = "#B9C6FF".toColorInt()
    private val reducedMotion =
        context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true ||
            context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true ||
            DeviceProfile.current.let { it.sampled && !it.enableUiAnimations } ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ValueAnimator.areAnimatorsEnabled())
    private var timeMs = if (reducedMotion) 1220f else 0f
    private var animator: ValueAnimator? = null
    private var rootDetection: Job? = null
    private val finish = Runnable { (parent as? ViewGroup)?.removeView(this) }

    init {
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (RootAccess.available.value == null) {
            rootDetection = CoroutineScope(Dispatchers.Main.immediate).launch {
                RootAccess.available.first { it != null }
                invalidate()
            }
        }
        if (reducedMotion) {
            postDelayed(finish, 320L)
            return
        }
        animator = ValueAnimator.ofFloat(0f, 1600f).apply {
            duration = 1600L
            interpolator = LinearInterpolator()
            addUpdateListener {
                timeMs = it.animatedValue as Float
                alpha = 1f - progress(1220f, 380f)
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    post(finish)
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        rootDetection?.cancel()
        rootDetection = null
        removeCallbacks(finish)
        animator?.removeAllListeners()
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(backgroundColor)
        val scale = minOf(width / 1280f, height / 720f).coerceAtLeast(0.01f)
        canvas.save()
        canvas.translate(width / 2f, height / 2f - 54f * scale)
        canvas.scale(scale, scale)
        val logoScale = 0.78f
        if (!reducedMotion) {
            glow.alpha = (255 * progress(50f, 900f)).toInt()
            canvas.drawCircle(0f, 0f, 270f, glow)
        }
        canvas.save()
        canvas.scale(logoScale, logoScale)
        drawArc(canvas, outer, 36f, blue, progress(100f, 680f))
        val middleColor = if (RootAccess.available.value == true) rootGreen else innerBlue
        drawArc(canvas, inner, 26f, middleColor, progress(280f, 580f))

        val sweep = progress(720f, 550f)
        if (!reducedMotion && sweep > 0f && sweep < 1f) {
            val end = (sweep * 1.14f).coerceAtMost(1f) * outer.length
            val start = (sweep * 1.14f - 0.14f).coerceIn(0f, 1f) * outer.length
            segment.rewind()
            if (outer.getSegment(start, end, segment, true)) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 36f
                paint.color = flowColor
                paint.alpha = (220 * minOf(sweep * 5f, 1f - sweep)).toInt()
                canvas.drawPath(segment, paint)
            }
        }

        val pop = ((timeMs - 740f) / 1000f).coerceAtLeast(0f)
        val radius = 22f * (1f - exp(-15f * pop) * cos(20f * pop))
        paint.style = Paint.Style.FILL
        paint.color = blue
        if (radius > 0f) canvas.drawCircle(0f, 0f, radius, paint)
        val ripple = progress(780f, 620f)
        if (!reducedMotion && ripple > 0f && ripple < 1f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            paint.alpha = (140 * (1f - ripple)).toInt()
            canvas.drawCircle(0f, 0f, 22f * (0.25f + 2.35f * ripple), paint)
        }
        canvas.restore()

        drawLabel(canvas, title, 170f, 64f, titleColor, progress(820f, 380f), bold = true)
        drawLabel(canvas, subtitle, 206f, 17f, subtitleColor, progress(1040f, 180f), bold = false)
        canvas.restore()
    }

    private fun drawArc(canvas: Canvas, measure: PathMeasure, width: Float, color: Int, fraction: Float) {
        if (fraction <= 0f) return
        segment.rewind()
        measure.getSegment(0f, measure.length * fraction, segment, true)
        paint.style = Paint.Style.STROKE
        paint.color = color
        // 每帧重置 alpha：上一帧流光/涟漪设置过半透明，不能串到下一帧双弧。
        paint.alpha = 255
        paint.strokeWidth = width
        canvas.drawPath(segment, paint)
    }

    private fun drawLabel(canvas: Canvas, text: String, y: Float, size: Float, color: Int, fraction: Float, bold: Boolean) {
        paint.style = Paint.Style.FILL
        paint.color = color
        paint.alpha = (255 * fraction).toInt()
        paint.textSize = size
        paint.isFakeBoldText = bold
        canvas.drawText(text, 0f, y + 14f * (1f - fraction), paint)
    }

    private fun progress(delay: Float, duration: Float): Float {
        val t = ((timeMs - delay) / duration).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun arc(radius: Float, start: Float, sweep: Float): PathMeasure =
        PathMeasure(Path().apply { arcTo(-radius, -radius, radius, radius, start, sweep, true) }, false)
}
