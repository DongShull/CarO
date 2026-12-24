package org.caro.receiver.byd

import org.caro.receiver.vehicle.api.Gear
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ParkingReadingTest {
    @Test fun unauthorizedGearProbeWaitsForVideoGraceAndPromptsOnce() {
        assertEquals(false, gearPromptDue(5000, Long.MAX_VALUE, false))
        assertEquals(false, gearPromptDue(4999, 5000, false))
        assertEquals(true, gearPromptDue(5000, 5000, false))
        assertEquals(false, gearPromptDue(9000, 5000, true))
    }

    @Test fun parsesNeutralGearAndRespectsFreshnessWindow() {
        assertNull(ParkingReading.parse("GEAR 100 null 1"))
        assertNull(ParkingReading.parse("GEAR 100 2 4"))
        assertNull(ParkingReading.parse("GEAR_ERROR stage=lookup NoSuchMethodException: isParking"))

        val driving = ParkingReading.parse("GEAR 100 0 4")!!
        assertNull(driving.current(99))
        assertEquals(Gear.DRIVE, driving.current(2099))
        assertNull(driving.current(2100))

        assertEquals(Gear.PARK, ParkingReading.parse("GEAR 100 1 1")?.current(100))
        assertEquals(Gear.UNKNOWN, ParkingReading.parse("GEAR 100 -1 ?")?.current(100))
        assertEquals(Gear.PARK, ParkingReading.parse("GEAR 100 true ?")?.current(100))
        assertEquals(Gear.DRIVE, ParkingReading.parse("GEAR 100 false 4")?.current(100))
        assertEquals("P档", ParkingReading.label("1"))
        assertEquals("未知(99)", ParkingReading.label("99"))
    }

    @Test fun gearProbeFreshnessWindowCanExtendToEightSeconds() {
        // 回归：DrivingReporter 的档位探针宽限从 1.5s/2s 延长到 8s，避免冷启动期间误发 drivingMode=-1。
        val driving = ParkingReading.parse("GEAR 100 0 4")!!
        assertEquals(Gear.DRIVE, driving.current(100 + 7_999, maxAgeMs = 8_000))
        assertNull(driving.current(100 + 8_000, maxAgeMs = 8_000))
        assertEquals(2_000L, ParkingReading.DEFAULT_MAX_AGE_MS)
        assertNull(driving.current(100 + ParkingReading.DEFAULT_MAX_AGE_MS))
    }

    @Test fun mapsBydGearboxAutoModeToNeutralGear() {
        assertEquals(Gear.PARK, ParkingReading.mapGearboxAutoMode(1)) // P
        assertEquals(Gear.REVERSE, ParkingReading.mapGearboxAutoMode(2)) // R
        assertEquals(Gear.NEUTRAL, ParkingReading.mapGearboxAutoMode(3)) // N
        assertEquals(Gear.DRIVE, ParkingReading.mapGearboxAutoMode(4)) // D
        assertEquals(Gear.UNKNOWN, ParkingReading.mapGearboxAutoMode(0))
        assertEquals(Gear.UNKNOWN, ParkingReading.mapGearboxAutoMode(-1))
        assertEquals(Gear.UNKNOWN, ParkingReading.mapGearboxAutoMode(99))
    }

    @Test fun permissionDeniedProbeBackoffStopsSpamming() {
        assertEquals(10_000L, nextGearProbeRetryDelayMs(permissionDenied = false, deniedStreak = 0))
        assertEquals(10_000L, nextGearProbeRetryDelayMs(permissionDenied = false, deniedStreak = 5))
        assertEquals(60_000L, nextGearProbeRetryDelayMs(permissionDenied = true, deniedStreak = 0))
        assertEquals(300_000L, nextGearProbeRetryDelayMs(permissionDenied = true, deniedStreak = 1))
        assertNull(nextGearProbeRetryDelayMs(permissionDenied = true, deniedStreak = 2))
    }
}
