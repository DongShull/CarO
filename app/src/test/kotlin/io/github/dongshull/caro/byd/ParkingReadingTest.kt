package io.github.dongshull.caro.byd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ParkingReadingTest {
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
}
