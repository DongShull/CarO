package org.caro.receiver.vehicle

import org.caro.receiver.byd.BydVehicleProvider
import org.caro.receiver.vehicle.api.GENERIC_VEHICLE_ID
import org.caro.receiver.vehicle.api.VehicleSelector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** 底座选车型：按指纹自动选，设置可以手动覆盖；不依赖安卓类。 */
class VehicleRuntimePickTest {

    private val bydBuild = VehicleRuntime.BuildInfo(manufacturer = "BYD", brand = "BYD", model = "DiLink4", product = "dilink")
    private val plainBuild = VehicleRuntime.BuildInfo(manufacturer = "generic", brand = "generic", model = "box", product = "box")

    @Test
    fun bydFingerprintSelectsByd() {
        val choice = VehicleRuntime.pick(bydBuild, resolvable = emptySet(), overrideId = null)
        assertSame(BydVehicleProvider, choice.provider)
        assertEquals("byd", choice.id)
        assertEquals(VehicleSelector.REASON_FINGERPRINT, choice.reason)
    }

    @Test
    fun resolvableBydEntrySelectsBydEvenWithoutBrandKeyword() {
        val choice = VehicleRuntime.pick(
            plainBuild,
            resolvable = setOf(BydVehicleProvider.ACTION_BYD_APP_START_MANAGEMENT),
            overrideId = null,
        )
        assertSame(BydVehicleProvider, choice.provider)
    }

    @Test
    fun unknownHeadUnitFallsBackToGeneric() {
        val choice = VehicleRuntime.pick(plainBuild, resolvable = emptySet(), overrideId = null)
        assertNull(choice.provider)
        assertEquals(GENERIC_VEHICLE_ID, choice.id)
        assertEquals(VehicleSelector.REASON_GENERIC, choice.reason)
    }

    @Test
    fun settingOverrideToGenericBeatsBydFingerprint() {
        val choice = VehicleRuntime.pick(bydBuild, resolvable = emptySet(), overrideId = GENERIC_VEHICLE_ID)
        assertNull(choice.provider)
        assertEquals(VehicleSelector.REASON_OVERRIDE, choice.reason)
    }
}
