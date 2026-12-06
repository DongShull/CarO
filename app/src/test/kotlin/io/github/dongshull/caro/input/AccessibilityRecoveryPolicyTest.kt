package io.github.dongshull.caro.input

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccessibilityRecoveryPolicyTest {

    @Test
    fun promptsOncePerBootCycleWhenRebootClearsOrBreaksBinding() {
        val boot1 = AccessibilityRecoveryPolicy.bootCycleId(nowWallMs = 1_700_000_000_000L, elapsedRealtimeMs = 60_000L)
        val boot2 = AccessibilityRecoveryPolicy.bootCycleId(nowWallMs = 1_700_001_000_000L, elapsedRealtimeMs = 30_000L)
        assertTrue(boot2 > boot1)

        // 已绑定不弹
        assertFalse(
            AccessibilityRecoveryPolicy.shouldPrompt(
                everBound = true,
                bindState = CaroWheelKeyService.BindState.BOUND,
                currentBootCycle = boot1,
                lastPromptedBootCycle = -1L,
                lastDismissedBootCycle = -1L,
            ),
        )
        // 从未开启过且未在列表里 -> 不打扰首次用户
        assertFalse(
            AccessibilityRecoveryPolicy.shouldPrompt(
                everBound = false,
                bindState = CaroWheelKeyService.BindState.DISABLED,
                currentBootCycle = boot1,
                lastPromptedBootCycle = -1L,
                lastDismissedBootCycle = -1L,
            ),
        )
        // 此前绑定过但重启后被 BYD ROM 清除为 DISABLED -> 弹出引导
        assertTrue(
            AccessibilityRecoveryPolicy.shouldPrompt(
                everBound = true,
                bindState = CaroWheelKeyService.BindState.DISABLED,
                currentBootCycle = boot1,
                lastPromptedBootCycle = -1L,
                lastDismissedBootCycle = -1L,
            ),
        )
        // 假启用（ENABLED_NOT_BOUND）-> 弹出引导
        assertTrue(
            AccessibilityRecoveryPolicy.shouldPrompt(
                everBound = false,
                bindState = CaroWheelKeyService.BindState.ENABLED_NOT_BOUND,
                currentBootCycle = boot1,
                lastPromptedBootCycle = -1L,
                lastDismissedBootCycle = -1L,
            ),
        )
        // 本周期已弹过或已关闭 -> 不再重复打扰
        assertFalse(
            AccessibilityRecoveryPolicy.shouldPrompt(
                everBound = true,
                bindState = CaroWheelKeyService.BindState.DISABLED,
                currentBootCycle = boot1,
                lastPromptedBootCycle = boot1,
                lastDismissedBootCycle = -1L,
            ),
        )
        assertFalse(
            AccessibilityRecoveryPolicy.shouldPrompt(
                everBound = true,
                bindState = CaroWheelKeyService.BindState.DISABLED,
                currentBootCycle = boot1,
                lastPromptedBootCycle = -1L,
                lastDismissedBootCycle = boot1,
            ),
        )
        // 再次重启（新周期 boot2）-> 再次允许引导
        assertTrue(
            AccessibilityRecoveryPolicy.shouldPrompt(
                everBound = true,
                bindState = CaroWheelKeyService.BindState.DISABLED,
                currentBootCycle = boot2,
                lastPromptedBootCycle = boot1,
                lastDismissedBootCycle = boot1,
            ),
        )
        // 同一启动周期内微小时间偏移保持相同 bootCycleId
        assertEquals(
            boot1,
            AccessibilityRecoveryPolicy.bootCycleId(nowWallMs = 1_700_000_005_000L, elapsedRealtimeMs = 65_000L),
        )
    }
}
