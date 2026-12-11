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
) {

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
    private val pendingRaw = ArrayList<String>()
    private val entries = ArrayList<Entry>()
    private var cachedSnapshot: List<Entry> = emptyList()
    private var nextId = 1L
    private var clearEpoch = 0L
    private var notified = false

    /** 挂载瞬间回填保留的历史日志（调用前队列为空）。 */
    fun enqueueInitial(lines: List<String>) {
        if (lines.isEmpty()) return
        synchronized(lock) {
            pendingRaw.addAll(lines)
        }
    }

    /**
     * 追加一行实时日志。返回 `true` 表示距离上次界面取数后首次有新日志到达，调用方只需在这时唤醒节流协程，
     * 避免短时间刷出几百行时重复发唤醒信号。
     */
    fun enqueueRaw(line: String): Boolean {
        synchronized(lock) {
            pendingRaw.add(line)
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
            if (pendingRaw.isEmpty()) return cachedSnapshot
            batch = ArrayList(pendingRaw)
            pendingRaw.clear()
            epochBefore = clearEpoch
        }
        val processed = ArrayList<Pair<String, DiagnosticsLogPipeline.ParsedLine>>(batch.size)
        for (raw in batch) {
            val redactedCompat = DiagnosticsReport.redact(raw)
            val parsed = DiagnosticsLogPipeline.parseLine(raw, profiles, customTranslator)
            processed.add(redactedCompat to parsed)
        }
        synchronized(lock) {
            if (clearEpoch != epochBefore) {
                return cachedSnapshot
            }
            for ((compatText, parsed) in processed) {
                entries.add(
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
            entries.clear()
            cachedSnapshot = emptyList()
            notified = false
        }
    }

    companion object {
        /** 按时间顺序回填轮转文件和当前文件中的所有行。调用方持有写入锁。 */
        fun readHistory(files: List<File>): List<String> = buildList {
            for (file in files) {
                try {
                    file.forEachLine { add(it) }
                } catch (_: IOException) {
                    // 一个文件不可读时仍继续读取其余文件。
                }
            }
        }
    }
}
