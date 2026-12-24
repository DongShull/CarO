package org.caro.receiver.byd

import org.caro.receiver.vehicle.api.GENERIC_VEHICLE_ID
import org.caro.receiver.vehicle.api.VehicleFingerprint
import org.caro.receiver.vehicle.api.VehicleSelector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** 比亚迪车型适配的指纹选择（从 base/app 运行时选择测试迁入；底座源码不直接引用车型类）。 */
class BydVehicleSelectionTest {
    private val provider = BydVehicleProviderEntry()
    private val bydFingerprint = VehicleFingerprint(manufacturer = "BYD", brand = "BYD", model = "DiLink4", product = "dilink")
    private val plainFingerprint = VehicleFingerprint(manufacturer = "generic", brand = "generic", model = "box", product = "box")

    @Test
    fun bydFingerprintSelectsByd() {
        val choice = VehicleSelector.pick(listOf(provider), bydFingerprint)
        assertSame(provider, choice.provider)
        assertEquals("byd", choice.id)
        assertEquals(VehicleSelector.REASON_FINGERPRINT, choice.reason)
    }

    @Test
    fun resolvableBydEntrySelectsBydEvenWithoutBrandKeyword() {
        val fingerprint = plainFingerprint.copy(
            resolvableEntryActions = setOf(BydVehicleProvider.ACTION_BYD_APP_START_MANAGEMENT),
        )
        val choice = VehicleSelector.pick(listOf(provider), fingerprint)
        assertSame(provider, choice.provider)
    }

    @Test
    fun unknownHeadUnitFallsBackToGeneric() {
        val choice = VehicleSelector.pick(listOf(provider), plainFingerprint)
        assertNull(choice.provider)
        assertEquals(GENERIC_VEHICLE_ID, choice.id)
        assertEquals(VehicleSelector.REASON_GENERIC, choice.reason)
    }

    @Test
    fun settingOverrideToGenericBeatsBydFingerprint() {
        val choice = VehicleSelector.pick(listOf(provider), bydFingerprint, overrideId = GENERIC_VEHICLE_ID)
        assertNull(choice.provider)
        assertEquals(VehicleSelector.REASON_OVERRIDE, choice.reason)
    }
}
