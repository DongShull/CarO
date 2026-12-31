// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.mirror

import android.content.Context
import androidx.core.content.edit
import kotlin.math.roundToInt

/** 车机方向和手机画面方向分开记忆，独立应用使用自己的记录。一次松手只写一条完整的窗口记录。 */
internal class MirrorPlacement(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("caro-mirror", Context.MODE_PRIVATE)

    fun load(area: MirrorBounds, independent: Boolean, aspect: Float, minimum: Int): MirrorBounds {
        val saved = prefs.getString(key(area, independent, aspect), null)
        return restore(area, independent, aspect, minimum, saved)
    }

    fun save(area: MirrorBounds, independent: Boolean, aspect: Float, frame: MirrorBounds) {
        prefs.edit { putString(key(area, independent, aspect), encode(area, frame)) }
    }

    companion object {
        internal fun key(area: MirrorBounds, independent: Boolean, aspect: Float): String {
            val orientation = if (area.width >= area.height) "landscape" else "portrait"
            // 保留已有竖屏镜像和独立应用的键。横屏视频不再读取手机竖窗的宽高。
            val mode = when {
                independent -> "independent"
                aspect > 1f -> "phone_wide"
                else -> "phone"
            }
            return "${orientation}_$mode"
        }

        /** 位置按剩余的可移动距离算，使贴边窗口在系统栏变化后依然贴边。 */
        internal fun encode(area: MirrorBounds, frame: MirrorBounds): String {
            val b = frame.move(frame.x, frame.y, area)
            val left = (b.x - area.x).toDouble() / (area.width - b.width).coerceAtLeast(1)
            val top = (b.y - area.y).toDouble() / (area.height - b.height).coerceAtLeast(1)
            return "$left,$top,${b.width.toDouble() / area.width},${b.height.toDouble() / area.height}"
        }

        internal fun restore(
            area: MirrorBounds,
            independent: Boolean,
            aspect: Float,
            minimum: Int,
            saved: String?,
        ): MirrorBounds {
            val values = saved?.split(',')?.map { it.toDoubleOrNull() ?: Double.NaN }
            if (values != null && values.size == 4 && values.all { it in 0.0..1.0 } && values[2] > 0 && values[3] > 0) {
                val (left, top, width, height) = values
                val frame = area.resize((width * area.width).roundToInt(), (height * area.height).roundToInt(), area, minimum)
                return frame.position(area, left, top)
            }

            // 首次打开按画面比例取尺寸，尽量同时满足短边下限和可用区域上限。
            val ratio = aspect.toDouble().takeIf { it.isFinite() && it > 0 } ?: 1.0
            val target = area.height * if (independent || ratio > 1.0) 0.75 else 0.66
            val h = maxOf(target, minimum.toDouble(), minimum / ratio).coerceAtMost(minOf(area.height.toDouble(), area.width / ratio))
            val frame = area.resize((h * ratio).roundToInt(), h.roundToInt(), area, minimum)
            return frame.position(area, 0.75, 0.5)
        }

        private fun MirrorBounds.position(area: MirrorBounds, left: Double, top: Double) = copy(
            x = area.x + ((area.width - width) * left).roundToInt(),
            y = area.y + ((area.height - height) * top).roundToInt(),
        )
    }
}

/** 镜像转横屏时先放大，回到竖屏时恢复原来的状态。手动缩小不会被同方向的消息覆盖。 */
internal class MirrorExpansion(private val autoExpand: Boolean) {
    private var portraitExpanded = false
    private var landscapeExpanded = true
    private var independent = false
    private var landscape = false
    var expanded = false
        private set

    fun enter(independent: Boolean, landscape: Boolean = false) {
        this.independent = independent
        this.landscape = landscape
        expanded = when {
            independent -> autoExpand
            landscape -> landscapeExpanded
            else -> portraitExpanded
        }
    }

    // 按窗口实际显示的方向判断。手机可能仍用横向视频流传回竖屏页面。
    fun requestedBars(minimized: Boolean, fullScreen: Boolean): MirrorBars = when {
        minimized || !expanded || (!independent && !landscape) -> MirrorBars.VISIBLE
        fullScreen -> MirrorBars.FULL
        else -> MirrorBars.HIDE_STATUS
    }

    fun toggle() {
        expanded = !expanded
        if (independent) return
        if (landscape) landscapeExpanded = expanded else portraitExpanded = expanded
    }
}
