package org.caro.receiver.diagnostics

import android.content.Context
import android.os.Build
import android.util.Base64
import org.caro.receiver.protocol.hicar.host.BuildConfig
import org.caro.receiver.CaroApp
import org.caro.receiver.identity.DeviceIdentity
import org.caro.receiver.platform.log.Log
import java.io.IOException
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

internal object DiagnosticsReporter {
    private const val TAG = "CarO-DiagReport"
    private const val MAX_UPLOAD_RETRIES = 2
    private const val RETRY_BASE_DELAY_MS = 1_000L
    private const val RETRY_MAX_DELAY_MS = 4_000L

    data class Result(
        val message: String,
        val success: Boolean = false,
        val localCopy: String? = null,
        val shortId: String? = null,
        val longId: String? = null,
    )

    private val sending = AtomicBoolean()
    val enabled: Boolean get() = BuildConfig.REPORT_ENABLED && BuildConfig.REPORT_TOKEN.isNotBlank()

    /** 仅对临时服务端错误（5xx）和请求超时（408）重试；鉴权/限流/过大等 4xx 立即停止不重试。 */
    internal fun isRetryableStatus(httpCode: Int): Boolean = httpCode == 408 || httpCode in 500..599

    fun send(context: Context): Result {
        if (!enabled) return Result("当前安装包未配置诊断上报")
        if (!sending.compareAndSet(false, true)) return Result("正在上报，请稍候")
        var localCopy: String? = null
        val retryCounter = RetryCounter(
            name = "日志上报",
            maxRetries = MAX_UPLOAD_RETRIES,
            baseDelayMillis = RETRY_BASE_DELAY_MS,
            maxDelayMillis = RETRY_MAX_DELAY_MS,
        )
        try {
            val app = context.applicationContext
            Log.i(TAG, "一键上报触发：正文、副本和摘要强制脱敏，忽略本地显示开关")
            val identity = DeviceIdentity.get(app)
            LogRecorder.flush()
            val segment = SessionLogArchiver.snapshotForReport() ?: return Result("当前没有可上报的日志")
            val start = Date(segment.startedAt)
            val end = Date(segment.endedAt)
            val clock = SimpleDateFormat("HH:mm", Locale.US)
            val model = Build.MODEL.replace(Regex("[^A-Za-z0-9_-]+"), "-").trim('-').take(48).ifEmpty { "Android" }
            val protocol = (app as? CaroApp)?.projectionRegistryIfCreated?.activeExtensionProtocol()?.displayName
                ?: segment.channels.filter { it.contains("HiCar", true) || it.contains("CarPlay", true) }
                    .joinToString("+").ifBlank { "协议未知" }
            val now = System.currentTimeMillis()
            val target = IdentityReportCatalog.build(app, identity, protocol, now)
            val summary = "[诊断] 短ID=${identity.shortId} | 车型=${identity.vehicleId} | $model | " +
                "${BuildConfig.VERSION_NAME} | $protocol | " +
                "E×${segment.errors} W×${segment.warnings} | ${clock.format(start)}-${clock.format(end)}"
            val reportedContent = SessionLogArchiver.redactReportContent(
                target.header.toByteArray(Charsets.UTF_8) + segment.content,
            )
            val local = DiagnosticsExport.saveReportedLog(app, target.fileName, reportedContent)
            if (local is DiagnosticsExport.Result.Failed) return Result("保存上报副本失败：${local.reason}")
            localCopy = (local as? DiagnosticsExport.Result.Saved)?.location
            val payload = JSONObject()
                .put("access_token", BuildConfig.REPORT_TOKEN)
                .put("content", Base64.encodeToString(reportedContent, Base64.NO_WRAP))
                .put("message", DiagnosticsLogPipeline.redactSensitive(summary))
                .toString().toByteArray(Charsets.UTF_8)
            val url = URL("https://gitee.com/api/v5/repos/${BuildConfig.REPORT_OWNER}/${BuildConfig.REPORT_REPO}/contents/${target.relativePath}")
            Log.i(TAG, "一键上报目标路径=${target.relativePath} 短ID=${identity.shortId} 车型=${identity.vehicleId}")

            while (true) {
                try {
                    val code = postPayload(url, payload)
                    if (code == 201) {
                        val cleared = retryCounter.onSuccess()
                        Log.i(
                            TAG,
                            "诊断日志上报成功（HTTP 201，${reportedContent.size} 字节，路径=${target.relativePath}，" +
                                "短ID=${identity.shortId}" +
                                (if (cleared > 0) "，历史重试计数 $cleared 已清零" else "") + "）",
                        )
                        return Result(
                            "上报成功（设备短 ID：${identity.shortId}），已保存同一份脱敏日志副本",
                            success = true,
                            localCopy = localCopy,
                            shortId = identity.shortId,
                            longId = identity.longId,
                        )
                    }
                    val retryable = isRetryableStatus(code)
                    val decision = retryCounter.onFailure("HTTP $code", retryable = retryable)
                    when (decision) {
                        is RetryCounter.Decision.Retry -> {
                            Log.w(TAG, decision.describe())
                            if (!sleepQuietly(decision.delayMillis)) {
                                return Result("上报被中断，已保留脱敏日志副本", localCopy = localCopy)
                            }
                            continue
                        }
                        is RetryCounter.Decision.Exhausted -> {
                            Log.w(TAG, decision.describe())
                            val msg = when (code) {
                                401, 403 -> "上报服务拒绝访问（HTTP $code）"
                                404 -> "上报失败：诊断仓库不可访问（HTTP 404）"
                                413 -> "上报失败：日志超过接收平台大小限制（HTTP 413）"
                                429 -> "上报过于频繁，请稍后重试（HTTP 429）"
                                else -> "诊断仓库拒绝或未能处理上报（HTTP $code）"
                            }
                            return Result(msg, localCopy = localCopy)
                        }
                    }
                } catch (e: IOException) {
                    val reason = e.javaClass.simpleName
                    when (val decision = retryCounter.onFailure(reason, retryable = true)) {
                        is RetryCounter.Decision.Retry -> {
                            Log.w(TAG, decision.describe())
                            if (!sleepQuietly(decision.delayMillis)) {
                                return Result("上报被中断，已保留脱敏日志副本", localCopy = localCopy)
                            }
                            continue
                        }
                        is RetryCounter.Decision.Exhausted -> {
                            Log.w(TAG, decision.describe())
                            return Result("上报未完成，请连接网络（可开手机热点）后重试", localCopy = localCopy)
                        }
                    }
                }
            }
        } catch (_: RuntimeException) {
            return Result("上报未完成，无法处理当前诊断日志", localCopy = localCopy)
        } finally {
            sending.set(false)
        }
    }

    @Throws(IOException::class)
    private fun postPayload(url: URL, payload: ByteArray): Int {
        val connection = url.openConnection() as HttpsURLConnection
        connection.instanceFollowRedirects = false
        return try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5_000
            connection.readTimeout = 10_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    private fun sleepQuietly(millis: Long): Boolean {
        if (millis <= 0L) return true
        return try {
            Thread.sleep(millis)
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}
