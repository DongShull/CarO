package io.github.dongshull.caro.byd

import android.os.Handler
import android.os.Looper
import io.github.dongshull.caro.core.session.MirrorSize
import io.github.dongshull.caro.platform.log.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 小窗边框各侧内边距（像素），供内屏 Surface 尺寸计算与第 4 组原厂边框共用。 */
internal data class MirrorFrameInsets(
    val leftPx: Int = 0,
    val topPx: Int = 0,
    val rightPx: Int = 0,
    val bottomPx: Int = 0,
)

/**
 * 镜像小窗内屏 Surface 尺寸计算（照原厂 calcSurfaceSize / setInnerScreenSize 思路）：
 * - 全屏或断开态（stateCode 2 / 10）返回完整应用区画布尺寸 [fullScreenCanvas]；
 * - 小窗态（stateCode 1 / 3 / 6）由窗口外尺寸扣除边框得到实际内屏像素尺寸，并按 2 像素对齐以适配硬件编码/解码器。
 */
internal object MirrorSurfaceSizing {
    fun calcInnerScreenSize(
        windowSize: MirrorSize,
        insets: MirrorFrameInsets = MirrorFrameInsets(),
    ): MirrorSize {
        val rawW = (windowSize.width - insets.leftPx - insets.rightPx).coerceAtLeast(2)
        val rawH = (windowSize.height - insets.topPx - insets.bottomPx).coerceAtLeast(2)
        val alignedW = (rawW and 1.inv()).coerceAtLeast(2)
        val alignedH = (rawH and 1.inv()).coerceAtLeast(2)
        return MirrorSize(alignedW, alignedH)
    }

    fun targetSurfaceSize(
        fullscreen: Boolean,
        fullScreenCanvas: MirrorSize,
        smallWindowSize: MirrorSize,
        insets: MirrorFrameInsets = MirrorFrameInsets(),
    ): MirrorSize = if (fullscreen) {
        fullScreenCanvas
    } else {
        calcInnerScreenSize(smallWindowSize, insets)
    }
}

/**
 * 镜像 Surface 尺寸同步桥接：
 * - 活跃的投屏视图（页内 [ProjectionView] 或系统悬浮窗内的 [ProjectionView]）挂载后向此桥注册当前 [SurfaceApplier]；
 * - [MirrorController] 在发送 546 回包之前同步切到主线程执行 `SurfaceHolder.setFixedSize` / `setSizeFromLayout`
 *   （最多等待 [SYNC_APPLY_TIMEOUT_MS]，保证先改 Surface 再发 546 且绝不死锁）。
 */
internal object MirrorSurfaceBridge {
    fun interface SurfaceApplier {
        /** [fixedSize] 为 null 表示恢复跟随布局全屏尺寸；非 null 表示按指定像素固定 Surface 缓冲区尺寸。 */
        fun applySurfaceSize(fixedSize: MirrorSize?, reason: String)
    }

    private const val TAG = "CarO-MirrorSurface"
    private const val SYNC_APPLY_TIMEOUT_MS = 150L
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val activeApplier = AtomicReference<SurfaceApplier?>(null)
    @Volatile
    private var pendingDesired: Pair<MirrorSize?, String>? = null

    fun register(applier: SurfaceApplier) {
        activeApplier.set(applier)
        val desired = pendingDesired ?: return
        runOnMainAsync {
            if (activeApplier.get() === applier) {
                applier.applySurfaceSize(desired.first, "viewAttached:${desired.second}")
            }
        }
    }

    fun unregister(applier: SurfaceApplier) {
        activeApplier.compareAndSet(applier, null)
    }

    fun clearDesired() {
        pendingDesired = null
    }

    /**
     * 同步请求更新当前活跃 Surface 尺寸：主线程直接执行，非主线程投递主线程并最多等 [SYNC_APPLY_TIMEOUT_MS]。
     * 返回 true 表示当前已有活跃视图并已完成调用；false 表示视图尚未挂载（已记录期望值待挂载立即补齐）。
     */
    fun applySync(fixedSize: MirrorSize?, reason: String): Boolean {
        pendingDesired = fixedSize to reason
        val applier = activeApplier.get() ?: return false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { applier.applySurfaceSize(fixedSize, reason) }
                .onFailure { Log.w(TAG, "同步设置 Surface 尺寸异常：$reason ${it.message}") }
            return true
        }
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                if (activeApplier.get() === applier) {
                    applier.applySurfaceSize(fixedSize, reason)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "主线程设置 Surface 尺寸异常：$reason ${t.message}")
            } finally {
                latch.countDown()
            }
        }
        val done = runCatching { latch.await(SYNC_APPLY_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!done) Log.w(TAG, "主线程同步设置 Surface 尺寸超过 ${SYNC_APPLY_TIMEOUT_MS}ms（reason=$reason），继续回包避免阻塞")
        return true
    }

    private fun runOnMainAsync(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }
}
