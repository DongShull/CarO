package io.github.dongshull.caro.diagnostics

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

    const val DEFAULT_FEEDBACK_FORM_LABEL = "打开反馈收集表提交"

    private val SUMMARY_FACT_KEYS = listOf("OpenHC", "系统", "车机", "固件", "无线方式", "导出时间")

    /**
     * 校验编译期配置的在线反馈收集表链接（飞书多维表格表单 / WPS 表单 / 腾讯文档收集表等）：
     * 仅接受合法 `https://` 地址，拒绝空白、控制字符、`javascript:` 及非加密 `http://`。
     */
    fun sanitizeFeedbackFormUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (!trimmed.startsWith("https://", ignoreCase = true)) return null
        val normalized = "https://" + trimmed.substring(8)
        for (ch in normalized) {
            if (ch.code <= 0x20 || ch == '<' || ch == '>' || ch == '"' || ch == '\'' || ch == '\\') {
                return null
            }
        }
        val authority = normalized.substring(8).substringBefore('/').substringBefore('?').substringBefore('#')
        val host = authority.substringBefore(':')
        if (host.isBlank() || !host.contains('.') || host.startsWith('.') || host.endsWith('.')) return null
        return normalized
    }

    /** 拼装适合直接粘贴进飞书/WPS 收集表或工单的精简设备摘要文本。 */
    fun buildSummaryClipboardText(facts: List<Pair<String, String>>, warningCount: Int): String = buildString {
        val byKey = facts.toMap()
        var wrote = 0
        for (key in SUMMARY_FACT_KEYS) {
            val value = byKey[key]?.takeIf { it.isNotBlank() } ?: continue
            if (wrote > 0) append('\n')
            append(key).append("：").append(value)
            wrote++
        }
        if (wrote == 0) {
            for ((k, v) in facts.take(6)) {
                if (wrote > 0) append('\n')
                append(k).append("：").append(v.ifBlank { "（空）" })
                wrote++
            }
        }
        if (wrote > 0) append('\n')
        append("异常日志：").append(warningCount).append(" 条")
    }

    /** 手机扫码打开的纯本地单页 HTML（零外链、自适应手机深浅色、双格式下载、一键复制摘要、可选反馈收集表直达 + 最近异常折叠预览）。 */
    fun renderLandingHtml(
        token: String,
        txtFileName: String,
        zipFileName: String,
        txtBytes: Long,
        zipBytes: Long,
        facts: List<Pair<String, String>>,
        recentWarnings: List<String>,
        warningCount: Int,
        feedbackFormUrl: String? = null,
        feedbackFormLabel: String? = null,
        redacted: Boolean = true,
    ): String {
        val safeToken = escapeHtml(token)
        val safeFormUrl = sanitizeFeedbackFormUrl(feedbackFormUrl)
        val formButtonLabel = feedbackFormLabel?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_FEEDBACK_FORM_LABEL
        val summaryCopyText = buildSummaryClipboardText(facts, warningCount)
        val privacySubtitle = if (redacted) {
            "已开启关键信息脱敏：App 运行日志与各协议连接日志已分节并中文解析，MAC / IP / Wi-Fi / 密钥等已自动打码。"
        } else {
            "当前为原始日志模式（已关闭脱敏）：保留完整地址与网络参数，便于深度排障，请勿直接公开分享。"
        }
        val factRows = buildString {
            for ((k, v) in facts.take(8)) {
                append("<div class=\"kv\"><span class=\"k\">")
                append(escapeHtml(k))
                append("</span><span class=\"v\">")
                append(escapeHtml(v.ifBlank { "（空）" }))
                append("</span></div>\n")
            }
        }
        val feedbackSection = if (safeFormUrl != null) {
            """
              <div class="card">
                <h2>在线提交反馈</h2>
                <p class="sub">1. 先点上方下载 ZIP 日志　2. 复制下方设备摘要　3. 打开收集表粘贴摘要并附上 ZIP 提交。</p>
                <div class="btns">
                  <a class="btn submit" href="${escapeHtml(safeFormUrl)}" target="_blank" rel="noopener noreferrer">
                    <span>${escapeHtml(formButtonLabel)}</span>
                    <small>↗</small>
                  </a>
                </div>
                <p class="tip">提示：若手机正连着无外网的车机热点，先完成上方下载，再切回 4G/5G 打开收集表即可提交。</p>
              </div>
            """.trimIndent()
        } else {
            ""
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
            h2{margin:0 0 6px;font-size:16px}
            .sub{margin:0;color:var(--muted);font-size:13px}
            .tip{margin:10px 0 0;color:var(--muted);font-size:12px}
            .btns{display:flex;flex-direction:column;gap:10px;margin-top:14px}
            .btn{display:flex;justify-content:space-between;align-items:center;width:100%;padding:14px 16px;border-radius:12px;text-decoration:none;font:600 15px/1.3 inherit;border:1px solid var(--border);color:var(--text);background:var(--code);cursor:pointer;text-align:left}
            .btn.primary{background:var(--accent);color:var(--accent-fg);border-color:transparent}
            .btn.submit{background:var(--ok);color:#fff;border-color:transparent}
            .btn small{font-weight:400;opacity:.85}
            .card-hd{display:flex;justify-content:space-between;align-items:center;gap:10px;margin-bottom:8px}
            .copy-btn{padding:6px 12px;border-radius:999px;border:1px solid var(--border);background:var(--code);color:var(--text);font:600 12px/1.2 inherit;cursor:pointer}
            .copy-btn.done{color:var(--ok);border-color:var(--ok)}
            .kv{display:flex;justify-content:space-between;gap:12px;padding:6px 0;border-bottom:1px solid var(--border);font-size:13px}
            .kv:last-child{border-bottom:none}
            .k{color:var(--muted);flex-shrink:0}
            .v{text-align:right;word-break:break-all}
            details summary{cursor:pointer;font-weight:600;font-size:14px}
            pre{margin:10px 0 0;padding:12px;border-radius:10px;background:var(--code);border:1px solid var(--border);overflow-x:auto;font:12px/1.45 ui-monospace,SFMono-Regular,Menlo,monospace;white-space:pre-wrap;word-break:break-all}
            .ok{margin:0;color:var(--ok);font-size:13px}
            .sr{position:fixed;left:-9999px;top:0;opacity:0}
            </style>
            </head>
            <body>
            <div class="wrap">
              <div class="card">
                <h1>OpenHC 诊断日志</h1>
                <p class="sub">$privacySubtitle</p>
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
              $feedbackSection
              <div class="card">
                <div class="card-hd">
                  <h2>设备与版本摘要</h2>
                  <button type="button" class="copy-btn" id="copyBtn" onclick="copySummary()">复制设备摘要</button>
                </div>
                $factRows
                <textarea id="sum" class="sr" readonly>${escapeHtml(summaryCopyText)}</textarea>
              </div>
              <div class="card">
                $warnSection
              </div>
            </div>
            <script>
            function copySummary(){
              var el=document.getElementById('sum');
              var btn=document.getElementById('copyBtn');
              if(!el||!btn)return;
              var done=function(){btn.textContent='已复制 ✓';btn.classList.add('done');setTimeout(function(){btn.textContent='复制设备摘要';btn.classList.remove('done');},2200);};
              if(navigator.clipboard&&navigator.clipboard.writeText){
                navigator.clipboard.writeText(el.value).then(done).catch(function(){fallbackCopy(el,done);});
              }else{fallbackCopy(el,done);}
            }
            function fallbackCopy(el,done){
              el.focus();el.select();el.setSelectionRange(0,el.value.length);
              try{if(document.execCommand('copy'))done();}catch(e){}
            }
            </script>
            </body>
            </html>
        """.trimIndent()
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
