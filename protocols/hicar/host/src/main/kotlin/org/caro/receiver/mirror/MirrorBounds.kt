// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.mirror

import kotlin.math.roundToInt

/** 和实际布局一样，边距、标题栏和拖动条各自取整。坐标指窗口左上角，宽高只计视频区域。 */
internal class MirrorDecor(density: Float, expanded: Boolean = false) {
    val side = (4 * density).roundToInt()
    val title = (32 * density).roundToInt()
    val grip = if (expanded) 0 else (12 * density).roundToInt()

    fun videoArea(
        width: Int, height: Int, left: Int = 0, top: Int = 0, right: Int = 0, bottom: Int = 0,
    ): MirrorBounds {
        val safe = MirrorBounds(left, 0, (width - left - right).coerceAtLeast(1), (height - bottom).coerceAtLeast(1))
            .belowStatusBar(top)
        return safe.copy(
            width = (safe.width - 2 * side).coerceAtLeast(1),
            height = (safe.height - title - grip).coerceAtLeast(1),
        )
    }
}

/** 在系统栏以内放置窗口。窗口宽高独立，视频本身由 ProjectionView 等比居中。 */
internal data class MirrorBounds(val x: Int, val y: Int, val width: Int, val height: Int) {
    /** 顶部使用屏幕坐标，底部保持原来的可用边界。 */
    fun belowStatusBar(statusBarBottom: Int): MirrorBounds {
        val offset = (statusBarBottom - y).coerceIn(0, height - 1)
        return copy(y = y + offset, height = height - offset)
    }

    fun move(left: Int, top: Int, area: MirrorBounds): MirrorBounds {
        val w = width.coerceIn(1, area.width)
        val h = height.coerceIn(1, area.height)
        return MirrorBounds(
            left.coerceIn(area.x, area.x + (area.width - w)),
            top.coerceIn(area.y, area.y + (area.height - h)),
            w, h,
        )
    }

    /** 固定左上角。只有系统可用区域缩小、当前位置连最小窗口都放不下时才挪动。 */
    fun resize(width: Int, height: Int, area: MirrorBounds, minimum: Int): MirrorBounds {
        val minWidth = minimum.coerceIn(1, area.width)
        val minHeight = minimum.coerceIn(1, area.height)
        val left = x.coerceIn(area.x, area.x + (area.width - minWidth))
        val top = y.coerceIn(area.y, area.y + (area.height - minHeight))
        return MirrorBounds(
            left, top,
            width.coerceIn(minWidth, area.width - (left - area.x)),
            height.coerceIn(minHeight, area.height - (top - area.y)),
        )
    }
}

/** 请求和实际生效的系统栏范围。状态栏仍显示时不允许标题栏移到屏幕顶端。 */
internal enum class MirrorBars {
    VISIBLE, HIDE_STATUS, FULL;

    fun confirmedFromFrame(frame: MirrorBounds, width: Int, height: Int): MirrorBars {
        if (width <= 0 || height <= 0 || frame.width <= 0 || frame.height <= 0) return VISIBLE
        return confirmed(
            statusVisible = frame.y > 0,
            navigationVisible = frame.x > 0 || frame.width < width || frame.height < height,
        )
    }

    fun confirmed(statusVisible: Boolean, navigationVisible: Boolean): MirrorBars = when {
        statusVisible || this == VISIBLE -> VISIBLE
        navigationVisible || this == HIDE_STATUS -> HIDE_STATUS
        else -> FULL
    }
}
