package io.github.dongshull.caro.startup

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PermissionWatchdogPolicyTest {

    @Test
    fun bydAndAlreadyEnabledServicesRequireManualBinding() {
        assertTrue(PermissionWatchdogPolicy.requiresManualAccessibilityBinding(isByd = true, listedEnabled = false))
        assertTrue(PermissionWatchdogPolicy.requiresManualAccessibilityBinding(isByd = false, listedEnabled = true))
        assertFalse(PermissionWatchdogPolicy.requiresManualAccessibilityBinding(isByd = false, listedEnabled = false))
    }

    @Test
    fun detectsFullAndShortAccessibilityComponentNames() {
        val selfFull = "io.github.dongshull.caro/io.github.dongshull.caro.input.CaroWheelKeyService"
        val selfShort = "io.github.dongshull.caro/.input.CaroWheelKeyService"
        val other = "com.example.tool/.HelperService"
        assertTrue(PermissionWatchdogPolicy.containsAccessibilityComponent("$other:$selfShort", selfFull, selfShort))
        assertFalse(PermissionWatchdogPolicy.containsAccessibilityComponent(other, selfFull, selfShort))
    }

    @Test
    fun layer3PromptRespectsWizardCompletionAndCooldown() {
        assertFalse(
            PermissionWatchdogPolicy.shouldEmitLayer3Prompt(
                wizardCompleted = false,
                hasMissingLayer3Item = true,
                lastPromptElapsedMs = 0L,
                nowElapsedMs = 10_000L,
            ),
        )
        assertTrue(
            PermissionWatchdogPolicy.shouldEmitLayer3Prompt(
                wizardCompleted = true,
                hasMissingLayer3Item = true,
                lastPromptElapsedMs = 0L,
                nowElapsedMs = 10_000L,
            ),
        )
        // 冷却期内不重复弹窗
        assertFalse(
            PermissionWatchdogPolicy.shouldEmitLayer3Prompt(
                wizardCompleted = true,
                hasMissingLayer3Item = true,
                lastPromptElapsedMs = 10_000L,
                nowElapsedMs = 60_000L,
                cooldownMs = 300_000L,
            ),
        )
        // 冷却过后允许再次提醒
        assertTrue(
            PermissionWatchdogPolicy.shouldEmitLayer3Prompt(
                wizardCompleted = true,
                hasMissingLayer3Item = true,
                lastPromptElapsedMs = 10_000L,
                nowElapsedMs = 310_000L,
                cooldownMs = 300_000L,
            ),
        )
    }
}
