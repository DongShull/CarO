package org.caro.receiver.platform.display

import org.caro.receiver.projection.api.MirrorSize
import org.caro.receiver.vehicle.api.DefaultMirrorFrameSpec
import org.junit.Assert.assertEquals
import org.junit.Test

class MirrorGeometryTest {

    @Test
    fun calculatesInnerScreenSizeSubtractingBorderInsetsAndAligningEven() {
        val full = MirrorSize(1920, 1080)
        val small = MirrorSize(426, 946)
        val noInset = MirrorSurfaceSizing.targetSurfaceSize(
            fullscreen = false,
            fullScreenCanvas = full,
            smallWindowSize = small,
        )
        assertEquals(MirrorSize(426, 946), noInset)

        val withInsets = MirrorSurfaceSizing.calcInnerScreenSize(
            windowSize = MirrorSize(426, 946),
            insets = MirrorFrameInsets(leftPx = 57, topPx = 48, rightPx = 57, bottomPx = 33),
        )
        // 426 - 114 = 312 (even), 946 - 81 = 865 -> aligned even = 864
        assertEquals(MirrorSize(312, 864), withInsets)
    }

    @Test
    fun fullscreenRestoresFullCanvasSize() {
        val full = MirrorSize(1920, 990)
        val result = MirrorSurfaceSizing.targetSurfaceSize(
            fullscreen = true,
            fullScreenCanvas = full,
            smallWindowSize = MirrorSize(364, 810),
        )
        assertEquals(full, result)
    }

    @Test
    fun defaultFrameBoundsProduces426x946On1080pWithStandardBarsAndScalesProportionally() {
        val comp = MirrorFrameGeometry.calcSmallWindowBounds(
            spec = DefaultMirrorFrameSpec,
            screenWidthPx = 1920,
            screenHeightPx = 1080,
            statusBarPx = 44,
            navBarPx = 90,
        )
        assertEquals(MirrorSize(946, 946), comp.bounds)
        val fittedPhone = MirrorSize(1080, 2400).fit(comp.bounds)
        assertEquals(MirrorSize(426, 946), fittedPhone)

        // 720p 车机无硬编码像素，按比例自适应。
        val hd = MirrorFrameGeometry.calcSmallWindowBounds(DefaultMirrorFrameSpec, 1280, 720, statusBarPx = 30, navBarPx = 60)
        assertEquals(MirrorSize(630, 630), hd.bounds)
        assertEquals(MirrorSize(284, 630), MirrorSize(1080, 2400).fit(hd.bounds))

        // 读不到系统栏时走参考比例回退并标明 fallback=true。
        val noBars = MirrorFrameGeometry.calcSmallWindowBounds(DefaultMirrorFrameSpec, 1920, 1080, statusBarPx = 0, navBarPx = 0)
        assertEquals(true, noBars.usedFallback)
        assertEquals(MirrorSize(946, 946), noBars.bounds)
    }
}
