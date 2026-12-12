package io.github.dongshull.caro.platform.media

import io.github.dongshull.caro.platform.device.DeviceTierParams
import io.github.dongshull.caro.platform.device.PerformanceTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CongestionBitrateControllerTest {

    @Test
    fun isolatedJitterKeyFrameRecoveryAndNoInputCannotStackDowngrades() {
        val c = CongestionBitrateController(fullBitrateBps = 10_000_000)
        assertNull(c.onStats(60f, 0, 287f, false, 1000).targetBitrateBps)
        assertNull(c.onStats(60f, 4, 260f, false, 2000, waitingForKeyFrame = true).targetBitrateBps)
        assertNull(c.onStats(60f, 0, 250f, false, 3000).targetBitrateBps)
        assertEquals(8_000_000, c.onStats(60f, 0, 250f, false, 4000).targetBitrateBps)
        assertEquals(30, c.fpsCap)
        assertFalse(c.reduceResolution)
        repeat(20) {
            assertNull(c.onStats(0f, 4, 287f, false, 5000L + it * 1000).targetBitrateBps)
        }
        assertEquals(8_000_000, c.currentBitrateBps)
        assertNull(c.onStats(30f, 0, 287f, false, 26_000).targetBitrateBps)
        assertEquals(6_400_000, c.onStats(30f, 0, 287f, false, 27_000).targetBitrateBps)
        assertTrue(c.reduceResolution)
    }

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

        // 全景下也要连续两次观测到真实低帧输入。
        assertNull(c.onStats(8f, 0, 10f, true, 500L).targetBitrateBps)
        val d1 = c.onStats(8f, 0, 10f, true, 1_000L)
        assertEquals(8_000_000, d1.targetBitrateBps)
        assertFalse(d1.restored)

        assertNull(c.onStats(8f, 0, 10f, true, 2_000L).targetBitrateBps)
        assertEquals(6_400_000, c.onStats(8f, 0, 10f, true, 3_000L).targetBitrateBps)
        assertEquals(5_120_000, c.onStats(8f, 0, 10f, true, 5_000L).targetBitrateBps)
        assertEquals(4_096_000, c.onStats(8f, 0, 10f, true, 7_000L).targetBitrateBps)
        assertEquals(4_000_000, c.onStats(8f, 0, 10f, true, 9_000L).targetBitrateBps)
        assertNull(c.onStats(8f, 0, 10f, true, 12_000L).targetBitrateBps)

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
    fun invalidOrSuspendedWindowsBreakLowInputStreak() {
        val c = CongestionBitrateController(fullBitrateBps = 9_000_000, restoreHoldMs = 1_000L)
        assertNull(c.onStats(0.8f, 0, 5f, false, 100L).targetBitrateBps)
        assertNull(c.onStats(0f, 0, -1f, true, 200L).targetBitrateBps)
        assertNull(c.onStats(0f, 0, -1f, true, 300L).targetBitrateBps)
        assertNull(c.onStats(0.8f, 0, 5f, false, 400L).targetBitrateBps)
        assertNull(c.onStats(15f, 4, 180f, true, 500L, suspended = true).targetBitrateBps)
        assertNull(c.onStats(0.8f, 0, 5f, false, 1_000L).targetBitrateBps)
        assertEquals(9_000_000, c.currentBitrateBps)
        val drop = c.onStats(0.8f, 0, 5f, false, 2_000L)
        assertEquals(7_200_000, drop.targetBitrateBps)

        // 恢复时文案不应误报「全景退出」
        assertNull(c.onStats(24f, 0, 5f, panoramaActive = false, nowMillis = 3_000L).targetBitrateBps)
        val restored = c.onStats(24f, 0, 5f, panoramaActive = false, nowMillis = 4_000L)
        assertEquals(9_000_000, restored.targetBitrateBps)
        assertTrue(restored.restored)
        assertTrue("全景退出" !in restored.reason, restored.reason)
    }

    @Test
    fun sustainedHighDropRateTriggersTierAwareDowngradeWithLowFpsGuard() {
        val c = CongestionBitrateController(
            fullBitrateBps = 8_000_000,
            stepDownCooldownMs = 2_000L,
            restoreHoldMs = 1_000L,
        )
        val lowParams = DeviceTierParams.forTier(PerformanceTier.LOW)
        // 低帧率静止画面（inputFps < 3）即使有少量丢帧也不误触发降码率
        repeat(5) { i ->
            assertNull(
                c.onStats(
                    inputFps = 1.5f,
                    waitingForInput = 0,
                    maxArrivalJitterMs = 10f,
                    panoramaActive = false,
                    nowMillis = 1_000L + i * 1_000L,
                    droppedInWindow = 2,
                    decodedFps = 2f,
                    tierParams = lowParams,
                ).targetBitrateBps,
            )
        }
        // LOW 档阈值 10% 持续 3 秒：前 2 秒不触发，第 3 秒触发温和降码率
        assertNull(c.onStats(25f, 0, 10f, false, 10_000L, droppedInWindow = 4, decodedFps = 20f, tierParams = lowParams).targetBitrateBps)
        assertNull(c.onStats(25f, 0, 10f, false, 11_000L, droppedInWindow = 4, decodedFps = 20f, tierParams = lowParams).targetBitrateBps)
        val d = c.onStats(25f, 0, 10f, false, 12_000L, droppedInWindow = 4, decodedFps = 20f, tierParams = lowParams)
        assertEquals(6_400_000, d.targetBitrateBps)
        assertTrue("丢帧率过高" in d.reason, d.reason)
    }
}
