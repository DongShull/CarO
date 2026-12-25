package org.caro.receiver.projection.api

import kotlin.math.roundToInt

/** 镜像画面尺寸（宽、高，正像素）。协议与底座平台共用的中性值类型。 */
data class MirrorSize(val width: Int, val height: Int) {
    init { require(width > 0 && height > 0) }

    fun fit(bounds: MirrorSize): MirrorSize {
        val scale = minOf(1.0, bounds.width.toDouble() / width, bounds.height.toDouble() / height)
        return MirrorSize((width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
    }

    companion object
}
