package io.github.dongshull.caro.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VideoPlayoutClockTest {
    @Test
    fun burstAfterScanIsStillScheduledAtSourceCadence() {
        val clock = VideoPlayoutClock()
        assertEquals(1310L, clock.dueAt(1000, 0))
        assertEquals(1326L, clock.dueAt(1300, 16_000))
        assertEquals(1342L, clock.dueAt(1300, 32_000))
    }

    @Test
    fun adaptsToLatePacketsAndResetsOnNewStream() {
        val clock = VideoPlayoutClock()
        clock.dueAt(1000, 0)
        val lateDue = clock.dueAt(1330, 16_000)
        assertTrue(lateDue >= 1330L)
        assertTrue(clock.dueAt(1330, 32_000) >= lateDue)
        clock.reset()
        assertEquals(2310L, clock.dueAt(2000, 0))
    }
}
