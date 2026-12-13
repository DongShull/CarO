package io.github.dongshull.caro.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RetryCounterTest {

    @Test
    fun countsUpWithExponentialBackoffCapsAtLimitAndResetsOnSuccess() {
        val counter = RetryCounter(
            name = "日志上报",
            maxRetries = 3,
            baseDelayMillis = 1_000L,
            maxDelayMillis = 3_000L,
            backoffMultiplier = 2,
        )
        assertIs<RetryCounter.Gate.Allowed>(counter.canAttempt(0L))

        val d1 = assertIs<RetryCounter.Decision.Retry>(counter.onFailure("timeout", nowMillis = 100L))
        assertEquals(1, d1.retryNumber)
        assertEquals(1_000L, d1.delayMillis)
        assertIs<RetryCounter.Gate.Backoff>(counter.canAttempt(500L))
        assertIs<RetryCounter.Gate.Allowed>(counter.canAttempt(1_100L))

        val d2 = assertIs<RetryCounter.Decision.Retry>(counter.onFailure("timeout", nowMillis = 1_100L))
        assertEquals(2, d2.retryNumber)
        assertEquals(2_000L, d2.delayMillis)

        val d3 = assertIs<RetryCounter.Decision.Retry>(counter.onFailure("timeout", nowMillis = 3_100L))
        assertEquals(3, d3.retryNumber)
        assertEquals(3_000L, d3.delayMillis, "退避时长应封顶于 maxDelayMillis")

        val d4 = assertIs<RetryCounter.Decision.Exhausted>(counter.onFailure("timeout", nowMillis = 6_100L))
        assertEquals(4, d4.failures)
        assertFalse(d4.nonRetryable)
        assertTrue(counter.exhausted)
        assertIs<RetryCounter.Gate.Exhausted>(counter.canAttempt(999_999L))

        val cleared = counter.onSuccess()
        assertEquals(4, cleared)
        assertEquals(0, counter.failures)
        assertFalse(counter.exhausted)
        assertIs<RetryCounter.Gate.Allowed>(counter.canAttempt(0L))
    }

    @Test
    fun nonRetryableFailureExhaustsImmediately() {
        val counter = RetryCounter(name = "日志上报", maxRetries = 2, baseDelayMillis = 1_000L)
        val decision = assertIs<RetryCounter.Decision.Exhausted>(
            counter.onFailure("HTTP 403", nowMillis = 0L, retryable = false),
        )
        assertTrue(decision.nonRetryable)
        assertEquals(1, decision.failures)
        assertTrue(counter.exhausted)
        assertTrue("不可重试" in decision.describe())
    }

    @Test
    fun diagnosticsReporterRetryableStatusClassification() {
        assertTrue(DiagnosticsReporter.isRetryableStatus(408))
        assertTrue(DiagnosticsReporter.isRetryableStatus(500))
        assertTrue(DiagnosticsReporter.isRetryableStatus(502))
        assertTrue(DiagnosticsReporter.isRetryableStatus(503))
        assertFalse(DiagnosticsReporter.isRetryableStatus(201))
        assertFalse(DiagnosticsReporter.isRetryableStatus(401))
        assertFalse(DiagnosticsReporter.isRetryableStatus(403))
        assertFalse(DiagnosticsReporter.isRetryableStatus(404))
        assertFalse(DiagnosticsReporter.isRetryableStatus(413))
        assertFalse(DiagnosticsReporter.isRetryableStatus(429))
    }
}
