package org.caro.receiver.platform.media

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VideoViewportTest {

    @Test
    fun sameCanvasFitsExpandedCompactAndExtremeWindows() {
        // 只改变本地视频区域，源画布保持不变。奇数像素的余量留在下侧或右侧。
        fun checkFrame(w: Int, h: Int, left: Int, top: Int, right: Int, bottom: Int) {
            val vp = VideoViewport(w, h, 2400, 1080)
            assertEquals(listOf(left, top, right, bottom), listOf(vp.left, vp.top, vp.right, vp.bottom), "${w}x$h")
            assertEquals(vp.left, vp.surfaceLeft)
            assertEquals(vp.width, vp.surfaceWidth)
        }
        checkFrame(1600, 720, 0, 0, 1600, 720)
        checkFrame(533, 361, 0, 60, 533, 300)
        checkFrame(120, 961, 0, 453, 120, 507)
        checkFrame(1367, 90, 583, 0, 783, 90)
    }

    @Test
    fun centeredPortraitUsesTheWholeStreamForDisplayAndTouch() {
        // 原视频中只有第 720..1199 列是竖屏内容。缩小一半，窗口上下各留 30 像素。
        val vp = VideoViewport(240, 600, 1920, 1080, contentWidth = 480)
        assertEquals(listOf(0, 30, 240, 540), listOf(vp.left, vp.top, vp.width, vp.height))
        assertEquals(-360, vp.surfaceLeft)
        assertEquals(960, vp.surfaceWidth)
        assertEquals(1920, vp.videoWidth)
        assertEquals(1080, vp.videoHeight)
        assertEquals(720, vp.videoX(0f))
        assertEquals(960, vp.videoX(120f))
        assertEquals(1199, vp.videoX(239.99f))
        assertEquals(0, vp.videoY(30f))
        assertEquals(1079, vp.videoY(569.99f))
        assertEquals(30f, vp.distanceOutside(120f, 0f))
    }

    @Test
    fun embeddedSideBarsStayOutsideTheTouchArea() {
        val vp = VideoViewport(800, 540, 1920, 1080, contentWidth = 480)
        assertEquals(listOf(280, 0, 240, 540), listOf(vp.left, vp.top, vp.width, vp.height))
        assertEquals(-80, vp.surfaceLeft)
        assertEquals(960, vp.surfaceWidth)
        assertEquals(80f, vp.distanceOutside(200f, 270f))
        assertEquals(80f, vp.distanceOutside(600f, 270f))
        assertEquals(720, vp.videoX(0f))
        assertEquals(1199, vp.videoX(799f))
        assertEquals(960, vp.videoX(400f))
        assertEquals(540, vp.videoY(270f))
    }

    @Test
    fun oddPaddingKeepsTheExtraSourceColumnOnTheRight() {
        val vp = VideoViewport(6, 12, 10, 6, contentWidth = 3)
        assertEquals(-6, vp.surfaceLeft)
        assertEquals(20, vp.surfaceWidth)
        assertEquals(3, vp.videoX(-1f))
        assertEquals(5, vp.videoX(6f))
        val one = vp.copy(contentWidth = 1)
        assertEquals(4, one.videoX(0f))
        assertEquals(4, one.videoX(6f))
        assertFailsWith<IllegalArgumentException> { vp.copy(contentWidth = 0) }
        assertFailsWith<IllegalArgumentException> { vp.copy(contentWidth = 11) }
    }

    @Test
    fun exactFitHasNoBars() {
        val vp = VideoViewport(1920, 1080, 1920, 1080)
        assertEquals(listOf(0, 0, 1920, 1080), listOf(vp.left, vp.top, vp.width, vp.height))
        assertEquals(0, vp.videoX(0f))
        assertEquals(1919, vp.videoX(1919.9f))
        assertEquals(540, vp.videoY(540.5f))
    }

    @Test
    fun widerVideoGetsBarsTopAndBottom() {
        // 1920×720 的宽屏画面放进 1920×1080：上下各 180 像素黑边。
        val vp = VideoViewport(1920, 1080, 1920, 720)
        assertEquals(listOf(0, 180, 1920, 720), listOf(vp.left, vp.top, vp.width, vp.height))
        assertEquals(0, vp.videoY(180f))
        assertEquals(719, vp.videoY(899.9f))
        assertEquals(0f, vp.distanceOutside(960f, 500f))
        assertEquals(30f, vp.distanceOutside(960f, 150f))
        assertEquals(20f, vp.distanceOutside(960f, 920f))
    }

    @Test
    fun tallerVideoGetsBarsLeftAndRight() {
        // 竖屏 1080×2340 放进 1920×1080：高度占满，宽度按比例四舍五入成 498。
        val vp = VideoViewport(1920, 1080, 1080, 2340)
        assertEquals(1080, vp.height)
        assertEquals(498, vp.width)
        assertEquals((1920 - 498) / 2, vp.left)
        assertEquals(0, vp.top)
        assertEquals(0, vp.videoX(vp.left.toFloat()))
        assertEquals(1079, vp.videoX(vp.right - 0.01f))
        assertEquals(2339, vp.videoY(1079.99f))
    }

    @Test
    fun scalesUpSmallVideoAndMapsBackToPixels() {
        // 320×180 放大 6 倍铺满 1920×1080：视图上 6 个像素对应视频 1 个像素。
        val vp = VideoViewport(1920, 1080, 320, 180)
        assertEquals(listOf(0, 0, 1920, 1080), listOf(vp.left, vp.top, vp.width, vp.height))
        assertEquals(0, vp.videoX(5.99f))
        assertEquals(1, vp.videoX(6f))
        assertEquals(160, vp.videoX(960f))
        assertEquals(90, vp.videoY(540f))
    }

    @Test
    fun clampsOutsidePointsToEdgePixels() {
        val vp = VideoViewport(1920, 1080, 1080, 1080)
        assertEquals(420, vp.left)
        assertEquals(0, vp.videoX(0f), "左边黑边钳到第 0 列")
        assertEquals(1079, vp.videoX(1919f), "右边黑边钳到最后一列")
        assertEquals(0, vp.videoY(-50f))
        assertEquals(1079, vp.videoY(5000f))
        assertEquals(0, vp.videoX(Float.NaN))
        assertEquals(50f, vp.distanceOutside(370f, 500f))
        assertEquals(5f, vp.distanceOutside(417f, -4f), "角上按直线距离：3-4-5")
    }

    @Test
    fun equalityDependsOnInputsOnly() {
        assertEquals(VideoViewport(800, 480, 1280, 720), VideoViewport(800, 480, 1280, 720))
        assertFailsWith<IllegalArgumentException> { VideoViewport(0, 480, 1280, 720) }
        assertFailsWith<IllegalArgumentException> { VideoViewport(800, 480, 1280, 0) }
    }
}
