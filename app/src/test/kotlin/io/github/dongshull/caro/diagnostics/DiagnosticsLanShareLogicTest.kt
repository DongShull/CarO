package io.github.dongshull.caro.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

class DiagnosticsLanShareLogicTest {

    @Test
    fun selectLanEndpointsFiltersNonLanAndPrioritizesHotspotThenWifiThenEthernet() {
        val selected = DiagnosticsLanShareLogic.selectLanEndpoints(
            listOf(
                "lo" to "127.0.0.1",
                "tun0" to "10.0.0.2",
                "rmnet_data0" to "10.88.12.34",
                "ccmni0" to "100.64.1.2",
                "wlan0" to "169.254.12.34",
                "eth0" to "192.168.1.50",
                "wlan0" to "192.168.1.88",
                "ap0" to "192.168.43.1",
                "p2p-wlan0-0" to "192.168.49.1",
                "wlan0" to "192.168.1.88", // duplicate IP
                "wwan0" to "172.20.10.2",
                "br0" to "8.8.8.8", // public IP rejected
            ),
        )

        assertEquals(
            listOf("192.168.43.1", "192.168.49.1", "192.168.1.88", "192.168.1.50"),
            selected.map { it.ipAddress },
        )
        assertEquals("车机热点", selected[0].label)
        assertEquals("Wi-Fi", selected[2].label)
        assertEquals("有线局域网", selected[3].label)
    }

    @Test
    fun resolveRouteEnforcesTokenMethodAndPathTraversalProtection() {
        val token = "0123456789abcdef0123456789abcdef"

        assertEquals(
            DiagnosticsLanShareLogic.Route.LANDING,
            DiagnosticsLanShareLogic.resolveRoute("GET /r/$token HTTP/1.1", token),
        )
        assertEquals(
            DiagnosticsLanShareLogic.Route.LANDING,
            DiagnosticsLanShareLogic.resolveRoute("HEAD /r/$token/?t=123 HTTP/1.1", token),
        )
        assertEquals(
            DiagnosticsLanShareLogic.Route.DOWNLOAD_ZIP,
            DiagnosticsLanShareLogic.resolveRoute("GET /r/$token/download.zip HTTP/1.1", token),
        )
        assertEquals(
            DiagnosticsLanShareLogic.Route.DOWNLOAD_TXT,
            DiagnosticsLanShareLogic.resolveRoute("GET /r/$token/download.txt?dl=1 HTTP/1.1", token),
        )
        assertEquals(
            DiagnosticsLanShareLogic.Route.METHOD_NOT_ALLOWED,
            DiagnosticsLanShareLogic.resolveRoute("POST /r/$token HTTP/1.1", token),
        )
        assertEquals(
            DiagnosticsLanShareLogic.Route.NOT_FOUND,
            DiagnosticsLanShareLogic.resolveRoute("GET / HTTP/1.1", token),
        )
        assertEquals(
            DiagnosticsLanShareLogic.Route.NOT_FOUND,
            DiagnosticsLanShareLogic.resolveRoute("GET /r/wrongtoken HTTP/1.1", token),
        )
        assertEquals(
            DiagnosticsLanShareLogic.Route.NOT_FOUND,
            DiagnosticsLanShareLogic.resolveRoute("GET /r/$token/../../etc/passwd HTTP/1.1", token),
        )
        assertEquals(
            DiagnosticsLanShareLogic.Route.NOT_FOUND,
            DiagnosticsLanShareLogic.resolveRoute("GET /r/$token/%2e%2e/secret HTTP/1.1", token),
        )
    }

    @Test
    fun writeZipCreatesValidArchiveWithExactEntryAndContent() {
        val dir = Files.createTempDirectory("openhc-lan-zip-test").toFile()
        try {
            val txt = File(dir, "openhc-diagnostics-20261129-185000.txt")
            val content = "OpenHC 诊断日志\n车机：BYD DiLink3.0\n" + "W OpenHC-Audio: test line\n".repeat(200)
            txt.writeText(content, Charsets.UTF_8)
            val zip = File(dir, "openhc-diagnostics-20261129-185000.zip")

            DiagnosticsLanShareLogic.writeZip(txt, txt.name, zip)

            assertTrue(zip.isFile && zip.length() > 0L)
            assertTrue(zip.length() < txt.length())
            ZipFile(zip).use { zf ->
                val entry = zf.getEntry(txt.name)
                assertTrue(entry != null)
                val restored = zf.getInputStream(entry!!).bufferedReader(Charsets.UTF_8).readText()
                assertEquals(content, restored)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun renderLandingHtmlEscapesContentAndIncludesBothDownloadLinks() {
        val token = "abcdef0123456789"
        val html = DiagnosticsLanShareLogic.renderLandingHtml(
            token = token,
            txtFileName = "openhc-diagnostics-20261129-185000.txt",
            zipFileName = "openhc-diagnostics-20261129-185000.zip",
            txtBytes = 2_450_000L,
            zipBytes = 215_000L,
            facts = listOf("车机" to "BYD <DiLink & 3.0>"),
            recentWarnings = listOf("11-29 18:50:00 W OpenHC: <script>alert(1)</script>"),
            warningCount = 3,
        )

        assertTrue(html.contains("/r/$token/download.zip"))
        assertTrue(html.contains("/r/$token/download.txt"))
        assertTrue(html.contains("BYD &lt;DiLink &amp; 3.0&gt;"))
        assertFalse(html.contains("<script>alert(1)</script>"))
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        assertTrue(html.contains("共 3 条警告/错误"))
        assertTrue(html.contains("复制设备摘要"))
        assertFalse(html.contains("在线提交反馈"))
    }

    @Test
    fun sanitizeFeedbackFormUrlOnlyAllowsCleanHttpsUrlsAndRendersFormCard() {
        assertEquals(
            "https://example.feishu.cn/share/base/form/shrcn123?a=1",
            DiagnosticsLanShareLogic.sanitizeFeedbackFormUrl("  HTTPS://example.feishu.cn/share/base/form/shrcn123?a=1  "),
        )
        assertEquals(null, DiagnosticsLanShareLogic.sanitizeFeedbackFormUrl(""))
        assertEquals(null, DiagnosticsLanShareLogic.sanitizeFeedbackFormUrl("http://example.feishu.cn/form"))
        assertEquals(null, DiagnosticsLanShareLogic.sanitizeFeedbackFormUrl("javascript:alert(1)"))
        assertEquals(null, DiagnosticsLanShareLogic.sanitizeFeedbackFormUrl("https://bad host/form"))
        assertEquals(null, DiagnosticsLanShareLogic.sanitizeFeedbackFormUrl("https://localhost/form"))

        val html = DiagnosticsLanShareLogic.renderLandingHtml(
            token = "abcdef0123456789",
            txtFileName = "diag.txt",
            zipFileName = "diag.zip",
            txtBytes = 1024L,
            zipBytes = 256L,
            facts = listOf("OpenHC" to "0.3.23", "车机" to "BYD DiLink3.0"),
            recentWarnings = emptyList(),
            warningCount = 0,
            feedbackFormUrl = "https://f.wps.cn/g/abc123/",
            feedbackFormLabel = "去 WPS 收集表提交",
        )
        assertTrue(html.contains("在线提交反馈"))
        assertTrue(html.contains("https://f.wps.cn/g/abc123/"))
        assertTrue(html.contains("去 WPS 收集表提交"))
        assertTrue(html.contains("rel=\"noopener noreferrer\""))
        assertTrue(html.contains("OpenHC：0.3.23"))
    }

    @Test
    fun encodeHexTokenAndFormatBytesProduceExpectedStrings() {
        val hex = DiagnosticsLanShareLogic.encodeHexToken(byteArrayOf(0x00, 0x0f, 0xa5.toByte(), 0xff.toByte()))
        assertEquals("000fa5ff", hex)
        assertEquals("512 B", DiagnosticsLanShareLogic.formatBytes(512L))
        assertEquals("200.0 KB", DiagnosticsLanShareLogic.formatBytes(204_800L))
        assertEquals("2.00 MB", DiagnosticsLanShareLogic.formatBytes(2L * 1024L * 1024L))
    }
}
