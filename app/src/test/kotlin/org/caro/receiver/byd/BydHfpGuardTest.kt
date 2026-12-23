package org.caro.receiver.byd

import kotlin.test.Test
import kotlin.test.assertEquals

class BydHfpGuardTest {
    private class FakeHfpTransport(
        private val connectedMacs: MutableSet<String> = mutableSetOf(),
    ) : BydHfpGuard.HfpClientTransport {
        var monitoring = false
        var listener: ((String) -> Unit)? = null
        val disconnected = mutableListOf<String>()
        val reconnected = mutableListOf<String>()

        override fun startMonitoring(
            onConnected: (mac: String) -> Unit,
            onDeferredResult: (mac: String, result: BydHfpGuard.DisconnectResult) -> Unit,
        ) {
            monitoring = true
            listener = onConnected
        }

        override fun stopMonitoring() {
            monitoring = false
            listener = null
        }

        override fun disconnectIfConnected(targetMac: String): BydHfpGuard.DisconnectResult {
            if (targetMac !in connectedMacs) return BydHfpGuard.DisconnectResult.NOT_CONNECTED
            connectedMacs.remove(targetMac)
            disconnected += targetMac
            return BydHfpGuard.DisconnectResult.DISCONNECTED
        }

        override fun reconnect(targetMac: String): Boolean {
            connectedMacs.add(targetMac)
            reconnected += targetMac
            return true
        }

        fun simulateAutoReconnect(mac: String) {
            connectedMacs.add(mac)
            listener?.invoke(mac)
        }
    }

    @Test
    fun disconnectsOnlyMatchingPhoneAndRestoresOnDeactivate() {
        val phoneMac = "70:90:B7:AB:B3:BF"
        val passengerMac = "AA:BB:CC:DD:EE:FF"
        val transport = FakeHfpTransport(mutableSetOf(phoneMac, passengerMac))
        var now = 1_000L
        val guard = BydHfpGuard(transport, clockMs = { now }, logInfo = {}, logWarn = {})
        val session = Any()

        guard.activate(session, phoneMac.lowercase())
        assertEquals(listOf(phoneMac), transport.disconnected)
        assertEquals(true, transport.monitoring)

        // Wrong owner cannot deactivate active session
        guard.deactivate(Any(), reason = "stale")
        assertEquals(emptyList(), transport.reconnected)
        assertEquals(true, transport.monitoring)

        // Matching owner restores HFP cleanly
        guard.deactivate(session, reason = "HiCar断开")
        assertEquals(listOf(phoneMac), transport.reconnected)
        assertEquals(false, transport.monitoring)
    }

    @Test
    fun doesNotReconnectIfHfpWasNotConnectedOriginally() {
        val phoneMac = "70:90:B7:AB:B3:BF"
        val transport = FakeHfpTransport(mutableSetOf())
        val guard = BydHfpGuard(transport, clockMs = { 1_000L }, logInfo = {}, logWarn = {})
        val session = Any()

        guard.activate(session, phoneMac)
        assertEquals(emptyList(), transport.disconnected)

        guard.deactivate(session, reason = "HiCar断开")
        assertEquals(emptyList(), transport.reconnected)
    }

    @Test
    fun reDisconnectsAutoReconnectWithCooldownAndCap() {
        val phoneMac = "70:90:B7:AB:B3:BF"
        val transport = FakeHfpTransport(mutableSetOf(phoneMac))
        var now = 1_000L
        val guard = BydHfpGuard(transport, clockMs = { now }, logInfo = {}, logWarn = {})
        val session = Any()

        guard.activate(session, phoneMac)
        assertEquals(1, transport.disconnected.size)

        // Within 1500ms cooldown -> ignored
        now += 500L
        transport.simulateAutoReconnect(phoneMac)
        assertEquals(1, transport.disconnected.size)

        // After cooldown -> disconnected again
        now += 1_500L
        transport.simulateAutoReconnect(phoneMac)
        assertEquals(2, transport.disconnected.size)

        // Repeated reconnects capped at 6 total attempts per session
        repeat(10) {
            now += 2_000L
            transport.simulateAutoReconnect(phoneMac)
        }
        assertEquals(6, transport.disconnected.size)
    }
}
