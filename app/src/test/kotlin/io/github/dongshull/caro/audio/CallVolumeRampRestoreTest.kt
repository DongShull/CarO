package io.github.dongshull.caro.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CallVolumeRampRestoreTest {

    @Test
    fun restoresMusicBaselineWhenClosedAtHangupLowStart() {
        val ramp = ActiveStreamRamp(
            stream = 3, // AudioManager.STREAM_MUSIC
            targetVolume = 13,
            lastWrittenVolume = 10,
        )
        assertEquals(13, ramp.restoreVolumeIfUnmodified(actualVolume = 10))
    }

    @Test
    fun restoresTargetAfterIntermediateRampStep() {
        val initial = ActiveStreamRamp(
            stream = 0, // AudioManager.STREAM_VOICE_CALL
            targetVolume = 24,
            lastWrittenVolume = 16,
        )
        val mid = initial.withLastWritten(19)
        assertEquals(24, mid.restoreVolumeIfUnmodified(actualVolume = 19))
    }

    @Test
    fun skipsRestoreWhenUserManuallyChangedVolume() {
        val ramp = ActiveStreamRamp(
            stream = 3,
            targetVolume = 13,
            lastWrittenVolume = 11,
        )
        // 用户把音量旋钮调到 8 或 18，与最后写入值 11 不同，关闭时必须尊重用户选择。
        assertNull(ramp.restoreVolumeIfUnmodified(actualVolume = 8))
        assertNull(ramp.restoreVolumeIfUnmodified(actualVolume = 18))
    }

    @Test
    fun skipsRestoreWhenAlreadyAtTargetBaseline() {
        val ramp = ActiveStreamRamp(
            stream = 3,
            targetVolume = 13,
            lastWrittenVolume = 13,
        )
        assertNull(ramp.restoreVolumeIfUnmodified(actualVolume = 13))
    }
}
