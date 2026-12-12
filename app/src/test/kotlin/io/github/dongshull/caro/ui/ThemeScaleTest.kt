package io.github.dongshull.caro.ui

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 主题色板统一品牌蓝与四档等比缩放规则的单测。 */
class ThemeScaleTest {

    @Test
    fun brandAccentUnifiedToLogoBlue() {
        val snapshot = Snapshot.takeMutableSnapshot()
        try {
            snapshot.enter {
                for (dark in listOf(true, false)) {
                    Palette.dark = dark
                    assertEquals(Color(0xFF4D6BFE), Palette.Accent, "dark=$dark Accent 应统一为 #4D6BFE")
                    assertEquals(Color(0xFF60A5FA), Palette.BrandStart, "dark=$dark BrandStart 应为 #60A5FA")
                    assertEquals(Color(0xFF2E54D4), Palette.BrandInner, "dark=$dark BrandInner 应为 #2E54D4")
                    assertEquals(Color(0xFF4D6BFE), Palette.On, "dark=$dark 主按钮色应统一为 #4D6BFE")
                }
            }
        } finally {
            snapshot.dispose()
        }
    }

    @Test
    fun screenTiersMatchFourTargetDevices() {
        val civic = UiScale.from(1024f, 600f)
        assertEquals(ScreenTier.COMPACT_CAR, civic.tier)
        assertFalse(civic.compact)
        assertTrue(civic.factor in 0.78f..0.82f, "1024×600 因子应约 0.80，实际 ${civic.factor}")

        val standard = UiScale.from(1280f, 720f)
        assertEquals(ScreenTier.STANDARD, standard.tier)
        assertFalse(standard.compact)
        assertEquals(1.0f, standard.factor, 0.001f)

        val tablet = UiScale.from(1920f, 1200f)
        assertEquals(ScreenTier.LARGE_TABLET, tablet.tier)
        assertFalse(tablet.compact)
        assertTrue(tablet.factor > 1.2f && tablet.factor <= 1.32f, "大平板应适度放大并留白，实际 ${tablet.factor}")

        val phoneLandscape = UiScale.from(844f, 390f)
        assertEquals(ScreenTier.ULTRA_WIDE_SHORT, phoneLandscape.tier)
        assertTrue(phoneLandscape.compact)
        assertTrue(phoneLandscape.factor in 0.56f..0.66f, "手机横屏应紧凑防裁切，实际 ${phoneLandscape.factor}")
    }

    @Test
    fun typographyScaleMatchesPrototypeAt1280() {
        val standard = UiScale.from(1280f, 720f)
        val titleSp = UiType.heroTitle(standard).fontSize.value
        val bodySp = UiType.heroBody(standard).fontSize.value
        val auxSp = UiType.aux(standard).fontSize.value

        assertEquals(43.52f, titleSp, 0.2f)
        assertEquals(16.0f, bodySp, 0.1f)
        assertEquals(14.08f, auxSp, 0.2f)
        assertTrue(titleSp / bodySp >= 2.7f, "大标题与正文比值应接近 3 倍，实际 ${titleSp / bodySp}")
    }

    @Test
    fun degenerateScreenSizesStayClampedAndSafe() {
        val tiny = UiScale.from(0f, 0f)
        assertTrue(tiny.factor >= 0.56f)
        assertTrue(UiType.heroTitle(tiny).fontSize.value >= 24f)
        assertTrue(UiType.heroBody(tiny).fontSize.value >= 12f)
        assertTrue(UiType.aux(tiny).fontSize.value >= 11f)
    }

    @Test
    fun faintTextMeetsWcagAaContrastInBothThemes() {
        fun contrast(fg: Color, bg: Color): Float {
            val l1 = fg.luminance()
            val l2 = bg.luminance()
            val hi = maxOf(l1, l2)
            val lo = minOf(l1, l2)
            return (hi + 0.05f) / (lo + 0.05f)
        }

        val snapshot = Snapshot.takeMutableSnapshot()
        try {
            snapshot.enter {
                for (dark in listOf(true, false)) {
                    Palette.dark = dark
                    for (surface in listOf(Palette.Background, Palette.Card, Palette.CardElevated)) {
                        val ratio = contrast(Palette.Faint, surface)
                        assertTrue(
                            ratio >= 4.5f,
                            "dark=$dark Palette.Faint 对比度应达到 WCAG AA >=4.5:1，实际 ${"%.2f".format(ratio)}",
                        )
                    }
                }
            }
        } finally {
            snapshot.dispose()
        }
    }
}
