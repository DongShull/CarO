package io.github.dongshull.caro.diagnostics

import io.github.dongshull.caro.projection.HiCarProjectionBackend
import io.github.dongshull.caro.projection.api.ProjectionLogProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionLogArchiverTest {
    private val carPlayProfile = ProjectionLogProfile(
        channelId = "carplay",
        badge = "CarPlay",
        tagPrefixes = setOf("CarO-CarPlay", "xcertplay", "DiPlay", "CarPlay", "AirPlay"),
    )
    private val profiles = listOf(HiCarProjectionBackend.LOG_PROFILE, carPlayProfile)

    @Test
    fun segmentFileNameAndRotationRules() {
        val name = SessionLogArchiver.buildSegmentFileName(1_733_300_000_000L)
        assertTrue(name.startsWith("CarO_"))
        assertTrue(name.endsWith("_运行日志.txt"))

        assertFalse(SessionLogArchiver.shouldRotateSegment(0L, 60_000L, 1024L))
        assertTrue(SessionLogArchiver.shouldRotateSegment(0L, 2L * 60 * 60 * 1000, 1024L))
        assertTrue(SessionLogArchiver.shouldRotateSegment(0L, 1_000L, 3L * 1024 * 1024))
    }

    @Test
    fun automaticAnomalyDetectionCatchesWarningsErrorsAndContentKeywords() {
        val normal = DiagnosticsLogPipeline.parseLine(
            "12-04 16:00:01.001  1000  1001 I CarO-App: 应用冷启动：CarO 0.3.40",
            profiles,
        )
        assertFalse(normal.isAnomaly)
        assertEquals(DiagnosticsLogPipeline.AnomalyLevel.NONE, normal.anomaly)

        val infoTimeout = DiagnosticsLogPipeline.parseLine(
            "12-04 16:00:02.002  1000  1001 I CarO-CarPlay: AirPlay transport error: SocketTimeoutException",
            profiles,
        )
        assertTrue(infoTimeout.isAnomaly)
        assertEquals(DiagnosticsReport.LineKind.WARN, infoTimeout.kind)
        assertTrue(infoTimeout.archivedLine().startsWith("【异常】"))

        val fatal = DiagnosticsLogPipeline.parseLine(
            "12-04 16:00:03.003  1000  1001 E AndroidRuntime: FATAL EXCEPTION: main",
            profiles,
        )
        assertTrue(fatal.isAnomaly)
        assertEquals(DiagnosticsLogPipeline.AnomalyLevel.ERROR, fatal.anomaly)
        assertTrue(fatal.archivedLine().startsWith("【严重异常】"))

        val benignSummary = DiagnosticsLogPipeline.parseLine(
            "12-04 16:00:04.004  1000  1001 I CarO-App: 本时间段未发现异常 error=0",
            profiles,
        )
        assertFalse(benignSummary.isAnomaly)
    }

    @Test
    fun archiveAnomalyStaysRedactedWhenRawDisplayIsRequested() {
        val address = "A1:B2:C3:D4:E5:F6"
        val parsed = DiagnosticsLogPipeline.parseLine(
            "12-04 16:00:04.004  1000  1001 E CarO-App: 蓝牙连接失败 $address",
            profiles,
        )
        assertTrue(parsed.formatted(redact = false).contains(address))
        assertFalse(parsed.archivedLine().contains(address))
        assertTrue(parsed.archivedLine().startsWith("【严重异常】"))
    }

    @Test
    fun archiveHeaderIncludesTimeRangeChannelCountsAndAnomalySummary() {
        val header = SessionLogArchiver.buildArchiveHeader(
            startMillis = 1_733_300_000_000L,
            endMillis = 1_733_301_800_000L,
            appVersion = "0.3.40",
            deviceInfo = "BYD / DiLink",
            totalLines = 42,
            channelCounts = mapOf("App" to 10, "HiCar" to 20, "CarPlay" to 12),
            anomalyCount = 1,
            errorCount = 1,
            anomalies = listOf("【严重异常】12-04 16:05:00.000 E [CarPlay] 解码器异常"),
            envNoiseCount = 5,
        )
        assertTrue(header.contains("运行时间段："))
        assertTrue(header.contains("App 10 行 · HiCar 20 行 · CarPlay 12 行"))
        assertTrue(header.contains("应用异常 1 条（其中严重异常 1 条），已过滤环境噪声 5 条"))
        assertTrue(header.contains("[1] 【严重异常】12-04 16:05:00.000 E [CarPlay] 解码器异常"))
    }
}
