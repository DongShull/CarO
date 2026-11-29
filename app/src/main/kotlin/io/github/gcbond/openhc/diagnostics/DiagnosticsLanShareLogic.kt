package io.github.gcbond.openhc.diagnostics

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 局域网「扫码取日志」纯逻辑（零 Android 依赖，完整 JVM 单测覆盖）：
 * - 多网卡候选筛选与排序（剔除回环、有线投屏 TUN、蜂窝 4G 网卡，优先车机热点/Wi-Fi）；
 * - 128 位一次性随机 Token 路由解析（严格拦截路径穿越与非 GET/HEAD 请求）；
 * - 手机扫码落地页 HTML 渲染（零外链、自动适配手机深浅色、提供 `.zip`/`.txt` 双下载与最近异常折叠预览）；
 * - 标准 ZIP 打包与字节大小格式化。
 */
internal object DiagnosticsLanShareLogic {

    data class LanEndpoint(
        val interfaceName: String,
        val ipAddress: String,
        val label: String,
        val priority: Int,
    )

    enum class Route {
        LANDING,
        DOWNLOAD_ZIP,
        DOWNLOAD_TXT,
        NOT_FOUND,
        METHOD_NOT_ALLOWED,
    }

    private val EXCLUDED_PREFIXES = listOf(
        "lo",
        "tun",
        "tap",
        "ppp",
        "wg",
        "rmnet",
        "ccmni",
        "pdp",
        "wwan",
        "clat",
        "dummy",
        "sit",
        "ip6tnl",
        "v4-",
    )

    private val HOTSPOT_PREFIXES = listOf("ap", "swlan", "softap", "p2p-", "tether")
    private val WIFI_PREFIXES = listOf("wlan", "wifi", "wlp")
    private val ETHERNET_PREFIXES = listOf("eth", "en", "rndis", "usb")

    /** 从 `(网卡名, IPv4)` 候选列表中筛选局域网可达地址，按车机热点 → Wi-Fi → 有线 → 其它私网排序并去重。 */
    fun selectLanEndpoints(candidates: List<Pair<String, String>>): List<LanEndpoint> {
        val seenIp = HashSet<String>()
        val result = ArrayList<LanEndpoint>(candidates.size)
        for ((rawName, rawIp) in candidates) {
            val name = rawName.trim()
            val ip = rawIp.trim()
            if (name.isEmpty() || !isReachableLanIpv4(ip)) continue
            val lower = name.lowercase(Locale.ROOT)
            if (EXCLUDED_PREFIXES.any { lower.startsWith(it) }) continue
            if (!seenIp.add(ip)) continue
            val (priority, label) = classifyInterface(lower)
            result.add(LanEndpoint(interfaceName = name, ipAddress = ip, label = label, priority = priority))
        }
        return result.sortedWith(compareBy<LanEndpoint>({ it.priority }, { it.interfaceName }, { it.ipAddress }))
    }

    /** 仅接受私网 IPv4（RFC1918：192.168/16、10/8、172.16-31/12），自动剔除回环、链路本地与运营商公网/CGNAT 地址。 */
    fun isReachableLanIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return false
            if (v !in 0..255) return false
            octets[i] = v
        }
        val a = octets[0]
        val b = octets[1]
        if (a == 127 || a == 0 || (a == 169 && b == 254)) return false
        return a == 192 && b == 168 ||
            a == 10 ||
            (a == 172 && b in 16..31)
    }

    private fun classifyInterface(lowerName: String): Pair<Int, String> = when {
        HOTSPOT_PREFIXES.any { lowerName.startsWith(it) } || lowerName == "wlan1" -> 10 to "车机热点"
        WIFI_PREFIXES.any { lowerName.startsWith(it) } -> 20 to "Wi-Fi"
        ETHERNET_PREFIXES.any { lowerName.startsWith(it) } -> 30 to "有线局域网"
        else -> 40 to "局域网"
    }

    fun encodeHexToken(randomBytes: ByteArray): String {
        val sb = StringBuilder(randomBytes.size * 2)
        for (b in randomBytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    fun buildLandingUrl(ip: String, port: Int, token: String): String = "http://$ip:$port/r/$token"

    /**
     * 严格解析 HTTP/1.x 请求行：
     * - 仅允许 `GET` / `HEAD`；
     * - 拒绝含 `..`、`\`、编码点号的路径穿越；
     * - 仅放行匹配本次随机 [expectedToken] 的 3 条只读路径。
     */
    fun resolveRoute(requestLine: String?, expectedToken: String): Route {
        if (requestLine.isNullOrBlank() || expectedToken.isBlank()) return Route.NOT_FOUND
        val parts = requestLine.trim().split(' ')
        if (parts.size < 2) return Route.NOT_FOUND
        val method = parts[0].uppercase(Locale.ROOT)
        if (method != "GET" && method != "HEAD") return Route.METHOD_NOT_ALLOWED
        val rawTarget = parts[1]
        val path = rawTarget.substringBefore('?').substringBefore('#')
        if (path.contains("..") || path.contains('\\') || path.lowercase(Locale.ROOT).contains("%2e")) {
            return Route.NOT_FOUND
        }
        val base = "/r/$expectedToken"
        return when (path) {
            base, "$base/" -> Route.LANDING
            "$base/download.zip" -> Route.DOWNLOAD_ZIP
            "$base/download.txt" -> Route.DOWNLOAD_TXT
            else -> Route.NOT_FOUND
        }
    }

    fun isHeadRequest(requestLine: String?): Boolean =
        requestLine?.trim()?.startsWith("HEAD ", ignoreCase = true) == true

    /** 将原始诊断文本压缩为单文件标准 ZIP（手机邮箱、微信与系统文件均原生支持预览解压）。 */
    fun writeZip(sourceFile: File, entryName: String, destZip: File) {
        ZipOutputStream(FileOutputStream(destZip)).use { zos ->
            zos.setLevel(Deflater.DEFAULT_COMPRESSION)
            val entry = ZipEntry(entryName).apply {
                time = sourceFile.lastModified()
            }
            zos.putNextEntry(entry)
            FileInputStream(sourceFile).use { input ->
                input.copyTo(zos, bufferSize = 32 * 1024)
            }
            zos.closeEntry()
            zos.finish()
        }
    }

    fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    }

    fun escapeHtml(text: String): String {
        val sb = StringBuilder(text.length + 16)
        for (ch in text) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&#39;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /** 手机扫码打开的纯本地单页 HTML（零外链、自适应手机深浅色、双格式一键下载 + 最近异常折叠预览）。 */
    fun renderLandingHtml(
        token: String,
        txtFileName: String,
        zipFileName: String,
        txtBytes: Long,
        zipBytes: Long,
        facts: List<Pair<String, String>>,
        recentWarnings: List<String>,
        warningCount: Int,
    ): String {
        val safeToken = escapeHtml(token)
        val factRows = buildString {
            for ((k, v) in facts.take(8)) {
                append("<div class=\"kv\"><span class=\"k\">")
                append(escapeHtml(k))
                append("</span><span class=\"v\">")
                append(escapeHtml(v.ifBlank { "（空）" }))
                append("</span></div>\n")
            }
        }
        val warnSection = if (recentWarnings.isEmpty()) {
            "<p class=\"ok\">本次日志未检测到警告或错误（WARN / ERROR）。</p>"
        } else {
            val lines = recentWarnings.joinToString("\n") { escapeHtml(it) }
            """
            <details>
              <summary>展开查看最近 ${recentWarnings.size} 条异常（共 $warningCount 条警告/错误）</summary>
              <pre>$lines</pre>
            </details>
            """.trimIndent()
        }
        return """
            <!doctype html>
            <html lang="zh-CN">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>OpenHC 诊断日志取回</title>
            <style>
            :root{--bg:#f4f6f8;--card:#fff;--border:#e2e8f0;--text:#0f172a;--muted:#64748b;--accent:#2563eb;--accent-fg:#fff;--ok:#16a34a;--code:#f8fafc}
            @media(prefers-color-scheme:dark){:root{--bg:#0b1118;--card:#131c26;--border:#233142;--text:#f1f5f9;--muted:#94a3b8;--accent:#3b82f6;--accent-fg:#fff;--ok:#4ade80;--code:#0f1720}}
            *{box-sizing:border-box}
            body{margin:0;padding:18px 14px 32px;background:var(--bg);color:var(--text);font:15px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif}
            .wrap{max-width:640px;margin:0 auto;display:flex;flex-direction:column;gap:14px}
            .card{background:var(--card);border:1px solid var(--border);border-radius:16px;padding:16px}
            h1{margin:0 0 6px;font-size:20px}
            .sub{margin:0;color:var(--muted);font-size:13px}
            .btns{display:flex;flex-direction:column;gap:10px;margin-top:14px}
            .btn{display:flex;justify-content:space-between;align-items:center;padding:14px 16px;border-radius:12px;text-decoration:none;font-weight:600;border:1px solid var(--border);color:var(--text);background:var(--code)}
            .btn.primary{background:var(--accent);color:var(--accent-fg);border-color:transparent}
            .btn small{font-weight:400;opacity:.85}
            .kv{display:flex;justify-content:space-between;gap:12px;padding:6px 0;border-bottom:1px solid var(--border);font-size:13px}
            .kv:last-child{border-bottom:none}
            .k{color:var(--muted);flex-shrink:0}
            .v{text-align:right;word-break:break-all}
            details summary{cursor:pointer;font-weight:600;font-size:14px}
            pre{margin:10px 0 0;padding:12px;border-radius:10px;background:var(--code);border:1px solid var(--border);overflow-x:auto;font:12px/1.45 ui-monospace,SFMono-Regular,Menlo,monospace;white-space:pre-wrap;word-break:break-all}
            .ok{margin:0;color:var(--ok);font-size:13px}
            </style>
            </head>
            <body>
            <div class="wrap">
              <div class="card">
                <h1>OpenHC 诊断日志</h1>
                <p class="sub">仅含 OpenHC 运行记录，不含连接密钥与 WiFi 密码，蓝牙/网卡地址已自动脱敏。</p>
                <div class="btns">
                  <a class="btn primary" href="/r/$safeToken/download.zip" download="${escapeHtml(zipFileName)}">
                    <span>下载 ZIP 压缩日志（推荐）</span>
                    <small>${formatBytes(zipBytes)}</small>
                  </a>
                  <a class="btn" href="/r/$safeToken/download.txt" download="${escapeHtml(txtFileName)}">
                    <span>下载 TXT 原始文本</span>
                    <small>${formatBytes(txtBytes)}</small>
                  </a>
                </div>
              </div>
              <div class="card">
                $factRows
              </div>
              <div class="card">
                $warnSection
              </div>
            </div>
            </body>
            </html>
        """.trimIndent()
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
