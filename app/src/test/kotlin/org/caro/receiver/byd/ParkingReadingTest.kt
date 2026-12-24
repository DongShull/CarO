package org.caro.receiver.byd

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

    @Test fun parsesDrivingModeAndRespectsFreshnessWindow() {
        assertNull(ParkingReading.parse("GEAR 100 null 1"))
        assertNull(ParkingReading.parse("GEAR 100 2 4"))
        assertNull(ParkingReading.parse("GEAR_ERROR stage=lookup NoSuchMethodException: isParking"))

        val driving = ParkingReading.parse("GEAR 100 0 4")!!
        assertNull(driving.current(99))
        assertEquals(ParkingReading.DRIVING, driving.current(2099))
        assertNull(driving.current(2100))

        assertEquals(ParkingReading.PARKING, ParkingReading.parse("GEAR 100 1 1")?.current(100))
        assertEquals(ParkingReading.UNSUPPORTED, ParkingReading.parse("GEAR 100 -1 ?")?.current(100))
        assertEquals(ParkingReading.PARKING, ParkingReading.parse("GEAR 100 true ?")?.current(100))
        assertEquals(ParkingReading.DRIVING, ParkingReading.parse("GEAR 100 false 4")?.current(100))
    }

    @Test fun gearProbeFreshnessWindowCanExtendToEightSeconds() {
        // 回归：DrivingReporter 的档位探针宽限从 1.5s/2s 延长到 8s，避免冷启动期间误发 drivingMode=-1。
        val driving = ParkingReading.parse("GEAR 100 0 4")!!
        assertEquals(ParkingReading.DRIVING, driving.current(100 + 7_999, maxAgeMs = 8_000))
        assertNull(driving.current(100 + 8_000, maxAgeMs = 8_000))
        assertEquals(2_000L, ParkingReading.DEFAULT_MAX_AGE_MS)
        assertNull(driving.current(100 + ParkingReading.DEFAULT_MAX_AGE_MS))
    }

    @Test fun mapsBydGearboxAutoModeToHiCarDrivingMode() {
        assertEquals(ParkingReading.PARKING, ParkingReading.mapGearboxAutoMode(1)) // P -> 1
        assertEquals(ParkingReading.DRIVING, ParkingReading.mapGearboxAutoMode(2)) // R -> 0
        assertEquals(ParkingReading.DRIVING, ParkingReading.mapGearboxAutoMode(3)) // N -> 0
        assertEquals(ParkingReading.DRIVING, ParkingReading.mapGearboxAutoMode(4)) // D -> 0
        assertEquals(ParkingReading.UNSUPPORTED, ParkingReading.mapGearboxAutoMode(0))
        assertEquals(ParkingReading.UNSUPPORTED, ParkingReading.mapGearboxAutoMode(-1))
        assertEquals(ParkingReading.UNSUPPORTED, ParkingReading.mapGearboxAutoMode(99))
    }

    @Test fun permissionDeniedProbeBackoffStopsSpamming() {
        assertEquals(10_000L, nextGearProbeRetryDelayMs(permissionDenied = false, deniedStreak = 0))
        assertEquals(10_000L, nextGearProbeRetryDelayMs(permissionDenied = false, deniedStreak = 5))
        assertEquals(60_000L, nextGearProbeRetryDelayMs(permissionDenied = true, deniedStreak = 0))
        assertEquals(300_000L, nextGearProbeRetryDelayMs(permissionDenied = true, deniedStreak = 1))
        assertNull(nextGearProbeRetryDelayMs(permissionDenied = true, deniedStreak = 2))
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
