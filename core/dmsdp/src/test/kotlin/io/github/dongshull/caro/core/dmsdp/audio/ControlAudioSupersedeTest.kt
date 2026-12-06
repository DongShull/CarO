package io.github.dongshull.caro.core.dmsdp.audio

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ControlAudioSupersedeTest {

    @Test
    fun controlAudioPlaysWhenDataChannelNeverDelivered() {
        assertFalse(ControlAudioSupersede.drop(true, 1_000L, ControlAudioSupersede.NEVER))
    }

    @Test
    fun controlAudioIsDroppedWhileDataChannelIsActive() {
        assertTrue(ControlAudioSupersede.drop(true, 1_000L, 900L))
        assertTrue(
            ControlAudioSupersede.drop(true, 1_000L, 1_000L - ControlAudioSupersede.DATA_ACTIVE_MILLIS),
            "正好卡在时限上也丢",
        )
    }

    @Test
    fun controlAudioResumesAfterDataChannelQuietWindow() {
        assertFalse(ControlAudioSupersede.drop(true, 10_000L, 1_000L))
    }

    @Test
    fun dataChannelPacketsAreNeverDropped() {
        assertFalse(ControlAudioSupersede.drop(false, 1_000L, 900L))
    }
}
