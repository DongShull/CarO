package org.caro.receiver.settings

import kotlin.test.Test
import kotlin.test.assertEquals

class WirelessModeTest {
    @Test fun onlyDirectSwitchesToCarHotspotWhenWifiOff() {
        for (mode in WirelessMode.values()) {
            assertEquals(mode, WirelessPreferences.startMode(mode, true))
            val expected = if (mode == WirelessMode.DIRECT) WirelessMode.CAR_HOTSPOT else mode
            assertEquals(expected, WirelessPreferences.startMode(mode, false))
        }
    }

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
