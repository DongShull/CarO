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
        assertEquals(3, check.size)
        assertEquals(DownloadRoute.DIRECT, check[0].route)
        assertEquals(DownloadRoute.DIRECT, check[1].route)
        assertEquals(DownloadRoute.GITEE, check[2].route)
        assertTrue(check[2].url.endsWith("/raw/main/latest.json"))
    }

    @Test
    fun parsesGiteeManifestAndBuildsThreeTierDownloadCandidates() {
        val sha = "fda8995f6479812d1da6688d55f551c1020c45871ccecaf1d51706fa30ce0b6d"
        val stableManifest = """
            {
              "versionName": "0.4.0",
              "versionCode": 400,
              "tagName": "v0.4.0",
              "title": "CarO 0.4.0",
              "notes": "### 📌 本版新增改动\n#### ✨ 新增功能\n- **[update]** 新增 Gitee 国内镜像兜底\n### 📦 安装包校验清单\n- SHA-256",
              "apkName": "CarO-0.4.0.apk",
              "apkSizeBytes": 1885000,
              "sha256": "$sha",
              "prerelease": false,
              "githubHtmlUrl": "https://github.com/DongShull/CarO/releases/tag/v0.4.0"
            }
        """.trimIndent()
        val release = AppUpdateLogic.parseGiteeManifestJson(stableManifest)
        assertNotNull(release)
        assertEquals("0.4.0", release!!.versionName)
        assertFalse(release.prerelease)
        assertEquals(sha, release.expectedSha256)
        assertTrue(release.notes.contains("新增 Gitee 国内镜像兜底"))
        assertFalse(release.notes.contains("SHA-256"))

        val routes = AppUpdateLogic.releaseDownloadCandidates(release)
        assertEquals(3, routes.size)
        assertEquals(DownloadRoute.DIRECT, routes[0].first)
        assertEquals(DownloadRoute.PROXY, routes[1].first)
        assertEquals(DownloadRoute.GITEE, routes[2].first)
        assertEquals("https://gitee.com/DongShul/openhc-releases/raw/main/CarO-0.4.0.apk", routes[2].second)

        val preManifest = """
            {
              "versionName": "0.4.1",
              "tagName": "v0.4.1",
              "apkName": "CarO-0.4.1.apk",
              "prerelease": true
            }
        """.trimIndent()
        assertNull(AppUpdateLogic.parseGiteeManifestJson(preManifest))
        val preRelease = AppUpdateLogic.parseGiteeManifestJson(preManifest, includePrereleases = true)
        assertNotNull(preRelease)
        assertTrue(preRelease!!.prerelease)
        assertFalse(AppUpdateLogic.isUpdateAvailable("0.4.0", preRelease))
        assertTrue(AppUpdateLogic.isUpdateAvailable("0.4.0", preRelease, includePrereleases = true))
    }

    @Test
    fun parsesLatestReleaseJsonIgnoringDraftPrereleaseAndDebugApk() {
        val json = """
            [
              {
                "tag_name": "v0.4.2",
                "name": "Draft Release",
                "draft": true,
                "prerelease": false,
                "html_url": "https://github.com/DongShull/CarO/releases/tag/v0.4.2",
                "body": "draft",
                "assets": [
                  {"name": "CarO-0.4.2.apk", "size": 1800000, "browser_download_url": "https://github.com/DongShull/CarO/releases/download/v0.4.2/CarO-0.4.2.apk"}
                ]
              },
              {
                "tag_name": "v0.4.1",
                "name": "CarO 0.4.1（测试预发布版）",
                "draft": false,
                "prerelease": true,
                "html_url": "https://github.com/DongShull/CarO/releases/tag/v0.4.1",
                "body": "### 本版新增\n- 内部测试改动",
                "assets": [
                  {"name": "CarO-0.4.1.apk", "size": 1860000, "browser_download_url": "https://github.com/DongShull/CarO/releases/download/v0.4.1/CarO-0.4.1.apk"}
                ]
              },
              {
                "tag_name": "v0.4.0",
                "name": "CarO 0.4.0",
                "draft": false,
                "prerelease": false,
                "html_url": "https://github.com/DongShull/CarO/releases/tag/v0.4.0",
                "body": "### 本版新增\n- 优化侧边栏版本更新卡片\n- 支持 ghfast.top 代理回退下载",
                "assets": [
                  {"name": "CarO-0.4.0-debug.apk", "size": 14000000, "browser_download_url": "https://github.com/DongShull/CarO/releases/download/v0.4.0/CarO-0.4.0-debug.apk"},
                  {"name": "CarO-0.4.0.apk", "size": 1850000, "browser_download_url": "https://github.com/DongShull/CarO/releases/download/v0.4.0/CarO-0.4.0.apk"},
                  {"name": "checksums.txt", "size": 170, "browser_download_url": "https://github.com/DongShull/CarO/releases/download/v0.4.0/checksums.txt"}
                ]
              },
              {
                "tag_name": "v0.3.0",
                "name": "CarO 0.3.0",
                "draft": false,
                "prerelease": false,
                "html_url": "https://github.com/DongShull/CarO/releases/tag/v0.3.0",
                "body": "",
                "assets": [
                  {"name": "CarO-0.3.0.apk", "size": 1840000, "browser_download_url": "https://github.com/DongShull/CarO/releases/download/v0.3.0/CarO-0.3.0.apk"}
                ]
              }
            ]
        """.trimIndent()

        val latest = AppUpdateLogic.parseLatestReleaseJson(json)
        assertNotNull(latest)
        assertEquals("0.4.0", latest!!.versionName)
        assertFalse(latest.prerelease)
        assertEquals("CarO-0.4.0.apk", latest.apkName)
        assertEquals(1850000L, latest.apkSizeBytes)
        assertEquals("https://github.com/DongShull/CarO/releases/download/v0.4.0/checksums.txt", latest.checksumUrl)
        assertTrue(AppUpdateLogic.isUpdateAvailable("0.3.0", latest))
        assertFalse(AppUpdateLogic.isUpdateAvailable("0.4.0", latest))
        assertTrue(latest.notes.contains("优化侧边栏版本更新卡片"))

        val betaLatest = AppUpdateLogic.parseLatestReleaseJson(json, includePrereleases = true)
        assertNotNull(betaLatest)
        assertEquals("0.4.1", betaLatest!!.versionName)
        assertTrue(betaLatest.prerelease)
        assertFalse(AppUpdateLogic.isUpdateAvailable("0.4.0", betaLatest))
        assertTrue(AppUpdateLogic.isUpdateAvailable("0.4.0", betaLatest, includePrereleases = true))
    }

    @Test
    fun parsesAtomFeedFallbackSkippingPrereleasesByDefault() {
        val atom = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <title>CarO 0.4.1（测试预发布版）</title>
                <link rel="alternate" type="text/html" href="https://github.com/DongShull/CarO/releases/tag/v0.4.1"/>
                <content type="html">&lt;h4&gt;✨ 新增功能&lt;/h4&gt;&lt;ul&gt;&lt;li&gt;预发布测试特性&lt;/li&gt;&lt;/ul&gt;</content>
              </entry>
              <entry>
                <title>CarO 0.4.0</title>
                <link rel="alternate" type="text/html" href="https://github.com/DongShull/CarO/releases/tag/v0.4.0"/>
                <content type="html">&lt;h4&gt;✨ 新增功能&lt;/h4&gt;&lt;ul&gt;&lt;li&gt;按定位/时区太阳起落自动切换昼夜&lt;/li&gt;&lt;/ul&gt;&lt;h3&gt;📦 安装包校验清单&lt;/h3&gt;&lt;ul&gt;&lt;li&gt;SHA256 boilerplate&lt;/li&gt;&lt;/ul&gt;</content>
              </entry>
              <entry>
                <title>CarO 0.3.0</title>
                <link rel="alternate" type="text/html" href="https://github.com/DongShull/CarO/releases/tag/v0.3.0"/>
              </entry>
            </feed>
        """.trimIndent()

        val latest = AppUpdateLogic.parseLatestReleaseAtom(atom)
        assertNotNull(latest)
        assertEquals("0.4.0", latest!!.versionName)
        assertFalse(latest.prerelease)
        assertEquals("CarO-0.4.0.apk", latest.apkName)
        assertEquals(
            "https://github.com/DongShull/CarO/releases/download/v0.4.0/CarO-0.4.0.apk",
            latest.apkUrl,
        )
        assertTrue(AppUpdateLogic.isUpdateAvailable("0.3.0", latest))
        assertTrue(latest.notes.contains("✨ 新增功能"))
        assertTrue(latest.notes.contains("• 按定位/时区太阳起落自动切换昼夜"))
        assertFalse(latest.notes.contains("SHA256 boilerplate"))
        assertEquals("按定位/时区太阳起落自动切换昼夜", AppUpdateLogic.firstChangeLine(latest.notes))

        val betaLatest = AppUpdateLogic.parseLatestReleaseAtom(atom, includePrereleases = true)
        assertNotNull(betaLatest)
        assertEquals("0.4.1", betaLatest!!.versionName)
        assertTrue(betaLatest.prerelease)
    }

    @Test
    fun filtersPrereleasesAcrossAllParsersUnlessExplicitlyEnabled() {
        // Gitee 清单未显式写 prerelease 时按 Z>0 判定预发布；显式标记 prerelease=true 时即使 Z==0 也跳过
        assertNull(AppUpdateLogic.parseGiteeManifestJson("""{"versionName":"0.4.1"}"""))
        assertNull(AppUpdateLogic.parseGiteeManifestJson("""{"versionName":"0.4.0","prerelease":true}"""))
        assertNotNull(AppUpdateLogic.parseGiteeManifestJson("""{"versionName":"0.4.0"}"""))
        assertNotNull(AppUpdateLogic.parseGiteeManifestJson("""{"versionName":"0.4.1"}""", includePrereleases = true))

        // GitHub JSON 全为 prerelease 时默认返回 null，不向正式版用户推送测试包
        val onlyPrereleaseJson = """
            [
              {
                "tag_name": "v0.5.1",
                "draft": false,
                "prerelease": true,
                "assets": [
                  {"name": "CarO-0.5.1.apk", "size": 2000000, "browser_download_url": "https://github.com/DongShull/CarO/releases/download/v0.5.1/CarO-0.5.1.apk"}
                ]
              }
            ]
        """.trimIndent()
        assertNull(AppUpdateLogic.parseLatestReleaseJson(onlyPrereleaseJson))
        assertEquals("0.5.1", AppUpdateLogic.parseLatestReleaseJson(onlyPrereleaseJson, includePrereleases = true)?.versionName)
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
        assertTrue(candidates.any { it.url == "https://github.com/MyOrg/MyCarO/releases.atom" })
        assertTrue(candidates.none { it.route == DownloadRoute.PROXY })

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
}
