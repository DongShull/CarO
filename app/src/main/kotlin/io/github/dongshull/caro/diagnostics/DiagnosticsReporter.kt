package io.github.dongshull.caro.diagnostics

import android.content.Context
import android.os.Build
import android.util.Base64
import io.github.dongshull.caro.BuildConfig
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.device.DeviceProfile
import java.io.IOException
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

internal object DiagnosticsReporter {
    data class Result(val message: String, val success: Boolean = false, val localCopy: String? = null)

    private val sending = AtomicBoolean()
    @Volatile private var nextReportAt = 0L
    private var retryDelayMs = 0L
    val enabled: Boolean get() = BuildConfig.REPORT_ENABLED

    fun send(context: Context): Result {
        if (!enabled || BuildConfig.REPORT_TOKEN.isBlank()) return Result("当前安装包未配置诊断上报")
        if (!io.github.dongshull.caro.settings.AppSettings(context).diagnosticsReportingEnabled) {
            return Result("诊断上报已关闭")
        }
        if (!sending.compareAndSet(false, true)) return Result("正在上报，请稍候")
        if (android.os.SystemClock.elapsedRealtime() < nextReportAt) {
            sending.set(false)
            return Result("诊断上报暂缓，请稍后重试")
        }
        try {
            return sendReport(context)
        } finally {
            sending.set(false)
        }
    }

    private val MODEM_FAILURE = Regex("""虚拟 Modem channel=\d+ stage=failed[^\r\n]*?reason=([a-z_]+)""")

    private fun sendReport(context: Context): Result {
        var localCopy: String? = null
        val result = try {
            val app = context.applicationContext
            LogRecorder.flush()
            val segment = SessionLogArchiver.snapshotForReport() ?: return Result("当前没有可上报的日志")
            val start = Date(segment.startedAt)
            val end = Date(segment.endedAt)
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(end)
            val clock = SimpleDateFormat("HH:mm", Locale.US)
            val model = Build.MODEL.replace(Regex("[^A-Za-z0-9_-]+"), "-").trim('-').take(48).ifEmpty { "Android" }
            val stamp = SimpleDateFormat("HHmm", Locale.US).format(end)
            val name = "${stamp}_${model}_diagnostics_${UUID.randomUUID().toString().take(8)}.log"
            val protocol = (app as? CaroApp)?.projectionRegistryIfCreated?.activeExtensionProtocol()?.displayName
                ?: segment.channels.filter { it.contains("HiCar", true) || it.contains("CarPlay", true) }
                    .joinToString("+").ifBlank { "协议未知" }
            val link = DeviceProfile.telemetry.value.linkSummary.ifBlank { "连接方式未知" }
            val modemFailures = MODEM_FAILURE.findAll(segment.content.toString(Charsets.UTF_8))
                .groupingBy { it.groupValues[1] }.eachCount()
            val modemSummary = if (modemFailures.isEmpty()) "" else
                " | Modem " + modemFailures.entries.joinToString(",") { "${it.key}×${it.value}" }
            val summary = "[诊断] $model | ${BuildConfig.VERSION_NAME} | $protocol/$link | " +
                "当前段 E×${segment.errors} W×${segment.warnings} | ${clock.format(start)}-${clock.format(end)}$modemSummary"
            val local = DiagnosticsExport.saveReportedLog(app, name, segment.content)
            if (local is DiagnosticsExport.Result.Failed) throw IOException("保存上报副本失败：${local.reason}")
            localCopy = (local as? DiagnosticsExport.Result.Saved)?.location
            val payload = JSONObject()
                .put("access_token", BuildConfig.REPORT_TOKEN)
                .put("content", Base64.encodeToString(segment.content, Base64.NO_WRAP))
                .put("message", DiagnosticsLogPipeline.redactSensitive(summary))
                .toString().toByteArray(Charsets.UTF_8)
            val url = URL("https://gitee.com/api/v5/repos/${BuildConfig.REPORT_OWNER}/${BuildConfig.REPORT_REPO}/contents/logs/$day/$name")
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 5_000
                connection.readTimeout = 10_000
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                connection.setFixedLengthStreamingMode(payload.size)
                connection.outputStream.use { it.write(payload) }
                when (val code = connection.responseCode) {
                    201 -> Result("上报成功，已保存同一份脱敏日志副本", success = true)
                    401, 403 -> Result("上报服务拒绝访问（HTTP $code）")
                    404 -> Result("上报失败：诊断仓库不可访问（HTTP 404）")
                    413 -> Result("上报失败：日志超过接收平台大小限制（HTTP 413）")
                    429 -> Result("上报过于频繁，请稍后重试（HTTP 429）")
                    else -> Result("诊断仓库拒绝或未能处理上报（HTTP $code）")
                }
                .copy(localCopy = localCopy)
            } finally {
                connection.disconnect()
            }
        } catch (e: IOException) {
            android.util.Log.w("CarO-Report", "诊断上报读写失败", e)
            Result("上报未完成，请检查网络或存储后重试", localCopy = localCopy)
        } catch (e: RuntimeException) {
            android.util.Log.w("CarO-Report", "诊断上报处理失败", e)
            Result("上报未完成，无法处理当前诊断日志", localCopy = localCopy)
        }
        if (result.success) {
            retryDelayMs = 0L
            nextReportAt = 0L
        } else {
            android.util.Log.w("CarO-Report", result.message)
            retryDelayMs = (retryDelayMs * 2).coerceIn(5_000L, 60_000L)
            nextReportAt = android.os.SystemClock.elapsedRealtime() + retryDelayMs
        }
        return result
    }
}
