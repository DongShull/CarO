package io.github.dongshull.caro.update

import io.github.dongshull.caro.update.AppUpdateLogic.DownloadRoute
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppUpdaterTest {
    private val dir = Files.createTempDirectory("caro-update").toFile()
    private val release = checkNotNull(AppUpdateLogic.parseGiteeManifestJson("""{"versionName":"1.2.0"}"""))
    private val giteeChecksumUrl = AppUpdateLogic.GITEE_CHECKSUM_URL
    private val part = File(dir, "${release.apkName}.part")
    private val target = File(dir, release.apkName)
    private val sha256 = "ab".repeat(32)

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun unavailableChecksumDeletesPartAndRejectsEvenWithManifestHash() {
        val withManifestHash = release.copy(expectedSha256 = sha256)
        part.writeText("APK")
        val contacted = mutableListOf<String>()
        val expected = AppUpdater.fetchExpectedChecksum(giteeChecksumUrl, release.apkName) {
            contacted += it.host
            response(it, 503)
        }

        assertNull(expected)
        assertEquals(listOf("gitee.com"), contacted)
        assertIs<UpdateState.Failed>(
            AppUpdater.completeDownload(withManifestHash, DownloadRoute.GITEE, part, target, sha256, expected),
        )
        assertFalse(part.exists())
        assertFalse(target.exists())
    }

    @Test
    fun matchingGiteeChecksumAllowsInstallation() {
        part.writeText("APK")
        val contacted = mutableListOf<String>()
        val expected = AppUpdater.fetchExpectedChecksum(giteeChecksumUrl, release.apkName) {
            contacted += it.host
            response(it, 200, body = "$sha256  ${release.apkName}")
        }
        val ready = assertIs<UpdateState.ReadyToInstall>(
            AppUpdater.completeDownload(release, DownloadRoute.GITEE, part, target, sha256, expected),
        )
        assertEquals(listOf("gitee.com"), contacted)
        assertTrue(ready.verifiedSha256)
        assertEquals("APK", target.readText())
        assertFalse(part.exists())
    }

    @Test
    fun checksumRedirectToProxyIsRejectedBeforeConnecting() {
        val contacted = mutableListOf<String>()
        val expected = AppUpdater.fetchExpectedChecksum(giteeChecksumUrl, release.apkName) {
            contacted += it.host
            response(it, 302, location = "https://ghfast.top/checksums.txt")
        }
        assertEquals(listOf("gitee.com"), contacted)
        assertNull(expected)
    }

    @Test
    fun giteeMetadataRedirectToOfficialContentCdnIsTrusted() {
        val contacted = mutableListOf<String>()
        val conn = AppUpdater.openWithRedirects(
            startUrl = "https://gitee.com/DongShul/openhc-releases/raw/main/latest.json",
            connectTimeoutMs = 1_000,
            readTimeoutMs = 1_000,
            accept = "text/plain",
            trustedHostsOnly = true,
        ) { url ->
            contacted += url.host
            if (url.host == "gitee.com") {
                response(
                    url,
                    302,
                    location = "https://raw.giteeusercontent.com/DongShul/openhc-releases/raw/main/latest.json?signature=test",
                )
            } else {
                response(url, 200, body = """{"versionName":"0.3.63"}""")
            }
        }

        assertEquals(200, conn.responseCode)
        assertEquals(listOf("gitee.com", "raw.giteeusercontent.com"), contacted)
    }

    @Test
    fun realGiteeManifestShapeDetectsUpdateOnTestingChannelOnly() {
        // 与 Gitee 线上 latest.json 同字段结构（实测 2026-12-13，raw 302 到 raw.giteeusercontent.com）。
        val body = """
            {"versionName":"0.3.62","versionCode":362,"tagName":"v0.3.62",
             "title":"CarO 0.3.62（测试预发布版）","notes":"测试预发布版",
             "apkName":"CarO-0.3.62.apk","apkSizeBytes":12345678,
             "sha256":"${sha256}","prerelease":true,"publishedAt":"2026-12-12T14:30:53+08:00"}
        """.trimIndent()
        val release = checkNotNull(AppUpdateLogic.parseGiteeManifestJson(body, includePrereleases = true))
        assertTrue(AppUpdateLogic.isUpdateAvailable("0.3.0", release, includePrereleases = true), "测试渠道应检测到 0.3.62")
        assertFalse(AppUpdateLogic.isUpdateAvailable("0.3.0", release, includePrereleases = false), "稳定渠道不推预发布版")
        assertTrue(AppUpdateLogic.isUpdateAvailable("0.3.61", release, includePrereleases = true))
    }

    @Test
    fun giteeChecksumRedirectToOfficialContentCdnIsAccepted() {
        val contacted = mutableListOf<String>()
        val expected = AppUpdater.fetchExpectedChecksum(giteeChecksumUrl, release.apkName) { url ->
            contacted += url.host
            when (url.host) {
                "gitee.com" -> response(
                    url,
                    302,
                    location = "https://raw.giteeusercontent.com/DongShul/openhc-releases/raw/main/checksums.txt?signature=test",
                )
                else -> response(url, 200, body = "$sha256  ${release.apkName}")
            }
        }

        assertEquals(listOf("gitee.com", "raw.giteeusercontent.com"), contacted)
        assertEquals(sha256, expected)
    }

    @Test
    fun rejectsUntrustedRedirectHostForMetadata() {
        val ex = assertFailsWith<IOException> {
            AppUpdater.openWithRedirects(
                startUrl = "https://gitee.com/DongShul/openhc-releases/raw/main/latest.json",
                connectTimeoutMs = 1_000,
                readTimeoutMs = 1_000,
                accept = "text/plain",
                trustedHostsOnly = true,
            ) { url ->
                response(url, 302, location = "https://evil.example/latest.json")
            }
        }
        assertContains(ex.message.orEmpty(), "evil.example")
    }

    @Test
    fun rejectsHttpBeforeOpeningInitialUrlOrDowngradeRedirect() {
        val contacted = mutableListOf<String>()
        val open: (URL) -> HttpURLConnection = {
            contacted += it.toString()
            response(it, 302, location = "http://github.com/apk")
        }

        assertFailsWith<IOException> {
            AppUpdater.openWithRedirects("http://github.com/apk", 1, 1, "*/*", openConnection = open)
        }
        assertEquals(emptyList(), contacted)
        assertFailsWith<IOException> {
            AppUpdater.openWithRedirects("https://github.com/apk", 1, 1, "*/*", openConnection = open)
        }
        assertEquals(listOf("https://github.com/apk"), contacted)
    }

    @Test
    fun rejectsWrongPackageSignatureAndNonIncreasingVersion() {
        val ownPackage = "io.github.dongshull.caro"
        val ownSigners = setOf("certificate-a", "certificate-b")
        fun error(
            packageName: String = ownPackage,
            signers: Set<String> = ownSigners,
            version: Long = 11,
        ) = AppUpdater.updateApkError(ownPackage, packageName, ownSigners, signers, 10, version)

        assertContains(checkNotNull(error(packageName = "org.example.other")), "包名")
        assertContains(checkNotNull(error(signers = setOf("certificate-a"))), "签名")
        assertContains(checkNotNull(error(signers = emptySet())), "签名")
        assertContains(checkNotNull(error(version = 10)), "版本")
        assertContains(checkNotNull(error(version = 9)), "版本")
        assertNull(error(signers = setOf("certificate-b", "certificate-a")))
    }

    @Test
    fun maxDownloadBytesComputesFivePercentSlackAndEnforcesHardCeiling() {
        assertEquals(AppUpdater.MAX_APK_DOWNLOAD_BYTES, AppUpdater.maxDownloadBytes(0L))
        assertEquals(AppUpdater.MAX_APK_DOWNLOAD_BYTES, AppUpdater.maxDownloadBytes(-1L))
        assertEquals(10_500_000L, AppUpdater.maxDownloadBytes(10_000_000L))
        assertEquals(
            AppUpdater.MAX_APK_DOWNLOAD_BYTES,
            AppUpdater.maxDownloadBytes(AppUpdater.MAX_APK_DOWNLOAD_BYTES + 1024L),
        )
        assertEquals(AppUpdater.MAX_APK_DOWNLOAD_BYTES, AppUpdater.maxDownloadBytes(Long.MAX_VALUE))
    }

    @Test
    fun streamToFileRejectsOversizedContentLengthBeforeWritingToDisk() {
        var streamOpened = false
        val ex = assertFailsWith<IOException> {
            AppUpdater.streamToFile(
                url = "https://github.com/DongShull/CarO/releases/download/v1.2.0/CarO-1.2.0.apk",
                dest = part,
                connectTimeoutMs = 1_000,
                readTimeoutMs = 1_000,
                cancel = AtomicBoolean(false),
                expectedSizeBytes = 1_000L,
                openConnection = { url ->
                    streamResponse(
                        url = url,
                        code = 200,
                        contentLength = 2_000L,
                        streamProvider = {
                            streamOpened = true
                            ByteArrayInputStream(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
                        },
                    )
                },
                onProgress = { _, _ -> },
            )
        }
        assertContains(ex.message.orEmpty(), "上限")
        assertFalse(streamOpened, "Content-Length 超限时应直接中止而不开始读流")
        assertFalse(part.exists())
    }

    @Test
    fun streamToFileAbortsOversizedStreamingBodyEvenWithoutContentLength() {
        // 模拟坏代理返回 PK 魔数前缀且不给 Content-Length 的无限流
        val infinitePkStream = object : InputStream() {
            private var emitted = 0L
            override fun read(): Int = 0x41
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = minOf(len, 256)
                for (i in 0 until n) {
                    val pos = emitted + i
                    b[off + i] = when (pos) {
                        0L -> 0x50
                        1L -> 0x4B
                        else -> 0x41
                    }
                }
                emitted += n
                return n
            }
        }
        val ex = assertFailsWith<IOException> {
            AppUpdater.streamToFile(
                url = "https://github.com/DongShull/CarO/releases/download/v1.2.0/CarO-1.2.0.apk",
                dest = part,
                connectTimeoutMs = 1_000,
                readTimeoutMs = 1_000,
                cancel = AtomicBoolean(false),
                expectedSizeBytes = 1_000L, // 上限 1050 字节
                openConnection = { url ->
                    streamResponse(url = url, code = 200, contentLength = -1L) { infinitePkStream }
                },
                onProgress = { _, _ -> },
            )
        }
        assertContains(ex.message.orEmpty(), "上限")
        assertFalse(part.exists(), "超限中止后应清理残留 .part 文件")
    }

    @Test
    fun streamToFileAbortsSlowDripStreamPastTotalDeadline() {
        val fakeNow = AtomicLong(1_000L)
        val slowStream = object : InputStream() {
            private var calls = 0
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                calls++
                // 每次读取推进 400ms，模拟慢滴流持续续命但超过总截止时间 1000ms
                fakeNow.addAndGet(400L)
                b[off] = 0x50
                b[off + 1] = 0x4B
                return 2
            }
        }
        val ex = assertFailsWith<IOException> {
            AppUpdater.streamToFile(
                url = "https://github.com/DongShull/CarO/releases/download/v1.2.0/CarO-1.2.0.apk",
                dest = part,
                connectTimeoutMs = 1_000,
                readTimeoutMs = 1_000,
                cancel = AtomicBoolean(false),
                expectedSizeBytes = 10_000L,
                maxDurationMs = 1_000L,
                openConnection = { url ->
                    streamResponse(url = url, code = 200, contentLength = -1L) { slowStream }
                },
                clockMs = { fakeNow.get() },
                onProgress = { _, _ -> },
            )
        }
        assertContains(ex.message.orEmpty(), "超时")
        assertFalse(part.exists(), "总超时中止后应清理残留 .part 文件")
    }

    @Test
    fun streamToFileDownloadsValidApkWithinLimitAndReturnsSha256() {
        val payload = ByteArray(1_024) { index ->
            when (index) {
                0 -> 0x50
                1 -> 0x4B
                else -> (index and 0xFF).toByte()
            }
        }
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it) }

        val actualSha = AppUpdater.streamToFile(
            url = "https://github.com/DongShull/CarO/releases/download/v1.2.0/CarO-1.2.0.apk",
            dest = part,
            connectTimeoutMs = 1_000,
            readTimeoutMs = 1_000,
            cancel = AtomicBoolean(false),
            expectedSizeBytes = 1_000L, // 1024 <= 1050 (+5%)
            openConnection = { url ->
                streamResponse(url = url, code = 200, contentLength = payload.size.toLong()) {
                    ByteArrayInputStream(payload)
                }
            },
            onProgress = { _, _ -> },
        )

        assertEquals(expectedSha, actualSha)
        assertTrue(part.isFile)
        assertEquals(payload.size.toLong(), part.length())
    }

    private fun response(url: URL, code: Int, location: String? = null, body: String = "") =
        object : HttpURLConnection(url) {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getResponseCode() = code
            override fun getHeaderField(name: String) = if (name == "Location") location else null
            override fun getInputStream() = body.byteInputStream()
        }

    private fun streamResponse(
        url: URL,
        code: Int,
        contentLength: Long,
        streamProvider: () -> InputStream,
    ) = object : HttpURLConnection(url) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = code
        override fun getContentLength() = if (contentLength in 0..Int.MAX_VALUE) contentLength.toInt() else -1
        override fun getHeaderField(name: String) =
            if (name.equals("Content-Length", ignoreCase = true) && contentLength >= 0L) contentLength.toString() else null
        override fun getInputStream() = streamProvider()
    }
}
