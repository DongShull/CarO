package io.github.dongshull.caro.startup

import io.github.dongshull.caro.startup.BluetoothSilentPolicy.TriggerDecision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 蓝牙触发静默运行与开机自启/前台互斥及无障碍 Bound 依赖纯规则测试。 */
class BluetoothSilentPolicyTest {

    @Test
    fun runsSilentOnlyWhenEnabledNotBootStartNotForegroundNotWiredOnlyAndA11yBound() {
        assertTrue(
            BluetoothSilentPolicy.isEffective(
                silentEnabled = true,
                bootStartEnabled = false,
                appInForeground = false,
                wiredOnly = false,
            ),
        )
        assertEquals(
            TriggerDecision.RUN_SILENT,
            BluetoothSilentPolicy.evaluateTrigger(
                silentEnabled = true,
                bootStartEnabled = false,
                appInForeground = false,
                wiredOnly = false,
                accessibilityBound = true,
            ),
        )
    }

    @Test
    fun blocksWhenAccessibilityNotBound() {
        assertEquals(
            TriggerDecision.BLOCKED_ACCESSIBILITY_UNBOUND,
            BluetoothSilentPolicy.evaluateTrigger(
                silentEnabled = true,
                bootStartEnabled = false,
                appInForeground = false,
                wiredOnly = false,
                accessibilityBound = false,
            ),
        )
    }

    @Test
    fun inhibitedByBootStartOrForegroundOrWiredOnly() {
        assertFalse(
            BluetoothSilentPolicy.isEffective(
                silentEnabled = true,
                bootStartEnabled = true,
                appInForeground = false,
                wiredOnly = false,
            ),
        )
        assertEquals(
            TriggerDecision.INHIBITED_BY_BOOT_START,
            BluetoothSilentPolicy.evaluateTrigger(
                silentEnabled = true,
                bootStartEnabled = true,
                appInForeground = false,
                wiredOnly = false,
                accessibilityBound = true,
            ),
        )
        assertEquals(
            TriggerDecision.INHIBITED_BY_FOREGROUND,
            BluetoothSilentPolicy.evaluateTrigger(
                silentEnabled = true,
                bootStartEnabled = false,
                appInForeground = true,
                wiredOnly = false,
                accessibilityBound = true,
            ),
        )
        assertEquals(
            TriggerDecision.DISABLED,
            BluetoothSilentPolicy.evaluateTrigger(
                silentEnabled = true,
                bootStartEnabled = false,
                appInForeground = false,
                wiredOnly = true,
                accessibilityBound = true,
            ),
        )
        assertEquals(
            TriggerDecision.DISABLED,
            BluetoothSilentPolicy.evaluateTrigger(
                silentEnabled = false,
                bootStartEnabled = false,
                appInForeground = false,
                wiredOnly = false,
                accessibilityBound = true,
            ),
        )
    }
}
