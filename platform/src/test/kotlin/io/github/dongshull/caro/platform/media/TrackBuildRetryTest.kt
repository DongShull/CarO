package io.github.dongshull.caro.platform.media

import io.github.dongshull.caro.platform.media.PcmTrack.Mode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrackBuildRetryTest {
    @Test
    fun fallsBackFromPerformanceModeBeforeReplacingExtendedAttributes() {
        val attempts = mutableListOf<Mode>()
        val (track, mode) = PcmTrack.buildWithFallback(lowLatency = true, extended = true) {
            attempts += it
            if (it != Mode.STANDARD) throw UnsupportedOperationException()
            "track"
        }
        assertEquals(listOf(Mode.LOW_LATENCY, Mode.DEFAULT, Mode.STANDARD), attempts)
        assertEquals("track", track)
        assertEquals(Mode.STANDARD, mode)
    }

    @Test
    fun propagatesTheLastFailureWithoutRepeatingStandardAttributes() {
        val attempts = mutableListOf<Mode>()
        val failure = assertFailsWith<UnsupportedOperationException> {
            PcmTrack.buildWithFallback(lowLatency = true, extended = false) {
                attempts += it
                throw UnsupportedOperationException(it.name)
            }
        }
        assertEquals(listOf(Mode.LOW_LATENCY, Mode.DEFAULT), attempts)
        assertEquals(Mode.DEFAULT.name, failure.message)
    }

    @Test
    fun backsOffUntilTheFifthConsecutiveFailureAndSuccessResetsTheBudget() {
        val retry = TrackBuildRetry()
        var now = -1L
        assertTrue(retry.canAttempt(now))
        repeat(4) { attempt ->
            assertFalse(retry.onFailure(now))
            now += 100_000_000L shl attempt
            assertFalse(retry.canAttempt(now - 1))
            assertTrue(retry.canAttempt(now))
        }
        assertTrue(retry.onFailure(now))
        retry.onSuccess()
        assertTrue(retry.canAttempt(now))
        assertFalse(retry.onFailure(now))
        assertTrue(retry.canAttempt(now + 100_000_000L))
    }
}
