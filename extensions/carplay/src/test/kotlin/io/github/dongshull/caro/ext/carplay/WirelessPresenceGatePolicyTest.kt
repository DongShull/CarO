package io.github.dongshull.caro.ext.carplay

import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WirelessPresenceGatePolicyTest {

    @Test
    fun waitsWhenNoIphoneConnectedAndProceedsImmediatelyWhenPresent() {
        val wait = WirelessPresenceGatePolicy.evaluate(
            WirelessPresenceGatePolicy.Snapshot(
                bluetoothEnabled = true,
                bondedIphoneCount = 1,
                connectedIphoneCount = 0,
                explicitTargetAddress = null,
                explicitTargetConnected = false,
            ),
        )
        assertIs<WirelessPresenceGatePolicy.Decision.WaitForIphone>(wait)
        assertTrue(wait.statusDetail.contains("等待"))

        val proceed = WirelessPresenceGatePolicy.evaluate(
            WirelessPresenceGatePolicy.Snapshot(
                bluetoothEnabled = true,
                bondedIphoneCount = 1,
                connectedIphoneCount = 1,
                explicitTargetAddress = null,
                explicitTargetConnected = false,
            ),
        )
        assertIs<WirelessPresenceGatePolicy.Decision.ProceedImmediately>(proceed)

        val waitTarget = WirelessPresenceGatePolicy.evaluate(
            WirelessPresenceGatePolicy.Snapshot(
                bluetoothEnabled = true,
                bondedIphoneCount = 2,
                connectedIphoneCount = 1,
                explicitTargetAddress = "AA:BB:CC:DD:EE:FF",
                explicitTargetConnected = false,
            ),
        )
        assertIs<WirelessPresenceGatePolicy.Decision.WaitForIphone>(waitTarget)

        val proceedTarget = WirelessPresenceGatePolicy.evaluate(
            WirelessPresenceGatePolicy.Snapshot(
                bluetoothEnabled = true,
                bondedIphoneCount = 2,
                connectedIphoneCount = 1,
                explicitTargetAddress = "AA:BB:CC:DD:EE:FF",
                explicitTargetConnected = true,
            ),
        )
        assertIs<WirelessPresenceGatePolicy.Decision.ProceedImmediately>(proceedTarget)
    }
}
