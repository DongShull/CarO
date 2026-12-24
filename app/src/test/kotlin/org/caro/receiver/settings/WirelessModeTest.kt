package org.caro.receiver.settings

import kotlin.test.Test
import kotlin.test.assertEquals

class WirelessModeTest {
    @Test
    fun fallbackChainIsDirectThenCarHotspotThenLocalHotspot() {
        assertEquals(
            listOf(WirelessMode.CAR_HOTSPOT, WirelessMode.LOCAL_HOTSPOT),
            WirelessPreferences.fallbackModesAfter(WirelessMode.DIRECT),
        )
        assertEquals(
            listOf(WirelessMode.LOCAL_HOTSPOT),
            WirelessPreferences.fallbackModesAfter(WirelessMode.CAR_HOTSPOT),
        )
        assertEquals(emptyList(), WirelessPreferences.fallbackModesAfter(WirelessMode.LOCAL_HOTSPOT))
    }
}
