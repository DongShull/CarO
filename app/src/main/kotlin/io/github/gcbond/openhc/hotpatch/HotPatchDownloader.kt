package io.github.gcbond.openhc.hotpatch

import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.core.hotpatch.HotPatchCatalog
import io.github.gcbond.openhc.core.hotpatch.HotPatchCrypto
import io.github.gcbond.openhc.core.hotpatch.HotPatchJson
import io.github.gcbond.openhc.platform.log.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 热更双源拉取与断点续传下载器（对应方案 §6）：
 * - 国内优先 Gitee 镜像，其次 GitHub 加速代理，再兜底 GitHub 直连；
 * - 元数据请求追加 `breakCache` 破除 CDN 缓存，并带本地缓存与失败退避防止 Gitee 频控；
 * - 补丁下载使用目标模块同目录 `.part` 临时文件 + HTTP `Range` 断点续传 + 流式 SHA-256 校验。
 */
internal object HotPatchDownloader {
    private const val TAG = "OpenHC-HotPatch"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 25_000
    private const val MAX_CATALOG_BYTES = 512 * 1024

    data class CatalogFetchResult(
        val catalog: HotPatchCatalog,
        val sourceLabel: String,
        val fromCache: Boolean = false,
    )

    fun catalogCandidates(): List<Pair<String, String>> {
        val bust = System.currentTimeMillis() / 1000L
        val gitee = "https://gitee.com/${BuildConfig.GITEE_MIRROR_OWNER}/${BuildConfig.GITEE_MIRROR_REPO}/raw/main/patches/patches-catalog.json?t=$bust"
        val github = "https://github.com/${BuildConfig.UPDATE_REPO}/releases/latest/download/patches-catalog.json?t=$bust"
        val proxyOrigin = BuildConfig.UPDATE_PROXY_ORIGIN.trimEnd('/')
        val proxy = if (proxyOrigin.isNotEmpty()) "$proxyOrigin/$github" else null
        return buildList {
            add("Gitee 国内源" to gitee)
            if (proxy != null) add("GitHub 加速代理" to proxy)
            add("GitHub 直连" to github)
        }
    }

    fun fetchCatalog(cacheFile: File): CatalogFetchResult {
        var lastError: String = "所有补丁源均不可达"
        for ((label, url) in catalogCandidates()) {
            try {
                val text = httpGetText(url)
                val parsed = HotPatchJson.parseCatalog(text)
                runCatching {
                    cacheFile.parentFile?.mkdirs()
                    cacheFile.writeText(text, Charsets.UTF_8)
                }
                Log.i(TAG, "拉取热更清单成功（$label，共 ${parsed.patches.size} 条补丁）")
                return CatalogFetchResult(parsed, label, fromCache = false)
            } catch (e: Exception) {
                lastError = "$label：${e.message ?: e.javaClass.simpleName}"
                Log.w(TAG, "拉取热更清单失败（$lastError）")
            }
        }
        if (cacheFile.isFile) {
            runCatching {
                val cached = HotPatchJson.parseCatalog(cacheFile.readText(Charsets.UTF_8))
                Log.i(TAG, "网络拉取热更清单失败，已回退本地缓存清单（共 ${cached.patches.size} 条）")
                return CatalogFetchResult(cached, "本地离线缓存", fromCache = true)
            }
        }
        throw IOException(lastError)
    }

    /**
     * 按候选镜像依次下载补丁字节（支持 HTTP `Range` 断点续传，临时 `.part` 文件严格位于 [samePartitionDir] 内），
     * 完成后校验 [expectedSha256] 并清理 `.part` 文件。
     */
    fun downloadVerifiedBytes(
        urls: List<Pair<String, String>>,
        samePartitionDir: File,
        partName: String,
        expectedSha256: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): ByteArray {
        if (!samePartitionDir.isDirectory && !samePartitionDir.mkdirs()) {
            throw IOException("无法创建下载目录：${samePartitionDir.absolutePath}")
        }
        val partFile = File(samePartitionDir, partName)
        var lastError = "没有可用的补丁下载地址"
        for ((label, url) in urls) {
            try {
                downloadWithResume(url, partFile, onProgress)
                val actualSha = HotPatchCrypto.sha256Hex(partFile)
                if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                    partFile.delete()
                    throw IOException("SHA-256 校验不匹配（期望 ${expectedSha256.take(12)}…，实际 ${actualSha.take(12)}…）")
                }
                val bytes = partFile.readBytes()
                partFile.delete()
                Log.i(TAG, "补丁下载并校验通过（$label，${bytes.size} 字节）")
                return bytes
            } catch (e: Exception) {
                lastError = "$label：${e.message ?: e.javaClass.simpleName}"
                Log.w(TAG, "补丁下载尝试失败（$lastError）")
            }
        }
        throw IOException(lastError)
    }

    private fun downloadWithResume(
        urlStr: String,
        partFile: File,
        onProgress: (Long, Long) -> Unit,
    ) {
        val existing = if (partFile.isFile) partFile.length() else 0L
        val conn = openConnection(urlStr)
        if (existing > 0L) {
            conn.setRequestProperty("Range", "bytes=$existing-")
        }
        try {
            val code = conn.responseCode
            val resumeAccepted = code == HttpURLConnection.HTTP_PARTIAL && existing > 0L
            if (code != HttpURLConnection.HTTP_OK && !resumeAccepted) {
                if (code == 416) {
                    // Range 越界，清掉残片重新完整下载
                    partFile.delete()
                }
                throw IOException("HTTP $code")
            }
            val append = resumeAccepted
            if (!append && partFile.exists()) partFile.delete()
            val contentLen = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: conn.contentLength.toLong()
            val total = if (contentLen > 0L) (if (append) existing + contentLen else contentLen) else -1L
            var written = if (append) existing else 0L
            conn.inputStream.use { input ->
                FileOutputStream(partFile, append).use { fos ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        written += n
                        onProgress(written, total)
                    }
                    fos.flush()
                    fos.fd.sync()
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpGetText(urlStr: String): String {
        val conn = openConnection(urlStr)
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            val raw = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_CATALOG_BYTES) throw IOException("清单体积超限")
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            return String(raw, Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnection(urlStr: String): HttpURLConnection =
        (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("User-Agent", "OpenHC/${BuildConfig.VERSION_NAME}")
            setRequestProperty("Cache-Control", "no-cache")
        }
}
