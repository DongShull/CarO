package io.github.dongshull.caro.diagnostics

import android.annotation.TargetApi
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import io.github.dongshull.caro.BuildConfig
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.projection.HiCarProjectionBackend
import io.github.dongshull.caro.projection.api.ProjectionLogProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 自动按使用时间段落盘的全量中文运行日志归档器（免手动导出，车机「文件管理」直接可见）：
 * - App 冷启动即开启当前运行时间段，全量收录 App + HiCar + CarPlay 日志（英文自动解析为中文）；
 * - 自动识别异常信息日志（按级别 + 关键词双维度），行前标注【异常】/【严重异常】并在文件头部生成「自动识别异常汇总」；
 * - 每行实时追加至私有运行段文件（断电不丢），并按 15 秒节流 + 退后台/崩溃立即刷新至公共目录：
 *   - Android 10+：`下载/CarO/logs/CarO_yyyy-MM-dd_HH-mm-ss_运行日志.txt`（免存储权限，文件管理立即可见）；
 *   - Android 9 及以下：`Android/data/<包名>/files/CarO/logs/CarO_yyyy-MM-dd_HH-mm-ss_运行日志.txt`；
 * - 单次运行超过 2 小时或正文超过 3 MB 自动切新时间段文件，并自动清理超限历史文件防止占满存储。
 */
internal object SessionLogArchiver {
    private const val TAG = "CarO-Archive"
    const val SUBFOLDER = "logs"
    private const val PRIVATE_SESSIONS_DIR = "diagnostics/sessions"
    private const val SEGMENT_MAX_DURATION_MS = 2L * 60 * 60 * 1000
    private const val SEGMENT_MAX_BYTES = 3L * 1024 * 1024
    private const val MAX_KEEP_SEGMENTS = 24
    private const val MAX_ANOMALY_SUMMARY_ITEMS = 80
    private const val SYNC_INTERVAL_SECONDS = 15L

    data class ArchiveStatus(
        val directoryLabel: String = "下载/${DiagnosticsReport.FOLDER}/$SUBFOLDER",
        val currentFileName: String = "",
        val totalLines: Int = 0,
        val anomalyCount: Int = 0,
        val errorCount: Int = 0,
        val envNoiseCount: Int = 0,
        val lastSyncedAtMillis: Long = 0L,
        val recentAnomalies: List<String> = emptyList(),
        val archiveError: String? = null,
    )

    private val lock = Any()
    private val syncLock = Any()
    // 仅持有 syncLock 时访问，轮转前已经排队的快照也要复用同一条 MediaStore 记录。
    private val mediaUris = LinkedHashMap<String, Uri>()
    private val _status = MutableStateFlow(ArchiveStatus())
    val status: StateFlow<ArchiveStatus> = _status.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var started = false

    private val syncScheduler by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "CarO-LogArchiveSync").apply { isDaemon = true }
        }
    }

    // 以下状态均受 lock 保护。
    private var segmentStartMillis = 0L
    private var lastLineMillis = 0L
    private var segmentFileName = ""
    private var privateBodyFile: File? = null
    private var privateBodyWriter: BufferedWriter? = null
    private var nextWriterRetryMs = 0L
    private var writerError: String? = null
    private var publicationError: String? = null
    private val delayedPublications = mutableSetOf<String>()
    private var skippedLines = 0L
    private var bodyBytes = 0L
    private var totalLines = 0
    private var anomalyCount = 0
    private var errorCount = 0
    private var envNoiseCount = 0
    private val channelCounts = LinkedHashMap<String, Int>()
    private val recentAnomalies = ArrayDeque<String>(MAX_ANOMALY_SUMMARY_ITEMS)
    private var dirty = false
    private var publicDirectFile: File? = null
    private var resolvedDirectoryLabel = "下载/${DiagnosticsReport.FOLDER}/$SUBFOLDER"

    fun start(context: Context) {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            if (started) return
            appContext = app
            started = true
            startNewSegmentLocked(app, System.currentTimeMillis())
        }
        syncScheduler.scheduleWithFixedDelay(
            { syncSafely(onlyDirty = true) },
            SYNC_INTERVAL_SECONDS,
            SYNC_INTERVAL_SECONDS,
            TimeUnit.SECONDS,
        )
    }

    /** 由 [LogRecorder] 写线程每落盘一行原始日志后顺带喂入，自动做中文解析、异常识别与按时间段落盘。 */
    fun onRawLine(rawLine: String) {
        val app = appContext ?: return
        val now = System.currentTimeMillis()
        val (profiles, translator) = resolveLogProfiles(app)
        val parsed = DiagnosticsLogPipeline.parseLine(rawLine, profiles, translator)
        val archivedLine = parsed.archivedLine()

        synchronized(lock) {
            if (!started) return
            if (shouldRotateSegmentLocked(now)) {
                flushAndSyncLocked(app)
                startNewSegmentLocked(app, now)
            }
            lastLineMillis = now
            totalLines++
            channelCounts[parsed.channelBadge] = (channelCounts[parsed.channelBadge] ?: 0) + 1
            if (parsed.isAnomaly) {
                anomalyCount++
                if (parsed.anomaly == DiagnosticsLogPipeline.AnomalyLevel.ERROR) errorCount++
                if (recentAnomalies.size >= MAX_ANOMALY_SUMMARY_ITEMS) recentAnomalies.removeFirst()
                recentAnomalies.addLast(archivedLine)
            } else if (parsed.isEnvNoise) {
                envNoiseCount++
            }
            if (privateBodyWriter == null) reopenWriterLocked()
            val writer = privateBodyWriter
            if (writer == null) {
                skippedLines++
            } else {
                try {
                    if (skippedLines > 0) {
                        writer.write("归档写入中断，跳过 $skippedLines 行（可另行导出原始诊断日志）\n")
                        skippedLines = 0
                    }
                    writer.write(archivedLine)
                    writer.write("\n")
                    bodyBytes += archivedLine.length * 2L + 1L
                } catch (e: IOException) {
                    skippedLines++
                    writerFailedLocked(e)
                }
            }
            dirty = true
            publishStatusLocked()
        }
    }

    /** 退后台 / 投屏结束时异步触发一次落盘刷新，不阻塞主线程。 */
    fun syncNowAsync() {
        if (!started) return
        syncScheduler.execute { syncSafely(onlyDirty = false) }
    }

    private fun syncSafely(onlyDirty: Boolean) {
        runCatching { syncCurrent(onlyDirty) }
            .onFailure { android.util.Log.w(TAG, "同步日志归档失败", it) }
    }

    private fun reopenWriterLocked() {
        val file = privateBodyFile ?: return
        if (android.os.SystemClock.elapsedRealtime() < nextWriterRetryMs) return
        try {
            file.parentFile?.mkdirs()
            privateBodyWriter = BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8))
            writerError = null
            nextWriterRetryMs = 0L
        } catch (e: IOException) {
            writerFailedLocked(e)
        }
    }

    private fun writerFailedLocked(e: IOException) {
        android.util.Log.w(TAG, "归档正文写入失败，15 秒后重试", e)
        writerError = "归档正文写入失败，正在重试"
        nextWriterRetryMs = android.os.SystemClock.elapsedRealtime() + SYNC_INTERVAL_SECONDS * 1000
        closePrivateWriterLocked()
        publishStatusLocked()
    }

    private fun syncCurrent(onlyDirty: Boolean) = synchronized(syncLock) {
        val app = appContext ?: return@synchronized
        val snap = synchronized(lock) {
            if (started && (!onlyDirty || dirty)) prepareSyncSnapshotLocked() else null
        } ?: return@synchronized
        performSyncOutsideLock(app, snap)
    }

    private data class SyncSnapshot(
        val fileName: String,
        val header: String,
        val bodyFile: File,
        val bodyLength: Long,
        val lines: Int,
        val directFile: File?,
    )

    private fun prepareSyncSnapshotLocked(): SyncSnapshot? {
        if (privateBodyWriter == null) reopenWriterLocked()
        try {
            privateBodyWriter?.flush()
        } catch (e: IOException) {
            writerFailedLocked(e)
            return null
        }
        val bodyFile = privateBodyFile ?: return null
        if (!bodyFile.isFile) return null
        val header = buildArchiveHeader(
            startMillis = segmentStartMillis,
            endMillis = lastLineMillis.coerceAtLeast(segmentStartMillis),
            appVersion = "${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}，${BuildConfig.BUILD_TYPE}）",
            deviceInfo = "${Build.MANUFACTURER} / ${Build.BRAND} / ${Build.MODEL} · Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）",
            totalLines = totalLines,
            channelCounts = channelCounts.toMap(),
            anomalyCount = anomalyCount,
            errorCount = errorCount,
            envNoiseCount = envNoiseCount,
            anomalies = recentAnomalies.toList(),
        )
        return SyncSnapshot(
            fileName = segmentFileName,
            header = header,
            bodyFile = bodyFile,
            bodyLength = bodyFile.length(),
            lines = totalLines,
            directFile = publicDirectFile,
        )
    }

    data class ReportSegment(
        val content: ByteArray,
        val startedAt: Long,
        val endedAt: Long,
        val errors: Int,
        val warnings: Int,
        val channels: List<String>,
    )

    /** 冻结当前段的写入边界，并收集最近两段及上次崩溃上下文。 */
    fun snapshotForReport(): ReportSegment? {
        val (metadata, files) = synchronized(lock) {
            privateBodyWriter?.flush()
            val current = privateBodyFile ?: return null
            val previous = current.parentFile?.listFiles().orEmpty()
                .filter { it != current && it.isFile && it.name.endsWith(".body") }
                .sortedByDescending { it.lastModified() }
                .take(2)
            val metadata = ReportSegment(
                content = ByteArray(0),
                startedAt = previous.minOfOrNull { it.lastModified() }?.coerceAtMost(segmentStartMillis)
                    ?: segmentStartMillis,
                endedAt = lastLineMillis.coerceAtLeast(segmentStartMillis),
                errors = errorCount,
                warnings = (anomalyCount - errorCount).coerceAtLeast(0),
                channels = channelCounts.keys.toList(),
            )
            metadata to (listOf(current) + previous).map { it to it.length() }
        }
        val crash = LogRecorder.crashFile()
        val sections = buildList {
            if (crash != null) add(readReportTail(crash, crash.length(), 128 * 1024))
            for ((file, length) in files.asReversed()) {
                val budget = if (file == files.first().first) 1024 * 1024 else 384 * 1024
                add(readReportTail(file, length, budget))
            }
        }.filter { it.isNotBlank() }
        if (sections.isEmpty()) return null
        val redacted = sections.joinToString("\n\n").lineSequence()
            .joinToString("\n", transform = DiagnosticsLogPipeline::redactSensitive)
        return metadata.copy(content = redacted.toByteArray(Charsets.UTF_8))
    }

    private fun readReportTail(file: File, length: Long, budget: Int): String {
        if (length <= 0) return ""
        return runCatching {
            java.io.RandomAccessFile(file, "r").use { input ->
                val end = minOf(input.length(), length)
                val size = minOf(end, budget.toLong()).toInt()
                val start = end - size
                input.seek(start)
                val bytes = ByteArray(size)
                input.readFully(bytes)
                val text = bytes.toString(Charsets.UTF_8)
                val lines = if (start == 0L) text else text.substringAfter('\n', "")
                if (lines.isBlank()) "" else "===== ${file.name} =====\n$lines"
            }
        }.getOrElse {
            android.util.Log.w(TAG, "读取上报上下文失败", it)
            "===== ${file.name} 读取失败 ====="
        }
    }

    private fun performSyncOutsideLock(app: Context, snap: SyncSnapshot): Boolean {
        val publicTarget = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val result = runCatching {
            val saved = if (publicTarget) writeToDownloadsQ(app, snap) else writeToAppExternal(app, snap)
            if (!saved) throw IOException("日志归档目录不可写")
        }
        result.onFailure { android.util.Log.w(TAG, "发布日志归档失败", it) }
        val fallbackSaved = if (result.isFailure && publicTarget) {
            runCatching { writeToAppExternal(app, snap) }
                .onFailure { android.util.Log.w(TAG, "应用目录归档失败", it) }
                .getOrDefault(false)
        } else false
        synchronized(lock) {
            if (segmentFileName == snap.fileName) {
                publicationError = when {
                    result.isSuccess -> null
                    fallbackSaved -> "公共目录归档失败，已保存到应用目录并等待重试"
                    else -> "日志归档失败，正在重试"
                }
                dirty = result.isFailure || totalLines != snap.lines
                val syncedAt = if (result.isSuccess || fallbackSaved) System.currentTimeMillis()
                    else _status.value.lastSyncedAtMillis
                publishStatusLocked(syncedAtMillis = syncedAt)
            }
        }
        return result.isSuccess
    }

    private fun shouldRotateSegmentLocked(nowMillis: Long): Boolean =
        shouldRotateSegment(
            startedAtMillis = segmentStartMillis,
            nowMillis = nowMillis,
            bodyBytes = bodyBytes,
            maxDurationMillis = SEGMENT_MAX_DURATION_MS,
            maxBytes = SEGMENT_MAX_BYTES,
        )

    private fun startNewSegmentLocked(app: Context, nowMillis: Long) {
        closePrivateWriterLocked()
        segmentStartMillis = nowMillis
        lastLineMillis = nowMillis
        segmentFileName = buildSegmentFileName(nowMillis)
        bodyBytes = 0L
        totalLines = 0
        anomalyCount = 0
        errorCount = 0
        envNoiseCount = 0
        channelCounts.clear()
        recentAnomalies.clear()
        publicDirectFile = null
        dirty = false

        val privDir = File(app.filesDir, PRIVATE_SESSIONS_DIR).apply { mkdirs() }
        pruneOldFiles(privDir, MAX_KEEP_SEGMENTS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            syncScheduler.execute {
                runCatching { pruneDownloadsQ(app) }
                    .onFailure { android.util.Log.w(TAG, "清理旧日志归档失败", it) }
            }
        }
        val bodyFile = File(privDir, "$segmentFileName.body")
        privateBodyFile = bodyFile
        reopenWriterLocked()
        publishStatusLocked()
    }

    private fun flushAndSyncLocked(app: Context) {
        val snap = prepareSyncSnapshotLocked() ?: return
        syncScheduler.execute { publishRotated(app, snap, delaySeconds = 0L) }
    }

    private fun publishRotated(app: Context, snap: SyncSnapshot, delaySeconds: Long) {
        val exists = snap.bodyFile.isFile
        val saved = exists && synchronized(syncLock) { performSyncOutsideLock(app, snap) }
        synchronized(lock) {
            if (saved || !exists) delayedPublications.remove(snap.fileName)
            else delayedPublications.add(snap.fileName)
            publishStatusLocked()
        }
        if (!saved && exists) {
            val nextDelay = (delaySeconds * 2).coerceIn(SYNC_INTERVAL_SECONDS, 120L)
            syncScheduler.schedule({ publishRotated(app, snap, nextDelay) }, nextDelay, TimeUnit.SECONDS)
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun writeToDownloadsQ(app: Context, snap: SyncSnapshot): Boolean {
        val resolver = app.contentResolver
        val relPath = "${Environment.DIRECTORY_DOWNLOADS}/${DiagnosticsReport.FOLDER}/$SUBFOLDER"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, snap.fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
        try {
            val stream = resolver.openOutputStream(uri, "wt") ?: throw IOException("无法打开归档输出流")
            stream.use { out -> writeCombined(out, snap) }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            if (resolver.update(uri, values, null, null) != 1) throw IOException("系统未发布日志归档")
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
                .onFailure { android.util.Log.w(TAG, "清理未发布归档失败", it) }
            throw e
        }
        mediaUris.put(snap.fileName, uri)?.let { previous ->
            runCatching { resolver.delete(previous, null, null) }
                .onFailure { android.util.Log.w(TAG, "清理上一版归档失败", it) }
        }
        if (mediaUris.size > MAX_KEEP_SEGMENTS) mediaUris.remove(mediaUris.keys.first())
        synchronized(lock) {
            if (segmentFileName == snap.fileName) resolvedDirectoryLabel = "下载/${DiagnosticsReport.FOLDER}/$SUBFOLDER"
        }
        return true
    }

    /** Android 10+ 公共 Downloads/CarO/logs/ 定期清理超出上限的旧日志段，防止长期驻车无限占满车机闪存。 */
    @TargetApi(Build.VERSION_CODES.Q)
    private fun pruneDownloadsQ(app: Context) {
        val resolver = app.contentResolver
        val relPathPrefix = "${Environment.DIRECTORY_DOWNLOADS}/${DiagnosticsReport.FOLDER}/$SUBFOLDER/"
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_MODIFIED)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
        val args = arrayOf(relPathPrefix)
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
        val uris = ArrayList<Uri>()
        resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, args, sortOrder)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
            if (idIdx >= 0) {
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIdx)
                    uris += android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                }
            }
        }
        if (uris.size <= MAX_KEEP_SEGMENTS) return
        for (oldUri in uris.drop(MAX_KEEP_SEGMENTS)) {
            runCatching { resolver.delete(oldUri, null, null) }
                .onFailure { android.util.Log.w(TAG, "删除旧归档失败", it) }
        }
    }

    private fun writeToAppExternal(app: Context, snap: SyncSnapshot): Boolean {
        val base = app.getExternalFilesDir(null) ?: return false
        val dir = File(base, "${DiagnosticsReport.FOLDER}/$SUBFOLDER")
        if (!dir.isDirectory && !dir.mkdirs()) return false
        pruneOldFiles(dir, MAX_KEEP_SEGMENTS)
        val target = snap.directFile ?: File(dir, snap.fileName)
        synchronized(lock) {
            if (segmentFileName == snap.fileName) {
                publicDirectFile = target
                resolvedDirectoryLabel = dir.absolutePath
            }
        }
        val pending = File.createTempFile("caro-log-", ".pending", dir)
        try {
            FileOutputStream(pending).use { out -> writeCombined(out, snap) }
            if (!pending.renameTo(target)) throw IOException("无法发布归档文件")
            return true
        } finally {
            pending.delete()
        }
    }

    private fun writeCombined(out: OutputStream, snap: SyncSnapshot) {
        out.write(snap.header.toByteArray(Charsets.UTF_8))
        snap.bodyFile.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            var remaining = snap.bodyLength
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n < 0) throw IOException("日志段正文提前结束")
                out.write(buf, 0, n)
                remaining -= n
            }
        }
        out.flush()
    }

    private fun closePrivateWriterLocked() {
        runCatching { privateBodyWriter?.close() }
            .onFailure { android.util.Log.w(TAG, "关闭归档正文失败", it) }
        privateBodyWriter = null
    }

    private fun publishStatusLocked(syncedAtMillis: Long = _status.value.lastSyncedAtMillis) {
        _status.value = ArchiveStatus(
            directoryLabel = resolvedDirectoryLabel,
            currentFileName = segmentFileName,
            totalLines = totalLines,
            anomalyCount = anomalyCount,
            errorCount = errorCount,
            envNoiseCount = envNoiseCount,
            lastSyncedAtMillis = syncedAtMillis,
            recentAnomalies = recentAnomalies.toList(),
            archiveError = writerError ?: publicationError
                ?: "有历史日志段未发布，正在重试".takeIf { delayedPublications.isNotEmpty() },
        )
    }

    private fun resolveLogProfiles(app: Context): Pair<List<ProjectionLogProfile>, ((String, String, String) -> String?)?> {
        val registry = (app as? CaroApp)?.projectionRegistryIfCreated
        return if (registry != null) {
            registry.logProfiles() to registry::translateProtocolLog
        } else {
            listOf(HiCarProjectionBackend.LOG_PROFILE) to null
        }
    }

    private fun pruneOldFiles(dir: File, keepMax: Int) {
        val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: return
        if (files.size <= keepMax) return
        for (old in files.drop(keepMax)) {
            runCatching { old.delete() }
        }
    }

    /** 纯 JVM 可测：按运行开始时间生成清晰可读的中文时间段文件名。 */
    internal fun buildSegmentFileName(startMillis: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
        return "CarO_${fmt.format(Date(startMillis))}_运行日志.txt"
    }

    /** 纯 JVM 可测：判断是否需要切分新的时间段日志文件。 */
    internal fun shouldRotateSegment(
        startedAtMillis: Long,
        nowMillis: Long,
        bodyBytes: Long,
        maxDurationMillis: Long = SEGMENT_MAX_DURATION_MS,
        maxBytes: Long = SEGMENT_MAX_BYTES,
    ): Boolean = (nowMillis - startedAtMillis >= maxDurationMillis) || (bodyBytes >= maxBytes)

    /** 纯 JVM 可测：生成自动落盘文件顶部的运行时间段概览与自动识别异常汇总。 */
    internal fun buildArchiveHeader(
        startMillis: Long,
        endMillis: Long,
        appVersion: String,
        deviceInfo: String,
        totalLines: Int,
        channelCounts: Map<String, Int>,
        anomalyCount: Int,
        errorCount: Int,
        anomalies: List<String>,
        envNoiseCount: Int = 0,
    ): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val channelText = if (channelCounts.isEmpty()) {
            "暂无"
        } else {
            channelCounts.entries.joinToString(" · ") { "${it.key} ${it.value} 行" }
        }
        return buildString {
            append("============================================================\n")
            append("CarO 自动运行日志（按使用时间段落盘 · 全量中文解析）\n")
            append("============================================================\n")
            append("运行时间段：").append(fmt.format(Date(startMillis))).append(" ~ ").append(fmt.format(Date(endMillis))).append('\n')
            append("应用版本：").append(appVersion).append('\n')
            append("车机环境：").append(deviceInfo).append('\n')
            append("日志统计：共 ").append(totalLines).append(" 行（").append(channelText).append("）\n")
            append("异常识别：应用异常 ").append(anomalyCount).append(" 条（其中严重异常 ").append(errorCount)
                .append(" 条），已过滤环境噪声 ").append(envNoiseCount).append(" 条\n")
            append("隐私脱敏：已开启（MAC / IP / Wi-Fi / 密钥 / 手机号已打码）\n\n")
            if (anomalies.isEmpty()) {
                append("===== 自动识别异常汇总：本时间段运行正常，未发现异常 =====\n")
            } else {
                append("===== 自动识别异常汇总（共 ").append(anomalyCount).append(" 条，展示最近 ").append(anomalies.size).append(" 条）=====\n")
                anomalies.forEachIndexed { idx, line ->
                    append('[').append(idx + 1).append("] ").append(line).append('\n')
                }
            }
            append("\n===== 完整运行日志（App + HiCar + CarPlay，按时间顺序）=====\n")
        }
    }
}
