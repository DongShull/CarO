package io.github.dongshull.caro.byd

import io.github.dongshull.caro.core.session.MirrorSize
import org.junit.Assert.assertEquals
import org.junit.Test

class MirrorSurfaceSizingTest {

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
}
