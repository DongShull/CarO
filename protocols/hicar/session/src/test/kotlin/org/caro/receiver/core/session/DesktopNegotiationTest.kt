package org.caro.receiver.core.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopNegotiationTest {
    private fun info(phone: List<Int>, remembered: Int? = null, mode: DesktopMode = DesktopMode.MIRROR) =
        linkedMapOf("CAR_BRAND" to "test").also {
            DesktopNegotiation.decide(mode, phone, remembered).appendTo(it)
        }

    @Test fun classicOmitsKeyEvenWithHistory() {
        assertEquals(mapOf("CAR_BRAND" to "test"), info(listOf(1, 2, 3), 3, DesktopMode.CLASSIC).toMap())
        assertEquals(mapOf("CAR_BRAND" to "test"), info(listOf(1, 2, 3), 2, DesktopMode.CLASSIC).toMap())
    }

    @Test fun insufficientChoicesOmitKey() {
        for (mode in listOf(DesktopMode.FUSION, DesktopMode.MIRROR)) {
            for (phone in listOf(emptyList(), listOf(3), listOf(1, 3), listOf(2), listOf(2, 2))) {
                assertEquals(false, "DESKTOP_INFO_KEY" in info(phone, mode = mode))
            }
        }
    }

    @Test fun fusionWorksWithoutMirrorButNeverSelectsMirrorWhenFusionIsMissing() {
        assertEquals(
            """{"currentDesktop":2,"allDesktop":[1,2]}""",
            info(listOf(1, 2, 2, 9), 3, DesktopMode.FUSION)["DESKTOP_INFO_KEY"],
        )
        assertEquals(null, info(listOf(1, 3), 3, DesktopMode.FUSION)["DESKTOP_INFO_KEY"])
        assertEquals(null, info(listOf(1, 2), 2, DesktopMode.MIRROR)["DESKTOP_INFO_KEY"])
    }

    @Test fun mirrorUsesPhoneDesktopFirstRegardlessOfPhoneOrder() {
        val params = Json.parseToJsonElement("""{"supportDesktops":[1,2,3]}""").jsonObject
        assertEquals(
            """{"currentDesktop":3,"allDesktop":[3,2]}""",
            info(DesktopNegotiation.parse(params), mode = DesktopMode.MIRROR)["DESKTOP_INFO_KEY"],
        )
    }

    @Test fun fusionDeclaresCurrent2AndPreservesIntersectionOrder() {
        assertEquals(
            """{"currentDesktop":2,"allDesktop":[1,2,3]}""",
            info(listOf(1, 2, 3), mode = DesktopMode.FUSION)["DESKTOP_INFO_KEY"],
        )
        assertEquals(
            """{"currentDesktop":2,"allDesktop":[3,1,2]}""",
            info(listOf(3, 1, 2), mode = DesktopMode.FUSION)["DESKTOP_INFO_KEY"],
        )
    }

    @Test fun userModeOverridesRememberedHistory() {
        // 之前记过融合(2)，用户切镜像(3)时必须声明 3，禁止记忆顶回 2
        assertEquals(
            """{"currentDesktop":3,"allDesktop":[3,2]}""",
            info(listOf(1, 2, 3), remembered = 2, mode = DesktopMode.MIRROR)["DESKTOP_INFO_KEY"],
        )
        // 之前记过镜像(3)，用户切融合(2)时必须声明 2，禁止记忆顶回 3
        assertEquals(
            """{"currentDesktop":2,"allDesktop":[1,2,3]}""",
            info(listOf(1, 2, 3), remembered = 3, mode = DesktopMode.FUSION)["DESKTOP_INFO_KEY"],
        )
    }

    @Test fun selectPrefersExplicitTargetOverRememberedAndFallback() {
        assertEquals(2, DesktopNegotiation.select(listOf(2, 3), preferred = 2, remembered = 3))
        assertEquals(3, DesktopNegotiation.select(listOf(2, 3), preferred = 3, remembered = 2))
        assertEquals(2, DesktopNegotiation.select(listOf(2), preferred = 3, remembered = 3))
        assertEquals(3, DesktopNegotiation.select(listOf(2, 3), preferred = null, remembered = 1))
        assertEquals(null, info(listOf(2, 1), 3, DesktopMode.MIRROR)["DESKTOP_INFO_KEY"])
    }
}
