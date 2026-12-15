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
        assertTrue(formatted.toByteArray(Charsets.UTF_16LE).size <= 255)
    }

    @Test
    fun acceptedValidatesZeroVendorReturnCodeAndClearingMode() {
        assertTrue(BydClusterSongController.accepted("source=0\nstate=0\ntext=0", clearing = false))
        assertTrue(BydClusterSongController.accepted("source=-2147482648\nstate=0\ntext=-2147482648", clearing = false))
        assertFalse(BydClusterSongController.accepted("source=0\nstate=-1\ntext=0", clearing = false))
        assertFalse(BydClusterSongController.accepted("write=ERR SecurityException", clearing = false))
        assertTrue(BydClusterSongController.accepted("state=0", clearing = true))
        assertFalse(BydClusterSongController.accepted("source=0\nstate=0", clearing = true))
    }
}
