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
        val d = c.onStats(inputFps = 60f, waitingForInput = 0, maxArrivalJitterMs = 15f, panoramaActive = false, nowMillis = 1_000L)
        assertNull(d.targetBitrateBps)
        assertEquals(10_000_000, c.currentBitrateBps)
    }

    @Test
    fun avmStallStepsDownGraduallyToFloorAndRestoresOnExit() {
        val c = CongestionBitrateController(
            fullBitrateBps = 10_000_000,
            stepDownCooldownMs = 2_000L,
            restoreHoldMs = 1_000L,
        )
        assertEquals(4_000_000, c.floorBitrateBps)

        // 首次断流：降 20% -> 8 Mbps
        val d1 = c.onStats(inputFps = 0f, waitingForInput = 4, maxArrivalJitterMs = -1f, panoramaActive = true, nowMillis = 1_000L)
        assertEquals(8_000_000, d1.targetBitrateBps)
        assertFalse(d1.restored)

        // 冷却期内（+1000ms）不再继续降
        val cooldown = c.onStats(inputFps = 0f, waitingForInput = 4, maxArrivalJitterMs = -1f, panoramaActive = true, nowMillis = 2_000L)
        assertNull(cooldown.targetBitrateBps)

        // 冷却过后继续阶梯下降：8M -> 6.4M -> 5.12M -> 4.096M -> 4.0M（下限）
        assertEquals(6_400_000, c.onStats(0f, 4, -1f, true, 3_000L).targetBitrateBps)
        assertEquals(5_120_000, c.onStats(0f, 4, -1f, true, 5_000L).targetBitrateBps)
        assertEquals(4_096_000, c.onStats(0f, 4, -1f, true, 7_000L).targetBitrateBps)
        assertEquals(4_000_000, c.onStats(0f, 4, -1f, true, 9_000L).targetBitrateBps)
        // 到达下限后不再继续降
        assertNull(c.onStats(0f, 4, -1f, true, 12_000L).targetBitrateBps)

        // 全景尚未退出前即使流短暂恢复也不急于拉满，防止震荡
        assertNull(c.onStats(30f, 0, 10f, panoramaActive = true, nowMillis = 14_000L).targetBitrateBps)
        assertNull(c.onStats(30f, 0, 10f, panoramaActive = true, nowMillis = 16_000L).targetBitrateBps)

        // 全景退出且流健康：首个健康样本起计时，保持 1s 后立刻恢复满码率 10 Mbps
        assertNull(c.onStats(30f, 0, 10f, panoramaActive = false, nowMillis = 17_000L).targetBitrateBps)
        val restored = c.onStats(30f, 0, 10f, panoramaActive = false, nowMillis = 18_000L)
        assertEquals(10_000_000, restored.targetBitrateBps)
        assertTrue(restored.restored)
        assertTrue("全景退出" in restored.reason, restored.reason)
        assertEquals(10_000_000, c.currentBitrateBps)
    }

    @Test
    fun singleZeroInputWindowWithoutPanoramaDoesNotDropBitrate() {
        val c = CongestionBitrateController(
            fullBitrateBps = 9_000_000,
            stepDownCooldownMs = 2_000L,
            restoreHoldMs = 1_000L,
        )
        // 非全景下单个 1 秒 0 帧窗口（静态画面）不应误降码率
        assertNull(c.onStats(0f, 0, -1f, panoramaActive = false, nowMillis = 1_000L).targetBitrateBps)
        assertEquals(9_000_000, c.currentBitrateBps)

        // 第 2 个窗口出现积压才降码率
        val drop = c.onStats(0f, 4, -1f, panoramaActive = false, nowMillis = 2_000L)
        assertEquals(7_200_000, drop.targetBitrateBps)

        // 恢复时文案不应误报「全景退出」
        assertNull(c.onStats(24f, 0, 5f, panoramaActive = false, nowMillis = 3_000L).targetBitrateBps)
        val restored = c.onStats(24f, 0, 5f, panoramaActive = false, nowMillis = 4_000L)
        assertEquals(9_000_000, restored.targetBitrateBps)
        assertTrue(restored.restored)
        assertTrue("全景退出" !in restored.reason, restored.reason)
    }
    @Test fun stillFrame() {
        val c = CongestionBitrateController()
        repeat(20) { assertNull(c.onStats(0f, 0, -1f, it < 10, it * 1000L).targetBitrateBps) }
    }
    @Test fun stillRecovery() {
        val c = CongestionBitrateController()
        assertEquals(7200000, c.onStats(0f, 4, -1f, false, 0).targetBitrateBps)
        c.onStats(0f, 0, -1f, false, 1000)
        assertTrue(c.onStats(0f, 0, -1f, false, 2000).restored)
    }
    @Test fun confirmJitter() {
        val c = CongestionBitrateController()
        listOf(172f, 174f, 0f, 174f, 0f, 150f).forEachIndexed { i, j ->
            assertNull(c.onStats(30f, 0, j, false, i * 1000L).targetBitrateBps)
        }
        assertEquals(7200000, c.onStats(30f, 0, 150f, false, 6000).targetBitrateBps)
    }
}
