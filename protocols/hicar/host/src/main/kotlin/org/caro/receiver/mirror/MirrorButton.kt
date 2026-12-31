// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.mirror

import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.RippleDrawable
import android.view.View
import org.caro.receiver.protocol.hicar.host.R

/** 图标都使用同一个 24 × 24 的坐标系。 */
internal class MirrorButton(context: Context, icon: Int) : View(context) {
    var symbol = icon
        set(value) {
            field = value
            contentDescription = context.getString(value)
            invalidate()
        }

    private val glyph = MirrorGlyph()

    init {
        symbol = icon
        background = RippleDrawable(android.content.res.ColorStateList.valueOf(0x40ffffff), null, null)
        isFocusable = true
    }

    fun setAvailable(available: Boolean) {
        isEnabled = available
        isClickable = available
        isFocusable = available
    }

    // 按下后手机可能收回切换许可，此时也不能执行已排队的点击。
    override fun performClick(): Boolean = isEnabled && isClickable && super.performClick()

    override fun onDraw(canvas: Canvas) {
        val density = resources.displayMetrics.density
        val unit = when (symbol) {
            R.string.mirror_move, R.string.mirror_wait -> 16f * density / 18f * .9f
            else -> minOf(16.8f * density, width.toFloat(), height.toFloat()) / 24f
        }
        glyph.draw(canvas, symbol, width * .5f, height * .5f, unit, enabled = isEnabled)
    }
}
