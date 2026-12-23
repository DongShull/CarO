package io.github.dongshull.caro.byd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BydClusterSongControllerTest {

    @Test
    fun formatSongTextFormatsTitleArtistAndCapsUtf16LeLength() {
        assertNull(BydClusterSongController.formatSongText(null, "周杰伦"))
        assertNull(BydClusterSongController.formatSongText("   ", "周杰伦"))
        assertEquals("晴天", BydClusterSongController.formatSongText(" 晴天 ", null))
        assertEquals("晴天 — 周杰伦", BydClusterSongController.formatSongText("晴天", "周杰伦"))

        val longTitle = "歌".repeat(200)
        val formatted = BydClusterSongController.formatSongText(longTitle, "歌手")!!
        assertTrue(formatted.toByteArray(Charsets.UTF_16LE).size <= 96, "应截断在 BYD MCU 96 字节上限内")
        assertEquals(50, BydClusterSongController.computeProgressPercent(90, 180))
        assertEquals(0, BydClusterSongController.computeProgressPercent(-5, 180))
        assertEquals(100, BydClusterSongController.computeProgressPercent(220, 180))
        assertNull(BydClusterSongController.computeProgressPercent(10, 0))
    }

    @Test
    fun acceptedValidatesZeroVendorReturnCodeAndClearingMode() {
        assertTrue(
            BydClusterSongController.accepted(
                "cmd=43e00030/43e0000a/43fb1008\nsource=0\nbroadcast=0\nstate=0\ntext=0\nsinger=0\nprogress=0",
                clearing = false,
            ),
        )
        assertTrue(BydClusterSongController.accepted("source=0\nstate=0\ntext=0", clearing = false))
        assertTrue(BydClusterSongController.accepted("source=-2147482648\nstate=0\ntext=-2147482648", clearing = false))
        assertFalse(BydClusterSongController.accepted("source=0\nstate=-1\ntext=0", clearing = false))
        assertFalse(BydClusterSongController.accepted("write=ERR SecurityException", clearing = false))
        assertTrue(BydClusterSongController.accepted("cmd=43e00030/43e0000a/43fb1008\nstate=0", clearing = true))
        assertFalse(BydClusterSongController.accepted("source=0\nstate=0", clearing = true))
    }
}
