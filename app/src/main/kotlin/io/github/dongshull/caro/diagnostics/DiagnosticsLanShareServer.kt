package io.github.dongshull.caro.diagnostics

import android.content.Context
import androidx.compose.runtime.Immutable
import io.github.dongshull.caro.BuildConfig
import io.github.dongshull.caro.diagnostics.DiagnosticsLanShareLogic.LanEndpoint
import io.github.dongshull.caro.diagnostics.DiagnosticsLanShareLogic.Route
import io.github.dongshull.caro.platform.log.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

@Immutable
internal sealed class LanShareState {
    object Idle : LanShareState()
    object Preparing : LanShareState()

    data class Active(
        val endpoints: List<LanEndpoint>,
        val selectedIndex: Int,
        val port: Int,
        val token: String,
        val txtFileName: String,
        val zipFileName: String,
        val txtBytes: Long,
        val zipBytes: Long,
        val warningCount: Int,
        val downloadCount: Int,
        val expiresAtMillis: Long,
        val redacted: Boolean = true,
    ) : LanShareState() {
        val selectedEndpoint: LanEndpoint
            get() = endpoints[selectedIndex.coerceIn(0, endpoints.lastIndex)]

        val url: String
            get() = DiagnosticsLanShareLogic.buildLandingUrl(selectedEndpoint.ipAddress, port, token)
    }

    data class Error(
        val message: String,
        val noLan: Boolean = false,
    ) : LanShareState()
}

/**
 * 一次性只读局域网日志下载服务（纯 JDK [ServerSocket]，零第三方依赖）：
 * - 仅在用户主动打开「扫码取日志」弹窗期间存活，关窗或满 [TTL_MILLIS]（3 分钟）自动关闭并清理临时缓存；
 * - 每次启动生成 128 位随机 Token，仅开放该次快照的预览页、`.zip`、`.txt` 三条只读路径；
 * - 支持手机连车机热点（含无线投屏进行中）、车机连手机热点、同 Wi-Fi 等所有局域网场景。
 */
internal class DiagnosticsLanShareServer {

    private val mutableState = MutableStateFlow<LanShareState>(LanShareState.Idle)
    val state: StateFlow<LanShareState> = mutableState.asStateFlow()

    private val lock = Any()
    private val generation = AtomicInteger(0)
    private val activeClients = AtomicInteger(0)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var activeSnapshot: DiagnosticsExport.ReportSnapshot? = null

    @Volatile
    private var activeLandingHtml: ByteArray = ByteArray(0)

    @Volatile
    private var activeToken: String = ""

    @Volatile
    private var expiresAtMillis: Long = 0L

    /** 打包最新日志并启动（或刷新）一次性局域网服务。 */
    fun startOrRefresh(context: Context, redact: Boolean = true) {
        val app = context.applicationContext ?: context
        val myGen = generation.incrementAndGet()
        closeSocketOnly()
        mutableState.value = LanShareState.Preparing
        Thread({
            try {
                val endpoints = discoverLanEndpoints()
                if (generation.get() != myGen) return@Thread
                if (endpoints.isEmpty()) {
                    DiagnosticsExport.cleanupShareCache(app)
                    mutableState.value = LanShareState.Error(
                        message = "未检测到可用局域网地址，请先让手机与车机连同一 Wi-Fi / 热点（或保持无线投屏连接），也可以直接点「导出」保存到本地。",
                        noLan = true,
                    )
                    return@Thread
                }

                val snapshot = DiagnosticsExport.buildShareSnapshot(app, redact = redact)
                if (generation.get() != myGen) {
                    DiagnosticsExport.cleanupShareCache(app)
                    return@Thread
                }

                val randomBytes = ByteArray(16)
                SecureRandom().nextBytes(randomBytes)
                val token = DiagnosticsLanShareLogic.encodeHexToken(randomBytes)
                val landingHtml = DiagnosticsLanShareLogic.renderLandingHtml(
                    token = token,
                    txtFileName = snapshot.txtFileName,
                    zipFileName = snapshot.zipFileName,
                    txtBytes = snapshot.txtBytes,
                    zipBytes = snapshot.zipBytes,
                    facts = snapshot.facts,
                    recentWarnings = snapshot.recentWarnings,
                    warningCount = snapshot.warningCount,
                    feedbackFormUrl = BuildConfig.FEEDBACK_FORM_URL,
                    feedbackFormLabel = BuildConfig.FEEDBACK_FORM_LABEL,
                    redacted = redact,
                ).toByteArray(Charsets.UTF_8)

                val socket = ServerSocket(0).apply {
                    soTimeout = ACCEPT_POLL_MS
                }
                val port = socket.localPort
                val expires = System.currentTimeMillis() + TTL_MILLIS

                synchronized(lock) {
                    if (generation.get() != myGen) {
                        runCatching { socket.close() }
                        DiagnosticsExport.cleanupShareCache(app)
                        return@Thread
                    }
                    serverSocket = socket
                    activeSnapshot = snapshot
                    activeLandingHtml = landingHtml
                    activeToken = token
                    expiresAtMillis = expires
                }

                mutableState.value = LanShareState.Active(
                    endpoints = endpoints,
                    selectedIndex = 0,
                    port = port,
                    token = token,
                    txtFileName = snapshot.txtFileName,
                    zipFileName = snapshot.zipFileName,
                    txtBytes = snapshot.txtBytes,
                    zipBytes = snapshot.zipBytes,
                    warningCount = snapshot.warningCount,
                    downloadCount = 0,
                    expiresAtMillis = expires,
                    redacted = redact,
                )
                Log.i(
                    TAG,
                    "局域网扫码取日志已就绪：${endpoints.first().ipAddress}:$port（候选网卡 ${endpoints.size} 个，ZIP ${snapshot.zipBytes} 字节，${if (redact) "已脱敏" else "原始日志"}）",
                )
                acceptLoop(app, socket, myGen)
            } catch (t: Throwable) {
                if (generation.get() != myGen) return@Thread
                val reason = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                Log.w(TAG, "启动扫码取日志服务失败：$reason")
                DiagnosticsExport.cleanupShareCache(app)
                mutableState.value = LanShareState.Error("启动局域网共享失败：$reason")
            }
        }, "OpenHC-LanShare").apply {
            isDaemon = true
            start()
        }
    }

    /** 多网卡时切换展示的局域网 IP 并即时刷新二维码。 */
    fun selectEndpoint(index: Int) {
        val cur = mutableState.value as? LanShareState.Active ?: return
        if (index !in cur.endpoints.indices || index == cur.selectedIndex) return
        mutableState.value = cur.copy(selectedIndex = index)
    }

    /** 立即停止服务并清理临时日志缓存（耗时 I/O 放后台线程，不阻塞界面主线程）。 */
    fun stop(context: Context) {
        val app = context.applicationContext ?: context
        generation.incrementAndGet()
        synchronized(lock) {
            activeSnapshot = null
            activeLandingHtml = ByteArray(0)
            activeToken = ""
            expiresAtMillis = 0L
        }
        mutableState.value = LanShareState.Idle
        Thread({
            closeSocketOnly()
            if (activeClients.get() <= 0) {
                runCatching { DiagnosticsExport.cleanupShareCache(app) }
            }
        }, "OpenHC-LanShareStop").apply {
            isDaemon = true
            start()
        }
    }

    private fun closeSocketOnly() {
        val sock = synchronized(lock) {
            val s = serverSocket
            serverSocket = null
            s
        }
        if (sock != null) {
            runCatching { sock.close() }
        }
    }

    private fun acceptLoop(app: Context, socket: ServerSocket, myGen: Int) {
        try {
            while (generation.get() == myGen && !socket.isClosed) {
                if (System.currentTimeMillis() >= expiresAtMillis) {
                    Log.i(TAG, "局域网扫码取日志已到 3 分钟自动关闭时间")
                    break
                }
                val client = try {
                    socket.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    break
                }
                if (activeClients.incrementAndGet() > MAX_CONCURRENT_CLIENTS) {
                    activeClients.decrementAndGet()
                    runCatching { client.close() }
                    continue
                }
                Thread({
                    try {
                        handleClient(client, myGen)
                    } catch (e: IOException) {
                        // 手机浏览器探测下载链接、取消预览或切后台断开 TCP（Broken pipe / Connection reset / 超时）属正常现象，不能拉崩进程。
                        Log.d(TAG, "扫码取日志客户端连接已断开：${e.message ?: e.javaClass.simpleName}")
                    } catch (e: Exception) {
                        Log.w(TAG, "处理扫码取日志请求失败：${e.javaClass.simpleName}：${e.message}")
                    } finally {
                        activeClients.decrementAndGet()
                        runCatching { client.close() }
                    }
                }, "OpenHC-LanShareClient").apply {
                    isDaemon = true
                    start()
                }
            }
        } finally {
            runCatching { socket.close() }
            if (generation.get() == myGen) {
                DiagnosticsExport.cleanupShareCache(app)
                mutableState.value = LanShareState.Error("本次扫码共享已满 3 分钟自动关闭，点「刷新日志」可重新开启。")
            }
        }
    }

    private fun handleClient(client: Socket, myGen: Int) {
        client.soTimeout = CLIENT_TIMEOUT_MS
        val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.ISO_8859_1))
        val requestLine = reader.readLine() ?: return
        // 读完并丢弃请求头（上限 64 行防畸形请求）。
        var headerLines = 0
        while (headerLines < 64) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            headerLines++
        }
        val out = client.getOutputStream()
        val headOnly = DiagnosticsLanShareLogic.isHeadRequest(requestLine)
        val route = DiagnosticsLanShareLogic.resolveRoute(requestLine, activeToken)
        val snapshot = activeSnapshot
        when (route) {
            Route.LANDING -> {
                val html = activeLandingHtml
                writeHeaders(
                    out = out,
                    status = "200 OK",
                    contentType = "text/html; charset=utf-8",
                    contentLength = html.size.toLong(),
                )
                if (!headOnly) out.write(html)
                out.flush()
            }
            Route.DOWNLOAD_ZIP -> {
                if (snapshot == null || !snapshot.zipFile.isFile) {
                    writeSimpleStatus(out, "404 Not Found", "Not Found")
                    return
                }
                streamFile(out, snapshot.zipFile, snapshot.zipFileName, "application/zip", headOnly)
                if (!headOnly) recordDownload(myGen)
            }
            Route.DOWNLOAD_TXT -> {
                if (snapshot == null || !snapshot.txtFile.isFile) {
                    writeSimpleStatus(out, "404 Not Found", "Not Found")
                    return
                }
                streamFile(out, snapshot.txtFile, snapshot.txtFileName, "text/plain; charset=utf-8", headOnly)
                if (!headOnly) recordDownload(myGen)
            }
            Route.METHOD_NOT_ALLOWED -> writeSimpleStatus(out, "405 Method Not Allowed", "Method Not Allowed")
            Route.NOT_FOUND -> writeSimpleStatus(out, "404 Not Found", "Not Found")
        }
    }

    private fun streamFile(
        out: OutputStream,
        file: File,
        downloadName: String,
        contentType: String,
        headOnly: Boolean,
    ) {
        writeHeaders(
            out = out,
            status = "200 OK",
            contentType = contentType,
            contentLength = file.length(),
            attachmentName = downloadName,
        )
        if (!headOnly) {
            FileInputStream(file).use { input ->
                input.copyTo(out, bufferSize = 32 * 1024)
            }
        }
        out.flush()
    }

    private fun writeHeaders(
        out: OutputStream,
        status: String,
        contentType: String,
        contentLength: Long,
        attachmentName: String? = null,
    ) {
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(status).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(contentLength).append("\r\n")
        if (attachmentName != null) {
            val safe = attachmentName.replace("\"", "").replace("\r", "").replace("\n", "")
            sb.append("Content-Disposition: attachment; filename=\"").append(safe).append("\"\r\n")
        }
        sb.append("Cache-Control: no-store\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun writeSimpleStatus(out: OutputStream, status: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        writeHeaders(out, status, "text/plain; charset=utf-8", bytes.size.toLong())
        out.write(bytes)
        out.flush()
    }

    private fun recordDownload(myGen: Int) {
        if (generation.get() != myGen) return
        mutableState.update { cur ->
            (cur as? LanShareState.Active)?.copy(downloadCount = cur.downloadCount + 1) ?: cur
        }
    }

    private fun discoverLanEndpoints(): List<LanEndpoint> {
        val pairs = ArrayList<Pair<String, String>>()
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        for (iface in Collections.list(interfaces)) {
            val up = try {
                iface.isUp && !iface.isLoopback
            } catch (_: Exception) {
                false
            }
            if (!up) continue
            val name = iface.name ?: continue
            val addrs = try {
                iface.inetAddresses?.let { Collections.list(it) } ?: emptyList()
            } catch (_: Throwable) {
                emptyList()
            }
            for (addr in addrs) {
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    val host = addr.hostAddress ?: continue
                    pairs.add(name to host)
                }
            }
        }
        return DiagnosticsLanShareLogic.selectLanEndpoints(pairs)
    }

    companion object {
        private const val TAG = "OpenHC-LanShare"
        private const val TTL_MILLIS = 180_000L
        private const val ACCEPT_POLL_MS = 1_000
        private const val CLIENT_TIMEOUT_MS = 10_000
        private const val MAX_CONCURRENT_CLIENTS = 6
    }
}
