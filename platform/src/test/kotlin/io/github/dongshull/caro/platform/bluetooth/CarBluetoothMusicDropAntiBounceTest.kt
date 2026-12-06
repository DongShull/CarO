package io.github.dongshull.caro.platform.bluetooth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 车机蓝牙隔离 10 秒防抖锁定与仅 STATE_CONNECTED 触发单测。 */
class CarBluetoothMusicDropAntiBounceTest {

    @Test
    fun restoreLockHoldsForTenSeconds() {
        assertEquals(0L, CarBluetoothMusicGuard.remainingRestoreLockMillis(nowMillis = 50_000L, lastRestoreCompletedAt = 0L))
        assertEquals(8_000L, CarBluetoothMusicGuard.remainingRestoreLockMillis(nowMillis = 12_000L, lastRestoreCompletedAt = 10_000L))
        assertEquals(0L, CarBluetoothMusicGuard.remainingRestoreLockMillis(nowMillis = 20_000L, lastRestoreCompletedAt = 10_000L))
        assertEquals(0L, CarBluetoothMusicGuard.remainingRestoreLockMillis(nowMillis = 25_000L, lastRestoreCompletedAt = 10_000L))
    }

    @Test
    fun linkConnectedIgnoresTransientConnectingState() {
        val stateConnecting = 1 // BluetoothProfile.STATE_CONNECTING
        val stateConnected = 2  // BluetoothProfile.STATE_CONNECTED
        val phone = "AA:BB:CC:DD:EE:FF"

        assertFalse(CarBluetoothMusicGuard.linkConnected(stateConnecting, phone, phone))
        assertTrue(CarBluetoothMusicGuard.linkConnected(stateConnected, phone, phone))
        assertFalse(CarBluetoothMusicGuard.linkConnected(stateConnected, "11:22:33:44:55:66", phone))
    }
}
