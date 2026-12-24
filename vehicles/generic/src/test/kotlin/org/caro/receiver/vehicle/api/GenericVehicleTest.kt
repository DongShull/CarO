package org.caro.receiver.vehicle.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GenericVehicleTest {

    @Test
    fun genericVehicleReportsEveryCapabilityAsMissing() {
        // 原生安卓兜底如实标缺：不读车辆信号、不写仪表、不屏蔽来电、不动别的应用、不内置厂商键码。
        val vehicle: Vehicle = GenericVehicle
        assertEquals(GENERIC_VEHICLE_ID, vehicle.identity.id)
        assertEquals(GENERIC_VEHICLE_ID, vehicle.identityProvider?.vehicleId)
        assertNull(vehicle.display)
        assertNull(vehicle.wheelKeys)
        assertNull(vehicle.accessibility)
        assertNull(vehicle.signals)
        assertNull(vehicle.outputs)
        assertNull(vehicle.lifecycle)
        assertNull(vehicle.network)
    }

    @Test
    fun systemEntryNeedsAtLeastOneTarget() {
        SystemEntry(action = "vendor.settings.MAIN")
        SystemEntry(componentPackage = "vendor.settings", componentClass = "vendor.settings.Main")
        SystemEntry(dataUri = "package:org.example.app")
        val error = runCatching { SystemEntry(action = null, componentPackage = "only.package", componentClass = null) }
            .exceptionOrNull()
        kotlin.test.assertNotNull(error)
    }

    @Test
    fun mirrorFrameSpecKeepsVendorGeometryAsPlainConstants() {
        val spec = MirrorFrameSpec(
            horizontalBorderDp = 38f,
            topBorderDp = 32f,
            bottomBorderDp = 22f,
            cornerRadiusDp = 20f,
            innerCornerRadiusDp = 12f,
            shadowElevationDp = 3f,
            menuAutoHideMillis = 3_000L,
            referenceHeightRatio = 946.0 / 1080.0,
            fallbackSquareRatio = 0.75,
        )
        assertEquals(38f, spec.horizontalBorderDp)
        assertEquals(3_000L, spec.menuAutoHideMillis)
    }
}
