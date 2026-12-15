package io.github.dongshull.caro.byd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ParkingReadingTest {
    @Test fun onlyFreshBooleanFramesAreUsable() {
        assertNull(ParkingReading.parse("GEAR 100 null 1"))
        assertNull(ParkingReading.parse("GEAR_ERROR unavailable"))
        val frame = ParkingReading.parse("GEAR 100 false 1")!!
        assertNull(frame.current(99))
        assertEquals(false, frame.current(2099))
        assertNull(frame.current(2100))
        assertEquals(true, ParkingReading.parse("GEAR 100 true ?")?.current(100))
    }
}
