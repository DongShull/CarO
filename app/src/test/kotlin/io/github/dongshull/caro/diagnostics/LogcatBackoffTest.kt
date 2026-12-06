package io.github.dongshull.caro.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 诊断日志 `logcat -T <timestamp>` 续抓参数与退避策略单测。 */
class LogcatBackoffTest {

    @Test
    fun extractsThreadtimeTimestampAndBuildsContinuationArgs() {
        val sample = "12-05 17:45:12.345  4321  4380 I CarO-Wireless: 收到蓝牙连接"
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
        val sample = "12-05 17:45:12.345  4321  4380 I CarO-Wireless: test"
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

    @Test
    fun restartDeduplicatorSkipsSameMillisecondSiblingsWithoutDroppingNewLines() {
        val l1 = "12-05 17:45:12.345  4321  4380 I CarO-Wireless: line 1"
        val l2 = "12-05 17:45:12.345  4321  4380 I CarO-Wireless: line 2"
        val l3 = "12-05 17:45:12.345  4321  4380 I CarO-Wireless: line 3"
        val l4 = "12-05 17:45:12.345  4321  4380 I CarO-Wireless: line 4 new"
        val l5 = "12-05 17:45:12.346  4321  4380 I CarO-Wireless: line 5 next ms"

        val dedup = LogcatBackoff.RestartDeduplicator(tailOnly = true, lastRecordedLine = l3)
        assertTrue(dedup.shouldSkip("--------- beginning of main"))
        assertTrue(dedup.shouldSkip(l1))
        assertTrue(dedup.shouldSkip(l2))
        assertTrue(dedup.shouldSkip(l3))
        assertTrue(!dedup.shouldSkip(l4), "锚点之后的同毫秒新行必须保留")
        assertTrue(!dedup.shouldSkip(l5), "更晚时间戳的新行必须保留")

        // 若锚点已被 logcat -c 清掉，遇到更晚时间戳（含跨年）立即放行。
        val yearWrap = LogcatBackoff.RestartDeduplicator(
            tailOnly = true,
            lastRecordedLine = "12-31 23:59:59.999  100  100 I Tag: old year",
        )
        assertTrue(!yearWrap.shouldSkip("01-01 00:00:00.001  100  100 I Tag: new year"))
    }

    @Test
    fun downgradesRoutineEofWithOutputAndEscalatesOnlyOnRepeatedEmptyEof() {
        val backoff = LogcatBackoff()
        val normalEof = backoff.onExited(livedMillis = 15_000L, launchFailed = false, unexpectedEof = true, linesProduced = 42)
        assertTrue(normalEof.isEnvNoise)
        assertTrue(!normalEof.escalateToAnomaly)
        assertTrue(!normalEof.shouldMark)
        assertEquals(0, backoff.consecutiveEmptyEof)

        val empty1 = backoff.onExited(livedMillis = 2_000L, launchFailed = false, unexpectedEof = true, linesProduced = 0)
        assertTrue(empty1.isEnvNoise)
        assertTrue(!empty1.escalateToAnomaly)
        assertTrue(!empty1.shouldMark)

        val empty2 = backoff.onExited(livedMillis = 2_000L, launchFailed = false, unexpectedEof = true, linesProduced = 0)
        assertTrue(empty2.isEnvNoise)
        assertTrue(!empty2.escalateToAnomaly)

        val empty3 = backoff.onExited(livedMillis = 2_000L, launchFailed = false, unexpectedEof = true, linesProduced = 0)
        assertTrue(!empty3.isEnvNoise)
        assertTrue(empty3.escalateToAnomaly)
        assertTrue(empty3.shouldMark)
    }
}
