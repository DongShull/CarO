package org.caro.receiver.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Base64
import org.caro.receiver.protocol.hicar.host.BuildConfig
import org.caro.receiver.CaroApp
import org.caro.receiver.identity.DeviceIdentity
import org.caro.receiver.identity.DeviceIdentitySnapshot
import org.caro.receiver.platform.log.Log
import java.io.File
import java.io.RandomAccessFile
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

/**
 * 自动全量日志上报（独立模块，与「一键上报」[DiagnosticsReporter] 完全隔离，互不依赖、互不触碰）：
 *
 * - **传什么**：[LogRecorder] 的全部日志（上一份 log.1.txt + 当前 log.txt 的全部新增尾部 + crash.txt），
 *   上报会话的「设置快照」（[SettingsSnapshotDump]，敏感键已脱敏）与车型/系统/版本/协议信息（文件名与提交说明都带）。
 *   正文逐行强制脱敏，设置仅含白名单项。
 * - **何时传**：App 启动（延迟 12 秒等日志文件就绪）、投屏会话断开（[requestDrain]）、网络恢复（ConnectivityManager 回调）。
 *   满足「有用了 → 断开 → 再次重启就把上次的全量日志全部上报」的节奏；无网络期间日志在本地文件里自然积攒，
 *   恢复后按字节增量把积攒部分全部补报。
 * - **前置检查**：先看车机有无网络（ConnectivityManager），再探测日志上报网址可达（Gitee API + 令牌，兼校验配置），
 *   都通过才动手；任一不过就退避等待下一次触发（5/15/30 分钟封顶），绝不阻塞、绝不打扰用户。
 * - **增量对账**：每个文件记「已上报字节偏移」，只传新增尾部（≤600KB 一块，Gitee contents 接口对大文件有限制），
 *   状态持久化在 auto-report/state.json，重启不丢；日志文件轮转/清空后偏移自动归零重新计。
 * - **失败保护**：令牌/仓库配置类错误（401/403/404）进程内停用并大声记日志；临时网络错误退避重试；
 *   413 按块过大自动减半重试。全程后台线程，不碰主线程与投屏链路。
 */
internal object AutoLogUploader {
    private const val TAG = "CarO-DiagAuto"
    private const val STATE_FILE = "state.json"
    private const val CHUNK_BYTES = 600_000
    private const val MIN_CHUNK_BYTES = 200_000
    private val BACKOFF_STEPS_MS = longArrayOf(5 * 60_000L, 15 * 60_000L, 30 * 60_000L)

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CarO-DiagAuto").apply { isDaemon = true }
    }
    private val drainQueued = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private var networkCallbackRegistered = false

    /** 状态（worker 线程独占读写）。 */
    private var state = State()
    private var disabledReason: String? = null
    private var chunkBytes = CHUNK_BYTES
    private var settingsSentDay = ""

    class State {
        /** 文件名 → 已上报字节偏移。 */
        val files = LinkedHashMap<String, Long>()
        var failures = 0
        var nextAttemptWallMs = 0L
        var seq = 0

        fun toJson(): String {
            val filesJson = JSONObject()
            for ((name, bytes) in files) filesJson.put(name, bytes)
            return JSONObject()
                .put("files", filesJson)
                .put("failures", failures)
                .put("nextAttemptWallMs", nextAttemptWallMs)
                .put("seq", seq)
                .toString()
        }

        companion object {
            fun fromJson(text: String): State {
                val out = State()
                runCatching {
                    val json = JSONObject(text)
                    val filesJson = json.optJSONObject("files")
                    if (filesJson != null) {
                        for (key in filesJson.keys()) out.files[key] = filesJson.optLong(key, 0L)
                    }
                    out.failures = json.optInt("failures", 0)
                    out.nextAttemptWallMs = json.optLong("nextAttemptWallMs", 0L)
                    out.seq = json.optInt("seq", 0)
                }
                return out
            }
        }
    }

    /** 进程内初始化：读状态、注册网络恢复回调、排第一次。任意线程可调，重复调用无害。 */
    fun start(context: Context) {
        if (!started.compareAndSet(false, true)) {
            requestDrain(context, "再次触发")
            return
        }
        val app = context.applicationContext ?: context
        worker.execute {
            state = State.fromJson(
                runCatching { File(reportDir(app), STATE_FILE).readText() }.getOrDefault(""),
            )
        }
        registerNetworkCallback(app)
        requestDrain(app, "启动")
    }

    /** 投屏会话断开、网络恢复等场景调：排一次条件检查与增量上报。幂等，一秒内的多次触发合并成一次。 */
    fun requestDrain(context: Context, reason: String) {
        val app = context.applicationContext ?: context
        if (drainQueued.compareAndSet(false, true)) {
            worker.execute {
                drainQueued.set(false)
                drain(app, reason)
            }
        }
    }

    // ---------------------------------------------------------------- 排水

    private fun drain(app: Context, reason: String) {
        if (!DiagnosticsReporter.enabled) return
        if (!LogRecorder.logFiles().any { it.isFile } && LogRecorder.crashFile()?.isFile != true) return
        disabledReason?.let {
            Log.w(TAG, "自动上报保持停用（$it）")
            return
        }
        val now = System.currentTimeMillis()
        if (state.failures > 0 && now < state.nextAttemptWallMs) {
            val leftSec = (state.nextAttemptWallMs - now) / 1000
            Log.i(TAG, "自动上报退避中（连续失败 ${state.failures} 次，剩 ${leftSec}s），本次跳过（来源=$reason）")
            return
        }
        if (!isNetworkUp(app)) {
            Log.i(TAG, "自动上报跳过：车机当前无可用网络（来源=$reason），日志继续本地积攒")
            return
        }
        if (!probeEndpoint(app)) return

        val model = sanitize(Build.MODEL)
        val identity = DeviceIdentity.get(app)
        var uploadedAny = false
        for (entry in uploadPlan()) {
            val (file, key) = entry
            if (!file.isFile) continue
            val length = file.length()
            val sent = state.files[key] ?: 0L
            if (length < sent) {
                // 文件被轮转/清空：偏移归零重新计。
                state.files[key] = 0L
                continue
            }
            if (length == sent) continue
            while (state.files[key] ?: 0L < length) {
                val offset = state.files[key] ?: 0L
                val chunk = runCatching { readChunk(file, offset, minOf(offset + chunkBytes, length)) }
                    .getOrElse { markFailure(); return }
                val (end, body) = chunk
                if (end == offset) break // 等待完整行
                val ok = uploadChunk(app, key, offset, end, model, body, identity)
                if (!ok) {
                    markFailure()
                    persistState(app)
                    return // 退避后由下一次触发续传剩余部分。
                }
                state.files[key] = end
                uploadedAny = true
                persistState(app)
            }
        }
        if (uploadedAny || state.failures > 0) {
            state.failures = 0
            state.nextAttemptWallMs = 0L
            persistState(app)
            Log.i(TAG, "自动全量上报完成（来源=$reason）")
        }
        uploadSettingsSnapshot(app, model, reason, identity)
    }

    /** 上传顺序：上一份 → 当前 → 崩溃记录。 */
    private fun uploadPlan(): List<Pair<File, String>> {
        val files = LogRecorder.logFiles()
        val previous = files.firstOrNull { it.name == LogRecorder.PREVIOUS } ?: files.getOrNull(0)
        val current = files.firstOrNull { it.name == LogRecorder.CURRENT }
        val out = ArrayList<Pair<File, String>>()
        if (previous != null) out += previous to previous.name
        if (current != null && current != previous) out += current to current.name
        LogRecorder.crashFile()?.let { out += it to it.name }
        return out
    }

    // ---------------------------------------------------------------- 单块上传

    internal fun safeBody(raw: String) = raw.lineSequence()
        .joinToString("\n", transform = DiagnosticsLogPipeline::redactSensitive).encodeToByteArray()

    // 偏移按原始字节计，不能让分块拆开待脱敏字段。
    internal fun readChunk(file: File, offset: Long, limit: Long): Pair<Long, ByteArray> =
        RandomAccessFile(file, "r").use { input ->
            // 旧版本可能停在敏感字段中间，回到该行开头重新脱敏。
            var start = offset
            while (start > 0) {
                input.seek(start - 1)
                if (input.read() == 10) break
                start--
            }
            input.seek(start)
            val data = ByteArray((limit - start).toInt())
            input.readFully(data)
            val size = if (file.name == LogRecorder.CRASH && limit == input.length()) data.size
                else data.indexOfLast { it == 10.toByte() } + 1
            if (start + size <= offset) return offset to byteArrayOf()
            start + size to safeBody(data.decodeToString(0, size))
        }

    private fun uploadChunk(
        app: Context,
        key: String,
        offset: Long,
        end: Long,
        model: String,
        bytes: ByteArray,
        identity: DeviceIdentitySnapshot,
    ): Boolean {
        state.seq += 1
        val now = System.currentTimeMillis()
        val protocolLabel = protocol(app)
        val suffix = "auto_${key.substringBeforeLast('.')}_${state.seq}"
        val target = IdentityReportCatalog.build(app, identity, protocolLabel, now, suffix)
        val headerWithSource = target.header + "上报来源：自动全量（文件=$key 偏移=$offset～$end）\n"
        val content = safeBody(headerWithSource + bytes.toString(Charsets.UTF_8))
        val summary = "[诊断-自动] 短ID=${identity.shortId} | 车型=${identity.vehicleId} | $model(A${Build.VERSION.RELEASE}) | " +
            "CarO ${BuildConfig.VERSION_NAME} | $protocolLabel | $key 增量 ${bytes.size} 字节（偏移 $offset～$end）"
        val payload = JSONObject()
            .put("access_token", BuildConfig.REPORT_TOKEN)
            .put("content", Base64.encodeToString(content, Base64.NO_WRAP))
            .put("message", DiagnosticsLogPipeline.redactSensitive(summary))
            .toString().toByteArray(Charsets.UTF_8)
        val url = URL("https://gitee.com/api/v5/repos/${BuildConfig.REPORT_OWNER}/${BuildConfig.REPORT_REPO}/contents/${target.relativePath}")
        return runCatching {
            val code = postPayload(url, payload)
            when {
                code == 201 -> {
                    Log.i(TAG, "自动上报 $key 偏移 $offset～$end（${bytes.size} 字节）成功，路径=${target.relativePath} 短ID=${identity.shortId}")
                    true
                }
                code == 413 -> {
                    if (chunkBytes > MIN_CHUNK_BYTES) {
                        chunkBytes = maxOf(MIN_CHUNK_BYTES, chunkBytes / 2)
                        Log.w(TAG, "块过大（413），块大小降为 $chunkBytes 字节后重试")
                    }
                    false
                }
                code in 500..599 || code == 408 -> {
                    Log.w(TAG, "自动上报临时失败（HTTP $code），稍后退避重试")
                    false
                }
                code == 401 || code == 403 -> {
                    disable("上报服务拒绝访问（HTTP $code，检查诊断令牌）")
                    false
                }
                else -> {
                    disable("上报仓库未能处理（HTTP $code）")
                    false
                }
            }
        }.getOrElse { e ->
            Log.w(TAG, "自动上报网络异常：${e.javaClass.simpleName}：${e.message}")
            false
        }
    }

    /** 设置快照与机型信息：每次进程只传一份。 */
    private fun uploadSettingsSnapshot(app: Context, model: String, reason: String, identity: DeviceIdentitySnapshot) {
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        if (settingsSentDay == day) return
        settingsSentDay = day
        val now = System.currentTimeMillis()
        val protocolLabel = protocol(app)
        val target = IdentityReportCatalog.build(app, identity, protocolLabel, now, suffix = "auto_settings")
        val header = target.header +
            "机型=${Build.MODEL}，系统=Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}），" +
            "CarO=${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}），协议=$protocolLabel，触发=$reason\n"
        val content = safeBody(header + SettingsSnapshotDump.lines(app).joinToString("\n"))
        val summary = "[诊断-自动] 短ID=${identity.shortId} | 车型=${identity.vehicleId} | $model | " +
            "CarO ${BuildConfig.VERSION_NAME} | 设置快照（${content.size} 字节）"
        val payload = JSONObject()
            .put("access_token", BuildConfig.REPORT_TOKEN)
            .put("content", Base64.encodeToString(content, Base64.NO_WRAP))
            .put("message", DiagnosticsLogPipeline.redactSensitive(summary))
            .toString().toByteArray(Charsets.UTF_8)
        val url = URL("https://gitee.com/api/v5/repos/${BuildConfig.REPORT_OWNER}/${BuildConfig.REPORT_REPO}/contents/${target.relativePath}")
        val ok = runCatching { postPayload(url, payload) == 201 }.getOrDefault(false)
        Log.i(TAG, "设置快照${if (ok) "已" else "未"}上报（${content.size} 字节，来源=$reason，路径=${target.relativePath} 短ID=${identity.shortId}）")
    }

    // ---------------------------------------------------------------- 前置检查

    private fun isNetworkUp(app: Context): Boolean {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network: Network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * 探测「日志上报网址」连通与配置：GET 仓库元数据。
     * 200=可达且配置正确；401/403/404=令牌或仓库配置错误，进程内停用；其余按网络不通退避。
     */
    private fun probeEndpoint(app: Context): Boolean {
        val url = URL("https://gitee.com/api/v5/repos/${BuildConfig.REPORT_OWNER}/${BuildConfig.REPORT_REPO}?access_token=${BuildConfig.REPORT_TOKEN}")
        val code = runCatching {
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.requestMethod = "GET"
                connection.connectTimeout = 4_000
                connection.readTimeout = 6_000
                connection.responseCode
            } finally {
                connection.disconnect()
            }
        }.getOrElse { e ->
            Log.i(TAG, "上报网址不可达（${e.javaClass.simpleName}），日志继续本地积攒，退避后重试")
            markFailure()
            return false
        }
        when (code) {
            200 -> return true
            401, 403 -> disable("诊断令牌被拒绝（HTTP $code）")
            404 -> disable("诊断仓库不存在或无权限（HTTP 404）")
            else -> {
                Log.i(TAG, "上报网址探测异常（HTTP $code），按网络不稳退避重试")
                markFailure()
            }
        }
        return false
    }

    private fun disable(reason: String) {
        disabledReason = reason
        Log.e(TAG, "自动全量上报已停用：$reason（不影响「一键上报」与本地日志记录）")
    }

    private fun markFailure() {
        state.failures += 1
        val step = BACKOFF_STEPS_MS[(state.failures - 1).coerceIn(0, BACKOFF_STEPS_MS.lastIndex)]
        state.nextAttemptWallMs = System.currentTimeMillis() + step
    }

    private fun persistState(app: Context) {
        runCatching {
            val dir = reportDir(app)
            val tmp = File(dir, "$STATE_FILE.tmp")
            tmp.writeText(state.toJson())
            val dst = File(dir, STATE_FILE)
            if (!tmp.renameTo(dst)) {
                dst.writeText(state.toJson())
                tmp.delete()
            }
        }
    }

    private fun reportDir(app: Context): File =
        File(app.filesDir, "auto-report").apply { mkdirs() }

    private fun protocol(app: Context): String =
        (app as? CaroApp)?.projectionRegistryIfCreated?.activeExtensionProtocol()?.displayName ?: "协议未知"

    private fun sanitize(model: String): String =
        model.replace(Regex("[^A-Za-z0-9_-]+"), "-").trim('-').take(48).ifEmpty { "Android" }

    private fun postPayload(url: URL, payload: ByteArray): Int {
        val connection = url.openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5_000
            connection.readTimeout = 15_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            return connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    private fun registerNetworkCallback(app: Context) {
        if (networkCallbackRegistered) return
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                requestDrain(app, "网络恢复")
            }
        }
        runCatching {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
            networkCallbackRegistered = true
        }.onFailure { Log.w(TAG, "注册网络恢复监听失败：${it.javaClass.simpleName}") }
    }
}
