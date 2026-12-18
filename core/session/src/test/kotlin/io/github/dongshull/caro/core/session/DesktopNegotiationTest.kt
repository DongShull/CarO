package io.github.dongshull.caro.core.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopNegotiationTest {
    private fun info(phone: List<Int>, remembered: Int? = null, mirror: Boolean = true) =
        linkedMapOf("CAR_BRAND" to "test").also {
            DesktopNegotiation.decide(mirror, phone, remembered).appendTo(it)
        }

    @Test fun classicOmitsKeyEvenWithHistory() {
        assertEquals(mapOf("CAR_BRAND" to "test"), info(listOf(1, 2, 3), 3, false).toMap())
    }

    @Test fun insufficientChoicesOmitKey() {
        for (phone in listOf(emptyList(), listOf(3), listOf(1, 3), listOf(2, 2))) {
            assertEquals(false, "DESKTOP_INFO_KEY" in info(phone))
        }
    }

    @Test fun phoneOrderAndFieldOrder() {
        val params = Json.parseToJsonElement("""{"supportDesktops":[1,2,3]}""").jsonObject
        assertEquals("""{"currentDesktop":3,"allDesktop":[2,3]}""",
            info(DesktopNegotiation.parse(params))["DESKTOP_INFO_KEY"])
    }

    @Test fun rememberedChoiceKeepsFullIntersection() {
        assertEquals("""{"currentDesktop":2,"allDesktop":[3,2]}""",
            info(listOf(3, 1, 2), 2)["DESKTOP_INFO_KEY"])
    }

    @Test fun fallbackStillRequiresTwoChoicesForDeclaration() {
        assertEquals(2, DesktopNegotiation.select(listOf(2), 3))
        assertEquals(3, DesktopNegotiation.select(listOf(2, 3), 1))
        assertEquals(null, info(listOf(2, 1), 3)["DESKTOP_INFO_KEY"])
    }
}
