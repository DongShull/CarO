// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.platform.media

import kotlin.math.floor

/**
 * 把视频中间 [contentWidth]×[videoHeight] 的有效画面等比放进视图，默认显示整幅视频。
 * 纯逻辑，不引用安卓类。
 *
 * 触摸按内容矩形（[left]、[top]、[width]、[height]）换算回原视频坐标。
 * 完整 Surface 按 [surfaceLeft]、[top]、[surfaceWidth]、[height] 摆放，超出视图的部分由父视图裁剪。
 */
data class VideoViewport(
    val viewWidth: Int,
    val viewHeight: Int,
    val videoWidth: Int,
    val videoHeight: Int,
    val contentWidth: Int = videoWidth,
) {
    val left: Int
    val top: Int
    val width: Int
    val height: Int
    val surfaceLeft: Int
    val surfaceWidth: Int
    private val contentLeft: Int

    init {
        require(viewWidth > 0 && viewHeight > 0 && videoWidth > 0 && videoHeight > 0) { "尺寸必须是正数" }
        require(contentWidth in 1..videoWidth) { "有效画面宽度超出视频范围" }
        contentLeft = (videoWidth - contentWidth) / 2
        // 交叉相乘比较宽高比，避免浮点误差；用 Long 防溢出。
        if (contentWidth.toLong() * viewHeight >= viewWidth.toLong() * videoHeight) {
            width = viewWidth
            height = roundDiv(viewWidth.toLong() * videoHeight, contentWidth.toLong()).coerceIn(1, viewHeight)
            surfaceWidth = roundDiv(viewWidth.toLong() * videoWidth, contentWidth.toLong())
        } else {
            height = viewHeight
            width = roundDiv(viewHeight.toLong() * contentWidth, videoHeight.toLong()).coerceIn(1, viewWidth)
            surfaceWidth = roundDiv(viewHeight.toLong() * videoWidth, videoHeight.toLong()).coerceAtLeast(width)
        }
        left = (viewWidth - width) / 2
        top = (viewHeight - height) / 2
        surfaceLeft = left - roundDiv(contentLeft.toLong() * surfaceWidth, videoWidth.toLong())
    }

    val right: Int get() = left + width
    val bottom: Int get() = top + height

    /** 视图坐标点到画面矩形的距离（视图像素），在画面里为 0。 */
    fun distanceOutside(x: Float, y: Float): Float {
        val dx = maxOf(left - x, 0f, x - right)
        val dy = maxOf(top - y, 0f, y - bottom)
        return if (dx == 0f) dy else if (dy == 0f) dx else kotlin.math.sqrt(dx * dx + dy * dy)
    }

    /** 视图横坐标 → 视频像素列，超出画面的钳到边缘像素。 */
    fun videoX(x: Float): Int = contentLeft + toPixel((x - left) * contentWidth / width, contentWidth)

    /** 视图纵坐标 → 视频像素行，超出画面的钳到边缘像素。 */
    fun videoY(y: Float): Int = toPixel((y - top) * videoHeight / height, videoHeight)

    private fun toPixel(value: Float, size: Int): Int {
        if (value.isNaN()) return 0
        return floor(value).toInt().coerceIn(0, size - 1)
    }

    private fun roundDiv(a: Long, b: Long): Int = ((a * 2 + b) / (b * 2)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}
