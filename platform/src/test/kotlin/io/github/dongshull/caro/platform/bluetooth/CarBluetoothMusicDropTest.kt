package io.github.dongshull.caro.platform.bluetooth

import android.bluetooth.BluetoothProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CarBluetoothMusicDropTest {
    private class MemoryJournal : CarMusicLinkJournal {
        var value: String? = null
        var failWrite = false
        override fun dropped(): String? = value
        override fun write(address: String?): Boolean {
            if (failWrite) return false
            value = address
            return true
        }
    }

    private class FakeLink(
        var connectedList: List<String>? = emptyList(),
        var bondedSet: Set<String>? = emptySet(),
        var disconnectResult: Boolean? = true,
        var connectResult: Boolean? = true,
    ) : CarMusicLink {
        val disconnected = mutableListOf<String>()
        val reconnected = mutableListOf<String>()

        override fun connected(): List<String>? = connectedList
        override fun disconnect(address: String): Boolean? {
            disconnected += address
            return disconnectResult
        }
        override fun connect(address: String): Boolean? {
            reconnected += address
            return connectResult
        }
        override fun bonded(address: String): Boolean? =
            bondedSet?.any { it.equals(address, ignoreCase = true) }
    }

    @Test
    fun dropsConnectedA2dpAndHfpAndRestoresCleanly() {
        val a2dpJournal = MemoryJournal()
        val hfpJournal = MemoryJournal()
        val a2dpLink = FakeLink(connectedList = listOf("AA:BB:CC:DD:EE:FF"), bondedSet = setOf("AA:BB:CC:DD:EE:FF"))
        val hfpLink = FakeLink(connectedList = listOf("AA:BB:CC:DD:EE:FF"), bondedSet = setOf("AA:BB:CC:DD:EE:FF"))

        val a2dpGuard = CarBluetoothMusicGuard(a2dpJournal, CarBtProfile.A2DP_SINK.label)
        val hfpGuard = CarBluetoothMusicGuard(hfpJournal, CarBtProfile.HEADSET_CLIENT.label)

        a2dpGuard.drop(a2dpLink, "aa:bb:cc:dd:ee:ff")
        hfpGuard.drop(hfpLink, "aa:bb:cc:dd:ee:ff")

        assertTrue(a2dpGuard.dropped)
        assertTrue(hfpGuard.dropped)
        assertEquals("AA:BB:CC:DD:EE:FF", a2dpJournal.value)
        assertEquals("AA:BB:CC:DD:EE:FF", hfpJournal.value)

        a2dpLink.connectedList = emptyList()
        hfpLink.connectedList = emptyList()
        assertNotNull(a2dpGuard.restore(a2dpLink))
        assertNotNull(hfpGuard.restore(hfpLink))
        assertEquals(listOf("AA:BB:CC:DD:EE:FF"), a2dpLink.reconnected)
        assertEquals(listOf("AA:BB:CC:DD:EE:FF"), hfpLink.reconnected)
        assertFalse(a2dpGuard.restoreConfirmed)
        assertFalse(hfpGuard.restoreConfirmed)
        assertEquals("AA:BB:CC:DD:EE:FF", a2dpJournal.value)
        assertEquals("AA:BB:CC:DD:EE:FF", hfpJournal.value)

        a2dpGuard.restore(a2dpLink, requestReconnect = false)
        assertEquals("AA:BB:CC:DD:EE:FF", a2dpJournal.value)
        assertEquals(1, a2dpLink.reconnected.size)

        a2dpLink.connectedList = listOf("aa:bb:cc:dd:ee:ff")
        hfpLink.connectedList = a2dpLink.connectedList
        a2dpGuard.restore(a2dpLink)
        hfpGuard.restore(hfpLink)
        assertTrue(a2dpGuard.restoreConfirmed)
        assertTrue(hfpGuard.restoreConfirmed)
        assertNull(a2dpJournal.value)
        assertNull(hfpJournal.value)
    }

    @Test
    fun staleJournalSurvivesRejectedAndUnconfirmedRestore() {
        val stale = "AA:BB:CC:DD:EE:FF"
        val target = "11:22:33:44:55:66"
        val journal = MemoryJournal().apply { value = stale }
        val link = FakeLink(connectedList = listOf(target), bondedSet = setOf(stale, target), connectResult = false)
        val guard = CarBluetoothMusicGuard(journal)

        guard.drop(link, target)
        assertTrue(guard.staleRestorePending)
        assertEquals(stale, journal.value)

        link.connectResult = true
        guard.drop(link, target)
        assertTrue(guard.staleRestorePending)
        assertEquals(stale, journal.value)
        assertTrue(link.disconnected.isEmpty())

        link.connectedList = listOf(stale, target)
        guard.drop(link, target)
        assertTrue(guard.dropped)
        assertEquals(listOf(target), link.disconnected)
        assertEquals(target, journal.value)
    }

    @Test
    fun wiredSingleConnectedPhoneFallbackWorksSafely() {
        val journal = MemoryJournal()
        val link = FakeLink(connectedList = listOf("11:22:33:44:55:66"))
        val guard = CarBluetoothMusicGuard(journal, CarBtProfile.HEADSET_CLIENT.label)

        guard.drop(link, null)
        assertTrue(guard.dropped)
        assertEquals("11:22:33:44:55:66", journal.value)
    }

    @Test
    fun wiredMultipleConnectedPhonesAreSkippedSafely() {
        val journal = MemoryJournal()
        val link = FakeLink(connectedList = listOf("11:22:33:44:55:66", "AA:BB:CC:DD:EE:FF"))
        val guard = CarBluetoothMusicGuard(journal, CarBtProfile.A2DP_SINK.label)

        val msg = guard.drop(link, null)
        assertFalse(guard.dropped)
        assertTrue(link.disconnected.isEmpty())
        assertTrue(msg.contains("多台"))
    }

    @Test
    fun clearsJournalWhenDeviceUnbonded() {
        val journal = MemoryJournal().apply { value = "AA:BB:CC:DD:EE:FF" }
        val link = FakeLink(connectedList = emptyList(), bondedSet = emptySet())
        val guard = CarBluetoothMusicGuard(journal)

        val msg = guard.restore(link)
        assertNotNull(msg)
        assertTrue(msg.contains("取消配对"))
        assertTrue(link.reconnected.isEmpty())
        assertNull(journal.value)
    }

    @Test
    fun clearsJournalWhenHeadunitRefusesDisconnect() {
        val journal = MemoryJournal()
        val link = FakeLink(connectedList = listOf("AA:BB:CC:DD:EE:FF"), disconnectResult = false)
        val guard = CarBluetoothMusicGuard(journal)

        guard.drop(link, "AA:BB:CC:DD:EE:FF")
        assertFalse(guard.dropped)
        assertNull(journal.value)
    }

    @Test
    fun skipReasonRespectsSettingsAndFallbackFlag() {
        assertNotNull(CarBluetoothMusicGuard.skipReason(enabled = false, audioMutedToCar = false, address = "AA:BB:CC:DD:EE:FF"))
        assertNotNull(CarBluetoothMusicGuard.skipReason(enabled = true, audioMutedToCar = true, address = "AA:BB:CC:DD:EE:FF"))
        assertNotNull(CarBluetoothMusicGuard.skipReason(enabled = true, audioMutedToCar = false, address = null, allowSingleConnectedFallback = false))
        assertNull(CarBluetoothMusicGuard.skipReason(enabled = true, audioMutedToCar = false, address = null, allowSingleConnectedFallback = true))
        assertTrue(CarBluetoothMusicGuard.linkUp(BluetoothProfile.STATE_CONNECTED, "AA:BB:CC:DD:EE:FF", "aa:bb:cc:dd:ee:ff"))
        assertTrue(CarBluetoothMusicGuard.linkUp(BluetoothProfile.STATE_CONNECTING, "AA:BB:CC:DD:EE:FF", null))
        assertFalse(CarBluetoothMusicGuard.linkUp(BluetoothProfile.STATE_DISCONNECTED, "AA:BB:CC:DD:EE:FF", "AA:BB:CC:DD:EE:FF"))
    }
}
