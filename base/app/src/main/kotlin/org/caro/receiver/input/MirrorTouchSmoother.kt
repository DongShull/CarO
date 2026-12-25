package org.caro.receiver.input

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.caro.receiver.projection.api.ProjectionInput
import org.caro.receiver.platform.log.Log
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 镜像小窗专用触摸 60Hz 合并与一阶低通平滑器（仅作用于镜像小窗，不影响全屏/经典/融合触摸）：
 * - 采样全收，发送按 [WINDOW_MS]（16ms / 60Hz）合并窗口，窗口内只保留最新 MOVE；
 * - 对 MOVE 坐标做一阶低通平滑（系数 [SMOOTH_ALPHA]），抑制小窗 2.5~3x 增益下的手抖窜动；
 * - DOWN 首点不平滑、不合并，防起手漂移；UP 必发真实最终坐标、不平滑、不丢弃；
 * - 触点集合变化（多指增减）立即透传不延迟；
 * - 每秒汇总采样数、发送包数、合并丢弃数与平滑前后平均坐标偏差，DOWN/UP 逐条记日志。
 */
internal class MirrorTouchSmoother(
    private val deliver: (ProjectionInput.Touch) -> Unit,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val schedule: (Long, Runnable) -> Unit = { delayMs, task -> mainHandler.postDelayed(task, delayMs) },
    private val cancelScheduled: (Runnable) -> Unit = { task -> mainHandler.removeCallbacks(task) },
    private val log: (String) -> Unit = { Log.i(TAG, it) },
    private val windowMs: Long = WINDOW_MS,
    private val smoothAlpha: Float = SMOOTH_ALPHA,
) {
    private data class SmoothCoord(var x: Float, var y: Float)

    private val smoothed = HashMap<Int, SmoothCoord>(4)
    private var lastSentMoveAtMs: Long = -1L
    private var lastSentPointerMask: Int = 0
    private var pendingMove: ProjectionInput.Touch? = null
    private var flushRunnable: Runnable? = null

    private var statsWindowStartMs: Long = 0L
    private var sampledCount: Int = 0
    private var sentCount: Int = 0
    private var mergedDropCount: Int = 0
    private var smoothDeltaSumPx: Double = 0.0
    private var smoothDeltaSamples: Int = 0

    fun offer(touch: ProjectionInput.Touch) {
        val now = nowMs()
        if (statsWindowStartMs == 0L) statsWindowStartMs = now
        sampledCount++
        when (touch.action) {
            ProjectionInput.Touch.Action.DOWN -> {
                cancelPendingFlush()
                pendingMove = null
                smoothed.clear()
                for (p in touch.points) {
                    smoothed[p.id] = SmoothCoord(p.x.toFloat(), p.y.toFloat())
                }
                lastSentMoveAtMs = now
                lastSentPointerMask = pointerMask(touch.points)
                val p0 = touch.points.firstOrNull()
                log("镜像触摸 DOWN x=${p0?.x ?: -1} y=${p0?.y ?: -1} pts=${touch.points.size} canvas=${touch.width}x${touch.height} ts=$now")
                emit(touch, now)
            }
            ProjectionInput.Touch.Action.UP -> {
                cancelPendingFlush()
                if (pendingMove != null) {
                    pendingMove = null
                    mergedDropCount++
                }
                smoothed.clear()
                lastSentMoveAtMs = -1L
                lastSentPointerMask = 0
                val p0 = touch.points.firstOrNull()
                log("镜像触摸 UP x=${p0?.x ?: -1} y=${p0?.y ?: -1} pts=${touch.points.size} canvas=${touch.width}x${touch.height} ts=$now")
                emit(touch, now)
            }
            ProjectionInput.Touch.Action.MOVE -> {
                val mask = pointerMask(touch.points)
                val pointerSetChanged = lastSentPointerMask != 0 && mask != lastSentPointerMask
                val processed = smoothMove(touch, pointerSetChanged)
                if (pointerSetChanged) {
                    cancelPendingFlush()
                    if (pendingMove != null) {
                        pendingMove = null
                        mergedDropCount++
                    }
                    lastSentPointerMask = mask
                    lastSentMoveAtMs = now
                    emit(processed, now)
                    return
                }
                val elapsed = if (lastSentMoveAtMs < 0L) windowMs else (now - lastSentMoveAtMs)
                if (elapsed >= windowMs) {
                    cancelPendingFlush()
                    if (pendingMove != null) {
                        pendingMove = null
                        mergedDropCount++
                    }
                    lastSentPointerMask = mask
                    lastSentMoveAtMs = now
                    emit(processed, now)
                } else {
                    if (pendingMove != null) mergedDropCount++
                    pendingMove = processed
                    if (flushRunnable == null) {
                        val delay = (windowMs - elapsed).coerceAtLeast(1L)
                        val task = Runnable { flushPending() }
                        flushRunnable = task
                        schedule(delay, task)
                    }
                }
            }
        }
        maybeLogStats(now)
    }

    /** 清理状态并取消未发送的定时 MOVE（窗口失焦、重置或离屏时调用）。 */
    fun reset() {
        cancelPendingFlush()
        pendingMove = null
        smoothed.clear()
        lastSentMoveAtMs = -1L
        lastSentPointerMask = 0
    }

    private fun flushPending() {
        flushRunnable = null
        val move = pendingMove ?: return
        pendingMove = null
        val now = nowMs()
        lastSentMoveAtMs = now
        lastSentPointerMask = pointerMask(move.points)
        emit(move, now)
        maybeLogStats(now)
    }

    private fun smoothMove(touch: ProjectionInput.Touch, resetNewPointers: Boolean): ProjectionInput.Touch {
        val outPoints = ArrayList<ProjectionInput.Point>(touch.points.size)
        val maxX = (touch.width - 1).coerceAtLeast(0)
        val maxY = (touch.height - 1).coerceAtLeast(0)
        for (p in touch.points) {
            val prev = smoothed[p.id]
            if (prev == null || resetNewPointers) {
                smoothed[p.id] = SmoothCoord(p.x.toFloat(), p.y.toFloat())
                outPoints.add(p)
            } else {
                val nx = prev.x + smoothAlpha * (p.x - prev.x)
                val ny = prev.y + smoothAlpha * (p.y - prev.y)
                prev.x = nx
                prev.y = ny
                val rx = nx.roundToInt().coerceIn(0, maxX)
                val ry = ny.roundToInt().coerceIn(0, maxY)
                smoothDeltaSumPx += hypot((p.x - rx).toDouble(), (p.y - ry).toDouble())
                smoothDeltaSamples++
                outPoints.add(ProjectionInput.Point(p.id, rx, ry))
            }
        }
        return ProjectionInput.Touch(ProjectionInput.Touch.Action.MOVE, outPoints, touch.width, touch.height)
    }

    private fun emit(touch: ProjectionInput.Touch, now: Long) {
        sentCount++
        deliver(touch)
        maybeLogStats(now)
    }

    private fun maybeLogStats(now: Long) {
        if (statsWindowStartMs == 0L || now - statsWindowStartMs < STATS_INTERVAL_MS) return
        if (sampledCount > 0 || sentCount > 0) {
            val avgDelta = if (smoothDeltaSamples > 0) smoothDeltaSumPx / smoothDeltaSamples else 0.0
            val avgText = String.format(java.util.Locale.US, "%.2f", avgDelta)
            log(
                "镜像触摸统计(1s)：采样点数=$sampledCount 发送包数=$sentCount 合并丢弃=$mergedDropCount " +
                    "平滑前后坐标差均值=${avgText}px(样本=$smoothDeltaSamples,alpha=$smoothAlpha,window=${windowMs}ms)",
            )
        }
        statsWindowStartMs = now
        sampledCount = 0
        sentCount = 0
        mergedDropCount = 0
        smoothDeltaSumPx = 0.0
        smoothDeltaSamples = 0
    }

    private fun cancelPendingFlush() {
        val task = flushRunnable ?: return
        flushRunnable = null
        cancelScheduled(task)
    }

    private fun pointerMask(points: List<ProjectionInput.Point>): Int {
        var mask = 0
        for (p in points) mask = mask or (1 shl (p.id and 31))
        return mask
    }

    companion object {
        private const val TAG = "CarO-MirrorTouch"

        /** 60Hz 发送合并节拍窗口（毫秒）。 */
        const val WINDOW_MS = 16L

        /** 一阶低通平滑系数（可调，0.5 兼顾跟手与防抖）。 */
        const val SMOOTH_ALPHA = 0.5f

        /** 统计日志输出周期（毫秒）。 */
        const val STATS_INTERVAL_MS = 1_000L

        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    }
}
