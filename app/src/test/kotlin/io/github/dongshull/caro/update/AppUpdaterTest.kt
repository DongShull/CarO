package io.github.dongshull.caro.update

import io.github.dongshull.caro.update.AppUpdateLogic.DownloadRoute
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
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
    private val release = checkNotNull(AppUpdateLogic.parseGiteeManifestJson("""{"versionName":"1.2.3"}"""))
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
        val expected = AppUpdater.fetchExpectedChecksum(withManifestHash.checksumUrl, release.apkName) {
            contacted += it.host
            response(it, 503)
        }

        assertNull(expected)
        assertEquals(listOf("github.com", "gitee.com"), contacted)
        assertIs<UpdateState.Failed>(
            AppUpdater.completeDownload(withManifestHash, DownloadRoute.PROXY, part, target, sha256, expected),
        )
        assertFalse(part.exists())
        assertFalse(target.exists())
    }

    @Test
    fun matchingDirectChecksumAllowsDirectAndProxiedApkDownloads() {
        for (route in listOf(DownloadRoute.DIRECT, DownloadRoute.PROXY)) {
            part.writeText("APK")
            val contacted = mutableListOf<String>()
            val expected = AppUpdater.fetchExpectedChecksum(release.checksumUrl, release.apkName) {
                contacted += it.host
                if (it.host == "github.com") {
                    response(it, 302, location = "https://release-assets.githubusercontent.com/checksums.txt")
                } else {
                    response(it, 200, body = "$sha256  ${release.apkName}")
                }
            }

            val ready = assertIs<UpdateState.ReadyToInstall>(
                AppUpdater.completeDownload(release, route, part, target, sha256, expected),
            )
            assertEquals(listOf("github.com", "release-assets.githubusercontent.com"), contacted)
            assertEquals(route, ready.route)
            assertTrue(ready.verifiedSha256)
            assertEquals("APK", target.readText())
            assertFalse(part.exists())
        }
    }

    @Test
    fun checksumRedirectToProxyIsRejectedAndGiteeCanProvideChecksum() {
        val contacted = mutableListOf<String>()
        val expected = AppUpdater.fetchExpectedChecksum(release.checksumUrl, release.apkName) {
            contacted += it.host
            if (it.host == "github.com") {
                response(it, 302, location = "https://ghfast.top/checksums.txt")
            } else {
                response(it, 200, body = "$sha256  ${release.apkName}")
            }
        }
        assertEquals(listOf("github.com", "gitee.com"), contacted)
        assertEquals(sha256, expected)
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

    private fun response(url: URL, code: Int, location: String? = null, body: String = "") =
        object : HttpURLConnection(url) {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getResponseCode() = code
            override fun getHeaderField(name: String) = if (name == "Location") location else null
            override fun getInputStream() = body.byteInputStream()
        }
}
