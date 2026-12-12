package io.github.dongshull.caro.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AudioTrackBufferGrowthTest {
    @Test
    fun growsOneStepPerNewSampleAndStopsAtCapacity() {
        val growth = AudioTrackBufferGrowth(80, 130, 20)
        assertNull(growth.onUnderruns(0))
        assertEquals(100, growth.onUnderruns(5))
        growth.onResize(100)
        assertNull(growth.onUnderruns(5))
        assertEquals(120, growth.onUnderruns(6))
        growth.onResize(120)
        assertEquals(130, growth.onUnderruns(7))
        growth.onResize(130)
        assertNull(growth.onUnderruns(8))
    }

    @Test
    fun stopsRetryingWhenTheSystemRejectsOrClampsGrowth() {
        for (actual in listOf(-1, 80)) {
            val growth = AudioTrackBufferGrowth(80, 160, 20)
            assertEquals(100, growth.onUnderruns(1))
            growth.onResize(actual)
            assertNull(growth.onUnderruns(2))
        }
    }
}
