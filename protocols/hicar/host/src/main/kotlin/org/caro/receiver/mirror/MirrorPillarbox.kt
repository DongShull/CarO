// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.mirror

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Surface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

/** 只识别和原手机比例一致、两侧对称的竖屏。纯黑帧、过场和普通电影的黑边不应触发缩窗。 */
internal class PhoneEdges(private val fraction: Float, wasPortrait: Boolean = false) {
    private var hits = 0
    private var portrait = wasPortrait

    /** Surface 恢复时可能还没有首帧。中断连续计数，但不能据此认定已转回横屏。 */
    fun missingFrame(): Boolean {
        hits = 0
        return portrait
    }

    fun observe(bright: (Int, Int) -> Boolean): Boolean {
        val edge = ((1f - fraction) * COLS / 2).roundToInt()
        if (edge !in 3 until COLS / 2 - 3) return false
        var left = 0
        var right = 0
        for (x in 0 until COLS) {
            val distance = minOf(x, COLS - x - 1)
            if (distance >= edge + 2) continue
            var count = 0
            for (y in 0 until ROWS) if (bright(x, y)) count++
            if (distance < edge - 1 && count != 0) {
                hits = 0
                portrait = false
                return false
            }
            if (distance >= edge) {
                if (x < COLS / 2) left += count else right += count
            }
        }
        hits = if (left >= 4 && right >= 4) minOf(3, hits + 1) else 0
        if (hits == 3) portrait = true
        return portrait
    }

    companion object {
        const val COLS = 96
        const val ROWS = 40

        fun centeredWidth(width: Int, height: Int, phoneAspect: Float): Int {
            if (width <= height || height <= 0 || phoneAspect !in 0.3f..0.85f) return width
            if (abs(height.toFloat() / width - phoneAspect) > 0.015f) return width
            return (height * phoneAspect).roundToInt().coerceIn(1, width)
        }
    }
}

/** 有些手机转横后不再通知转向，仍用横屏流传竖屏。只在这种流上低频核对边界，不保存画面。 */
internal class MirrorPillarbox(
    private val surface: () -> Surface?,
    private val changed: (Boolean) -> Unit,
) {
    private var job: Job? = null
    private var fraction = 0f

    fun watch(next: Float, centered: Boolean = false) {
        if (fraction == next) return
        fraction = next
        job?.cancel()
        if (next <= 0f || Build.VERSION.SDK_INT < 24) return
        val edges = PhoneEdges(next, centered)
        job = CoroutineScope(Dispatchers.Main).launch {
            var portrait = centered
            while (isActive) {
                delay(if (portrait) 340L else 480L)
                val source = surface()
                val detected = if (source != null && source.isValid) {
                    withContext(Dispatchers.Default) { sample(source, edges) }
                } else null
                val narrow = detected ?: edges.missingFrame()
                if (narrow != portrait) {
                    portrait = narrow
                    changed(narrow)
                }
            }
        }
    }

    @androidx.annotation.RequiresApi(24)
    private suspend fun sample(source: Surface, edges: PhoneEdges): Boolean? =
        suspendCancellableCoroutine { continuation ->
            val bitmap = Bitmap.createBitmap(PhoneEdges.COLS, PhoneEdges.ROWS, Bitmap.Config.ARGB_8888)
            try {
                PixelCopy.request(source, bitmap, { result ->
                    val detected = if (result == PixelCopy.SUCCESS && continuation.isActive) {
                        edges.observe { x, y ->
                            val rgb = bitmap.getPixel(x, y)
                            (rgb and 0x00e0e0e0) != 0
                        }
                    } else null
                    bitmap.recycle()
                    continuation.resume(detected)
                }, Handler(Looper.getMainLooper()))
            } catch (_: RuntimeException) {
                // 视图刚被收起，Surface 可能已失效。
                bitmap.recycle()
                continuation.resume(null)
            }
        }
}
