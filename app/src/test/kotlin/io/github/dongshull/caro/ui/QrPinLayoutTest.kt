package io.github.dongshull.caro.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 首页无线卡片里二维码和连接码的尺寸：各种宽高下都放得下，不出现负数。 */
class QrPinLayoutTest {

    @Test
    fun wideCardKeepsBothQrAndPin() {
        // 堆叠布局（约 686dp × 386dp）：优先保连接码尺寸，二维码收紧至 <=210dp。
        val size = QrPinLayout.plan(width = 686f, height = 386f, digits = 6, compact = false)
        assertEquals(210f, QrPinLayout.MAX_QR)
        assertEquals(136f, QrPinLayout.PIN_BOX)
        assertEquals(14f, QrPinLayout.PIN_TOP)
        assertEquals(6f, QrPinLayout.QR_MARGIN)
        assertTrue(size.qr in QrPinLayout.MIN_QR..QrPinLayout.MAX_QR, "二维码 ${size.qr}")
        assertTrue(size.pinBox in QrPinLayout.MIN_PIN..QrPinLayout.PIN_BOX, "连接码方框 ${size.pinBox}")
        assertTrue(size.pinBox >= 95f, "连接码方框应显著放大，实际 ${size.pinBox}")
        assertTrue(6 * (size.pinBox + 2 * size.pinGap) <= 686f + 0.01f, "连接码一行不超宽")
        assertTrue(size.qr + size.pinTop + size.pinBox + 2 * QrPinLayout.QR_MARGIN <= 386f + 0.01f, "竖向放得下")
    }

    @Test
    fun wideSplitGivesFullWidthPinBoxAuthPageSize() {
        // 0.3.52 改进 1：连接码拆出独占全宽行（约 900dp × 420dp，左栏二维码 ~370dp）
        val full = QrPinLayout.planWideSplit(
            cardWidth = 900f,
            qrColumnWidth = 370f,
            totalHeight = 420f,
            digits = 6,
            compact = false,
        )
        assertTrue(full.pinBox >= 130f && full.pinBox <= 140f, "900dp 全宽连接码应达到 130~140dp，实际 ${full.pinBox}")
        assertTrue(full.qr in QrPinLayout.MIN_QR..QrPinLayout.MAX_QR, "二维码保持紧凑，实际 ${full.qr}")
        assertTrue(6 * (full.pinBox + 2 * full.pinGap) <= 900f + 0.01f, "全宽连接码不溢出")
        assertTrue(full.qr + full.pinTop + full.pinBox + 2 * QrPinLayout.QR_MARGIN <= 420f + 0.01f, "竖向不溢出")

        // 矮屏 compact 档同样安全不溢出
        val compact = QrPinLayout.planWideSplit(
            cardWidth = 680f,
            qrColumnWidth = 280f,
            totalHeight = 320f,
            digits = 6,
            compact = true,
        )
        assertEquals(QrPinLayout.PIN_BOX_COMPACT, compact.pinBox)
        assertTrue(compact.qr in QrPinLayout.MIN_QR..QrPinLayout.MAX_QR, "compact 二维码 ${compact.qr}")
        assertTrue(compact.qr + compact.pinTop + compact.pinBox + 2 * QrPinLayout.QR_MARGIN <= 320f + 0.01f)

        // 极矮屏幕先隐藏连接码、保全二维码不低于 FLOOR_QR
        val tiny = QrPinLayout.planWideSplit(
            cardWidth = 600f,
            qrColumnWidth = 250f,
            totalHeight = 120f,
            digits = 6,
            compact = true,
        )
        assertEquals(0f, tiny.pinBox)
        assertTrue(tiny.qr >= QrPinLayout.FLOOR_QR)
    }

    @Test
    fun shortCardDropsPinBeforeShrinkingQrBelowFloor() {
        val size = QrPinLayout.plan(width = 600f, height = 120f, digits = 6, compact = true)
        assertEquals(0f, size.pinBox)
        assertEquals(120f - 2 * QrPinLayout.QR_MARGIN, size.qr)
    }

    @Test
    fun narrowCardHidesPin() {
        // 一行六个方框连最小尺寸都放不下。
        val size = QrPinLayout.plan(width = 200f, height = 600f, digits = 6, compact = false)
        assertEquals(0f, size.pinBox)
        assertTrue(size.qr <= 200f)
    }

    @Test
    fun unboundedHeightUsesWidthAndCap() {
        val size = QrPinLayout.plan(width = 1200f, height = Float.POSITIVE_INFINITY, digits = 6, compact = false)
        assertEquals(QrPinLayout.MAX_QR, size.qr)
        assertEquals(QrPinLayout.PIN_BOX, size.pinBox)
        assertEquals(QrPinLayout.PIN_GAP, size.pinGap)
    }

    @Test
    fun degenerateSpaceNeverGoesNegative() {
        for ((w, h) in listOf(0f to 0f, -5f to 10f, 10f to -5f, 1f to 1f)) {
            val size = QrPinLayout.plan(w, h, digits = 6, compact = true)
            assertTrue(size.qr >= 1f && size.pinBox >= 0f && size.pinGap >= 0f, "$w x $h -> $size")
        }
    }

    @Test
    fun noPinGivesQrAllTheSpace() {
        val size = QrPinLayout.plan(width = 686f, height = 200f, digits = 0, compact = false)
        assertEquals(0f, size.pinBox)
        assertEquals(200f - 2 * QrPinLayout.QR_MARGIN, size.qr)
    }

    @Test
    fun pinRowShrinksToWidth() {
        val (box, gap) = QrPinLayout.pinRow(width = 300f, digits = 6, maxBox = QrPinLayout.PIN_BOX)
        assertTrue(6 * (box + 2 * gap) <= 300f + 0.01f)
        val (wideBox, wideGap) = QrPinLayout.pinRow(width = 2000f, digits = 6, maxBox = QrPinLayout.PIN_BOX)
        assertEquals(QrPinLayout.PIN_BOX, wideBox)
        assertEquals(QrPinLayout.PIN_GAP, wideGap)
    }
}
