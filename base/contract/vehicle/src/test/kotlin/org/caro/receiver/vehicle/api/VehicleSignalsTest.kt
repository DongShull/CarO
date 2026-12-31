package org.caro.receiver.vehicle.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VehicleSignalsTest {

    @Test
    fun freshReadingKeepsGear() {
        val snapshot = VehicleSignalsSnapshot(gear = Gear.PARK, gearRaw = "1", sampledAtMillis = 1_000L)
        assertEquals(Gear.PARK, snapshot.gearAt(nowMillis = 1_999L, maxAgeMillis = 1_000L))
    }

    @Test
    fun expiredReadingReportsUnknown() {
        val snapshot = VehicleSignalsSnapshot(gear = Gear.DRIVE, gearRaw = "4", sampledAtMillis = 1_000L)
        assertEquals(Gear.UNKNOWN, snapshot.gearAt(nowMillis = 2_000L, maxAgeMillis = 1_000L))
        assertEquals(Gear.UNKNOWN, snapshot.gearAt(nowMillis = 60_000L, maxAgeMillis = 1_000L))
    }

    @Test
    fun neverSampledOrClockWentBackwardsReportsUnknown() {
        // 从没采到过（sampledAtMillis < 0）不报档位。
        assertEquals(Gear.UNKNOWN, VehicleSignalsSnapshot(gear = Gear.REVERSE, sampledAtMillis = -1L).gearAt(5L, 1_000L))
        // 采样时刻在未来（时钟倒退 / 单位错位）同样按未知，不拿脏值去报。
        assertEquals(
            Gear.UNKNOWN,
            VehicleSignalsSnapshot(gear = Gear.NEUTRAL, sampledAtMillis = 9_000L).gearAt(nowMillis = 5L, maxAgeMillis = 100_000L),
        )
    }

    @Test
    fun otherSignalsExpireTheSameWay() {
        val snapshot = VehicleSignalsSnapshot(night = true, speedKmh = 42, parkingBrake = false, sampledAtMillis = 100L)
        assertEquals(true, snapshot.fresh(snapshot.night, nowMillis = 150L, maxAgeMillis = 100L))
        assertEquals(42, snapshot.fresh(snapshot.speedKmh, nowMillis = 150L, maxAgeMillis = 100L))
        assertFalse(snapshot.fresh(snapshot.parkingBrake, nowMillis = 150L, maxAgeMillis = 100L)!!)
        assertNull(snapshot.fresh(snapshot.night, nowMillis = 300L, maxAgeMillis = 100L))
        assertNull(VehicleSignalsSnapshot().fresh(VehicleSignalsSnapshot().night, nowMillis = 0L, maxAgeMillis = 100L))
    }

    @Test
    fun defaultSnapshotIsAllUnknown() {
        val snapshot = VehicleSignalsSnapshot()
        assertEquals(Gear.UNKNOWN, snapshot.gear)
        assertNull(snapshot.parkingBrake)
        assertNull(snapshot.speedKmh)
        assertNull(snapshot.night)
    }
}
