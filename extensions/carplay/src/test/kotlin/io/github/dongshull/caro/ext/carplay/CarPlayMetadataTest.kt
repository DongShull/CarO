package io.github.dongshull.caro.ext.carplay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CarPlayMetadataTest {

    @Test
    fun carPlayProtocolIsMarkedAsRemovableExtension() {
        val protocol = OpenHcCarPlayBackend.PROTOCOL
        assertEquals("carplay", protocol.id)
        assertFalse(protocol.builtIn)
        assertTrue(protocol.displayName.contains("CarPlay"))
    }

    @Test
    fun modeListContainsWirelessAndWiredOptions() {
        val ids = CarPlayPreferences.MODES.map { it.id }
        assertTrue(CarPlayPreferences.MODE_WIRELESS_P2P in ids)
        assertTrue(CarPlayPreferences.MODE_WIRELESS_LOH in ids)
        assertTrue(CarPlayPreferences.MODE_WIRED_USB in ids)
    }
}
