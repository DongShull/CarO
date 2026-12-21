package io.github.dongshull.caro.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectStageTracerTest {

    @Test
    fun stageDeltasSumToTotalAndSummaryIsEmittedAtFirstFrame() {
        var clock = 1_000L
        val logs = mutableListOf<String>()
        val tracer = ConnectStageTracer(
            connectId = "W-1-a1",
            transport = "wireless",
            nowMs = { clock },
            log = { logs += it },
        )

        tracer.mark(ConnectStageTracer.STAGE_CONNECT_START, detail = "mode=DIRECT")
        clock += 200L
        tracer.mark(ConnectStageTracer.STAGE_BT_CONNECTED)
        clock += 550L
        tracer.mark(ConnectStageTracer.STAGE_AUTH_DONE)
        clock += 450L
        tracer.mark(ConnectStageTracer.STAGE_HOTSPOT_READY, detail = "5745MHz")
        clock += 600L
        tracer.mark(ConnectStageTracer.STAGE_TCP_CONNECTED)
        clock += 300L
        tracer.mark(ConnectStageTracer.STAGE_SESSION_READY)
        clock += 1_100L
        tracer.mark(ConnectStageTracer.STAGE_NEGOTIATION_DONE)
        clock += 400L
        tracer.mark(ConnectStageTracer.STAGE_FIRST_FRAME)

        // 重复同名阶段不再记入主链。
        clock += 500L
        assertNull(tracer.mark(ConnectStageTracer.STAGE_FIRST_FRAME))

        val samples = tracer.snapshot()
        assertEquals(8, samples.size)
        assertEquals(3_600L, samples.last().elapsedMs)
        assertEquals(3_600L, samples.sumOf { it.deltaMs })
        assertTrue(logs.any { it.contains("connect_stage_summary") && it.contains("totalMs=3600 sumDeltaMs=3600") })
    }

    @Test
    fun milestoneAndTeardownDoNotSkewConnectTimeline() {
        var clock = 5_000L
        val logs = mutableListOf<String>()
        val tracer = ConnectStageTracer("W-2-a2", "wireless", nowMs = { clock }, log = { logs += it })

        tracer.mark(ConnectStageTracer.STAGE_CONNECT_START)
        clock += 300L
        val iconElapsed = tracer.markMilestone(ConnectStageTracer.STAGE_FUSION_ICONS_SHOWN, detail = "apps=23")
        assertEquals(300L, iconElapsed)
        clock += 200L
        val auth = tracer.mark(ConnectStageTracer.STAGE_AUTH_DONE)
        assertEquals(500L, auth?.elapsedMs)
        assertEquals(500L, auth?.deltaMs)

        clock += 1_000L
        val tdStart = tracer.markTeardown(ConnectStageTracer.STAGE_TEARDOWN_START)
        clock += 80L
        val tdDone = tracer.markTeardown(ConnectStageTracer.STAGE_TEARDOWN_DONE)
        assertEquals(0L, tdStart.elapsedMs)
        assertEquals(80L, tdDone.elapsedMs)
        assertEquals(80L, tdDone.deltaMs)
        assertTrue(logs.any { it.contains("stage=teardown_done teardownElapsedMs=80 deltaMs=80") })
        assertNotEquals(ConnectStageTracer.nextConnectId("W", 1), ConnectStageTracer.nextConnectId("W", 1))
    }
}
