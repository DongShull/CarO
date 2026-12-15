package io.github.dongshull.caro.settings

import kotlin.test.*

class RemainingPhonesTest {
    private val phones = mapOf("a" to "1", "b" to "2", "c" to null)
    @Test fun one() = assertEquals(listOf("b", "c"), remainingPhones(phones, "1"))
    @Test fun clearAndLegacy() {
        assertTrue(remainingPhones(phones, null).isEmpty())
        assertEquals(listOf("a", "b"), remainingPhones(phones, "3"))
    }
}
