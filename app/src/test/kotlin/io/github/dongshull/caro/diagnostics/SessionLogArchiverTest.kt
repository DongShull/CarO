package io.github.dongshull.caro.diagnostics

import io.github.dongshull.caro.projection.HiCarProjectionBackend
import io.github.dongshull.caro.projection.api.ProjectionLogProfile
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionLogArchiverTest {
    @get:Rule
    val temp = TemporaryFolder()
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
        assertTrue(infoTimeout.archivedLine(true).startsWith("【异常】"))

        val fatal = DiagnosticsLogPipeline.parseLine(
            "12-04 16:00:03.003  1000  1001 E AndroidRuntime: FATAL EXCEPTION: main",
            profiles,
        )
        assertTrue(fatal.isAnomaly)
        assertEquals(DiagnosticsLogPipeline.AnomalyLevel.ERROR, fatal.anomaly)
        assertTrue(fatal.archivedLine(true).startsWith("【严重异常】"))

        val benignSummary = DiagnosticsLogPipeline.parseLine(
            "12-04 16:00:04.004  1000  1001 I CarO-App: 本时间段未发现异常 error=0",
            profiles,
        )
        assertFalse(benignSummary.isAnomaly)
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
            redacted = true,
        )
        assertTrue(header.contains("运行时间段："))
        assertTrue(header.contains("App 10 行 · HiCar 20 行 · CarPlay 12 行"))
        assertTrue(header.contains("共识别 1 条异常（其中严重异常 1 条）"))
        assertTrue(header.contains("[1] 【严重异常】12-04 16:05:00.000 E [CarPlay] 解码器异常"))
    }

    @Test
    fun archiveHeaderAndCombinedOutputRedactHistoricalRawLinesWhenRedactionIsEnabled() {
        val rawLine = """12-14 00:30:01.000 W [App] MAC=8C:11:22:33:44:55 SSID="My Home AP" 密码="top secret 99" IP=192.168.43.1"""
        val bodyFile = temp.newFile("segment.body").apply { writeText("$rawLine\n", Charsets.UTF_8) }

        val redactedHeader = SessionLogArchiver.buildArchiveHeader(
            startMillis = 1_733_300_000_000L,
            endMillis = 1_733_301_800_000L,
            appVersion = "0.3.40",
            deviceInfo = "BYD / DiLink",
            totalLines = 1,
            channelCounts = mapOf("App" to 1),
            anomalyCount = 1,
            errorCount = 0,
            anomalies = listOf(rawLine),
            redacted = true,
        )
        val redactedOut = ByteArrayOutputStream()
        SessionLogArchiver.writeCombined(redactedOut, redactedHeader, bodyFile, redacted = true)
        val redactedText = redactedOut.toString(Charsets.UTF_8.name())
        assertTrue("隐私脱敏：已开启" in redactedText)
        assertFalse("8C:11:22:33:44:55" in redactedText)
        assertFalse("My Home AP" in redactedText)
        assertFalse("top secret 99" in redactedText)
        assertFalse("192.168.43.1" in redactedText)
        assertTrue("8C:**:**:**:44:55" in redactedText)
        assertTrue("""SSID="<已脱敏>"""" in redactedText)
        assertTrue("""密码="<已脱敏>"""" in redactedText)

        val rawHeader = SessionLogArchiver.buildArchiveHeader(
            startMillis = 1_733_300_000_000L,
            endMillis = 1_733_301_800_000L,
            appVersion = "0.3.40",
            deviceInfo = "BYD / DiLink",
            totalLines = 1,
            channelCounts = mapOf("App" to 1),
            anomalyCount = 1,
            errorCount = 0,
            anomalies = listOf(rawLine),
            redacted = false,
        )
        val rawOut = ByteArrayOutputStream()
        SessionLogArchiver.writeCombined(rawOut, rawHeader, bodyFile, redacted = false)
        val rawText = rawOut.toString(Charsets.UTF_8.name())
        assertTrue("隐私脱敏：已关闭" in rawText)
        assertTrue("8C:11:22:33:44:55" in rawText)
        assertTrue("My Home AP" in rawText)
        assertTrue("top secret 99" in rawText)
    }

    @Test
    fun reportSnapshotAlwaysForceRedactsRegardlessOfRawBody() {
        val rawBody = """12-14 00:30:02.000 I [App] 蓝牙MAC探测：MAC=8C:11:22:33:44:55
12-14 00:30:02.100 I [App] 设备热点探测：SSID="车机 5G 热点"，密码="pass word!@"，BSSID=AA:BB:CC:DD:EE:FF，IP=192.168.43.1"""
        val out = SessionLogArchiver.redactReportContent(rawBody.toByteArray(Charsets.UTF_8)).toString(Charsets.UTF_8)
        assertFalse("8C:11:22:33:44:55" in out)
        assertFalse("车机 5G 热点" in out)
        assertFalse("pass word!@" in out)
        assertFalse("AA:BB:CC:DD:EE:FF" in out)
        assertFalse("192.168.43.1" in out)
        assertTrue("MAC=8C:**:**:**:44:55" in out)
        assertTrue("""SSID="<已脱敏>"""" in out)
        assertTrue("""密码="<已脱敏>"""" in out)
        assertTrue("BSSID=AA:**:**:**:EE:FF" in out)
        assertTrue("IP=192.168.*.*" in out)
    }
}
