package io.github.dongshull.caro.audio

import kotlin.test.Test
import kotlin.test.assertEquals

class MicWatchdogPolicyTest {
    @Test
    fun recoveryBackoffDoublesAndCaps() {
        assertEquals(0L, MicWatchdogPolicy.recoveryBackoffMillis(0))
        assertEquals(500L, MicWatchdogPolicy.recoveryBackoffMillis(1))
        assertEquals(1_000L, MicWatchdogPolicy.recoveryBackoffMillis(2))
        assertEquals(2_000L, MicWatchdogPolicy.recoveryBackoffMillis(3))
        assertEquals(8_000L, MicWatchdogPolicy.recoveryBackoffMillis(10), "封顶 8 秒，避免长退避让通话长时间没麦克风")
    }

    @Test
    fun zeroSignalRotatesToTheOtherSource() {
        assertEquals(1, MicWatchdogPolicy.nextSourceRotation(0))
        assertEquals(0, MicWatchdogPolicy.nextSourceRotation(1))
    }
}
