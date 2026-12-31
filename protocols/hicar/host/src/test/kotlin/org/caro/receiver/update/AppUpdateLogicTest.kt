package org.caro.receiver.update

import android.content.pm.PackageInstaller
import org.caro.receiver.update.AppUpdateLogic.CheckFormat
import org.caro.receiver.update.AppUpdateLogic.DownloadRoute
import org.caro.receiver.update.AppUpdateLogic.SemanticVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateLogicTest {
    @Test fun missingSigningInfoFallsBackWithoutMixingHistoricalSigners() {
        val old = listOf("old")
        val rotated = listOf("old", "new")
        val current = listOf("new")
        assertEquals(current, AppUpdateLogic.signingCandidates(current, rotated, old))
        assertEquals(rotated, AppUpdateLogic.signingCandidates(emptyList(), rotated, old))
        assertEquals(old, AppUpdateLogic.signingCandidates(emptyList(), emptyList(), old))
    }

    private fun readme(version: String, code: Int) = """
        # CarO
        <!-- CARO_UPDATE_BEGIN
        channel: test
        versionName: $version
        versionCode: $code
        apk: CarO-$version.apk
        url: https://gitee.com/Car_O/CarO/raw/master/%E6%B5%8B%E8%AF%95%E7%89%88/CarO-$version.apk
        apkSizeBytes: 2540000
        sha256: ${"a".repeat(64)}
        notes: 简介
        CARO_UPDATE_END -->
        ## 更新日志
        ### v$version — 2026-12-23
        - **[update]** 仅保留 Gitee 国内直连通道
        - 修复连接
        ### v0.3.99 — 旧版
        - 旧内容
        ## 安装说明
        不显示
    """.trimIndent()

    @Test fun rejectPlaceholderOrExternalApk() {
        val doc = readme("0.3.100", 3100)
        for (bad in listOf(doc.replace("a".repeat(64), "-"), doc.replace("3100", "1"),
            doc.replace("gitee.com", "example.com"), doc + "\n" + doc)) {
            assertNull(AppUpdateLogic.parseGiteeReadme(bad))
        }
    }

    @Test fun releaseChannel() {
        val preview = requireNotNull(AppUpdateLogic.parseGiteeReadme(readme("0.3.101", 3101)))
        val config = AppUpdateLogic.ChannelConfig(testChannel = false)
        val stableDoc = readme("0.3.102", 3102).replace("channel: test", "channel: stable")
            .replace("%E6%B5%8B%E8%AF%95%E7%89%88", "%E6%AD%A3%E5%BC%8F%E7%89%88")
        val stable = requireNotNull(AppUpdateLogic.parseGiteeReadme(stableDoc, config))
        assertNull(AppUpdateLogic.parseGiteeReadme(stableDoc))
        assertNull(AppUpdateLogic.parseGiteeReadme(readme("0.3.101", 3101), config))
        assertNull(AppUpdateLogic.parseGiteeReadme(stableDoc.replace("channel: stable", "channel: test"), config))
        assertTrue(AppUpdateLogic.isUpdateAvailable("0.3.100", preview))
        assertFalse(AppUpdateLogic.isUpdateAvailable("0.3.101", preview))
        assertTrue(AppUpdateLogic.isUpdateAvailable("0.3.100", stable))
        assertFalse(AppUpdateLogic.isUpdateAvailable("0.3.102", preview))
        assertTrue(AppUpdateLogic.matchesChannel(config, stable, "stable"))
        assertTrue(AppUpdateLogic.matchesChannel(AppUpdateLogic.ChannelConfig(), preview, "test"))
        assertFalse(AppUpdateLogic.matchesChannel(config, preview, "test"))
        assertFalse(AppUpdateLogic.matchesChannel(config, stable, "test"))
        assertFalse(AppUpdateLogic.matchesChannel(config, stable, null))
    }

    @Test fun integrityRequired() {
        assertNotNull(AppUpdateLogic.integrityFailure(null, "abc", 1, 1, true))
        assertNotNull(AppUpdateLogic.integrityFailure("def", "abc", 1, 1, true))
        assertNull(AppUpdateLogic.integrityFailure("ABC", "abc", 1, 1, true))
    }

    @Test fun rejectTruncationAndDowngrade() {
        assertNotNull(AppUpdateLogic.integrityFailure("abc", "abc", 2, 1, true))
        assertNotNull(AppUpdateLogic.integrityFailure("abc", "abc", 1, 1, false))
    }

    @Test
    fun parsesAndComparesSemanticVersions() {
        val v351 = SemanticVersion.parse("v0.3.51")
        val v3100 = SemanticVersion.parse("0.3.100")
        val v3101 = SemanticVersion.parse("0.3.101")
        val v400 = SemanticVersion.parse("0.4.0")
        assertNotNull(v351)
        assertNotNull(v3100)
        assertNotNull(v3101)
        assertNotNull(v400)
        assertTrue(v3100!! > v351!!)
        assertTrue(v3101!! > v3100)
        assertTrue(v400!! > v3101)
        assertEquals(SemanticVersion(0, 3, 100), v3100)
        assertEquals(SemanticVersion(1, 2, 0), SemanticVersion.parse("1.2"))
        assertNull(SemanticVersion.parse("invalid"))
    }

    @Test
    fun checkAndDownloadCandidatesUseGiteeOnly() {
        val check = AppUpdateLogic.checkCandidates()
        assertEquals(1, check.size)
        assertEquals(DownloadRoute.GITEE, check[0].route)
        assertEquals(CheckFormat.GITEE_README, check[0].format)
        assertEquals("https://gitee.com/Car_O/CarO/raw/master/%E6%B5%8B%E8%AF%95%E7%89%88/README.md", check[0].url)

        val sha = "a".repeat(64)
        val manifest = readme("0.3.100", 3100).replace("\n", "\r\n")
        val release = AppUpdateLogic.parseGiteeReadme(manifest)
        assertNotNull(release)
        assertEquals("0.3.100", release!!.versionName)
        assertEquals(sha, release.expectedSha256)
        assertEquals(AppUpdateLogic.ChannelConfig().giteePageUrl, release.htmlUrl)
        assertTrue(release.notes.contains("仅保留 Gitee 国内直连通道"))
        assertTrue(release.notes.contains("修复连接"))
        assertFalse(release.notes.contains("旧内容"))
        assertFalse(release.notes.contains("不显示"))
        assertEquals("[update] 仅保留 Gitee 国内直连通道", AppUpdateLogic.firstChangeLine(release.notes))

        val external = "https://example.com/CarO.apk"
        assertTrue(AppUpdateLogic.releaseDownloadCandidates(
            release.copy(giteeApkUrl = external, apkUrl = external)
        ).isEmpty())
        val routes = AppUpdateLogic.releaseDownloadCandidates(release)
        assertEquals(1, routes.size)
        assertEquals(DownloadRoute.GITEE, routes[0].first)
        assertEquals("https://gitee.com/Car_O/CarO/raw/master/%E6%B5%8B%E8%AF%95%E7%89%88/CarO-0.3.100.apk", routes[0].second)
    }

    @Test
    fun summarizesMarkdownNotesWithoutChecksumBoilerplate() {
        val md = """
            **测试预发布版（`0.3.100`）**
            > 提示信息
            ### 📌 本版新增改动
            #### ✨ 新增功能
            - **[theme]** switch auto theme by solar sunrise/sunset（[`b46ca63`](https://example.com)）
            #### 🐛 问题修复
            - **[theme]** fix visibility（[`95dfd5f`](https://example.com)）
            <details><summary>历史</summary>
            - old change
            </details>
            ### 📦 安装包校验清单
            - **签名证书 SHA-256**：`1234`
        """.trimIndent()
        val summary = AppUpdateLogic.summarizeReleaseNotes(md)
        assertTrue(summary.contains("✨ 新增功能"))
        assertTrue(summary.contains("• [theme] switch auto theme by solar sunrise/sunset"))
        assertTrue(summary.contains("🐛 问题修复"))
        assertFalse(summary.contains("old change"))
        assertFalse(summary.contains("签名证书"))
    }

    @Test
    fun describeStatusMapsPackageInstallerFailureCodes() {
        val blocked = ApkInstallReceiver.describeStatus(PackageInstaller.STATUS_FAILURE_BLOCKED, "OEM_POLICY")
        assertTrue(blocked.contains("拦截"))
        assertTrue(blocked.contains("OEM_POLICY"))

        val conflict = ApkInstallReceiver.describeStatus(PackageInstaller.STATUS_FAILURE_CONFLICT, "")
        assertTrue(conflict.contains("冲突"))
        assertTrue(conflict.contains("CONFLICT"))

        val storage = ApkInstallReceiver.describeStatus(PackageInstaller.STATUS_FAILURE_STORAGE, "no space")
        assertTrue(storage.contains("存储空间不足"))

        val unknown = ApkInstallReceiver.describeStatus(PackageInstaller.STATUS_FAILURE, "")
        assertTrue(unknown.contains("错误码"))
    }

    @Test
    fun parseChannelConfigSupportsGiteeOverridesAndSafeDefaults() {
        val custom = AppUpdateLogic.parseChannelConfig(
            giteeOwner = "MyGitee",
            giteeRepo = "my-releases",
        )
        assertEquals("MyGitee", custom.giteeOwner)
        assertEquals("my-releases", custom.giteeRepo)
        assertEquals("https://gitee.com/MyGitee/my-releases/raw/master/%E6%B5%8B%E8%AF%95%E7%89%88/README.md", custom.giteeReadmeUrl)
        val candidates = AppUpdateLogic.checkCandidates(custom)
        assertEquals(1, candidates.size)
        assertEquals("https://gitee.com/MyGitee/my-releases/raw/master/%E6%B5%8B%E8%AF%95%E7%89%88/README.md", candidates[0].url)

        val fallback = AppUpdateLogic.parseChannelConfig(
            giteeOwner = "",
            giteeRepo = "bad/name",
        )
        assertEquals(AppUpdateLogic.GITEE_OWNER, fallback.giteeOwner)
        assertEquals(AppUpdateLogic.GITEE_REPO, fallback.giteeRepo)
    }

    @Test
    fun classifiesRetryableVsPermanentDownloadErrors() {
        assertTrue(AppUpdateLogic.isRetryableDownloadError("SocketTimeoutException"))
        assertTrue(AppUpdateLogic.isRetryableDownloadError("HTTP 503"))
        assertTrue(AppUpdateLogic.isRetryableDownloadError("HTTP 408"))
        assertTrue(AppUpdateLogic.isRetryableDownloadError("HTTP 429"))
        assertFalse(AppUpdateLogic.isRetryableDownloadError("HTTP 404"))
        assertFalse(AppUpdateLogic.isRetryableDownloadError("HTTP 403"))
        assertFalse(AppUpdateLogic.isRetryableDownloadError("返回内容不是有效 APK 安装包"))
        assertFalse(AppUpdateLogic.isRetryableDownloadError("安装包 SHA-256 校验不一致"))
        assertFalse(AppUpdateLogic.isRetryableDownloadError("已取消"))
    }

    @Test
    fun enforcesHttpsGiteeOnlyWhitelist() {
        assertTrue(AppUpdateLogic.isAllowedUpdateUrl("https://gitee.com/Car_O/CarO/raw/master/%E6%B5%8B%E8%AF%95%E7%89%88/README.md"))
        assertTrue(AppUpdateLogic.isAllowedUpdateUrl("https://assets.gitee.com/CarO.apk"))
        // Gitee raw 直链会 302 到 raw.giteeusercontent.com（带临时签名参数），必须放行否则检查更新和下载都会报“拒绝不安全的更新地址”。
        assertTrue(
            AppUpdateLogic.isAllowedUpdateUrl(
                "https://raw.giteeusercontent.com/Car_O/CarO/raw/master/%E6%B5%8B%E8%AF%95%E7%89%88/CarO-0.3.103.apk?signature=abc",
            ),
        )
        assertTrue(AppUpdateLogic.isAllowedUpdateUrl("https://giteeusercontent.com/CarO/README.md"))
        assertFalse(AppUpdateLogic.isAllowedUpdateUrl("http://raw.giteeusercontent.com/Car_O/CarO/raw/master/CarO.apk"))
        assertFalse(AppUpdateLogic.isAllowedUpdateUrl("http://gitee.com/Car_O/CarO/raw/master/%E6%B5%8B%E8%AF%95%E7%89%88/README.md"))
        assertFalse(AppUpdateLogic.isAllowedUpdateUrl("https://github.com/any/repo/releases/download/v1.0.0/CarO.apk"))
        assertFalse(AppUpdateLogic.isAllowedUpdateUrl("https://evil.example.com/CarO.apk"))
        assertFalse(AppUpdateLogic.isAllowedUpdateUrl("https://raw.giteeusercontent.com.evil.example/CarO.apk"))
        assertFalse(AppUpdateLogic.isAllowedUpdateUrl("https://evilgiteeusercontent.com/CarO.apk"))
        assertFalse(AppUpdateLogic.isAllowedUpdateUrl("https://giteeusercontent.com@evil.example/CarO.apk"))

        assertTrue(AppUpdateLogic.isAllowedReleasePageUrl("https://gitee.com/Car_O/CarO"))
        assertFalse(AppUpdateLogic.isAllowedReleasePageUrl("https://github.com/any/repo/releases"))
        assertFalse(AppUpdateLogic.isAllowedReleasePageUrl("intent://scan/#Intent;end"))
        assertFalse(AppUpdateLogic.isAllowedReleasePageUrl("tel:10086"))
        assertFalse(AppUpdateLogic.isAllowedReleasePageUrl("file:///etc/hosts"))
        assertFalse(AppUpdateLogic.isAllowedReleasePageUrl("https://evil.example.com/phish"))
    }

    @Test
    fun sanitizesSignedUrlInUpdateMessages() {
        val signed = "拒绝不安全的更新地址或跨站重定向：" +
            "https://raw.giteeusercontent.com/Car_O/CarO/raw/master/%E6%B5%8B%E8%AF%95%E7%89%88/README.md?signature=TEST_SIGNATURE_SECRET"
        val sanitized = AppUpdateLogic.sanitizeUpdateMessageForLog(signed)
        assertFalse("TEST_SIGNATURE_SECRET" in sanitized)
        assertTrue("signature=***" in sanitized)
        val urlOnly = AppUpdateLogic.sanitizeUpdateUrlForLog(
            "https://raw.giteeusercontent.com/Car_O/CarO/raw/master/%E6%B5%8B%E8%AF%95%E7%89%88/README.md?signature=TEST_SIGNATURE_SECRET",
        )
        assertFalse("TEST_SIGNATURE_SECRET" in urlOnly)
        assertFalse("?" in urlOnly)
    }
}
