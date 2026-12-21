package io.github.dongshull.caro.byd

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 镜像系统悬浮窗拖动、贴边吸附与 fling 惯性落点纯数学计算（JVM 可测）：
 * - 初始默认贴左上吸附（对齐原厂比亚迪小窗落位）；
 * - 松手时若速度超过 [FLING_VELOCITY_THRESHOLD_PX_S]，按 [FLING_PROJECTION_SEC] 投影惯性落点；
 * - 水平方向吸附到较近屏幕边缘（左/右，相等优先左），垂直方向钳制在避开状态栏与导航栏的安全区内。
 */
internal object MirrorOverlayPhysics {
    const val SNAP_ANIMATION_MS = 220L
    const val FLING_VELOCITY_THRESHOLD_PX_S = 800f
    const val FLING_PROJECTION_SEC = 0.18f
    const val EDGE_MARGIN_DP = 16f

    enum class SnapEdge { LEFT, RIGHT }

    data class Bounds(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    )

    data class SnapTarget(
        val x: Int,
        val y: Int,
        val edge: SnapEdge,
        val isFling: Boolean,
    )

    /** 初始贴左上落点。 */
    fun initialPosition(bounds: Bounds): Pair<Int, Int> = bounds.left to bounds.top

    /** 拖动过程中的安全坐标钳制。 */
    fun clampPosition(x: Int, y: Int, winW: Int, winH: Int, bounds: Bounds): Pair<Int, Int> {
        val maxX = (bounds.right - winW).coerceAtLeast(bounds.left)
        val maxY = (bounds.bottom - winH).coerceAtLeast(bounds.top)
        return x.coerceIn(bounds.left, maxX) to y.coerceIn(bounds.top, maxY)
    }

    /** 计算松手后的吸附落点（含 fling 惯性投影）。 */
    fun computeSnapTarget(
        currentX: Int,
        currentY: Int,
        velocityXPxPerSec: Float,
        velocityYPxPerSec: Float,
        winW: Int,
        winH: Int,
        bounds: Bounds,
    ): SnapTarget {
        val speed = hypot(velocityXPxPerSec.toDouble(), velocityYPxPerSec.toDouble()).toFloat()
        val isFling = speed >= FLING_VELOCITY_THRESHOLD_PX_S
        val projectedX = if (isFling) currentX + (velocityXPxPerSec * FLING_PROJECTION_SEC).roundToInt() else currentX
        val projectedY = if (isFling) currentY + (velocityYPxPerSec * FLING_PROJECTION_SEC).roundToInt() else currentY

        val maxX = (bounds.right - winW).coerceAtLeast(bounds.left)
        val maxY = (bounds.bottom - winH).coerceAtLeast(bounds.top)
        val centerX = projectedX + winW / 2
        val midX = (bounds.left + bounds.right) / 2

        val edge = when {
            isFling && abs(velocityXPxPerSec) >= FLING_VELOCITY_THRESHOLD_PX_S ->
                if (velocityXPxPerSec < 0f) SnapEdge.LEFT else SnapEdge.RIGHT
            centerX <= midX -> SnapEdge.LEFT
            else -> SnapEdge.RIGHT
        }
        val targetX = if (edge == SnapEdge.LEFT) bounds.left else maxX
        val targetY = projectedY.coerceIn(bounds.top, maxY)
        return SnapTarget(targetX, targetY, edge, isFling)
    }
}
