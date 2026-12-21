package io.github.dongshull.caro.byd

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.dongshull.caro.core.session.MirrorSize
import io.github.dongshull.caro.platform.log.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/** 小窗边框各侧内边距（像素），供内屏 Surface 尺寸计算与第 4 组原厂边框共用。 */
internal data class MirrorFrameInsets(
    val leftPx: Int = 0,
    val topPx: Int = 0,
    val rightPx: Int = 0,
    val bottomPx: Int = 0,
)

/** 尺寸公式计算结果与日志快照（照原厂 calcInnerSize 思路）。 */
internal data class MirrorBoundsComputation(
    val bounds: MirrorSize,
    val usedFallback: Boolean,
    val summary: String,
)

/**
 * 镜像小窗原厂几何常量与比例公式（第 4 组与第 2 组共用唯一数据源）：
 * - 1920×1080 典型车机（状态栏 44px + 导航栏 90px）算出可用高度 946px，9:20 手机映射为 426×946 贴左上；
 * - 其他分辨率按状态栏/底栏实时计算，读不到系统栏时按 946/1080 比例回退，不写死固定像素；
 * - 边框：左右 38dp / 上 32dp / 下 22dp，圆角 20dp，阴影 3dp，菜单自动隐藏 3000ms。
 */
internal object MirrorOemFrame {
    const val HORIZONTAL_BORDER_DP = 38f
    const val TOP_BORDER_DP = 32f
    const val BOTTOM_BORDER_DP = 22f
    const val CORNER_RADIUS_DP = 20f
    const val INNER_CORNER_RADIUS_DP = 12f
    const val SHADOW_ELEVATION_DP = 3f
    const val MENU_AUTO_HIDE_MS = 3_000L

    /** 1920×1080 参考屏上 946 / 1080 的高度占比，供读不到系统栏时按比例回退。 */
    const val REF_HEIGHT_RATIO = 946.0 / 1080.0
    const val FALLBACK_SQUARE_RATIO = 0.75

    fun insetsPx(density: Float): MirrorFrameInsets = MirrorFrameInsets(
        leftPx = (HORIZONTAL_BORDER_DP * density).roundToInt(),
        topPx = (TOP_BORDER_DP * density).roundToInt(),
        rightPx = (HORIZONTAL_BORDER_DP * density).roundToInt(),
        bottomPx = (BOTTOM_BORDER_DP * density).roundToInt(),
    )

    @SuppressLint("DiscouragedApi")
    fun readSystemBarPx(context: Context, name: String): Int {
        val resId = context.resources.getIdentifier(name, "dimen", "android")
        return if (resId > 0) context.resources.getDimensionPixelSize(resId) else 0
    }

    /**
     * 按屏幕物理尺寸与系统状态栏/导航栏高度计算小窗外框约束（照原厂 calcInnerSize 思路）：
     * - 读到状态栏或导航栏时：可用高度 = screenH - statusBarPx - navBarPx，并确保不超过屏幕短边；
     * - 均读不到（均为 0）时：回退到原 75% 方形/参考比例并显式标注回退。
     */
    fun calcSmallWindowBounds(
        screenWidthPx: Int,
        screenHeightPx: Int,
        statusBarPx: Int,
        navBarPx: Int,
    ): MirrorBoundsComputation {
        val safeW = screenWidthPx.coerceAtLeast(2)
        val safeH = screenHeightPx.coerceAtLeast(2)
        val hasBars = statusBarPx > 0 || navBarPx > 0
        val usableH: Int
        val usedFallback: Boolean
        if (hasBars) {
            val rawUsable = safeH - statusBarPx - navBarPx
            if (rawUsable >= (safeH * 0.5).roundToInt()) {
                usableH = rawUsable.coerceAtMost(safeH)
                usedFallback = false
            } else {
                usableH = (minOf(safeW, safeH) * FALLBACK_SQUARE_RATIO).roundToInt().coerceAtLeast(1)
                usedFallback = true
            }
        } else {
            // 读不到系统栏时按原厂 946/1080 比例估算（1080p -> 946），并记明回退。
            usableH = (minOf(safeW, safeH) * REF_HEIGHT_RATIO).roundToInt().coerceAtLeast(1)
            usedFallback = true
        }
        val usableW = minOf(usableH, (safeW * 0.85).roundToInt()).coerceAtLeast(1)
        val bounds = MirrorSize(usableW, usableH)
        val summary = "screen=${safeW}x${safeH} statusBar=${statusBarPx}px navBar=${navBarPx}px " +
            "fallback=$usedFallback -> bounds=${bounds.width}x${bounds.height}"
        return MirrorBoundsComputation(bounds, usedFallback, summary)
    }
}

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
