package org.caro.receiver.platform.vehicleui

import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame

/** 回归：当前车型=generic 时不得命中任何车型 UI 插件；只有 active 车型与插件 id 一致才启用。 */
class VehicleUiPluginsTest {
    private class FakePlugin(override val vehicleId: String) : VehicleUiPlugin

    @Test
    fun activePluginSelectionMatchesOnlyCurrentVehicleId() {
        val byd = FakePlugin("byd")
        val plugins = listOf(byd)
        assertSame(byd, activePluginOf("byd", plugins))
        assertSame(byd, activePluginOf(" byd ", plugins))
        assertNull(activePluginOf("generic", plugins), "generic 当前车型不能命中比亚迪插件")
        assertNull(activePluginOf(null, plugins))
        assertNull(activePluginOf("", plugins))
        assertNull(activePluginOf("other", plugins))
    }
}
