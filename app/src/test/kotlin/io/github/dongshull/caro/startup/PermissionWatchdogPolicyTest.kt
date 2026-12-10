package io.github.dongshull.caro.startup

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
    fun mergeAccessibilityServicesPreservesExistingAppsAndDeduplicatesSelf() {
        val selfFull = "io.github.dongshull.caro/io.github.dongshull.caro.input.CaroWheelKeyService"
        val selfShort = "io.github.dongshull.caro/.input.CaroWheelKeyService"
        val sentry = "cc.omycar.magicsentry/.SentryService"
        val other = "com.example.tool/.HelperService"

        // 空列表直接写入本服务
        assertEquals(selfFull, PermissionWatchdogPolicy.mergeAccessibilityServices("", selfFull, selfShort))
        assertEquals(selfFull, PermissionWatchdogPolicy.mergeAccessibilityServices(null, selfFull, selfShort))

        // 保留其他 App 条目，不覆盖智能守卫
        assertEquals(
            "$sentry:$other:$selfFull",
            PermissionWatchdogPolicy.mergeAccessibilityServices("$sentry:$other", selfFull, selfShort),
        )

        // 去重旧的短格式或重复本服务条目
        assertEquals(
            "$sentry:$selfFull",
            PermissionWatchdogPolicy.mergeAccessibilityServices("$selfShort:$sentry:$selfFull", selfFull, selfShort),
        )
        assertTrue(PermissionWatchdogPolicy.containsAccessibilityComponent("$sentry:$selfShort", selfFull, selfShort))
        assertFalse(PermissionWatchdogPolicy.containsAccessibilityComponent(sentry, selfFull, selfShort))
    }

    @Test
    fun accessibilityEscalationTriggersAfterThreeConsecutiveFailuresAndResetsOnBind() {
        val d1 = PermissionWatchdogPolicy.evaluateAccessibilityOutcome(0, boundAfterWrite = false)
        assertEquals(1, d1.nextFailureCount)
        assertFalse(d1.shouldEscalateToGuide)

        val d2 = PermissionWatchdogPolicy.evaluateAccessibilityOutcome(d1.nextFailureCount, boundAfterWrite = false)
        assertEquals(2, d2.nextFailureCount)
        assertFalse(d2.shouldEscalateToGuide)

        val d3 = PermissionWatchdogPolicy.evaluateAccessibilityOutcome(d2.nextFailureCount, boundAfterWrite = false)
        assertEquals(3, d3.nextFailureCount)
        assertTrue(d3.shouldEscalateToGuide)
        assertTrue(d3.enterAwaitingManual)

        assertTrue(PermissionWatchdogPolicy.isAwaitingManualInCurrentBoot("boot_12", "boot_12"))
        assertFalse(PermissionWatchdogPolicy.isAwaitingManualInCurrentBoot("boot_12", "boot_13"))
        assertFalse(PermissionWatchdogPolicy.isAwaitingManualInCurrentBoot(null, "boot_13"))

        val reset = PermissionWatchdogPolicy.evaluateAccessibilityOutcome(d3.nextFailureCount, boundAfterWrite = true)
        assertEquals(0, reset.nextFailureCount)
        assertFalse(reset.shouldEscalateToGuide)
        assertFalse(reset.enterAwaitingManual)
    }

    @Test
    fun layer1AdbHealCommandCoversCoreAppOpsAndRejectsUnsafePackageNames() {
        val cmd = PermissionWatchdogPolicy.buildLayer1AdbHealCommand(
            packageName = "io.github.dongshull.caro",
            grantWriteSecureSettings = true,
            grantOverlayAppOp = true,
        )
        assertTrue("pm grant io.github.dongshull.caro android.permission.WRITE_SECURE_SETTINGS" in cmd)
        assertTrue("RUN_ANY_IN_BACKGROUND allow" in cmd)
        assertTrue("WRITE_SETTINGS allow" in cmd)
        assertTrue("ACTIVATE_VPN allow" in cmd)
        assertTrue("SYSTEM_ALERT_WINDOW allow" in cmd)
        assertTrue("deviceidle whitelist +io.github.dongshull.caro" in cmd)
        assertTrue("CARO_WATCHDOG_OK" in cmd)

        assertFailsWith<IllegalArgumentException> {
            PermissionWatchdogPolicy.buildLayer1AdbHealCommand("io.bad; rm -rf /", grantWriteSecureSettings = false)
        }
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
