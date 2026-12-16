package io.github.dongshull.caro.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CongestionBitrateControllerTest {

    @Test
    fun healthyStreamKeepsFullBitrate() {
        val c = CongestionBitrateController(fullBitrateBps = 10_000_000)
        val d = c.onStats(inputFps = 60f, waitingForInput = 0, maxArrivalJitterMs = 15f, nowMillis = 1_000L)
        assertNull(d.targetBitrateBps)
        assertEquals(10_000_000, c.currentBitrateBps)
    }

    @Test
    fun congestionStepsDownGraduallyToFloorAndRestoresWhenHealthy() {
        val c = CongestionBitrateController(
            fullBitrateBps = 10_000_000,
            stepDownCooldownMs = 2_000L,
            restoreHoldMs = 1_000L,
        )
        assertEquals(4_000_000, c.floorBitrateBps)

        assertNull(c.onStats(0f, 4, -1f, 0).targetBitrateBps)
        // 首次断流积压：降 20% -> 8 Mbps
        val d1 = c.onStats(inputFps = 0f, waitingForInput = 4, maxArrivalJitterMs = -1f, nowMillis = 1_000L)
        assertEquals(8_000_000, d1.targetBitrateBps)
        assertFalse(d1.restored)

        // 冷却期内（+1000ms）不再继续降
        val cooldown = c.onStats(inputFps = 0f, waitingForInput = 4, maxArrivalJitterMs = -1f, nowMillis = 2_000L)
        assertNull(cooldown.targetBitrateBps)

        // 冷却过后继续阶梯下降：8M -> 6.4M -> 5.12M -> 4.096M -> 4.0M（下限）
        assertEquals(6_400_000, c.onStats(0f, 4, -1f, 3_000L).targetBitrateBps)
        assertEquals(5_120_000, c.onStats(0f, 4, -1f, 5_000L).targetBitrateBps)
        assertEquals(4_096_000, c.onStats(0f, 4, -1f, 7_000L).targetBitrateBps)
        assertEquals(4_000_000, c.onStats(0f, 4, -1f, 9_000L).targetBitrateBps)
        // 到达下限后不再继续降
        assertNull(c.onStats(0f, 4, -1f, 12_000L).targetBitrateBps)

        // 流恢复健康：首个健康样本起计时，保持 1s 后仅恢复一级
        assertNull(c.onStats(30f, 0, 10f, nowMillis = 17_000L).targetBitrateBps)
        val restored = c.onStats(30f, 0, 10f, nowMillis = 18_000L)
        assertEquals(5_000_000, restored.targetBitrateBps)
        assertTrue(restored.restored)
        assertEquals(5_000_000, c.currentBitrateBps)
    }

    @Test
    fun singleZeroInputWindowDoesNotDropBitrate() {
        val c = CongestionBitrateController(
            fullBitrateBps = 9_000_000,
            stepDownCooldownMs = 2_000L,
            restoreHoldMs = 1_000L,
        )
        // 单个 1 秒 0 帧窗口（静态画面）不应误降码率
        assertNull(c.onStats(0f, 0, -1f, nowMillis = 1_000L).targetBitrateBps)
        assertEquals(9_000_000, c.currentBitrateBps)

        // 第 2 个窗口出现积压才降码率
        val drop = c.onStats(0f, 4, -1f, nowMillis = 2_000L)
        assertEquals(7_200_000, drop.targetBitrateBps)

        assertNull(c.onStats(24f, 0, 5f, nowMillis = 3_000L).targetBitrateBps)
        val restored = c.onStats(24f, 0, 5f, nowMillis = 4_000L)
        assertEquals(8_100_000, restored.targetBitrateBps)
        assertTrue(restored.restored)
    }

    @Test
    fun stillFrame() {
        val c = CongestionBitrateController()
        repeat(20) { assertNull(c.onStats(0f, 0, -1f, it * 1000L).targetBitrateBps) }
    }

    @Test
    fun stillRecovery() {
        val c = CongestionBitrateController()
        assertNull(c.onStats(0f, 4, -1f, 0).targetBitrateBps)
        assertEquals(7200000, c.onStats(0f, 4, -1f, 1000).targetBitrateBps)
        c.onStats(0f, 0, -1f, 1000)
        assertFalse(c.onStats(0f, 0, -1f, 6000).restored)
    }

    @Test
    fun confirmJitter() {
        val c = CongestionBitrateController()
        // 191ms 低于新阈值 200ms，不触发；必须连续 3 个高抖动窗口才判定拥塞。
        listOf(191f, 210f, 220f, 230f).forEachIndexed { i, j ->
            assertNull(c.onStats(30f, 0, j, i * 1000L).targetBitrateBps)
        }
        assertEquals(7_200_000, c.onStats(30f, 0, 230f, 4_000).targetBitrateBps)
    }

    @Test
    fun noRepeatedStepDownWithinRestoreCooldown() {
        val c = CongestionBitrateController(
            fullBitrateBps = 9_000_000,
            stepDownCooldownMs = 2_000L,
            restoreHoldMs = 1_000L,
        )
        assertNull(c.onStats(0f, 0, -1f, 0L).targetBitrateBps)
        assertEquals(7_200_000, c.onStats(0f, 4, -1f, 1_000L).targetBitrateBps)
        assertNull(c.onStats(30f, 0, 10f, 3_000L).targetBitrateBps)
        val restored = c.onStats(30f, 0, 10f, 4_000L)
        assertEquals(8_100_000, restored.targetBitrateBps)
        assertTrue(restored.restored)
        // 恢复后 60 秒冷却期内即使再次拥塞也保持当前码率，避免来回振荡。
        assertNull(c.onStats(0f, 4, -1f, 10_000L).targetBitrateBps)
        assertNull(c.onStats(0f, 4, -1f, 63_999L).targetBitrateBps)
        assertEquals(6_480_000, c.onStats(0f, 4, -1f, 64_000L).targetBitrateBps)
    }
}
