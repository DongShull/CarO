package io.github.dongshull.caro.diagnostics

import android.os.SystemClock
import io.github.dongshull.caro.platform.log.Log
import java.util.concurrent.atomic.AtomicLong

/**
 * 连接全链路分阶段耗时打点器：
 * - 每次连接生成唯一 [connectId] 贯穿所有阶段；
 * - 统一输出 `connect_stage` 结构化日志（阶段名、相对连接开始毫秒、本段增量毫秒、结果与补充信息）；
 * - 首帧到达（`first_frame`）或异常结束时汇总分段明细，保证各段之和与总耗时可核对；
 * - 断开清理（`teardown_*`）独立计时，与连接阶段互不混淆。
 */
internal class ConnectStageTracer(
    val connectId: String,
    val transport: String,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) {
    private val lock = Any()
    private val startedAtMs: Long = nowMs()
    private var lastStageAtMs: Long = startedAtMs
    private var teardownStartedAtMs: Long = -1L
    private var lastTeardownAtMs: Long = -1L
    private val recordedStages = LinkedHashSet<String>()
    private val timeline = ArrayList<StageSample>(12)
    private var summaryEmitted = false

    data class StageSample(
        val stage: String,
        val elapsedMs: Long,
        val deltaMs: Long,
        val result: String,
        val detail: String,
    )

    /** 记录连接主链阶段；同名阶段默认只记首次（[once] = true），避免重复事件污染分段表。 */
    fun mark(
        stage: String,
        result: String = "ok",
        detail: String = "",
        once: Boolean = true,
    ): StageSample? {
        val sample: StageSample
        val summaryLine: String?
        synchronized(lock) {
            if (once && !recordedStages.add(stage)) return null
            val now = nowMs()
            val elapsed = (now - startedAtMs).coerceAtLeast(0L)
            val delta = (now - lastStageAtMs).coerceAtLeast(0L)
            lastStageAtMs = now
            sample = StageSample(stage, elapsed, delta, result, detail)
            timeline.add(sample)
            summaryLine = if ((stage == STAGE_FIRST_FRAME || stage == STAGE_CONNECT_ENDED) && !summaryEmitted) {
                summaryEmitted = true
                buildSummaryLocked(stage, elapsed)
            } else {
                null
            }
        }
        val suffix = if (detail.isBlank()) "" else " detail=$detail"
        log("connect_stage connectId=$connectId transport=$transport stage=$stage elapsedMs=${sample.elapsedMs} deltaMs=${sample.deltaMs} result=$result$suffix")
        if (summaryLine != null) log(summaryLine)
        return sample
    }

    /** 记录独立非主链里程碑（例如融合缓存图标上屏、无障碍绑定），只记相对连接开始毫秒，不打断主链分段 delta。 */
    fun markMilestone(
        stage: String,
        result: String = "ok",
        detail: String = "",
        once: Boolean = true,
    ): Long? {
        val elapsed: Long
        synchronized(lock) {
            if (once && !recordedStages.add("milestone:$stage")) return null
            elapsed = (nowMs() - startedAtMs).coerceAtLeast(0L)
        }
        val suffix = if (detail.isBlank()) "" else " detail=$detail"
        log("connect_stage connectId=$connectId transport=$transport stage=$stage elapsedMs=$elapsed deltaMs=-1 result=$result$suffix")
        return elapsed
    }

    /** 记录断开清理（teardown）阶段，独立于连接主链计时。 */
    fun markTeardown(
        stage: String,
        result: String = "ok",
        detail: String = "",
    ): StageSample {
        val sample: StageSample
        synchronized(lock) {
            val now = nowMs()
            if (teardownStartedAtMs < 0L) {
                teardownStartedAtMs = now
                lastTeardownAtMs = now
            }
            val elapsed = (now - teardownStartedAtMs).coerceAtLeast(0L)
            val delta = (now - lastTeardownAtMs).coerceAtLeast(0L)
            lastTeardownAtMs = now
            sample = StageSample(stage, elapsed, delta, result, detail)
        }
        val suffix = if (detail.isBlank()) "" else " detail=$detail"
        log("connect_stage connectId=$connectId transport=$transport stage=$stage teardownElapsedMs=${sample.elapsedMs} deltaMs=${sample.deltaMs} result=$result$suffix")
        return sample
    }

    fun snapshot(): List<StageSample> = synchronized(lock) { timeline.toList() }

    private fun buildSummaryLocked(endStage: String, totalMs: Long): String {
        val sumDelta = timeline.sumOf { it.deltaMs }
        val breakdown = timeline.joinToString(" -> ") { "${it.stage}(+${it.deltaMs}ms@${it.elapsedMs}ms)" }
        return "connect_stage_summary connectId=$connectId transport=$transport end=$endStage totalMs=$totalMs sumDeltaMs=$sumDelta stages=$breakdown"
    }

    companion object {
        const val TAG = "CarO-ConnectStage"

        const val STAGE_CONNECT_START = "connect_start"
        const val STAGE_BT_CONNECTED = "bt_connected"
        const val STAGE_BT_HANDSHAKE = "bt_handshake"
        const val STAGE_AUTH_DONE = "auth_done"
        const val STAGE_HOTSPOT_READY = "hotspot_ready"
        const val STAGE_TCP_CONNECTED = "tcp_connected"
        const val STAGE_WIFI_HANDSHAKE = "wifi_handshake"
        const val STAGE_SESSION_READY = "session_ready"
        const val STAGE_NEGOTIATION_DONE = "negotiation_done"
        const val STAGE_FIRST_FRAME = "first_frame"
        const val STAGE_FUSION_ICONS_SHOWN = "fusion_icons_shown"
        const val STAGE_CONNECT_ENDED = "connect_ended"

        const val STAGE_TEARDOWN_START = "teardown_start"
        const val STAGE_TEARDOWN_RUNNER = "teardown_runner"
        const val STAGE_TEARDOWN_MEDIA = "teardown_media"
        const val STAGE_TEARDOWN_PLATFORM = "teardown_platform"
        const val STAGE_TEARDOWN_DONE = "teardown_done"

        private val sequence = AtomicLong(0L)

        fun nextConnectId(prefix: String, attemptId: Int): String =
            "$prefix-${sequence.incrementAndGet()}-a$attemptId"
    }
}
