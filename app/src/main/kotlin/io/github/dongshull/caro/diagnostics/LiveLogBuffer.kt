package io.github.dongshull.caro.diagnostics

import io.github.dongshull.caro.projection.HiCarProjectionBackend
import io.github.dongshull.caro.projection.api.ProjectionLogProfile
import java.io.File
import java.io.IOException
import java.util.ArrayList

/**
 * 设置页「实时日志」的内存缓冲与历史回填读取器（纯 JVM 逻辑，单元测试直接覆盖）：
 * - [LogRecorder] 写日志时只把原始字符串经 [enqueueRaw] 塞进待处理队列，不做正则脱敏，不阻塞写盘锁；
 * - 界面后台协程按节流周期调 [drainAndSnapshot]，在锁外完成通道归类、中文语义解析、脱敏/原始双版本渲染与级别分类，
 *   再生成带自增唯一 [Entry.id] 的不可变快照交给 Compose `LazyColumn`；切换「脱敏眼睛」开关时直接秒切，不丢行。
 */
internal class LiveLogBuffer(
    private val profiles: List<ProjectionLogProfile> = listOf(HiCarProjectionBackend.LOG_PROFILE),
    private val customTranslator: ((channelId: String, tag: String, message: String) -> String?)? = null,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxPendingRaw: Int = DEFAULT_MAX_PENDING_RAW,
) {
    init {
        require(maxEntries >= 1) { "maxEntries 必须至少为 1: $maxEntries" }
        require(maxPendingRaw >= 1) { "maxPendingRaw 必须至少为 1: $maxPendingRaw" }
    }

    class Entry(
        val id: Long,
        /** 兼容旧调用的日志原文脱敏文本。 */
        val text: String,
        val kind: DiagnosticsReport.LineKind,
        val channelId: String = DiagnosticsLogPipeline.CHANNEL_APP,
        val channelBadge: String = DiagnosticsLogPipeline.BADGE_APP,
        val redactedFormatted: String = text,
        val rawFormatted: String = text,
        val level: Char? = null,
    ) {
        val isWarn: Boolean get() = kind == DiagnosticsReport.LineKind.WARN

        fun displayText(redact: Boolean): String = if (redact) redactedFormatted else rawFormatted
    }

    private val lock = Any()
    private val pendingRaw = ArrayDeque<String>()
    private var droppedPending = 0L
    private val entries = ArrayDeque<Entry>()
    private var cachedSnapshot: List<Entry> = emptyList()
    private var nextId = 1L
    private var clearEpoch = 0L
    private var notified = false

    /** 挂载瞬间回填保留的历史日志（受 [maxPendingRaw] 约束，超限时丢最老行并记录丢弃标记）。 */
    fun enqueueInitial(lines: List<String>) {
        if (lines.isEmpty()) return
        synchronized(lock) {
            for (line in lines) appendPendingLocked(line)
        }
    }

    /**
     * 追加一行实时日志。返回 `true` 表示距离上次界面取数后首次有新日志到达，调用方只需在这时唤醒节流协程，
     * 避免短时间刷出几百行时重复发唤醒信号。队列满时丢弃最老待处理行，避免暂停刷新期间 OOM。
     */
    fun enqueueRaw(line: String): Boolean {
        synchronized(lock) {
            appendPendingLocked(line)
            val shouldWake = !notified
            notified = true
            return shouldWake
        }
    }

    /** 暂停状态下查询后台积压了多少行新日志，同时重置唤醒标记以便下一批继续刷新计数。 */
    fun pendingCount(): Int = synchronized(lock) {
        notified = false
        pendingRaw.size
    }

    /** 取出待处理行，在锁外完成地址脱敏与分类后更新内存缓冲，返回当前不可变快照。 */
    fun drainAndSnapshot(): List<Entry> {
        val batch: List<String>
        val epochBefore: Long
        synchronized(lock) {
            notified = false
            if (pendingRaw.isEmpty() && droppedPending == 0L) return cachedSnapshot
            val list = ArrayList<String>(pendingRaw.size + if (droppedPending > 0L) 1 else 0)
            if (droppedPending > 0L) {
                list.add("===== 实时日志待处理队列满（上限 $maxPendingRaw 行），已丢弃最老 $droppedPending 行 =====")
                droppedPending = 0L
            }
            while (pendingRaw.isNotEmpty()) {
                list.add(pendingRaw.removeFirst())
            }
            batch = list
            epochBefore = clearEpoch
        }
        val processed = ArrayList<Pair<String, DiagnosticsLogPipeline.ParsedLine>>(batch.size)
        for (raw in batch) {
            val item = runCatching {
                val redactedCompat = DiagnosticsReport.redact(raw)
                val parsed = DiagnosticsLogPipeline.parseLine(raw, profiles, customTranslator)
                redactedCompat to parsed
            }.getOrNull() ?: continue
            processed.add(item)
        }
        synchronized(lock) {
            if (clearEpoch != epochBefore) {
                return cachedSnapshot
            }
            for ((compatText, parsed) in processed) {
                entries.addLast(
                    Entry(
                        id = nextId++,
                        text = compatText,
                        kind = parsed.kind,
                        channelId = parsed.channelId,
                        channelBadge = parsed.channelBadge,
                        redactedFormatted = parsed.redactedFormatted,
                        rawFormatted = parsed.rawFormatted,
                        level = parsed.level,
                    ),
                )
            }
            while (entries.size > maxEntries) {
                entries.removeFirst()
            }
            val snapshot = ArrayList(entries)
            cachedSnapshot = snapshot
            return snapshot
        }
    }

    /** 清空界面缓冲（只清内存显示，不动磁盘上的日志文件）。 */
    fun clear() {
        synchronized(lock) {
            clearEpoch++
            pendingRaw.clear()
            droppedPending = 0L
            entries.clear()
            cachedSnapshot = emptyList()
            notified = false
        }
    }

    private fun appendPendingLocked(line: String) {
        while (pendingRaw.size >= maxPendingRaw) {
            pendingRaw.removeFirst()
            droppedPending++
        }
        pendingRaw.addLast(line)
    }

    companion object {
        /** 实时日志页面内存保留的展示条目上限，防长时间打开实时日志页 OOM。 */
        const val DEFAULT_MAX_ENTRIES = 8_000

        /** 实时日志待解析队列上限，防暂停刷新或突发洪水期间 OOM。 */
        const val DEFAULT_MAX_PENDING_RAW = 8_000

        /** 按时间顺序回填轮转文件和当前文件中的最新 [maxLines] 行。调用方持有写入锁。 */
        fun readHistory(files: List<File>, maxLines: Int = DEFAULT_MAX_ENTRIES): List<String> {
            val cap = maxLines.coerceAtLeast(1)
            val window = ArrayDeque<String>()
            for (file in files) {
                try {
                    file.forEachLine { line ->
                        while (window.size >= cap) window.removeFirst()
                        window.addLast(line)
                    }
                } catch (_: IOException) {
                    // 一个文件不可读时仍继续读取其余文件。
                }
            }
            return ArrayList(window)
        }
    }
}
