package org.caro.receiver.update

/**
 * 版本检查与下载纯逻辑（JVM 可单测）：
 * - 仅使用 Gitee 国内直连镜像通道（`README.md` 清单 + raw/master APK 直链 + SHA-256 完整性校验），
 *   不访问 GitHub，不依赖第三方代理站。
 */
internal object AppUpdateLogic {
    fun <T> signingCandidates(current: List<T>, history: List<T>, legacy: List<T>): List<T> =
        current.ifEmpty { history.ifEmpty { legacy } }

    const val GITEE_OWNER = "Car_O"
    const val GITEE_REPO = "CarO"
    /** 可通过 Gradle / CI 动态注入的 Gitee 更新通道配置（换镜像仓库时无需改代码）。 */
    data class ChannelConfig(
        val giteeOwner: String = GITEE_OWNER,
        val giteeRepo: String = GITEE_REPO,
        val testChannel: Boolean = true,
    ) {
        val channel: String get() = if (testChannel) "test" else "stable"
        private val folder: String get() = if (testChannel) "%E6%B5%8B%E8%AF%95%E7%89%88" else "%E6%AD%A3%E5%BC%8F%E7%89%88"
        val giteePageUrl: String get() = "https://gitee.com/$giteeOwner/$giteeRepo/tree/master/$folder"
        val giteeRawBase: String get() = "https://gitee.com/$giteeOwner/$giteeRepo/raw/master/$folder"
        val giteeReadmeUrl: String get() = "$giteeRawBase/README.md"
    }

    /** 解析编译期传入的 Gitee 更新通道参数，非法或留空时安全回退到默认地址。 */
    fun parseChannelConfig(
        giteeOwner: String?,
        giteeRepo: String?,
        testChannel: Boolean = true,
    ): ChannelConfig {
        val gOwner = giteeOwner?.trim()?.takeIf { it.isNotEmpty() && !it.contains('/') } ?: GITEE_OWNER
        val gRepo = giteeRepo?.trim()?.takeIf { it.isNotEmpty() && !it.contains('/') } ?: GITEE_REPO
        return ChannelConfig(
            giteeOwner = gOwner,
            giteeRepo = gRepo,
            testChannel = testChannel,
        )
    }

    fun matchesChannel(config: ChannelConfig, release: ReleaseInfo, apkChannel: String?): Boolean =
        config.channel == release.channel && apkChannel == release.channel

    enum class DownloadRoute { GITEE }

    enum class CheckFormat { GITEE_README }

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
        val channel: String,
        val giteeApkUrl: String? = apkUrl,
        val expectedSha256: String,
        val versionCode: Int,
    )

    /** 拼接 Gitee 纯安装包仓库的 raw/master 直链。 */
    fun giteeRawUrl(fileName: String, rawBase: String): String =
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
        return remote.version > current
    }

    /** 安装包下载地址（仅 Gitee 国内直连）。 */
    fun releaseDownloadCandidates(release: ReleaseInfo): List<Pair<DownloadRoute, String>> {
        val gitee = release.giteeApkUrl?.takeIf { isAllowedUpdateUrl(it) }
            ?: release.apkUrl.takeIf { it.isNotBlank() && isAllowedUpdateUrl(it) }
            ?: return emptyList()
        return listOf(DownloadRoute.GITEE to gitee)
    }

    /** 检查更新候选链路（仅 Gitee `README.md` 清单）。 */
    fun checkCandidates(config: ChannelConfig = ChannelConfig()): List<CheckCandidate> = listOf(
        CheckCandidate(DownloadRoute.GITEE, config.giteeReadmeUrl, CheckFormat.GITEE_README),
    )

    /** 只读取发布区块和对应版本的可见日志，历史版本及安装说明不进入卡片。 */
    fun parseGiteeReadme(markdown: String, config: ChannelConfig = ChannelConfig()): ReleaseInfo? {
        val text = markdown.replace("\r\n", "\n")
        val block = Regex("""<!--\s*CARO_UPDATE_BEGIN\s*\n([\s\S]*?)\nCARO_UPDATE_END\s*-->""")
            .findAll(text).singleOrNull() ?: return null
        val fields = mutableMapOf<String, String>()
        for (line in block.groupValues[1].lines()) {
            if (line.isBlank()) continue
            if (':' !in line || fields.put(line.substringBefore(':').trim(), line.substringAfter(':').trim()) != null) return null
        }
        val version = SemanticVersion.parse(fields["versionName"] ?: return null) ?: return null
        if (version.toString() != fields["versionName"]) return null
        val code = fields["versionCode"]?.toIntOrNull() ?: return null
        if (code.toLong() != version.major * 1000000L + version.minor * 1000L + version.patch) return null
        val tag = "v$version"
        val title = "CarO $version"
        val apkName = "CarO-$version.apk"
        val giteeUrl = giteeRawUrl(apkName, config.giteeRawBase)
        if (fields["apk"] != apkName || fields["url"] != giteeUrl) return null
        val sha = fields["sha256"]?.lowercase()?.takeIf { it.matches(Regex("[a-f0-9]{64}")) } ?: return null
        val apkSize = fields["apkSizeBytes"]?.toLongOrNull()?.takeIf { it > 0 } ?: return null
        val section = text.substringAfter("## 更新日志\n", "").lineSequence()
            .dropWhile { it.trim().split(' ').take(2) != listOf("###", tag) }
            .drop(1).takeWhile { !it.startsWith("## ") && !it.startsWith("### ") }
            .joinToString("\n")
        val notes = summarizeReleaseNotes(section.ifBlank { fields["notes"].orEmpty() })
        if (notes.isBlank()) return null
        val htmlUrl = config.giteePageUrl
        if (fields["channel"] != config.channel) return null
        return ReleaseInfo(
            version = version,
            versionName = version.toString(),
            tagName = tag,
            title = title,
            notes = notes,
            htmlUrl = htmlUrl,
            apkName = apkName,
            apkUrl = giteeUrl,
            apkSizeBytes = apkSize,
            channel = config.channel,
            giteeApkUrl = giteeUrl,
            expectedSha256 = sha,
            versionCode = code,
        )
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

    /** 严格校验外部更新清单返回的 APK 文件名，拒绝路径分隔符与 `..` 路径穿越。 */
    internal fun sanitizeApkFileName(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.contains("..") || trimmed.contains('/') || trimmed.contains('\\')) return null
        return if (SAFE_APK_NAME_REGEX.matches(trimmed)) trimmed else null
    }

    /** 判断一次下载失败是否值得在退避后重试（4xx 永久拒绝、非 APK 响应、取消与校验不匹配不重试）。 */
    internal fun isRetryableDownloadError(message: String?): Boolean {
        val text = message?.trim().orEmpty()
        if (text.isEmpty()) return true
        if ("已取消" in text || "不是有效 APK" in text || "SHA-256" in text) return false
        val code = HTTP_STATUS_REGEX.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (code != null && code in 400..499 && code != 408 && code != 429) return false
        return true
    }

    /** 校验在浏览器打开的更新页面链接：仅允许 https://gitee.com，防止 intent:/tel:/file: 注入。 */
    internal fun isAllowedReleasePageUrl(url: String): Boolean {
        val host = extractHttpsHost(url) ?: return false
        return host == "gitee.com" || host.endsWith(".gitee.com")
    }

    /** 校验 Release tag 合法性，防止路径穿越与特殊字符注入。 */
    internal fun sanitizeTagName(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.contains("..")) return null
        return if (SAFE_TAG_REGEX.matches(trimmed)) trimmed else null
    }

    /**
     * 校验更新请求与重定向目标：强制 https://，仅允许 Gitee 自有域名。
     * - `gitee.com` 与其子域：更新清单与 APK 直链；
     * - `giteeusercontent.com` 与其子域：Gitee raw 直链 302 后的内容 CDN（如 `raw.giteeusercontent.com`，带临时签名参数）。
     */
    internal fun isAllowedUpdateUrl(url: String): Boolean {
        val host = extractHttpsHost(url) ?: return false
        return host == "gitee.com" || host.endsWith(".gitee.com") ||
            host == "giteeusercontent.com" || host.endsWith(".giteeusercontent.com")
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

    /** 更新检查/下载失败日志脱敏：Gitee raw CDN 的临时签名参数不得写入日志或界面错误信息。 */
    internal fun sanitizeUpdateMessageForLog(message: String): String =
        SIGNATURE_PARAM_REGEX.replace(message) { "${it.groupValues[1]}***" }

    /** 日志里只保留 URL 的协议/主机/路径，避免连带查询参数中的临时签名一起记录。 */
    internal fun sanitizeUpdateUrlForLog(url: String): String =
        url.substringBefore('#').substringBefore('?')

    private val SIGNATURE_PARAM_REGEX = Regex("""([?&]signature=)[^&\s"'<>]+""", RegexOption.IGNORE_CASE)
    private val SAFE_APK_NAME_REGEX = Regex("^[A-Za-z0-9._-]+\\.[Aa][Pp][Kk]$")
    private val SAFE_TAG_REGEX = Regex("^[A-Za-z0-9._+-]{1,64}$")
    private val HTTP_STATUS_REGEX = Regex("""HTTP\s+(\d{3})""")
}
