package io.github.dongshull.caro.settings

import kotlin.test.Test
import kotlin.test.assertEquals

class WirelessModeTest {
    @Test
    fun fallbackChainIsDirectThenLocalHotspotThenCarHotspot() {
        assertEquals(
            listOf(WirelessMode.LOCAL_HOTSPOT, WirelessMode.CAR_HOTSPOT),
            WirelessPreferences.fallbackModesAfter(WirelessMode.DIRECT),
        )
        assertEquals(
            listOf(WirelessMode.CAR_HOTSPOT),
            WirelessPreferences.fallbackModesAfter(WirelessMode.LOCAL_HOTSPOT),
        )
        assertEquals(emptyList(), WirelessPreferences.fallbackModesAfter(WirelessMode.CAR_HOTSPOT))
    }
}
