package io.github.gcbond.openhc.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 诊断日志 `logcat -T <timestamp>` 续抓参数与退避策略单测。 */
class LogcatBackoffTest {

    @Test
    fun extractsThreadtimeTimestampAndBuildsContinuationArgs() {
        val sample = "12-05 17:45:12.345  4321  4380 I OpenHC-Wireless: 收到蓝牙连接"
        assertEquals("12-05 17:45:12.345", LogcatBackoff.extractTimestamp(sample))
        assertNull(LogcatBackoff.extractTimestamp("--------- beginning of main"))
        assertNull(LogcatBackoff.extractTimestamp("read: unexpected EOF!"))

        assertEquals(
            listOf("-T", "12-05 17:45:12.345"),
            LogcatBackoff.continuationArgs(sample, "12-05 17:46:00.000"),
        )
        assertEquals(
            listOf("-T", "12-05 17:46:00.000"),
            LogcatBackoff.continuationArgs("--------- beginning of main", "12-05 17:46:00.000"),
        )
        assertEquals(
            listOf("-T", "1"),
            LogcatBackoff.continuationArgs(null, null),
        )
    }

    @Test
    fun filtersDuplicateRestartNoiseAndBacksOff() {
        val sample = "12-05 17:45:12.345  4321  4380 I OpenHC-Wireless: test"
        assertTrue(LogcatBackoff.isNoiseOnRestart("read: unexpected EOF!", tailOnly = true, lastRecordedLine = sample))
        assertTrue(LogcatBackoff.isNoiseOnRestart("--------- beginning of main", tailOnly = true, lastRecordedLine = sample))
        assertTrue(LogcatBackoff.isNoiseOnRestart(sample, tailOnly = true, lastRecordedLine = sample))

        val backoff = LogcatBackoff()
        val first = backoff.onExited(livedMillis = 1_000L, launchFailed = false)
        assertEquals(5_000L, first.delayMillis)
        assertTrue(first.shouldMark)
        val second = backoff.onExited(livedMillis = 1_000L, launchFailed = false)
        assertEquals(10_000L, second.delayMillis)
    }
}
