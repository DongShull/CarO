package org.caro.receiver.vehicle.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VehicleIdentityProviderTest {

    @Test
    fun classInfoNormalizesBoardHardwareModelIntoStableCategory() {
        val a = VehicleClassInfo.of("  Vendor  Platform ", "ACME-Qualcomm", "Vendor 4.0")
        val b = VehicleClassInfo.of("vendor-platform", "acme-qualcomm", "vendor-4.0")
        assertEquals(a, b)
        assertEquals("vendor-platform/acme-qualcomm/vendor-4.0", a.summary)
        assertEquals(VehicleClassInfo.UNKNOWN, VehicleClassInfo.of(null, "", "  ").board)
        assertEquals("unknown/unknown/unknown", VehicleClassInfo.of(null, "", " ").summary)
    }

    @Test
    fun vehicleIdSanitizesForReportDirectoryAndFallsBackToGeneric() {
        assertEquals("vendor-dilink3", VehicleIdentityProvider.sanitizeVehicleId(" VENDOR DiLink3 "))
        assertEquals("generic", VehicleIdentityProvider.sanitizeVehicleId(null))
        assertEquals("generic", VehicleIdentityProvider.sanitizeVehicleId("   "))
        assertEquals("generic", VehicleIdentityProvider.sanitizeVehicleId("///"))
    }

    @Test
    fun vehicleContractIdentityProviderIsOptionalLabelOnly() {
        val vehicle = object : Vehicle {
            override val identity: VehicleIdentity = object : VehicleIdentity {
                override val id: String = "test"
                override val displayName: String = "test"
                override val detected: Boolean = true
                override fun defaultOf(setting: VehicleSetting): Boolean? = null
            }
            override val display: VehicleDisplay? = null
            override val wheelKeys: VehicleWheelKeys? = null
            override val accessibility: AccessibilityKeepAlive? = null
            override val signals: VehicleSignals? = null
            override val outputs: VehicleOutputs? = null
            override val lifecycle: VehicleLifecycle? = null
            override val network: VehicleNetwork? = null
        }
        assertNull(vehicle.identityProvider)
    }
}
