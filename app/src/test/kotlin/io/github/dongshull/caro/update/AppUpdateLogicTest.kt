package io.github.dongshull.caro.update

import android.content.pm.PackageInstaller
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
    fun parsesGiteeManifestAndPrereleasePolicy() {
        val sha = "fda8995f6479812d1da6688d55f551c1020c45871ccecaf1d51706fa30ce0b6d"
        val stable = """
            {
              "versionName": "0.4.0",
              "versionCode": 400,
              "tagName": "v0.4.0",
              "title": "CarO 0.4.0",
              "notes": "### 📌 本版新增改动\n#### ✨ 新增功能\n- **[update]** Gitee 国内镜像兜底\n### 📦 安装包校验清单\n- SHA-256",
              "apkName": "CarO-0.4.0.apk",
              "apkSizeBytes": 1885000,
              "sha256": "$sha",
              "prerelease": false
            }
        """.trimIndent()
        val release = checkNotNull(AppUpdateLogic.parseGiteeManifestJson(stable))
        assertEquals("0.4.0", release.versionName)
        assertFalse(release.prerelease)
        assertEquals(sha, release.expectedSha256)
        assertTrue(release.notes.isNotBlank())
        assertFalse(release.notes.contains("SHA-256"))
        assertEquals(
            "https://gitee.com/DongShul/openhc-releases/raw/main/CarO-0.4.0.apk",
            release.giteeApkUrl,
        )

        val pre = """
            {"versionName":"0.4.1","tagName":"v0.4.1","apkName":"CarO-0.4.1.apk","prerelease":true}
        """.trimIndent()
        assertNull(AppUpdateLogic.parseGiteeManifestJson(pre))
        val preRelease = checkNotNull(AppUpdateLogic.parseGiteeManifestJson(pre, includePrereleases = true))
        assertTrue(preRelease.prerelease)
        assertFalse(AppUpdateLogic.isUpdateAvailable("0.4.0", preRelease))
        assertTrue(AppUpdateLogic.isUpdateAvailable("0.4.0", preRelease, includePrereleases = true))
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
            giteeOwner = "MyGitee",
            giteeRepo = "my-releases",
        )
        assertEquals("MyOrg", custom.repoOwner)
        assertEquals("MyCarO", custom.repoName)
        assertEquals("https://gitee.com/MyGitee/my-releases/raw/main/latest.json", custom.giteeManifestUrl)
        val channels = AppUpdateLogic.MirrorChannel.entries.map { AppUpdateLogic.manifestUrl(custom, it) }
        assertEquals(
            listOf("main", "beta", "beta-coexist").map { "https://gitee.com/MyGitee/my-releases/raw/$it/latest.json" },
            channels,
        )
        val fallback = AppUpdateLogic.parseChannelConfig(repo = "invalid-repo", giteeOwner = "", giteeRepo = "bad/name")
        assertEquals(AppUpdateLogic.REPO_OWNER, fallback.repoOwner)
        assertEquals(AppUpdateLogic.REPO_NAME, fallback.repoName)
        assertEquals(AppUpdateLogic.GITEE_OWNER, fallback.giteeOwner)
        assertEquals(AppUpdateLogic.GITEE_REPO, fallback.giteeRepo)
    }
}
