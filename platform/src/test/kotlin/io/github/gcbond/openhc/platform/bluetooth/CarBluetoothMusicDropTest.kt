package io.github.gcbond.openhc.platform.bluetooth

import android.bluetooth.BluetoothProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CarBluetoothMusicDropTest {
    private class FakeJournal(var stored: String? = null, var writable: Boolean = true) : CarMusicLinkJournal {
        override fun dropped(): String? = stored
        override fun write(address: String?): Boolean {
            if (!writable) return false
            stored = address
            return true
        }
    }

    private class FakeLink(
        var connectedDevices: MutableList<String>? = mutableListOf(),
        var bondedDevices: MutableSet<String>? = mutableSetOf(),
        var disconnectResult: Boolean? = true,
        var connectResult: Boolean? = true,
    ) : CarMusicLink {
        val disconnected = mutableListOf<String>()
        val reconnected = mutableListOf<String>()

        override fun connected(): List<String>? = connectedDevices?.toList()

        override fun disconnect(address: String): Boolean? {
            disconnected += address
            if (disconnectResult == true) connectedDevices?.removeAll { it.equals(address, ignoreCase = true) }
            return disconnectResult
        }

        override fun connect(address: String): Boolean? {
            reconnected += address
            if (connectResult == true) connectedDevices?.add(address)
            return connectResult
        }

        override fun bonded(address: String): Boolean? =
            bondedDevices?.any { it.equals(address, ignoreCase = true) }
    }

    @Test
    fun dropsConnectedPhoneAndPersistsJournalBeforeRestoring() {
        val phone = "AA:BB:CC:DD:EE:FF"
        val journal = FakeJournal()
        val link = FakeLink(connectedDevices = mutableListOf(phone), bondedDevices = mutableSetOf(phone))
        val guard = CarBluetoothMusicGuard(journal)

        val dropMsg = guard.drop(link, phone)
        assertTrue(guard.dropped)
        assertEquals(phone, journal.stored)
        assertEquals(listOf(phone), link.disconnected)
        assertTrue(dropMsg.contains("已暂停"))

        val restoreMsg = guard.restore(link)
        assertNotNull(restoreMsg)
        assertNull(journal.stored)
        assertEquals(listOf(phone), link.reconnected)
    }

    @Test
    fun skipsDropWhenPhoneNotConnectedOnA2dpSink() {
        val journal = FakeJournal()
        val link = FakeLink(connectedDevices = mutableListOf("11:22:33:44:55:66"))
        val guard = CarBluetoothMusicGuard(journal)

        guard.drop(link, "AA:BB:CC:DD:EE:FF")
        assertFalse(guard.dropped)
        assertNull(journal.stored)
        assertTrue(link.disconnected.isEmpty())
    }

    @Test
    fun clearsJournalWhenDisconnectRefusedOrUnsupported() {
        val phone = "AA:BB:CC:DD:EE:FF"
        val journal = FakeJournal()
        val link = FakeLink(connectedDevices = mutableListOf(phone), disconnectResult = null)
        val guard = CarBluetoothMusicGuard(journal)

        guard.drop(link, phone)
        assertFalse(guard.dropped)
        assertNull(journal.stored)
    }

    @Test
    fun restoresPreviousPhoneBeforeDroppingNewPhone() {
        val oldPhone = "11:11:11:11:11:11"
        val newPhone = "22:22:22:22:22:22"
        val journal = FakeJournal(stored = oldPhone)
        val link = FakeLink(
            connectedDevices = mutableListOf(newPhone),
            bondedDevices = mutableSetOf(oldPhone, newPhone),
        )
        val guard = CarBluetoothMusicGuard(journal)

        guard.drop(link, newPhone)
        assertEquals(listOf(oldPhone), link.reconnected)
        assertEquals(listOf(newPhone), link.disconnected)
        assertEquals(newPhone, journal.stored)
    }

    @Test
    fun retainsJournalWhenReconnectTemporarilyRefusedButClearsWhenUnsupported() {
        val phone = "AA:BB:CC:DD:EE:FF"
        val journal = FakeJournal(stored = phone)
        val refusedLink = FakeLink(bondedDevices = mutableSetOf(phone), connectResult = false)
        val guard = CarBluetoothMusicGuard(journal)

        guard.restore(refusedLink)
        assertEquals(phone, journal.stored)

        val unsupportedLink = FakeLink(bondedDevices = mutableSetOf(phone), connectResult = null)
        guard.restore(unsupportedLink)
        assertNull(journal.stored)
    }

    @Test
    fun skipReasonAndLinkUpBehaveAsExpected() {
        assertNotNull(CarBluetoothMusicGuard.skipReason(enabled = false, audioMutedToCar = false, address = "AA:BB:CC:DD:EE:FF"))
        assertNotNull(CarBluetoothMusicGuard.skipReason(enabled = true, audioMutedToCar = true, address = "AA:BB:CC:DD:EE:FF"))
        assertNotNull(CarBluetoothMusicGuard.skipReason(enabled = true, audioMutedToCar = false, address = null))
        assertNull(CarBluetoothMusicGuard.skipReason(enabled = true, audioMutedToCar = false, address = "AA:BB:CC:DD:EE:FF"))

        assertTrue(CarBluetoothMusicGuard.linkUp(BluetoothProfile.STATE_CONNECTED, "aa:bb:cc:dd:ee:ff", "AA:BB:CC:DD:EE:FF"))
        assertFalse(CarBluetoothMusicGuard.linkUp(BluetoothProfile.STATE_DISCONNECTED, "AA:BB:CC:DD:EE:FF", "AA:BB:CC:DD:EE:FF"))
    }
}
