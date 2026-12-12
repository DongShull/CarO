package io.github.dongshull.caro.wifi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HotspotSwitchMainTest {

    private class FakeWifi(
        private val states: ArrayDeque<Int>,
        private val stopSoftApResult: Boolean = false,
        private val stopSoftApThrows: Throwable? = null,
    ) {
        var stopSoftApCalls = 0
            private set
        private var lastState = HotspotSwitchMain.AP_ENABLED

        @Suppress("unused")
        fun getWifiApEnabledState(): Int {
            if (states.isNotEmpty()) lastState = states.removeFirst()
            return lastState
        }

        @Suppress("unused")
        fun stopSoftAp(): Boolean {
            stopSoftApCalls++
            stopSoftApThrows?.let { throw it }
            return stopSoftApResult
        }
    }

    private class FakeConnectivity {
        var stopCalls = 0
            private set

        @Suppress("unused")
        fun stopTethering(type: Int, pkg: String) {
            stopCalls++
        }
    }

    @Test
    fun stopModernFailsWhenStopSoftApReturnsFalseAndCmdExitsNonZero() {
        val wifi = FakeWifi(ArrayDeque(listOf(HotspotSwitchMain.AP_ENABLED, HotspotSwitchMain.AP_ENABLED)), stopSoftApResult = false)
        val stateMethod = FakeWifi::class.java.getMethod("getWifiApEnabledState")
        val stopSoftApMethod = FakeWifi::class.java.getMethod("stopSoftAp")
        var cmdInvoked = false
        val outcome = HotspotSwitchMain.stopModern(
            wifi,
            stateMethod,
            stopSoftApMethod,
            { cmdInvoked = true; 1 },
            50L,
            5L,
        )
        assertEquals(1, wifi.stopSoftApCalls)
        assertTrue(cmdInvoked)
        assertEquals("FAILED", outcome[0])
        assertTrue(outcome[1].contains("cmd_exit=1"), outcome[1])
    }

    @Test
    fun stopModernReturnsDoneAfterCmdFallbackAndApBecomesDisabled() {
        val wifi = FakeWifi(
            ArrayDeque(
                listOf(
                    HotspotSwitchMain.AP_ENABLED,
                    HotspotSwitchMain.AP_DISABLING,
                    HotspotSwitchMain.AP_DISABLED,
                ),
            ),
            stopSoftApResult = false,
        )
        val stateMethod = FakeWifi::class.java.getMethod("getWifiApEnabledState")
        val stopSoftApMethod = FakeWifi::class.java.getMethod("stopSoftAp")
        val outcome = HotspotSwitchMain.stopModern(
            wifi,
            stateMethod,
            stopSoftApMethod,
            { 0 },
            200L,
            5L,
        )
        assertEquals("DONE", outcome[0])
        assertEquals("state=${HotspotSwitchMain.AP_DISABLED}", outcome[1])
    }

    @Test
    fun stopModernFailsWhenStopSoftApReturnsTrueButApNeverDisables() {
        val wifi = FakeWifi(ArrayDeque(listOf(HotspotSwitchMain.AP_ENABLED)), stopSoftApResult = true)
        val stateMethod = FakeWifi::class.java.getMethod("getWifiApEnabledState")
        val stopSoftApMethod = FakeWifi::class.java.getMethod("stopSoftAp")
        var cmdInvoked = false
        val outcome = HotspotSwitchMain.stopModern(
            wifi,
            stateMethod,
            stopSoftApMethod,
            { cmdInvoked = true; 0 },
            40L,
            5L,
        )
        assertEquals(1, wifi.stopSoftApCalls)
        assertFalse(cmdInvoked)
        assertEquals("FAILED", outcome[0])
        assertTrue(outcome[1].contains("timeout"), outcome[1])
    }

    @Test
    fun stopModernReturnsDoneImmediatelyWhenAlreadyDisabled() {
        val wifi = FakeWifi(ArrayDeque(listOf(HotspotSwitchMain.AP_DISABLED)), stopSoftApResult = false)
        val stateMethod = FakeWifi::class.java.getMethod("getWifiApEnabledState")
        val stopSoftApMethod = FakeWifi::class.java.getMethod("stopSoftAp")
        var cmdInvoked = false
        val outcome = HotspotSwitchMain.stopModern(
            wifi,
            stateMethod,
            stopSoftApMethod,
            { cmdInvoked = true; 1 },
            50L,
            5L,
        )
        assertEquals(0, wifi.stopSoftApCalls)
        assertFalse(cmdInvoked)
        assertEquals("DONE", outcome[0])
    }

    @Test
    fun stopLegacyVerifiesApBecomesDisabledOrFailsOnTimeout() {
        val stateMethod = FakeWifi::class.java.getMethod("getWifiApEnabledState")
        val stopMethod = FakeConnectivity::class.java.getMethod("stopTethering", Int::class.javaPrimitiveType, String::class.java)

        val okWifi = FakeWifi(
            ArrayDeque(
                listOf(
                    HotspotSwitchMain.AP_ENABLED,
                    HotspotSwitchMain.AP_DISABLING,
                    HotspotSwitchMain.AP_DISABLED,
                ),
            ),
        )
        val okConn = FakeConnectivity()
        val okOutcome = HotspotSwitchMain.stopLegacy(okWifi, stateMethod, okConn, stopMethod, 200L, 5L)
        assertEquals(1, okConn.stopCalls)
        assertEquals("DONE", okOutcome[0])

        val stuckWifi = FakeWifi(ArrayDeque(listOf(HotspotSwitchMain.AP_ENABLED)))
        val stuckConn = FakeConnectivity()
        val stuckOutcome = HotspotSwitchMain.stopLegacy(stuckWifi, stateMethod, stuckConn, stopMethod, 40L, 5L)
        assertEquals(1, stuckConn.stopCalls)
        assertEquals("FAILED", stuckOutcome[0])
        assertTrue(stuckOutcome[1].contains("timeout"), stuckOutcome[1])

        val offWifi = FakeWifi(ArrayDeque(listOf(HotspotSwitchMain.AP_DISABLED)))
        val offConn = FakeConnectivity()
        val offOutcome = HotspotSwitchMain.stopLegacy(offWifi, stateMethod, offConn, stopMethod, 40L, 5L)
        assertEquals(0, offConn.stopCalls)
        assertEquals("DONE", offOutcome[0])
    }
}
