// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.mirror

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import org.caro.receiver.protocol.hicar.host.R

internal fun mirrorGlyphColor(symbol: Int, enabled: Boolean): Int = when {
    !enabled -> 0xff868e97.toInt()
    symbol == R.string.mirror_enter || symbol == R.string.mirror_exit -> 0xff54c5ff.toInt()
    else -> 0xffdae5ec.toInt()
}

/** 设置图解与悬浮窗共用同一套 24 × 24 图形。 */
internal class MirrorGlyph {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 1.9f
        strokeJoin = Paint.Join.ROUND
        style = Paint.Style.STROKE
    }

    private val path = Path()

    fun draw(canvas: Canvas, symbol: Int, x: Float, y: Float, unit: Float, enabled: Boolean = true) {
        pen.color = mirrorGlyphColor(symbol, enabled)
        val saved = canvas.save()
        canvas.translate(x - 12 * unit, y - 12 * unit)
        canvas.scale(unit, unit)
        when (symbol) {
            R.string.mirror_enter -> drawCast(canvas)
            R.string.mirror_exit, R.string.mirror_restore -> {
                canvas.drawRoundRect(6f, 2f, 18f, 22f, 3f, 3f, pen)
                canvas.drawLine(10f, 18f, 14f, 18f, pen)
            }
            R.string.mirror_wait, R.string.mirror_move -> {
                pen.style = Paint.Style.FILL
                repeat(3) { canvas.drawCircle(5f + 7f * it, 12f, 1.75f, pen) }
                pen.style = Paint.Style.STROKE
            }
            R.string.mirror_stop -> {
                canvas.drawLine(5.5f, 5.5f, 18.5f, 18.5f, pen)
                canvas.drawLine(5.5f, 18.5f, 18.5f, 5.5f, pen)
            }
            R.string.mirror_minimize -> canvas.drawLine(4.5f, 12f, 19.5f, 12f, pen)
            R.string.mirror_expand, R.string.mirror_compact -> {
                drawArrow(canvas, symbol == R.string.mirror_expand)
                canvas.rotate(180f, 12f, 12f)
                drawArrow(canvas, symbol == R.string.mirror_expand)
            }
            R.string.mirror_resize -> {
                canvas.drawLine(11f, 22f, 22f, 11f, pen)
                canvas.drawLine(18f, 22f, 22f, 18f, pen)
            }
        }
        canvas.restoreToCount(saved)
    }

    private fun drawCast(canvas: Canvas) {
        path.rewind()
        path.moveTo(4f, 9f)
        path.arcTo(4f, 5f, 8f, 9f, 180f, 90f, false)
        path.arcTo(16f, 5f, 20f, 9f, 270f, 90f, false)
        path.arcTo(16f, 15f, 20f, 19f, 0f, 90f, false)
        path.lineTo(14f, 19f)
        path.arcTo(-3f, 12f, 11f, 26f, 270f, 90f, true)
        path.arcTo(.5f, 15.5f, 7.5f, 22.5f, 270f, 90f, true)
        canvas.drawPath(path, pen)
        pen.style = Paint.Style.FILL
        canvas.drawCircle(4f, 19f, 1f, pen)
        pen.style = Paint.Style.STROKE
    }

    private fun drawArrow(canvas: Canvas, expand: Boolean) {
        val x = if (expand) 19f else 13.5f
        val y = if (expand) 5f else 10.5f
        path.rewind()
        path.moveTo(if (expand) 13.5f else 19f, y)
        path.lineTo(x, y)
        path.lineTo(x, if (expand) 10.5f else 5f)
        path.moveTo(19f, 5f)
        path.lineTo(13.5f, 10.5f)
        canvas.drawPath(path, pen)
    }
}
