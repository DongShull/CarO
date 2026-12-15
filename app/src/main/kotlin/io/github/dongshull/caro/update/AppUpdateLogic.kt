package io.github.dongshull.caro.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 版本检查与下载纯逻辑（JVM 可单测）：
 * - 三级兜底链路：GitHub 原始直连 → https://ghfast.top 代理加速 → Gitee 国内纯安装包镜像兜底；
 * - 支持 GitHub Releases JSON / Atom 与 Gitee `latest.json` 清单解析，以及 SHA-256 完整性校验。
 */
internal object AppUpdateLogic {
    const val REPO_OWNER = "DongShull"
    const val REPO_NAME = "CarO"
    const val RELEASES_PAGE_URL = "https://github.com/$REPO_OWNER/$REPO_NAME/releases"
    const val RELEASES_API_URL = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases?per_page=10"
    const val RELEASES_ATOM_URL = "https://github.com/$REPO_OWNER/$REPO_NAME/releases.atom"
    const val PROXY_BASE = "https://ghfast.top"

    const val GITEE_OWNER = "DongShul"
    const val GITEE_REPO = "openhc-releases"
    const val GITEE_PAGE_URL = "https://gitee.com/$GITEE_OWNER/$GITEE_REPO"
    const val GITEE_RAW_BASE = "https://gitee.com/$GITEE_OWNER/$GITEE_REPO/raw/main"
    const val GITEE_MANIFEST_URL = "$GITEE_RAW_BASE/latest.json"
    const val GITEE_CHECKSUM_URL = "$GITEE_RAW_BASE/checksums.txt"

    /** 可通过 Gradle / GitHub Actions 动态注入的更新通道配置（代理站失效或换镜像仓库时无需改代码）。 */
    data class ChannelConfig(
        val repoOwner: String = REPO_OWNER,
        val repoName: String = REPO_NAME,
        val proxyBase: String = PROXY_BASE,
        val giteeOwner: String = GITEE_OWNER,
        val giteeRepo: String = GITEE_REPO,
    ) {
        val releasesPageUrl: String get() = "https://github.com/$repoOwner/$repoName/releases"
        val releasesApiUrl: String get() = "https://api.github.com/repos/$repoOwner/$repoName/releases?per_page=10"
        val releasesAtomUrl: String get() = "https://github.com/$repoOwner/$repoName/releases.atom"
        val giteeRawBase: String get() = "https://gitee.com/$giteeOwner/$giteeRepo/raw/main"
        val giteeManifestUrl: String get() = "$giteeRawBase/latest.json"
        val giteeChecksumUrl: String get() = "$giteeRawBase/checksums.txt"
    }

    /** 解析编译期传入的更新通道参数，非法或留空时安全回退到默认地址。 */
    fun parseChannelConfig(
        repo: String?,
        proxyOrigin: String?,
        giteeOwner: String?,
        giteeRepo: String?,
    ): ChannelConfig {
        val repoParts = repo?.trim().orEmpty().split('/').map { it.trim() }.filter { it.isNotEmpty() }
        val owner = repoParts.getOrNull(0)?.takeIf { repoParts.size == 2 } ?: REPO_OWNER
        val name = repoParts.getOrNull(1)?.takeIf { repoParts.size == 2 } ?: REPO_NAME
        val rawProxy = proxyOrigin?.trim()?.trimEnd('/').orEmpty()
        val proxy = if (rawProxy.startsWith("https://", ignoreCase = true) && extractHttpsHost(rawProxy) != null) {
            rawProxy
        } else {
            PROXY_BASE
        }
        val gOwner = giteeOwner?.trim()?.takeIf { it.isNotEmpty() && !it.contains('/') } ?: GITEE_OWNER
        val gRepo = giteeRepo?.trim()?.takeIf { it.isNotEmpty() && !it.contains('/') } ?: GITEE_REPO
        return ChannelConfig(
            repoOwner = owner,
            repoName = name,
            proxyBase = proxy,
            giteeOwner = gOwner,
            giteeRepo = gRepo,
        )
    }

    enum class DownloadRoute { DIRECT, PROXY, GITEE }

    enum class CheckFormat { JSON_API, ATOM_FEED, GITEE_MANIFEST }

    data class CheckCandidate(
        val route: DownloadRoute,
        val url: String,
        val format: CheckFormat,
    )

    data class SemanticVersion(
        val major: Int,
        val minor: Int,
        val patch: Int,
    ) : Comparable<SemanticVersion> {
        override fun compareTo(other: SemanticVersion): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            return patch.compareTo(other.patch)
        }

        override fun toString(): String = "$major.$minor.$patch"

        companion object {
            private val VERSION_REGEX = Regex("""^[vV]?(\d+)\.(\d+)(?:\.(\d+))?""")

            fun parse(raw: String): SemanticVersion? {
                val match = VERSION_REGEX.find(raw.trim()) ?: return null
                val major = match.groupValues[1].toIntOrNull() ?: return null
                val minor = match.groupValues[2].toIntOrNull() ?: return null
                val patch = match.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
                return SemanticVersion(major, minor, patch)
            }
        }
    }

    data class ReleaseInfo(
        val version: SemanticVersion,
        val versionName: String,
        val tagName: String,
        val title: String,
        val notes: String,
        val htmlUrl: String,
        val apkName: String,
        val apkUrl: String,
        val apkSizeBytes: Long,
        val checksumUrl: String?,
        val prerelease: Boolean,
        val giteeApkUrl: String? = giteeRawUrl(apkName),
        val expectedSha256: String? = null,
    )

    /** 拼接 Gitee 纯安装包仓库的 raw/main 直链。 */
    fun giteeRawUrl(fileName: String, rawBase: String = GITEE_RAW_BASE): String =
        "${rawBase.trimEnd('/')}/${fileName.trimStart('/')}"

    internal fun integrityFailure(expected: String?, actual: String, size: Long, bytes: Long, newer: Boolean): String? = when {
        expected.isNullOrBlank() -> "缺少安装包 SHA-256，无法安装"
        !expected.equals(actual, true) -> "安装包 SHA-256 校验不一致"
        size > 0 && size != bytes -> "安装包字节数不符 $bytes/$size"
        !newer -> "安装包版本不高于当前版本或通道不符"
        else -> null
    }

    /** 判断 [remote] 是否严格高于本地 [currentVersionName]。 */
    fun isUpdateAvailable(currentVersionName: String, remote: ReleaseInfo): Boolean {
        val current = SemanticVersion.parse(currentVersionName) ?: return false
        return (!remote.prerelease || current.patch > 0) && remote.version > current
    }

    /** 拼接 ghfast.top 代理加速地址；已包含代理前缀时不重复拼接。 */
    fun proxiedUrl(originalUrl: String, proxyBase: String = PROXY_BASE): String {
        val cleanBase = proxyBase.trimEnd('/')
        if (originalUrl.startsWith("$cleanBase/")) return originalUrl
        return "$cleanBase/$originalUrl"
    }

    /**
     * 通用下载候选地址：先测原始 GitHub 地址，连接不上再回退到 https://ghfast.top 代理加速地址。
     */
    fun downloadCandidates(originalUrl: String, proxyBase: String = PROXY_BASE): List<Pair<DownloadRoute, String>> =
        listOf(
            DownloadRoute.DIRECT to originalUrl,
            DownloadRoute.PROXY to proxiedUrl(originalUrl, proxyBase),
        )

    /**
     * 安装包三级下载候选地址：
     * 1. GitHub 原始直链；
     * 2. https://ghfast.top 代理加速；
     * 3. Gitee 国内纯安装包镜像兜底（免登录 raw/main 直链）。
     */
    fun releaseDownloadCandidates(
        release: ReleaseInfo,
        proxyBase: String = PROXY_BASE,
    ): List<Pair<DownloadRoute, String>> {
        val list = ArrayList<Pair<DownloadRoute, String>>(3)
        if (release.apkUrl.isNotBlank()) {
            list += DownloadRoute.DIRECT to release.apkUrl
            list += DownloadRoute.PROXY to proxiedUrl(release.apkUrl, proxyBase)
        }
        val gitee = release.giteeApkUrl?.takeIf { it.isNotBlank() }
        if (gitee != null && list.none { it.second == gitee }) {
            list += DownloadRoute.GITEE to gitee
        }
        return list
    }

    /**
     * 检查更新三级候选链路：
     * 1. GitHub 原始 API / Atom；
     * 2. https://ghfast.top 代理（优先 Atom，其次 API）；
     * 3. Gitee 国内纯安装包镜像 `latest.json` 兜底。
     */
    fun checkCandidates(
        proxyBase: String = PROXY_BASE,
        giteeManifestUrl: String = GITEE_MANIFEST_URL,
        releasesApiUrl: String = RELEASES_API_URL,
        releasesAtomUrl: String = RELEASES_ATOM_URL,
    ): List<CheckCandidate> = listOf(
        CheckCandidate(DownloadRoute.DIRECT, releasesApiUrl, CheckFormat.JSON_API),
        CheckCandidate(DownloadRoute.DIRECT, releasesAtomUrl, CheckFormat.ATOM_FEED),
        CheckCandidate(DownloadRoute.PROXY, proxiedUrl(releasesAtomUrl, proxyBase), CheckFormat.ATOM_FEED),
        CheckCandidate(DownloadRoute.PROXY, proxiedUrl(releasesApiUrl, proxyBase), CheckFormat.JSON_API),
        CheckCandidate(DownloadRoute.GITEE, giteeManifestUrl, CheckFormat.GITEE_MANIFEST),
    )

    fun checkCandidates(config: ChannelConfig): List<CheckCandidate> = checkCandidates(
        proxyBase = config.proxyBase,
        giteeManifestUrl = config.giteeManifestUrl,
        releasesApiUrl = config.releasesApiUrl,
        releasesAtomUrl = config.releasesAtomUrl,
    )

    /** 解析 Gitee 镜像仓库 `latest.json` 清单，补齐 GitHub 直链、Gitee 兜底直链与内嵌 SHA-256。 */
    fun parseGiteeManifestJson(jsonText: String, config: ChannelConfig = ChannelConfig()): ReleaseInfo? {
        val obj = try {
            Json.parseToJsonElement(jsonText).jsonObject
        } catch (_: Exception) {
            return null
        }
        val rawVersion = obj["versionName"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: obj["tagName"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return null
        val version = SemanticVersion.parse(rawVersion) ?: return null
        val rawTag = obj["tagName"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: "v$version"
        val tag = sanitizeTagName(rawTag) ?: "v$version"
        val rawApkName = obj["apkName"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: "CarO-$version.apk"
        val apkName = sanitizeApkFileName(rawApkName) ?: return null
        val apkSize = obj["apkSizeBytes"]?.jsonPrimitive?.longOrNull ?: 0L
        val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: "CarO $version"
        val notes = summarizeReleaseNotes(obj["notes"]?.jsonPrimitive?.contentOrNull.orEmpty())
        val rawHtmlUrl = obj["githubHtmlUrl"]?.jsonPrimitive?.contentOrNull?.trim()
        val htmlUrl = rawHtmlUrl?.takeIf { isAllowedReleasePageUrl(it) }
            ?: "${config.releasesPageUrl}/tag/$tag"
        val sha = obj["sha256"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
        val prerelease = obj["prerelease"]?.jsonPrimitive?.booleanOrNull ?: (version.patch > 0)
        val baseGithub = "https://github.com/${config.repoOwner}/${config.repoName}/releases/download/$tag"
        return ReleaseInfo(
            version = version,
            versionName = version.toString(),
            tagName = tag,
            title = title,
            notes = notes,
            htmlUrl = htmlUrl,
            apkName = apkName,
            apkUrl = "$baseGithub/$apkName",
            apkSizeBytes = apkSize,
            checksumUrl = "$baseGithub/checksums.txt",
            prerelease = prerelease,
            giteeApkUrl = giteeRawUrl(apkName, config.giteeRawBase),
            expectedSha256 = sha,
        )
    }

    /** 解析 GitHub Releases API JSON 数组，跳过 draft，选出带正式签名 APK 且版本号最高的一条。 */
    fun parseLatestReleaseJson(jsonText: String, config: ChannelConfig = ChannelConfig(), includePrerelease: Boolean = true): ReleaseInfo? {
        val array: JsonArray = try {
            Json.parseToJsonElement(jsonText).jsonArray
        } catch (_: Exception) {
            return null
        }
        var best: ReleaseInfo? = null
        for (element in array) {
            val obj = element as? JsonObject ?: continue
            if (obj["draft"]?.jsonPrimitive?.booleanOrNull == true) continue
            val rawTag = obj["tag_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val tag = sanitizeTagName(rawTag) ?: continue
            val version = SemanticVersion.parse(tag) ?: continue
            val assets = (obj["assets"] as? JsonArray) ?: continue

            var apkName: String? = null
            var apkUrl: String? = null
            var apkSize = 0L
            var checksumUrl: String? = null

            for (assetEl in assets) {
                val asset = assetEl as? JsonObject ?: continue
                val name = asset["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (name.isEmpty() || url.isEmpty() || !isAllowedUpdateUrl(url, config.proxyBase)) continue
                val lower = name.lowercase()
                when {
                    lower.endsWith(".apk") && !lower.contains("debug") -> {
                        val safeName = sanitizeApkFileName(name) ?: continue
                        apkName = safeName
                        apkUrl = url
                        apkSize = asset["size"]?.jsonPrimitive?.longOrNull ?: 0L
                    }
                    lower == "checksums.txt" || lower.endsWith(".sha256") -> {
                        checksumUrl = url
                    }
                }
            }
            if (apkName == null || apkUrl == null) continue

            val title = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: "CarO $version"
            val rawHtmlUrl = obj["html_url"]?.jsonPrimitive?.contentOrNull?.trim()
            val htmlUrl = rawHtmlUrl?.takeIf { isAllowedReleasePageUrl(it) }
                ?: "${config.releasesPageUrl}/tag/$tag"
            val body = obj["body"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val prerelease = obj["prerelease"]?.jsonPrimitive?.booleanOrNull ?: (version.patch > 0)

            val candidate = ReleaseInfo(
                version = version,
                versionName = version.toString(),
                tagName = tag,
                title = title,
                notes = summarizeReleaseNotes(body),
                htmlUrl = htmlUrl,
                apkName = apkName,
                apkUrl = apkUrl,
                apkSizeBytes = apkSize,
                checksumUrl = checksumUrl,
                prerelease = prerelease,
                giteeApkUrl = giteeRawUrl(apkName, config.giteeRawBase),
            )
            if (!includePrerelease && candidate.prerelease) continue
            if (best == null || candidate.version > best.version) best = candidate
        }
        return best
    }

    /**
     * 解析 GitHub `releases.atom` XML（当 api.github.com 直连不可达且经代理回退时使用）。
     * 按仓库固定发布规范拼接正式签名包 `CarO-<version>.apk` 与 `checksums.txt` 下载地址，并提取更新日志。
     */
    fun parseLatestReleaseAtom(atomXml: String, config: ChannelConfig = ChannelConfig(), includePrerelease: Boolean = true): ReleaseInfo? {
        val entryRegex = Regex("""<entry>([\s\S]*?)</entry>""")
        val linkTagRegex = Regex("""/releases/tag/([^"'<\s]+)""")
        val titleRegex = Regex("""<title[^>]*>(.*?)</title>""")
        val contentRegex = Regex("""<content[^>]*>([\s\S]*?)</content>""")
        var best: ReleaseInfo? = null

        for (match in entryRegex.findAll(atomXml)) {
            val block = match.groupValues[1]
            val rawTag = linkTagRegex.find(block)?.groupValues?.get(1)?.trim() ?: continue
            val tag = sanitizeTagName(rawTag) ?: continue
            val version = SemanticVersion.parse(tag) ?: continue
            val rawTitle = titleRegex.find(block)?.groupValues?.get(1)?.trim().orEmpty()
            val title = decodeXmlEntities(rawTitle).ifEmpty { "CarO $version" }
            val rawContent = contentRegex.find(block)?.groupValues?.get(1).orEmpty()
            val notes = summarizeHtmlReleaseNotes(rawContent)
            val apkName = "CarO-$version.apk"
            val baseDownload = "https://github.com/${config.repoOwner}/${config.repoName}/releases/download/$tag"
            val candidate = ReleaseInfo(
                version = version,
                versionName = version.toString(),
                tagName = tag,
                title = title,
                notes = notes,
                htmlUrl = "${config.releasesPageUrl}/tag/$tag",
                apkName = apkName,
                apkUrl = "$baseDownload/$apkName",
                apkSizeBytes = 0L,
                checksumUrl = "$baseDownload/checksums.txt",
                prerelease = version.patch > 0,
                giteeApkUrl = giteeRawUrl(apkName, config.giteeRawBase),
            )
            if (!includePrerelease && candidate.prerelease) continue
            if (best == null || candidate.version > best.version) best = candidate
        }
        return best
    }

    /** 从 `checksums.txt`（`sha256  filename` 格式）中提取指定文件名的 64 位小写十六进制 SHA-256。 */
    fun parseChecksumFor(checksumText: String, fileName: String): String? {
        for (rawLine in checksumText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val parts = line.split(Regex("""\s+"""), limit = 2)
            if (parts.size != 2) continue
            val hash = parts[0].lowercase()
            val name = parts[1].removePrefix("*").trim()
            if (name == fileName && hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) {
                return hash
            }
        }
        return null
    }

    /**
     * 精简 Release Markdown 说明为车机弹窗清晰可读的更新列表：
     * - 去掉折叠的历史累计 `<details>` 块与文末「安装包校验清单」样板；
     * - 保留本版新增/优化/修复分类小标题与条目，去掉 commit 链接噪声。
     */
    fun summarizeReleaseNotes(rawMarkdown: String): String {
        if (rawMarkdown.isBlank()) return ""
        val withoutDetails = rawMarkdown.replace(Regex("""<details>[\s\S]*?</details>"""), "")
        val lines = ArrayList<String>()
        for (raw in withoutDetails.lineSequence()) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith("### 📦") || trimmed.contains("安装包校验清单") || trimmed.startsWith("**完整代码对比**")) {
                break
            }
            if (trimmed.startsWith(">") || trimmed.startsWith("|")) continue
            if (trimmed.startsWith("**测试预发布版") || trimmed.startsWith("**正式版")) continue
            if (trimmed.startsWith("### ")) continue
            if (trimmed.startsWith("#### ")) {
                val heading = trimmed.removePrefix("#### ").trim()
                if (heading.isNotEmpty()) {
                    lines += heading
                    if (lines.size >= 14) break
                }
                continue
            }
            if (trimmed.startsWith("#")) continue

            val isBullet = trimmed.startsWith("- ") || trimmed.startsWith("* ")
            val body = if (isBullet) trimmed.substring(2).trim() else trimmed
            val cleaned = body
                .replace(Regex("""\[([^\]]+)]\([^)]+\)"""), "$1")
                .replace("`", "")
                .replace("**", "")
                .replace(Regex("""[（(][0-9a-f]{7,}[）)]$"""), "")
                .trim()
            if (cleaned.isNotEmpty()) {
                lines += if (isBullet) "• $cleaned" else cleaned
                if (lines.size >= 14) break
            }
        }
        return lines.joinToString("\n").take(900)
    }

    /** 提取更新日志里的首条实际变更说明（用于侧边栏卡片单行预览）。 */
    fun firstChangeLine(notes: String): String {
        if (notes.isBlank()) return ""
        val bullet = notes.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("• ") }
            ?.removePrefix("• ")
            ?.trim()
        if (!bullet.isNullOrEmpty()) return bullet
        return notes.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
    }

    private fun summarizeHtmlReleaseNotes(rawHtml: String): String {
        if (rawHtml.isBlank()) return ""
        val decoded = decodeXmlEntities(rawHtml)
        val withoutDetails = decoded.replace(Regex("""<details[\s\S]*?</details>""", RegexOption.IGNORE_CASE), "")
        val withoutTables = withoutTablesBlock(withoutDetails)
        val asMarkdown = withoutTables
            .replace(Regex("""<h3[^>]*>""", RegexOption.IGNORE_CASE), "\n### ")
            .replace(Regex("""<h4[^>]*>""", RegexOption.IGNORE_CASE), "\n#### ")
            .replace(Regex("""<li[^>]*>""", RegexOption.IGNORE_CASE), "\n- ")
            .replace(Regex("""<blockquote[^>]*>[\s\S]*?</blockquote>""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""<br\s*/?>|</p>|</div>|</li>|</h3>|</h4>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""<[^>]+>"""), "")
        return summarizeReleaseNotes(asMarkdown)
    }

    private fun withoutTablesBlock(html: String): String =
        html.replace(Regex("""<table[\s\S]*?</table>""", RegexOption.IGNORE_CASE), "")

    private fun decodeXmlEntities(text: String): String = text
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")

    /** 严格校验外部更新清单返回的 APK 文件名，拒绝路径分隔符与 `..` 路径穿越。 */
    internal fun sanitizeApkFileName(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.contains("..") || trimmed.contains('/') || trimmed.contains('\\')) return null
        return if (SAFE_APK_NAME_REGEX.matches(trimmed)) trimmed else null
    }

    /** 判断一次同线路下载失败是否值得在退避后重试（4xx 永久拒绝、非 APK 响应、取消与校验不匹配直接切下一线路不原地重试）。 */
    internal fun isRetryableDownloadError(message: String?): Boolean {
        val text = message?.trim().orEmpty()
        if (text.isEmpty()) return true
        if ("已取消" in text || "不是有效 APK" in text || "SHA-256" in text) return false
        val code = HTTP_STATUS_REGEX.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (code != null && code in 400..499 && code != 408 && code != 429) return false
        return true
    }

    /** 校验在浏览器打开的 Release 详情页链接：仅允许 https://github.com 或 https://gitee.com，防止 intent:/tel:/file: 注入。 */
    internal fun isAllowedReleasePageUrl(url: String): Boolean {
        val host = extractHttpsHost(url) ?: return false
        return host == "github.com" || host == "gitee.com"
    }

    /** 校验 Release tag 合法性，防止路径穿越与特殊字符注入。 */
    internal fun sanitizeTagName(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.contains("..")) return null
        return if (SAFE_TAG_REGEX.matches(trimmed)) trimmed else null
    }

    /** 校验更新请求与重定向目标：强制 https://，拒绝 HTTPS→HTTP 降级与白名单外任意跨站重定向。 */
    internal fun isAllowedUpdateUrl(url: String, proxyBase: String = PROXY_BASE): Boolean {
        val host = extractHttpsHost(url) ?: return false
        if (host == "github.com" || host == "api.github.com" || host == "gitee.com") return true
        if (host.endsWith(".githubusercontent.com") || host.endsWith(".gitee.com")) return true
        val proxyHost = extractHttpsHost(proxyBase)
        if (proxyHost != null && host == proxyHost) return true
        return false
    }

    internal fun extractHttpsHost(url: String): String? {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return null
        return try {
            val uri = java.net.URI(trimmed)
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            uri.host?.lowercase()?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private val SAFE_APK_NAME_REGEX = Regex("^[A-Za-z0-9._-]+\\.[Aa][Pp][Kk]$")
    private val SAFE_TAG_REGEX = Regex("^[A-Za-z0-9._+-]{1,64}$")
    private val HTTP_STATUS_REGEX = Regex("""HTTP\s+(\d{3})""")
}
