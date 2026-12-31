package org.caro.receiver.vehicle.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VehicleSettingDefaultsTest {
    private val noDefault = object : VehicleIdentity {
        override val id: String = "test"
        override val displayName: String = "test"
        override val detected: Boolean = true
        override fun defaultOf(setting: VehicleSetting): Boolean? = null
    }


    @Test
    fun userSettingBeatsVehicleDefaultAndGenericDefault() {
        // 用户明确关掉：即使车型默认开，也按用户的来。
        assertFalse(VehicleSettingDefaults.resolve(VehicleSetting.HIDE_CALL_POPUP, userValue = false, vehicleDefault = true))
        // 用户明确打开：即使通用默认关，也按用户的来。
        assertTrue(VehicleSettingDefaults.resolve(VehicleSetting.CLUSTER_SONG, userValue = true, vehicleDefault = null))
    }

    @Test
    fun vehicleDefaultBeatsGenericDefaultWhenUserNeverSetIt() {
        assertTrue(VehicleSettingDefaults.resolve(VehicleSetting.HIDE_CALL_POPUP, userValue = null, vehicleDefault = true))
        assertFalse(VehicleSettingDefaults.resolve(VehicleSetting.YIELD_NAV_APP_DURING_PROJECTION, userValue = null, vehicleDefault = false))
    }

    @Test
    fun genericDefaultAppliesWhenNobodyElseHasOne() {
        // 与偏好文件里写死的默认值一致：来电浮窗、仪表歌名默认关，停用与恢复导航应用默认开。
        assertFalse(VehicleSettingDefaults.resolve(VehicleSetting.HIDE_CALL_POPUP, userValue = null, vehicleDefault = null))
        assertFalse(VehicleSettingDefaults.resolve(VehicleSetting.CLUSTER_SONG, userValue = null, vehicleDefault = null))
        assertTrue(VehicleSettingDefaults.resolve(VehicleSetting.YIELD_NAV_APP_DURING_PROJECTION, userValue = null, vehicleDefault = null))
        assertTrue(VehicleSettingDefaults.resolve(VehicleSetting.RESTORE_NAV_APP_ON_PROJECTION_END, userValue = null, vehicleDefault = null))
    }

    @Test
    fun genericVehicleHasNoVehicleDefaults() {
        for (setting in VehicleSetting.entries) {
            assertNull(noDefault.defaultOf(setting))
            assertEquals(
                VehicleSettingDefaults.genericDefault(setting),
                VehicleSettingDefaults.resolve(setting, userValue = null, vehicleDefault = noDefault.defaultOf(setting)),
            )
        }
    }
}
