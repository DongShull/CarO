package io.github.dongshull.caro.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    @Test
    fun reservedInitialAcceptsHalRoundUpBelowCapacityWithoutRebuilding() {
        val capacity = 4_800 + 3_840
        assertTrue(AudioTrackBufferGrowth.acceptsReservedInitial(actualFrames = 4_800, capacityFrames = capacity))
        // HAL 向上对齐到硬件周期后略高于 initialFrames，只要仍小于预留容量就应直接复用。
        assertTrue(AudioTrackBufferGrowth.acceptsReservedInitial(actualFrames = 5_120, capacityFrames = capacity))
        assertFalse(AudioTrackBufferGrowth.acceptsReservedInitial(actualFrames = 0, capacityFrames = capacity))
        assertFalse(AudioTrackBufferGrowth.acceptsReservedInitial(actualFrames = -1, capacityFrames = capacity))
        assertFalse(AudioTrackBufferGrowth.acceptsReservedInitial(actualFrames = capacity, capacityFrames = capacity))
    }
}
