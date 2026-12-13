package io.github.dongshull.caro.diagnostics

import android.annotation.TargetApi
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import io.github.dongshull.caro.BuildConfig
import io.github.dongshull.caro.IdentityLoader
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.connection.DeviceInfo
import io.github.dongshull.caro.connection.UsbAutoConnect
import io.github.dongshull.caro.projection.HiCarProjectionBackend
import io.github.dongshull.caro.projection.api.ProjectionLogProfile
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.WirelessPreferences
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.wireless.WirelessPermissions
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale

/**
 * 「导出诊断日志」：开头一段摘要（版本、系统、车机型号、关键设置、缺的权限，不含地址和密钥），接着上次崩溃的记录和
 * [LogRecorder] 记下的运行日志，存成一个文本文件，车主报告问题时附上。
 *
 * 存到哪：安卓 10 起经系统的媒体库存进公共的「下载/CarO」（不要权限，文件管理里能看到）；
 * 更早的系统写公共下载目录要存储权限，所以存进本应用的外部目录（`Android/data/…/files/CarO`），那些系统的文件管理一般也看得到。
 *
 * 阻塞：要读写几 MB 文件，别在界面线程上调。
 */
internal object DiagnosticsExport {

    sealed class Result {
        /** 存好了；[location] 是给车主看的位置。 */
        class Saved(val location: String) : Result()

        class Failed(val reason: String) : Result()
    }

    fun export(context: Context, redact: Boolean = true): Result {
        val app = context.applicationContext ?: context
        LogRecorder.flush()
        val now = Date()
        val name = DiagnosticsReport.fileName(SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now))
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveToDownloads(app, name, now, redact)
            } else {
                saveToAppFolder(app, name, now, redact)
            }
        } catch (e: Exception) {
            android.util.Log.w("CarO-Diag", "导出诊断日志失败", e)
            Result.Failed(describe(e))
        }
    }

    fun saveReportedLog(app: Context, name: String, content: ByteArray): Result {
        val now = Date()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveToDownloads(app, name, now, redact = true, content = content)
        } else {
            saveToAppFolder(app, name, now, redact = true, content = content)
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun saveToDownloads(app: Context, name: String, now: Date, redact: Boolean, content: ByteArray? = null): Result {
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/${DiagnosticsReport.FOLDER}")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return Result.Failed("系统不让在「下载」里建文件")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("打不开要写的文件")
            out.use { if (content == null) writeReport(app, it, facts(app, now, redact), redact) else it.write(content) }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            if (resolver.update(uri, values, null, null) != 1) throw IOException("系统未发布诊断日志")
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
                .onFailure { android.util.Log.w("CarO-Diag", "清理未发布诊断日志失败", it) }
            throw e
        }
        return Result.Saved("下载/${DiagnosticsReport.FOLDER}/$name")
    }

    private fun saveToAppFolder(app: Context, name: String, now: Date, redact: Boolean, content: ByteArray? = null): Result {
        val base = app.getExternalFilesDir(null) ?: return Result.Failed("读不到存储（可能没挂载）")
        val dir = File(base, DiagnosticsReport.FOLDER)
        if (!dir.isDirectory && !dir.mkdirs()) return Result.Failed("建不了文件夹 ${dir.absolutePath}")
        val file = File(dir, name)
        val pending = File.createTempFile("caro-diag-", ".pending", dir)
        try {
            FileOutputStream(pending).use { if (content == null) writeReport(app, it, facts(app, now, redact), redact) else it.write(content) }
            if (!pending.renameTo(file)) throw IOException("无法发布诊断日志")
            return Result.Saved(file.absolutePath)
        } finally {
            pending.delete()
        }
    }

    private fun resolveLogProfiles(app: Context): Pair<List<ProjectionLogProfile>, ((String, String, String) -> String?)?> {
        val registry = (app as? CaroApp)?.projectionRegistryIfCreated
        return if (registry != null) {
            registry.logProfiles() to registry::translateProtocolLog
        } else {
            listOf(HiCarProjectionBackend.LOG_PROFILE) to null
        }
    }

    private fun writeReport(
        app: Context,
        out: OutputStream,
        factsList: List<Pair<String, String>>,
        redact: Boolean,
    ) {
        val (profiles, translator) = resolveLogProfiles(app)
        val writer = out.bufferedWriter(Charsets.UTF_8)
        writer.write(DiagnosticsReport.header(factsList))
        LogRecorder.crashFile()?.let { crash ->
            writer.write(DiagnosticsReport.section("上次崩溃的记录"))
            streamFiltered(crash, writer, profiles, translator, redact, predicate = { true })
        }
        val logs = LogRecorder.logFiles()
        if (logs.isEmpty()) {
            writer.write(DiagnosticsReport.section("运行日志（没有记录：可能这台车机不让本应用读日志）"))
            writer.flush()
            return
        }

        val connCounts = LinkedHashMap<String, Int>()
        writer.write(DiagnosticsReport.section("App 运行日志（软件启动、界面、设置、权限与系统事件，旧的在前）"))
        for (file in logs) {
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    val parsed = DiagnosticsLogPipeline.parseLine(line, profiles, translator)
                    if (parsed.isConnectionLog) {
                        connCounts[parsed.channelBadge] = (connCounts[parsed.channelBadge] ?: 0) + 1
                    } else {
                        val formatted = parsed.formatted(redact)
                        writer.write(formatted)
                        writer.write("\n")
                    }
                }
            }
        }

        if (connCounts.isEmpty()) {
            writer.write(DiagnosticsReport.section("连接日志（暂无投屏协议连接记录）"))
        } else {
            val summary = connCounts.entries.joinToString(" / ") { "${it.key} ${it.value} 行" }
            writer.write(DiagnosticsReport.section("连接日志（$summary，旧的在前）"))
            for (file in logs) {
                streamFiltered(
                    file = file,
                    writer = writer,
                    profiles = profiles,
                    translator = translator,
                    redact = redact,
                    predicate = { it.isConnectionLog },
                )
            }
        }
        writer.flush()
    }

    private fun streamFiltered(
        file: File,
        writer: Writer,
        profiles: List<ProjectionLogProfile>,
        translator: ((String, String, String) -> String?)?,
        redact: Boolean,
        predicate: (DiagnosticsLogPipeline.ParsedLine) -> Boolean,
    ) {
        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                val parsed = DiagnosticsLogPipeline.parseLine(line, profiles, translator)
                if (!predicate(parsed)) continue
                val formatted = parsed.formatted(redact)
                writer.write(formatted)
                writer.write("\n")
            }
        }
    }

    private fun facts(app: Context, now: Date, redact: Boolean): List<Pair<String, String>> {
        val sdk = Build.VERSION.SDK_INT
        val appSettings = AppSettings(app)
        val wireless = WirelessPreferences(app)
        val metrics = app.resources.displayMetrics
        val missing = WirelessPermissions.missing(sdk) { app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        val canInstallUnknown = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { app.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }
        val extSummary = (app as? CaroApp)?.projectionRegistryIfCreated?.extensions?.value
            ?.joinToString("、") {
                "${it.protocol.displayName}（${if (it.enabled) "开" else "关"}，凭据${if (it.credentialsReady) "就绪" else "缺失"}）"
            }?.ifEmpty { "无" } ?: "未加载"
        return listOf(
            "导出时间" to SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(now),
            "隐私脱敏" to if (redact) "已开启（MAC / IP / Wi-Fi / 密钥 / 手机号已打码）" else "已关闭（原始日志，请注意保护隐私）",
            "CarO" to "${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}，${BuildConfig.BUILD_TYPE}）",
            "构建配置" to BuildConfig.BUILD_FEATURES,
            "系统" to "Android ${Build.VERSION.RELEASE}（API $sdk）",
            "车机" to "${Build.MANUFACTURER} / ${Build.BRAND} / ${Build.MODEL}（${Build.DEVICE}，${Build.HARDWARE}）",
            "固件" to Build.DISPLAY,
            "屏幕" to "${metrics.widthPixels}x${metrics.heightPixels}，${metrics.densityDpi} dpi",
            "界面大小" to "${appSettings.uiScalePercent}%",
            "默认启动协议" to appSettings.defaultProtocolId,
            "已注册扩展协议" to extSummary,
            "连接参数" to if (IdentityLoader.load(app) is IdentityLoader.Result.Loaded) "已带" else "缺",
            "系统读得到车机蓝牙地址" to yesNo(DeviceInfo.systemBluetoothAddress(app) != null),
            "只用数据线连接" to yesNo(wireless.wiredOnly),
            "无线方式" to when {
                wireless.carHotspot -> "车机自带热点（试验，${if (wireless.carHotspotFiveGhz) "5 GHz" else "2.4 GHz"}，" +
                    "名称密码${if (wireless.carHotspotSettings() != null) "已填" else "没填齐"}）"
                wireless.usesWifiDirect -> "WiFi 直连（试验）"
                wireless.wifiDirect -> "选了 WiFi 直连，但这台车机不支持，实际用热点"
                else -> "车机开热点"
            },
            "自动连接手机" to yesNo(wireless.connectOnBluetooth),
            "用无线连成功过的手机" to "${wireless.knownPhones.size} 台",
            "插线时不再弹窗" to yesNo(UsbAutoConnect.isEnabled(app)),
            "开机自动打开" to yesNo(BootStart.isEnabled(app)),
            "悬浮窗权限" to yesNo(BootStart.canDrawOverlays(app)),
            "安装未知应用权限" to yesNo(canInstallUnknown),
            "无线缺的权限" to if (missing.isEmpty()) "无" else missing.joinToString("、") { it.substringAfterLast('.') },
            "最近音频抗抖动统计" to (io.github.dongshull.caro.audio.AudioOutput.lastAudioHealthSummary ?: "本次尚未播放媒体音频"),
        )
    }

    private fun yesNo(value: Boolean) = if (value) "是" else "否"

    private fun describe(e: Throwable): String = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
}
