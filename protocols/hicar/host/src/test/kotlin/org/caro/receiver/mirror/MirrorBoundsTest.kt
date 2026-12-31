// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.mirror

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MirrorBoundsTest {
    private val area = MirrorBounds(18, 24, 1200, 720)
    private val start = MirrorBounds(218, 144, 400, 300)

    @Test
    fun expandedWindowReclaimsGripIncludingWhenDockRemainsVisible() {
        for (density in listOf(1f, 1.25f, 1.5f, 2.75f)) {
            val small = MirrorDecor(density)
            val expanded = MirrorDecor(density, expanded = true)
            assertEquals(0, expanded.grip)
            assertTrue(small.grip > 0)
            for (bottom in listOf(0, 72)) {
                val original = small.videoArea(1600, 960, bottom = bottom)
                val large = expanded.videoArea(1600, 960, bottom = bottom)
                assertEquals(original.copy(height = original.height + small.grip), large)
                assertEquals(960 - bottom, large.height + expanded.title)
            }
        }
    }

    @Test
    fun expandedLandscapeMirrorFollowsScreenSettingAndRestoresBarsOnReturn() {
        for (full in listOf(false, true)) {
            val mode = MirrorExpansion(autoExpand = false)
            val large = if (full) MirrorBars.FULL else MirrorBars.HIDE_STATUS
            mode.enter(independent = false)
            assertEquals(MirrorBars.VISIBLE, mode.requestedBars(false, full))
            mode.enter(independent = false, landscape = true)
            assertEquals(large, mode.requestedBars(false, full))
            assertEquals(MirrorBars.VISIBLE, mode.requestedBars(true, full))
            assertEquals(large, mode.requestedBars(false, full))
            mode.toggle()
            assertEquals(MirrorBars.VISIBLE, mode.requestedBars(false, full))
            mode.toggle()
            assertEquals(large, mode.requestedBars(false, full))
            mode.enter(independent = false)
            assertEquals(MirrorBars.VISIBLE, mode.requestedBars(false, full))
            mode.toggle()
            assertEquals(MirrorBars.VISIBLE, mode.requestedBars(false, full))
        }
    }

    @Test
    fun smallOrMinimizedWindowsAlwaysReleaseSystemBars() {
        val options = listOf(false, true)
        for (independent in options) for (wide in options) for (full in options) {
            val mode = MirrorExpansion(autoExpand = true)
            mode.enter(independent, wide)
            repeat(2) {
                assertEquals(MirrorBars.VISIBLE, mode.requestedBars(true, full))
                if (!mode.expanded) assertEquals(MirrorBars.VISIBLE, mode.requestedBars(false, full))
                mode.toggle()
            }
        }
    }

    @Test
    fun neverCoverSystemBarsThatRemainVisibleOrReappear() {
        for (bars in MirrorBars.entries) {
            assertEquals(MirrorBars.VISIBLE, bars.confirmed(statusVisible = true, navigationVisible = false))
            assertEquals(MirrorBars.VISIBLE, bars.confirmed(statusVisible = true, navigationVisible = true))
            assertEquals(bars, bars.confirmed(statusVisible = false, navigationVisible = false))
        }
        assertEquals(MirrorBars.HIDE_STATUS, MirrorBars.FULL.confirmed(statusVisible = false, navigationVisible = true))
        assertEquals(MirrorBars.HIDE_STATUS, MirrorBars.HIDE_STATUS.confirmed(statusVisible = false, navigationVisible = true))
        assertEquals(MirrorBars.VISIBLE, MirrorBars.VISIBLE.confirmed(statusVisible = false, navigationVisible = true))
    }

    @Test
    fun legacyImmersiveUsesVisibleFrameEvenWhenStableInsetsStillReserveBothBars() {
        fun actual(frame: MirrorBounds) = MirrorBars.FULL.confirmedFromFrame(frame, 1600, 960)
        val visible = MirrorBounds(0, 0, 1600, 960)
        assertEquals(MirrorBars.VISIBLE, actual(MirrorBounds(0, 72, 1600, 840)))
        assertEquals(MirrorBars.FULL, actual(visible))
        assertEquals(MirrorBars.HIDE_STATUS, actual(visible.copy(height = 912)))
        assertEquals(MirrorBars.HIDE_STATUS, actual(visible.copy(x = 48, width = 1552)))
        assertEquals(MirrorBars.HIDE_STATUS, actual(visible.copy(width = 1552)))
        assertEquals(MirrorBars.VISIBLE, actual(visible.copy(y = 72, height = 888)))
        assertEquals(MirrorBars.VISIBLE, actual(visible.copy(height = 0)))
        assertEquals(MirrorBars.VISIBLE, MirrorBars.FULL.confirmedFromFrame(visible, 0, 0))
    }

    @Test
    fun smallVideoExcludesSystemBarsCutoutAndWindowControls() {
        val decor = MirrorDecor(1.5f)
        val video = decor.videoArea(2048, 1080, left = 52, top = 36, right = 16, bottom = 54)
        assertEquals(MirrorBounds(52, 36, 1968, 924), video)
        assertEquals(2048 - 16, video.x + video.width + decor.side * 2)
        assertEquals(1080 - 54, video.y + video.height + decor.title + decor.grip)
    }

    @Test
    fun legacyAppSizeAndModernInsetsGiveTheSameCanvas() {
        val decor = MirrorDecor(1.25f)
        val legacy = decor.videoArea(1600, 912, top = 72)
        val modern = decor.videoArea(1600, 960, top = 72, bottom = 48)
        assertEquals(MirrorBounds(0, 72, 1590, 785), legacy)
        assertEquals(legacy, modern)
    }

    @Test
    fun bordersRoundSeparatelyLikeTheLayoutAndNeverLeaveAnEmptyCanvas() {
        // 4dp、32dp、12dp 分别取整为 5、36、14，不能先把左右边距合并再取整。
        val decor = MirrorDecor(1.125f)
        assertEquals(MirrorBounds(0, 0, 990, 670), decor.videoArea(1000, 720))
        assertEquals(MirrorBounds(2, 8, 1, 1), decor.videoArea(12, 30, left = 2, top = 8, right = 2))
    }

    @Test
    fun expandedAndDraggedWindowsStayBelowStatusBarWithoutSubtractingNavigationTwice() {
        val app = MirrorBounds(0, 0, 1600, 912)
        val safe = app.belowStatusBar(72)
        assertEquals(MirrorBounds(0, 72, 1600, 840), safe)
        assertEquals(safe, safe.belowStatusBar(72))
        assertEquals(72, start.move(0, 0, safe).y)
        assertEquals(72, start.move(0, 0, app).resize(1800, 1000, safe, 120).y)
        assertEquals(app, app.belowStatusBar(0))
    }

    @Test
    fun independentStartsLargeWithEitherDockSettingAndReentersLargeAfterShrink() {
        val mode = MirrorExpansion(autoExpand = true)
        mode.enter(independent = false)
        mode.enter(independent = true)
        assertTrue(mode.expanded)
        assertEquals(MirrorBars.HIDE_STATUS, mode.requestedBars(minimized = false, fullScreen = false))
        assertEquals(MirrorBars.FULL, mode.requestedBars(minimized = false, fullScreen = true))
        mode.toggle()
        assertTrue(!mode.expanded)
        mode.enter(independent = false)
        assertTrue(!mode.expanded)
        mode.enter(independent = true)
        assertTrue(mode.expanded)
    }

    @Test
    fun manualSmallWindowPreferenceAndPreviousPhoneSizeArePreserved() {
        val mode = MirrorExpansion(autoExpand = false)
        mode.enter(independent = false)
        mode.toggle()
        mode.enter(independent = true)
        assertTrue(!mode.expanded)
        mode.enter(independent = false)
        assertTrue(mode.expanded)
    }

    @Test
    fun widthAndHeightChangeIndependentlyWithoutMovingTheCorner() {
        val wide = start.resize(800, start.height, area, 120)
        assertEquals(start.copy(width = 800), wide)
        assertEquals(wide.copy(height = 152), wide.resize(800, 152, area, 120))
        assertEquals(start.copy(width = 120, height = 600), start.resize(-100, 2000, area, 120))
        assertEquals(start.copy(width = 1000, height = 120), start.resize(2000, 0, area, 120))
    }

    @Test
    fun moveAndResizeRespectInsetsAndTinyAreas() {
        assertEquals(start.copy(x = 18, y = 24), start.move(-50, -90, area))
        val corner = start.move(5000, 5000, area)
        assertEquals(MirrorBounds(818, 444, 400, 300), corner)
        assertEquals(corner, corner.resize(900, 660, area, 120))
        val tiny = MirrorBounds(22, 6, 150, 80)
        assertEquals(tiny, corner.move(800, 400, tiny))
        assertEquals(tiny, corner.resize(400, 300, tiny, 180))
        assertEquals(MirrorBounds(52, 6, 120, 80), corner.resize(1, 1, tiny, 120))
    }

    @Test
    fun firstUseFitsSourceRatioAndStartsRightOfCentre() {
        val phone = MirrorPlacement.restore(area, false, 0.5f, 120, null)
        assertEquals(MirrorBounds(740, 147, 238, 475), phone)
        val independent = MirrorPlacement.restore(area, true, 1.6f, 120, null)
        assertEquals(864, independent.width)
        assertEquals(540, independent.height)
        assertTrue(independent.x > area.x + (area.width - independent.width) / 2)
        assertEquals(area.y + (area.height - independent.height) / 2, independent.y)
    }

    @Test
    fun remembersFreeformSizeAndPositionAcrossResolutionChanges() {
        val saved = MirrorPlacement.encode(area, start)
        assertEquals(start, MirrorPlacement.restore(area, false, 0.5f, 120, saved))
        val larger = MirrorBounds(12, 48, 2400, 1440)
        assertEquals(MirrorBounds(412, 288, 800, 600), MirrorPlacement.restore(larger, false, 1.7f, 120, saved))
        val pinned = MirrorPlacement.encode(area, start.move(5000, 5000, area))
        val smaller = MirrorBounds(30, 26, 480, 240)
        assertEquals(MirrorBounds(350, 146, 160, 120), MirrorPlacement.restore(smaller, false, 0.5f, 120, pinned))
    }

    @Test
    fun rotationAndProjectionModesHaveSeparateRecords() {
        val portrait = MirrorBounds(10, 20, 720, 1200)
        val keys = listOf(area, portrait).flatMap { screen ->
            listOf(
                MirrorPlacement.key(screen, true, 2f),
                MirrorPlacement.key(screen, false, 0.5f),
                MirrorPlacement.key(screen, false, 2f),
            )
        }
        assertEquals(6, keys.distinct().size)
        assertEquals("landscape_phone", MirrorPlacement.key(area, false, 0.5f))
        assertEquals("landscape_independent", MirrorPlacement.key(area, true, 2f))
        assertEquals(MirrorPlacement.key(area, true, 2f), MirrorPlacement.key(area, true, 0.5f))
        assertEquals(MirrorPlacement.key(area, false, 2f), MirrorPlacement.key(MirrorBounds(0, 0, 960, 540), false, 1.8f))
    }

    @Test
    fun widePhoneVideoCannotInheritANarrowSavedWindow() {
        val narrow = MirrorBounds(56, 48, 320, 640)
        val stored = mapOf(MirrorPlacement.key(area, false, .5f) to MirrorPlacement.encode(area, narrow))
        fun load(ratio: Float) = MirrorPlacement.restore(area, false, ratio, 120, stored[MirrorPlacement.key(area, false, ratio)])
        assertEquals(narrow, load(.5f))
        assertEquals(1080, load(2f).width)
        assertEquals(540, load(2f).height)
        assertEquals(narrow, load(.5f))
    }

    @Test
    fun rotatingMirrorEnlargesWithoutEnteringIndependentOrOverwritingManualChoices() {
        val mode = MirrorExpansion(autoExpand = false)
        mode.enter(independent = false)
        assertTrue(!mode.expanded)
        mode.enter(independent = false, landscape = true)
        assertTrue(mode.expanded)
        mode.enter(independent = false)
        assertTrue(!mode.expanded)
        mode.toggle()
        mode.enter(independent = false, landscape = true)
        mode.toggle()
        mode.enter(independent = true, landscape = true)
        assertTrue(!mode.expanded)
        mode.enter(independent = false, landscape = true)
        assertTrue(!mode.expanded)
        mode.enter(independent = false)
        assertTrue(mode.expanded)
    }

    @Test
    fun malformedRecordsFallBackToInitialPlacement() {
        val initial = MirrorPlacement.restore(area, false, 0.5f, 120, null)
        for (bad in listOf("", "0,1", "0,0,0,1", "-1,1,1,1", "0,0,NaN,1", "1,0,1,2", "x,0,1,1")) {
            assertEquals(initial, MirrorPlacement.restore(area, false, 0.5f, 120, bad), bad)
        }
    }
}
