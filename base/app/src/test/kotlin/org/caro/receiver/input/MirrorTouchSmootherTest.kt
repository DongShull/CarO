package org.caro.receiver.input

import org.caro.receiver.projection.api.ProjectionInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorTouchSmootherTest {

    private fun touch(action: ProjectionInput.Touch.Action, x: Int, y: Int, id: Int = 0) =
        ProjectionInput.Touch(action, listOf(ProjectionInput.Point(id, x, y)), 1080, 2400)

    @Test
    fun downAndUpAreNeverSmoothedOrDroppedAndMoveIsCoalescedAt60Hz() {
        var clock = 1_000L
        val sent = mutableListOf<ProjectionInput.Touch>()
        val logs = mutableListOf<String>()
        var scheduledTask: Pair<Long, Runnable>? = null

        val smoother = MirrorTouchSmoother(
            deliver = { sent += it },
            nowMs = { clock },
            schedule = { delay, task -> scheduledTask = (clock + delay) to task },
            cancelScheduled = { scheduledTask = null },
            log = { logs += it },
        )

        // DOWN 立即发送且不平滑。
        smoother.offer(touch(ProjectionInput.Touch.Action.DOWN, 100, 200))
        assertEquals(1, sent.size)
        assertEquals(100, sent[0].points[0].x)
        assertEquals(200, sent[0].points[0].y)

        // 16ms 窗口内连来 4 次 MOVE，窗口内只保留最后一次待发。
        clock += 4L
        smoother.offer(touch(ProjectionInput.Touch.Action.MOVE, 120, 200))
        clock += 4L
        smoother.offer(touch(ProjectionInput.Touch.Action.MOVE, 140, 200))
        clock += 4L
        smoother.offer(touch(ProjectionInput.Touch.Action.MOVE, 160, 200))
        assertEquals(1, sent.size)
        assertTrue(scheduledTask != null)

        // 到达 16ms 节拍触发一次合并发送，且坐标经过一阶低通平滑（不等于跳变的 160）。
        clock = scheduledTask!!.first
        val task = scheduledTask!!.second
        scheduledTask = null
        task.run()
        assertEquals(2, sent.size)
        assertEquals(ProjectionInput.Touch.Action.MOVE, sent[1].action)
        assertTrue("平滑坐标应落在 (100, 160) 内，实际=${sent[1].points[0].x}", sent[1].points[0].x in 101..159)

        // UP 立即发真实最终坐标且清除待发 MOVE。
        clock += 4L
        smoother.offer(touch(ProjectionInput.Touch.Action.MOVE, 180, 200))
        clock += 4L
        smoother.offer(touch(ProjectionInput.Touch.Action.UP, 210, 250))
        assertEquals(3, sent.size)
        assertEquals(ProjectionInput.Touch.Action.UP, sent[2].action)
        assertEquals(210, sent[2].points[0].x)
        assertEquals(250, sent[2].points[0].y)
        assertTrue(scheduledTask == null)

        // 满 1 秒触发统计日志。
        clock += 1_000L
        smoother.offer(touch(ProjectionInput.Touch.Action.DOWN, 50, 60))
        assertTrue(logs.any { it.contains("镜像触摸 DOWN") })
        assertTrue(logs.any { it.contains("镜像触摸 UP") })
        assertTrue(logs.any { it.contains("镜像触摸统计(1s)") && it.contains("合并丢弃=") })
    }
}
