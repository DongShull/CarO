package org.caro.receiver.ext.carplay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CarPlayMetadataTest {

    @Test
    fun carPlayProtocolIsMarkedAsRemovableExtension() {
        val protocol = CaroCarPlayBackend.PROTOCOL
        assertEquals("carplay", protocol.id)
        assertFalse(protocol.builtIn)
        assertTrue(protocol.displayName.contains("CarPlay"))
    }

    @Test
    fun modeListContainsWirelessAndWiredOptions() {
        val ids = CarPlayPreferences.MODES.map { it.id }
        assertTrue(CarPlayPreferences.MODE_WIRELESS_P2P in ids)
        assertTrue(CarPlayPreferences.MODE_WIRELESS_LOH in ids)
        assertTrue(CarPlayPreferences.MODE_WIRED_USB in ids)
    }

    @Test
    fun bydHudToggleOnlyEligibleWhenCurrentVehicleIsByd() {
        // 回归：CarPlay 编入且当前车型=generic 时，扩展页不得再显示比亚迪 HUD/仪表开关。
        assertTrue(com.shilapi.xcertplay.hud.bydHudVehicleEligible("byd"))
        assertFalse(com.shilapi.xcertplay.hud.bydHudVehicleEligible("generic"))
        assertFalse(com.shilapi.xcertplay.hud.bydHudVehicleEligible(null))
        val plugins = org.caro.receiver.platform.vehicleui.VehicleUiPlugins
        val old = plugins.activeVehicleId()
        try {
            plugins.setActiveVehicle("generic")
            assertFalse(com.shilapi.xcertplay.hud.bydHudVehicleEligible(plugins.activeVehicleId()))
            plugins.setActiveVehicle("byd")
            assertTrue(com.shilapi.xcertplay.hud.bydHudVehicleEligible(plugins.activeVehicleId()))
        } finally {
            plugins.setActiveVehicle(old)
        }
    }
}
