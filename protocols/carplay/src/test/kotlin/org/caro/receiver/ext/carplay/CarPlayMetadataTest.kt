package org.caro.receiver.ext.carplay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CarPlayMetadataTest {

    @Test
    fun carPlayProtocolIsMarkedAsRemovableExtension() {
        val protocol = CaroCarPlayBackend.PROTOCOL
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

    @Test
    fun neutralVehicleBridgeDefaultsToNoVehicleOutputs() {
        val previous = org.caro.receiver.projection.api.ProjectionVehicleBridge.sink
        try {
            org.caro.receiver.projection.api.ProjectionVehicleBridge.reset()
            val sink = org.caro.receiver.projection.api.ProjectionVehicleBridge.sink
            assertFalse(sink.supportsVehiclePhoneAudio())
            assertFalse(sink.isVehiclePhoneAudioEnabled())
            assertFalse(sink.shouldUseVehiclePhoneAudio())
            assertFalse(sink.navigationOutputEnabled())
            assertTrue(sink.navigationReceivers().isEmpty())
            assertTrue(sink.isVehicleBluetoothSuspended() == false)
            // 空实现调用不抛异常。
            sink.onNavigationSessionStarted()
            sink.onNavigationGuidance(null)
            sink.onMediaCard(null)
            sink.onCallPhase(org.caro.receiver.projection.api.ProjectionCallPhase.IDLE)
            sink.onNavigationSessionEnded()
        } finally {
            org.caro.receiver.projection.api.ProjectionVehicleBridge.register(previous)
        }
    }
}
