package io.github.dongshull.caro.ui

import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.connection.Step
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessStep
import io.github.dongshull.caro.wireless.WirelessUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 首页主卡状态机 → 桥梁四站与场景规格的纯逻辑映射单测。 */
class HomeBridgeMappingTest {

    @Test
    fun wirelessConnectingStepsMapAcrossAllFourBridgeStations() {
        val stage0 = listOf(
            null,
            WirelessStep.BLUETOOTH_HANDSHAKE,
            WirelessStep.WAITING_AUTH,
            WirelessStep.CONFIRM_ON_PHONE,
            WirelessStep.AUTH_PAIRING,
            WirelessStep.AUTH_TRUSTED,
        )
        for (step in stage0) {
            val state = WirelessUiState(phase = WirelessPhase.CONNECTING, step = step, active = true)
            assertEquals(0, wirelessBridgeStageIndex(state), "step=$step 应落在①蓝牙握手·认证")
            val spec = wirelessBridgeSpec(state)
            assertEquals(BridgeScene.CONNECTING, spec.scene)
            assertEquals(0, spec.activeStageIndex)
        }

        val stage1 = listOf(
            WirelessStep.NEGOTIATING_WIFI,
            WirelessStep.SENDING_NETWORK,
            WirelessStep.WAITING_PHONE_JOIN,
            WirelessStep.WIFI_HANDSHAKE,
            WirelessStep.DEVICE_SESSION,
        )
        for (step in stage1) {
            val state = WirelessUiState(phase = WirelessPhase.CONNECTING, step = step, active = true)
            assertEquals(1, wirelessBridgeStageIndex(state), "step=$step 应落在②组建网络")
        }

        val stage2 = listOf(
            WirelessStep.WAITING_PROJECTION,
            WirelessStep.NEGOTIATING_PROJECTION,
        )
        for (step in stage2) {
            val state = WirelessUiState(phase = WirelessPhase.CONNECTING, step = step, active = true)
            assertEquals(2, wirelessBridgeStageIndex(state), "step=$step 应落在③投屏协商")
        }

        val stage3 = WirelessUiState(
            phase = WirelessPhase.CONNECTING,
            step = WirelessStep.WAITING_FIRST_FRAME,
            active = true,
        )
        assertEquals(3, wirelessBridgeStageIndex(stage3))
        assertEquals(BridgeStageStatus.ACTIVE, wirelessBridgeSpec(stage3).stageStatuses[3])
    }

    @Test
    fun wirelessFourCorePhasesMapToExpectedBridgeScenes() {
        assertEquals(BridgeScene.IDLE, wirelessBridgeSpec(WirelessUiState()).scene)
        assertEquals(BridgeScene.PREPARING, wirelessBridgeSpec(WirelessUiState(phase = WirelessPhase.PREPARING)).scene)
        assertEquals(
            BridgeScene.WAITING_FOR_SCAN,
            wirelessBridgeSpec(WirelessUiState(phase = WirelessPhase.WAITING_FOR_SCAN, qrCode = "demo")).scene,
        )
        val projecting = wirelessBridgeSpec(WirelessUiState(phase = WirelessPhase.PROJECTING, active = true))
        assertEquals(BridgeScene.PROJECTING, projecting.scene)
        assertTrue(projecting.flowActive)
        assertTrue(projecting.stageStatuses.all { it == BridgeStageStatus.DONE })

        val stopping = wirelessBridgeSpec(WirelessUiState(phase = WirelessPhase.STOPPING))
        assertEquals(BridgeScene.STOPPING, stopping.scene)
        assertFalse(stopping.flowActive)
    }

    @Test
    fun wiredPhasesMapCleanlyToReservedBridgeScenes() {
        assertEquals(BridgeScene.WAIT_PLUG, wiredBridgeSpec(ConnectionUiState(phase = Phase.WAITING_FOR_PHONE)).scene)
        assertEquals(BridgeScene.USB_PERMISSION, wiredBridgeSpec(ConnectionUiState(phase = Phase.WAITING_USB_PERMISSION)).scene)
        assertEquals(BridgeScene.CONFIRM_ON_PHONE, wiredBridgeSpec(ConnectionUiState(phase = Phase.CONFIRM_ON_PHONE)).scene)
        assertEquals(BridgeScene.PAIRING, wiredBridgeSpec(ConnectionUiState(phase = Phase.PAIRING, pinCode = "123456")).scene)
        assertEquals(BridgeScene.WIRED_PROJECTING, wiredBridgeSpec(ConnectionUiState(phase = Phase.PROJECTING)).scene)
        assertEquals(BridgeScene.WARN_USB_DEBUG, wiredBridgeSpec(ConnectionUiState(phase = Phase.USB_DEBUGGING_ON)).scene)
        assertEquals(BridgeScene.WARN_REPLUG, wiredBridgeSpec(ConnectionUiState(phase = Phase.REPLUG_REQUIRED)).scene)
        assertEquals(
            BridgeScene.WARN_REPLUG,
            wiredBridgeSpec(ConnectionUiState(phase = Phase.CONFIRM_ON_PHONE, step = Step.PHONE_SWITCH_SLOW)).scene,
        )
        assertEquals(1, wiredBridgeStageIndex(ConnectionUiState(phase = Phase.CONNECTING, step = Step.OPENING_NETWORK)))
        assertEquals(2, wiredBridgeStageIndex(ConnectionUiState(phase = Phase.CONNECTING, step = Step.NEGOTIATING)))
    }
}
