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
}
