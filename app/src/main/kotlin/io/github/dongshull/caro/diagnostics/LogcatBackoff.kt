package io.github.dongshull.caro.diagnostics

/**
 * `logcat` 子进程意外退出（如比亚迪 DiLink 后台闲置时频繁出现 `read: unexpected EOF!`）的退避与降噪策略（纯 JVM 逻辑）：
 * - 正常稳定运行满 [HEALTHY_RUN_MS]（60 秒）后退出，清零连续短命退出计数，下次仍快速重连；
 * - 连续短命退出按 5s → 10s → 20s → 40s → 60s → 120s 指数退避，且永不永久放弃（系统恢复后自动续抓）；
 * - 仅在首次退出和每隔 [MARK_EVERY] 次连续失败时打一条诊断标记，彻底消除 20 条重复刷屏；
 * - 只有连 `logcat` 进程本身都拉不起来（ROM 缺失或禁止执行）时，连续 [MAX_LAUNCH_FAILURES] 次后停止重试。
 */
internal class LogcatBackoff {
    var consecutiveShortExits: Int = 0
        private set
    var consecutiveLaunchFailures: Int = 0
        private set
    var consecutiveEmptyEof: Int = 0
        private set

    data class Decision(
        val stopPermanently: Boolean,
        val delayMillis: Long,
        val shouldMark: Boolean,
        val attempt: Int,
        /** 是否属于 BYD aplog 轮转等导致的常规 EOF 环境噪声。 */
        val isEnvNoise: Boolean = false,
        /** 连续多次空产出 EOF 后才升级为真实异常提示。 */
        val escalateToAnomaly: Boolean = false,
    )

    fun onExited(
        livedMillis: Long,
        launchFailed: Boolean,
        unexpectedEof: Boolean = false,
        linesProduced: Int = 0,
    ): Decision {
        if (launchFailed) {
            consecutiveLaunchFailures++
            consecutiveEmptyEof = 0
            val stop = consecutiveLaunchFailures >= MAX_LAUNCH_FAILURES
            return Decision(
                stopPermanently = stop,
                delayMillis = delayFor(consecutiveLaunchFailures),
                shouldMark = consecutiveLaunchFailures == 1 || stop,
                attempt = consecutiveLaunchFailures,
                isEnvNoise = false,
                escalateToAnomaly = true,
            )
        }
        consecutiveLaunchFailures = 0
        if (livedMillis >= HEALTHY_RUN_MS) {
            consecutiveShortExits = 1
        } else {
            consecutiveShortExits++
        }
        if (unexpectedEof) {
            if (linesProduced > 0) {
                consecutiveEmptyEof = 0
                return Decision(
                    stopPermanently = false,
                    delayMillis = delayFor(consecutiveShortExits),
                    shouldMark = false,
                    attempt = consecutiveShortExits,
                    isEnvNoise = true,
                    escalateToAnomaly = false,
                )
            }
            consecutiveEmptyEof++
            val escalate = consecutiveEmptyEof >= EMPTY_EOF_ANOMALY_THRESHOLD
            val shouldMark = escalate && (
                consecutiveEmptyEof == EMPTY_EOF_ANOMALY_THRESHOLD ||
                    consecutiveEmptyEof % MARK_EVERY == 0
                )
            return Decision(
                stopPermanently = false,
                delayMillis = delayFor(consecutiveShortExits),
                shouldMark = shouldMark,
                attempt = consecutiveShortExits,
                isEnvNoise = !escalate,
                escalateToAnomaly = escalate,
            )
        }
        consecutiveEmptyEof = 0
        val shouldMark = consecutiveShortExits == 1 || consecutiveShortExits % MARK_EVERY == 0
        return Decision(
            stopPermanently = false,
            delayMillis = delayFor(consecutiveShortExits),
            shouldMark = shouldMark,
            attempt = consecutiveShortExits,
            isEnvNoise = false,
            escalateToAnomaly = shouldMark,
        )
    }

    private fun delayFor(failures: Int): Long {
        val idx = (failures - 1).coerceIn(0, DELAYS_MS.lastIndex)
        return DELAYS_MS[idx]
    }

    /**
     * `logcat -T <MM-dd HH:mm:ss.SSS>` 重启续抓去重器（纯 JVM）：
     * 解决 `-T` 包含同毫秒内全部前置行导致的重放问题：
     * - 严格跳过时间戳早于上次锚点（`lineTs < anchorTs`）及同毫秒内位于锚点行之前的兄弟行；
     * - 命中 `lastRecordedLine` 后立即放行之后的所有行（包含同毫秒内的新行）；
     * - 若锚点行已被环缓冲冲掉，遇到更晚时间戳（含跨年 12-31 → 01-01）立即放行，绝不丢新日志。
     */
    class RestartDeduplicator(
        private val tailOnly: Boolean,
        private val lastRecordedLine: String?,
    ) {
        private val anchorTs: String? = extractTimestamp(lastRecordedLine)
        private var passedAnchor: Boolean = !tailOnly || lastRecordedLine == null

        fun shouldSkip(line: String): Boolean {
            if (line == "read: unexpected EOF!") return true
            if (tailOnly && line.startsWith("--------- beginning of ")) return true
            if (passedAnchor) return false
            if (line == lastRecordedLine) {
                passedAnchor = true
                return true
            }
            val aTs = anchorTs
            val lTs = extractTimestamp(line)
            if (aTs != null && lTs != null) {
                if (isStrictlyNewerTimestamp(lTs, aTs)) {
                    passedAnchor = true
                    return false
                }
                // 早于锚点或同毫秒内尚未遇到锚点行：均属于本次 -T 重放，跳过。
                return true
            }
            passedAnchor = true
            return false
        }
    }

    companion object {
        const val HEALTHY_RUN_MS = 60_000L
        const val MAX_LAUNCH_FAILURES = 5
        const val MARK_EVERY = 10
        const val EMPTY_EOF_ANOMALY_THRESHOLD = 3
        private val DELAYS_MS = longArrayOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 120_000L)
        private val THREADTIME_TIMESTAMP = Regex("^(\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3})\\s+.*")

        /** 从 `logcat -v threadtime` 输出行首提取 `MM-dd HH:mm:ss.SSS` 时间戳；不是标准日志行返回 null。 */
        fun extractTimestamp(line: String?): String? {
            if (line.isNullOrBlank()) return null
            return THREADTIME_TIMESTAMP.matchEntire(line)?.groupValues?.getOrNull(1)
        }

        /**
         * 生成 `logcat` 重启续抓的 `-T` 参数：优先用上一条已记录日志的时间戳（无记录时用当前墙上时间），
         * 避免外部工具执行 `logcat -c` 清空环形缓冲区后 `-T 1` 陷入异常 EOF 或丢段。
         */
        fun continuationArgs(lastRecordedLine: String?, fallbackTimestamp: String?): List<String> {
            val ts = extractTimestamp(lastRecordedLine) ?: fallbackTimestamp?.takeIf { it.isNotBlank() }
            return if (ts != null) listOf("-T", ts) else listOf("-T", "1")
        }

        /** 过滤 `logcat` 重启后重复吐出的缓冲区标头、上次最后一行以及无意义的 `read: unexpected EOF!` 噪声。 */
        fun isNoiseOnRestart(line: String, tailOnly: Boolean, lastRecordedLine: String?): Boolean {
            if (line == "read: unexpected EOF!") return true
            if (tailOnly && line.startsWith("--------- beginning of ")) return true
            if (tailOnly && lastRecordedLine != null && line == lastRecordedLine) return true
            return false
        }

        /** 比较 `MM-dd HH:mm:ss.SSS` 格式时间戳，正确处理跨年（12 月 → 01 月）。 */
        internal fun isStrictlyNewerTimestamp(candidate: String, anchor: String): Boolean {
            if (anchor.startsWith("12-") && candidate.startsWith("01-")) return true
            if (anchor.startsWith("01-") && candidate.startsWith("12-")) return false
            return candidate > anchor
        }
    }
}
