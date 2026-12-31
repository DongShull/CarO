package org.caro.receiver.platform.media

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
        // 首次断流积压：降 30% -> 7 Mbps
        val d1 = c.onStats(inputFps = 0f, waitingForInput = 4, maxArrivalJitterMs = -1f, nowMillis = 1_000L)
        assertEquals(7_000_000, d1.targetBitrateBps)
        assertFalse(d1.restored)

        // 冷却期内（+1000ms）不再继续降
        val cooldown = c.onStats(inputFps = 0f, waitingForInput = 4, maxArrivalJitterMs = -1f, nowMillis = 2_000L)
        assertNull(cooldown.targetBitrateBps)

        // 冷却过后继续阶梯下降：7M -> 5.6M -> 4.48M -> 4.0M（下限）
        assertEquals(5_600_000, c.onStats(0f, 4, -1f, 3_000L).targetBitrateBps)
        assertEquals(4_480_000, c.onStats(0f, 4, -1f, 5_000L).targetBitrateBps)
        assertEquals(4_000_000, c.onStats(0f, 4, -1f, 7_000L).targetBitrateBps)
        assertEquals(null, c.onStats(0f, 4, -1f, 9_000L).targetBitrateBps)
        // 到达下限后不再继续降
        assertNull(c.onStats(0f, 4, -1f, 12_000L).targetBitrateBps)

        // 流恢复健康：首个健康样本起计时，保持 1s 后仅恢复一级
        assertNull(c.onStats(30f, 0, 10f, nowMillis = 17_000L).targetBitrateBps)
        val restored = c.onStats(30f, 0, 10f, nowMillis = 18_000L)
        assertEquals(6_500_000, restored.targetBitrateBps)
        assertTrue(restored.restored)
        assertEquals(6_500_000, c.currentBitrateBps)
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
        assertEquals(6_300_000, drop.targetBitrateBps)

        assertNull(c.onStats(24f, 0, 5f, nowMillis = 3_000L).targetBitrateBps)
        val restored = c.onStats(24f, 0, 5f, nowMillis = 4_000L)
        assertEquals(8_550_000, restored.targetBitrateBps)
        assertTrue(restored.restored)
    }

    @Test
    fun isolatedJitterKeepsRecoveryAndIdleGapsAreExempt() {
        val c = CongestionBitrateController()
        repeat(3) { assertNull(c.onStats(2f, 0, 900f, it * 1000L).targetBitrateBps) }
        c.onStats(30f, 5, 10f, 3000)
        c.onStats(30f, 0, 10f, 4000)
        c.onStats(30f, 0, 250f, 5000)
        assertTrue(c.onStats(30f, 0, 10f, 6000).restored)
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
        assertEquals(6300000, c.onStats(0f, 4, -1f, 1000).targetBitrateBps)
        c.onStats(0f, 0, -1f, 1000)
        assertTrue(c.onStats(0f, 0, -1f, 6000).restored)
        c.onStats(0f, 0, -1f, 7000)
        assertEquals(c.fullBitrateBps, c.onStats(0f, 0, -1f, 9000).targetBitrateBps)
        assertNull(c.onStats(30f, 20, 500f, 15000, replaying = true).targetBitrateBps)
    }

    @Test
    fun confirmJitter() {
        val c = CongestionBitrateController()
        // 191ms 低于新阈值 200ms，不触发；必须连续 2 个高抖动窗口才判定拥塞。
        listOf(191f, 210f).forEachIndexed { i, j ->
            assertNull(c.onStats(30f, 0, j, i * 1000L).targetBitrateBps)
        }
        assertEquals(6_300_000, c.onStats(30f, 0, 230f, 2_000).targetBitrateBps)
    }

    @Test
    fun noRepeatedStepDownWithinRestoreCooldown() {
        val c = CongestionBitrateController(
            fullBitrateBps = 9_000_000,
            stepDownCooldownMs = 2_000L,
            restoreHoldMs = 1_000L,
        )
        assertNull(c.onStats(0f, 0, -1f, 0L).targetBitrateBps)
        assertEquals(6_300_000, c.onStats(0f, 4, -1f, 1_000L).targetBitrateBps)
        assertNull(c.onStats(30f, 0, 10f, 3_000L).targetBitrateBps)
        val restored = c.onStats(30f, 0, 10f, 4_000L)
        assertEquals(8_550_000, restored.targetBitrateBps)
        assertTrue(restored.restored)
        // 恢复后 3 秒冷却期内即使再次拥塞也保持当前码率，避免来回振荡。
        assertNull(c.onStats(0f, 4, -1f, 5_000L).targetBitrateBps)
        assertNull(c.onStats(0f, 4, -1f, 6_999L).targetBitrateBps)
        assertEquals(6_840_000, c.onStats(0f, 4, -1f, 7_000L).targetBitrateBps)
    }
}
