package io.github.dongshull.caro.update

import android.content.pm.PackageInstaller
import io.github.dongshull.caro.update.AppUpdateLogic.DownloadRoute
import io.github.dongshull.caro.update.AppUpdateLogic.SemanticVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateLogicTest {
    @Test fun releaseChannel() {
        val json = """[{"tag_name":"v0.5.1","prerelease":true,"assets":[{"name":"CarO-0.5.1.apk","browser_download_url":"https://github.com/a.apk"}]},{"tag_name":"v0.4.0","prerelease":false,"assets":[{"name":"CarO-0.4.0.apk","browser_download_url":"https://github.com/b.apk"}]}]"""
        val preview = requireNotNull(AppUpdateLogic.parseLatestReleaseJson(json))
        assertFalse(AppUpdateLogic.isUpdateAvailable("0.3.0", preview))
        assertTrue(AppUpdateLogic.isUpdateAvailable("0.3.1", preview))
        assertEquals("0.4.0", AppUpdateLogic.parseLatestReleaseJson(json, includePrerelease = false)?.versionName)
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
        val v312 = SemanticVersion.parse("v0.3.12")
        val v313 = SemanticVersion.parse("0.3.13")
        val v400 = SemanticVersion.parse("0.4.0")
        assertNotNull(v312)
        assertNotNull(v313)
        assertNotNull(v400)
        assertTrue(v313!! > v312!!)
        assertTrue(v400!! > v313)
        assertEquals(SemanticVersion(0, 3, 12), v312)
        assertEquals(SemanticVersion(1, 2, 0), SemanticVersion.parse("1.2"))
        assertNull(SemanticVersion.parse("invalid"))
    }

    @Test
    fun downloadCandidatesTryDirectFirstThenGhfastProxy() {
        val raw = "https://github.com/DongShull/CarO/releases/download/v0.3.13/CarO-0.3.13.apk"
        val candidates = AppUpdateLogic.downloadCandidates(raw)
        assertEquals(2, candidates.size)
        assertEquals(DownloadRoute.DIRECT to raw, candidates[0])
        assertEquals(
            DownloadRoute.PROXY to "https://ghfast.top/https://github.com/DongShull/CarO/releases/download/v0.3.13/CarO-0.3.13.apk",
            candidates[1],
        )
        // 不重复拼接代理前缀
        assertEquals(candidates[1].second, AppUpdateLogic.proxiedUrl(candidates[1].second))

        val check = AppUpdateLogic.checkCandidates()
        assertEquals(5, check.size)
        assertEquals(DownloadRoute.DIRECT, check[0].route)
        assertEquals(DownloadRoute.DIRECT, check[1].route)
        assertEquals(DownloadRoute.PROXY, check[2].route)
        assertEquals(DownloadRoute.PROXY, check[3].route)
        assertEquals(DownloadRoute.GITEE, check[4].route)
        assertTrue(check[4].url.endsWith("/raw/main/latest.json"))
    }

    @Test
    fun parsesGiteeManifestAndBuildsThreeTierDownloadCandidates() {
        val sha = "fda8995f6479812d1da6688d55f551c1020c45871ccecaf1d51706fa30ce0b6d"
        val manifest = """
            {
              "versionName": "0.3.19",
              "versionCode": 319,
              "tagName": "v0.3.19",
              "title": "CarO 0.3.19（测试预发布版）",
              "notes": "### 📌 本版新增改动\n#### ✨ 新增功能\n- **[update]** 新增 Gitee 国内镜像兜底\n### 📦 安装包校验清单\n- SHA-256",
              "apkName": "CarO-0.3.19.apk",
              "apkSizeBytes": 1885000,
              "sha256": "$sha",
              "prerelease": true,
              "githubHtmlUrl": "https://github.com/DongShull/CarO/releases/tag/v0.3.19"
            }
        """.trimIndent()
        val release = AppUpdateLogic.parseGiteeManifestJson(manifest)
        assertNotNull(release)
        assertEquals("0.3.19", release!!.versionName)
        assertEquals(sha, release.expectedSha256)
        assertTrue(release.notes.contains("新增 Gitee 国内镜像兜底"))
        assertFalse(release.notes.contains("SHA-256"))

        val routes = AppUpdateLogic.releaseDownloadCandidates(release)
        assertEquals(3, routes.size)
        assertEquals(DownloadRoute.DIRECT, routes[0].first)
        assertEquals(DownloadRoute.PROXY, routes[1].first)
        assertEquals(DownloadRoute.GITEE, routes[2].first)
        assertEquals("https://gitee.com/DongShul/openhc-releases/raw/main/CarO-0.3.19.apk", routes[2].second)
    }

    @Test
    fun parsesLatestReleaseJsonIgnoringDraftAndDebugApk() {
        val json = """
            [
              {
                "tag_name": "v0.3.14",
                "name": "Draft Release",
                "draft": true,
                "prerelease": true,
                "html_url": "https://github.com/DongShull/CarO/releases/tag/v0.3.14",
                "body": "draft",
                "assets": [
                  {"name": "CarO-0.3.14.apk", "size": 1800000, "browser_download_url": "https://github.com/DongShull/CarO/releases/download/v0.3.14/CarO-0.3.14.apk"}
                ]
              },
              {
                "tag_name": "v0.3.13",
                "name": "CarO 0.3.13",
                "draft": false,
                "prerelease": true,
                "html_url": "https://github.com/DongShull/CarO/releases/tag/v0.3.13",
                "body": "### 本版新增\n- 优化侧边栏版本更新卡片\n- 支持 ghfast.top 代理回退下载",
                "assets": [
                  {"name": "CarO-0.3.13-debug.apk", "size": 14000000, "browser_download_url": "https://github.com/DongShull/CarO/releases/download/v0.3.13/CarO-0.3.13-debug.apk"},
                  {"name": "CarO-0.3.13.apk", "size": 1850000, "browser_download_url": "https://github.com/DongShull/CarO/releases/download/v0.3.13/CarO-0.3.13.apk"},
                  {"name": "checksums.txt", "size": 170, "browser_download_url": "https://github.com/DongShull/CarO/releases/download/v0.3.13/checksums.txt"}
                ]
              },
              {
                "tag_name": "v0.3.12",
                "name": "CarO 0.3.12",
                "draft": false,
                "prerelease": true,
                "html_url": "https://github.com/DongShull/CarO/releases/tag/v0.3.12",
                "body": "",
                "assets": [
                  {"name": "CarO-0.3.12.apk", "size": 1840000, "browser_download_url": "https://github.com/DongShull/CarO/releases/download/v0.3.12/CarO-0.3.12.apk"}
                ]
              }
            ]
        """.trimIndent()

        val latest = AppUpdateLogic.parseLatestReleaseJson(json)
        assertNotNull(latest)
        assertEquals("0.3.13", latest!!.versionName)
        assertEquals("CarO-0.3.13.apk", latest.apkName)
        assertEquals(1850000L, latest.apkSizeBytes)
        assertEquals("https://github.com/DongShull/CarO/releases/download/v0.3.13/checksums.txt", latest.checksumUrl)
        assertTrue(AppUpdateLogic.isUpdateAvailable("0.3.12", latest))
        assertFalse(AppUpdateLogic.isUpdateAvailable("0.3.13", latest))
        assertTrue(latest.notes.contains("优化侧边栏版本更新卡片"))
    }

    @Test
    fun parsesAtomFeedFallback() {
        val atom = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <title>CarO 0.3.15（测试预发布版）</title>
                <link rel="alternate" type="text/html" href="https://github.com/DongShull/CarO/releases/tag/v0.3.15"/>
                <content type="html">&lt;h4&gt;✨ 新增功能&lt;/h4&gt;&lt;ul&gt;&lt;li&gt;按定位/时区太阳起落自动切换昼夜&lt;/li&gt;&lt;/ul&gt;&lt;h3&gt;📦 安装包校验清单&lt;/h3&gt;&lt;ul&gt;&lt;li&gt;SHA256 boilerplate&lt;/li&gt;&lt;/ul&gt;</content>
              </entry>
              <entry>
                <title>CarO 0.3.12</title>
                <link rel="alternate" type="text/html" href="https://github.com/DongShull/CarO/releases/tag/v0.3.12"/>
              </entry>
            </feed>
        """.trimIndent()

        val latest = AppUpdateLogic.parseLatestReleaseAtom(atom)
        assertNotNull(latest)
        assertEquals("0.3.15", latest!!.versionName)
        assertEquals("CarO-0.3.15.apk", latest.apkName)
        assertEquals(
            "https://github.com/DongShull/CarO/releases/download/v0.3.15/CarO-0.3.15.apk",
            latest.apkUrl,
        )
        assertTrue(AppUpdateLogic.isUpdateAvailable("0.3.12", latest))
        assertTrue(latest.notes.contains("✨ 新增功能"))
        assertTrue(latest.notes.contains("• 按定位/时区太阳起落自动切换昼夜"))
        assertFalse(latest.notes.contains("SHA256 boilerplate"))
        assertEquals("按定位/时区太阳起落自动切换昼夜", AppUpdateLogic.firstChangeLine(latest.notes))
    }

    @Test
    fun summarizesMarkdownNotesWithoutChecksumBoilerplate() {
        val md = """
            **测试预发布版（`0.3.14`）**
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
    fun parsesSha256ChecksumLine() {
        val hash = "c7ad4bb7b0a49a091234567890abcdef1234567890abcdef1234567890abcdef"
        val txt = """
            a036398be89c37781234567890abcdef1234567890abcdef1234567890abcdef  CarO-0.3.12-debug.apk
            $hash  CarO-0.3.12.apk
        """.trimIndent()
        assertEquals(hash, AppUpdateLogic.parseChecksumFor(txt, "CarO-0.3.12.apk"))
        assertNull(AppUpdateLogic.parseChecksumFor(txt, "missing.apk"))
    }

    @Test
    fun describeStatusMapsPackageInstallerFailureCodes() {
        val blocked = ApkInstallReceiver.describeStatus(PackageInstaller.STATUS_FAILURE_BLOCKED, "BYD_POLICY")
        assertTrue(blocked.contains("拦截"))
        assertTrue(blocked.contains("BYD_POLICY"))

        val conflict = ApkInstallReceiver.describeStatus(PackageInstaller.STATUS_FAILURE_CONFLICT, "")
        assertTrue(conflict.contains("冲突"))
        assertTrue(conflict.contains("CONFLICT"))

        val storage = ApkInstallReceiver.describeStatus(PackageInstaller.STATUS_FAILURE_STORAGE, "no space")
        assertTrue(storage.contains("存储空间不足"))

        val unknown = ApkInstallReceiver.describeStatus(PackageInstaller.STATUS_FAILURE, "")
        assertTrue(unknown.contains("错误码"))
    }

    @Test
    fun parseChannelConfigSupportsOverridesAndSafeDefaults() {
        val custom = AppUpdateLogic.parseChannelConfig(
            repo = "MyOrg/MyCarO",
            proxyOrigin = "https://mirror.example.com/",
            giteeOwner = "MyGitee",
            giteeRepo = "my-releases",
        )
        assertEquals("MyOrg", custom.repoOwner)
        assertEquals("MyCarO", custom.repoName)
        assertEquals("https://mirror.example.com", custom.proxyBase)
        assertEquals("https://gitee.com/MyGitee/my-releases/raw/main/latest.json", custom.giteeManifestUrl)
        val candidates = AppUpdateLogic.checkCandidates(custom)
        assertTrue(candidates.any { it.url == "https://mirror.example.com/https://github.com/MyOrg/MyCarO/releases.atom" })

        val fallback = AppUpdateLogic.parseChannelConfig(
            repo = "invalid-repo",
            proxyOrigin = "javascript:alert(1)",
            giteeOwner = "",
            giteeRepo = "bad/name",
        )
        assertEquals(AppUpdateLogic.REPO_OWNER, fallback.repoOwner)
        assertEquals(AppUpdateLogic.REPO_NAME, fallback.repoName)
        assertEquals(AppUpdateLogic.PROXY_BASE, fallback.proxyBase)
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
    fun enforcesHttpsOnlyAndRedirectHostWhitelist() {
        // 拒绝 http:// 代理配置，自动回退 HTTPS 默认代理
        val downgraded = AppUpdateLogic.parseChannelConfig(null, "http://evil-proxy.example.com", null, null)
        assertEquals(AppUpdateLogic.PROXY_BASE, downgraded.proxyBase)

        assertTrue(AppUpdateLogic.isAllowedUpdateUrl("https://github.com/DongShull/CarO/releases/download/v0.3.20/CarO.apk"))
        assertTrue(AppUpdateLogic.isAllowedUpdateUrl("https://release-assets.githubusercontent.com/github-production/CarO.apk"))
        assertTrue(AppUpdateLogic.isAllowedUpdateUrl("https://gitee.com/DongShul/openhc-releases/raw/main/latest.json"))
        assertTrue(AppUpdateLogic.isAllowedUpdateUrl("https://ghfast.top/https://github.com/DongShull/CarO/releases.atom"))
        assertFalse(AppUpdateLogic.isAllowedUpdateUrl("http://github.com/DongShull/CarO/releases/download/v0.3.20/CarO.apk"))
        assertFalse(AppUpdateLogic.isAllowedUpdateUrl("https://evil.example.com/CarO.apk"))
    }

    @Test
    fun rejectsMaliciousHtmlUrlAndUntrustedDownloadAsset() {
        assertTrue(AppUpdateLogic.isAllowedReleasePageUrl("https://github.com/DongShull/CarO/releases/tag/v0.3.20"))
        assertTrue(AppUpdateLogic.isAllowedReleasePageUrl("https://gitee.com/DongShul/openhc-releases"))
        assertFalse(AppUpdateLogic.isAllowedReleasePageUrl("intent://scan/#Intent;end"))
        assertFalse(AppUpdateLogic.isAllowedReleasePageUrl("tel:10086"))
        assertFalse(AppUpdateLogic.isAllowedReleasePageUrl("file:///etc/hosts"))
        assertFalse(AppUpdateLogic.isAllowedReleasePageUrl("https://evil.example.com/phish"))

        val json = """
            [{
              "tag_name": "v0.4.5",
              "html_url": "intent://evil/#Intent;end",
              "assets": [
                {"name": "CarO-0.4.5.apk", "browser_download_url": "https://evil.example.com/CarO-0.4.5.apk"},
                {"name": "CarO-0.4.5.apk", "browser_download_url": "https://github.com/DongShull/CarO/releases/download/v0.4.5/CarO-0.4.5.apk"}
              ]
            }]
        """.trimIndent()
        val release = requireNotNull(AppUpdateLogic.parseLatestReleaseJson(json))
        assertEquals("https://github.com/DongShull/CarO/releases/tag/v0.4.5", release.htmlUrl)
        assertTrue(release.apkUrl.startsWith("https://github.com/"))
    }
}
