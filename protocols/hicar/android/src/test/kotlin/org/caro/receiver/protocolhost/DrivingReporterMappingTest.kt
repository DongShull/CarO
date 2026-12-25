package org.caro.receiver.protocolhost

import org.caro.receiver.platform.vehicleui.DrivingReporter
import org.caro.receiver.platform.vehicleui.ProjectionDrivingMode


import org.caro.receiver.vehicle.api.Gear
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DrivingReporterMappingTest {
    @Test fun mapsNeutralGearToHiCarDrivingMode() {
        assertEquals(ProjectionDrivingMode.PARKING, ProjectionDrivingMode.of(Gear.PARK))
        assertEquals(ProjectionDrivingMode.DRIVING, ProjectionDrivingMode.of(Gear.DRIVE))
        assertEquals(ProjectionDrivingMode.DRIVING, ProjectionDrivingMode.of(Gear.REVERSE))
        assertEquals(ProjectionDrivingMode.DRIVING, ProjectionDrivingMode.of(Gear.NEUTRAL))
        assertEquals(ProjectionDrivingMode.UNSUPPORTED, ProjectionDrivingMode.of(Gear.UNKNOWN))
    }

    @Test fun parses506AckErrorCodeAndOptionalEcho() {
        val ok = DrivingReporter.parseAck("""{"errorCode":100000}""".toByteArray())
        assertEquals(100000, ok.errorCode)
        assertNull(ok.echoMode)
        assertEquals(true, ok.isSuccessFor(0))

        val okEcho = DrivingReporter.parseAck("""{"errorCode":100000,"drivingMode":0}""".toByteArray())
        assertEquals(true, okEcho.isSuccessFor(0))
        assertEquals(false, okEcho.isSuccessFor(1))

        val err = DrivingReporter.parseAck("""{"errorCode":100001}""".toByteArray())
        assertEquals(100001, err.errorCode)
        assertEquals(false, err.isSuccessFor(0))
    }
}
