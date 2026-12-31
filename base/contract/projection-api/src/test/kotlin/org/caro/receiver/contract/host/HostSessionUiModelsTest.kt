package org.caro.receiver.contract.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 通用会话 UI 模型单测：状态组合、脱敏 toString、回连判定。 */
class HostSessionUiModelsTest {
    @Test
    fun connectionStateKeepsGenericFieldsAndHidesPin() {
        val state = HostConnectionUiState(
            phase = HostWiredPhase.PAIRING,
            step = "auth",
            pinCode = "123456",
            attempt = 2,
            active = true,
            videoWidth = 1920,
            videoHeight = 1080,
        )
        assertTrue(state.active)
        assertEquals(2, state.attempt)
        assertEquals(1920, state.videoWidth)
        assertFalse(state.toString().contains("123456"))
    }

    @Test
    fun wirelessStateComputesInputAndReconnectFlags() {
        val state = HostWirelessUiState(
            phase = HostWirelessPhase.PROJECTING,
            active = true,
            autoReconnect = true,
            phoneConnected = false,
            projection = HostConnectionUiState(inputReady = true),
        )
        assertTrue(state.inputReady)
        assertTrue(state.waitingForReconnect)
        val connected = state.copy(phoneConnected = true)
        assertFalse(connected.waitingForReconnect)
        assertEquals("已停止", HostEndCause.UserStop.toString())
    }
}
