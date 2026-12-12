package io.github.dongshull.caro.ui

import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.connection.Step
import io.github.dongshull.caro.projection.ExtensionUiSnapshot
import io.github.dongshull.caro.projection.api.ProjectionBackendState
import io.github.dongshull.caro.projection.api.ProjectionModeOption
import io.github.dongshull.caro.projection.api.ProjectionPhase
import io.github.dongshull.caro.projection.api.ProjectionProtocol
import io.github.dongshull.caro.projection.api.ProjectionTransport
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessRecoveryStatus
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

    @Test
    fun wirelessRecoveringAndConfirmOnPhoneMapWithExpectedBridgeEffects() {
        val recovering = wirelessBridgeSpec(
            WirelessUiState(
                phase = WirelessPhase.IDLE,
                recoveryStatus = WirelessRecoveryStatus.RECOVERING,
            ),
        )
        assertEquals(BridgeScene.RECOVERING, recovering.scene)
        assertTrue(recovering.flowActive)
        assertTrue(recovering.flowSpeed > 1.5f)
        assertEquals(TowerLampMode.WARN_AMBER_BLINK, recovering.leftLamp)
        assertEquals(TowerLampMode.WARN_AMBER_BLINK, recovering.rightLamp)

        val confirmOnPhone = wirelessBridgeSpec(
            WirelessUiState(
                phase = WirelessPhase.CONNECTING,
                step = WirelessStep.CONFIRM_ON_PHONE,
                active = true,
            ),
        )
        assertEquals(BridgeScene.CONNECTING, confirmOnPhone.scene)
        assertEquals(0, confirmOnPhone.activeStageIndex)
        assertTrue(confirmOnPhone.phonePulseWarn, "无线主动回连等手机确认应点亮左岸手机呼吸圈")
    }

    @Test
    fun topStatusBadgeTonesAlignWithPrototypeAcrossAllFourteenStates() {
        assertEquals(BadgeTone.NEUTRAL, resolveTopStatusBadge(ConnectionUiState(), WirelessUiState(), wiredOnly = false).second)
        assertEquals(BadgeTone.ACCENT, resolveTopStatusBadge(ConnectionUiState(), WirelessUiState(phase = WirelessPhase.PREPARING), false).second)
        assertEquals(BadgeTone.WARN, resolveTopStatusBadge(ConnectionUiState(), WirelessUiState(phase = WirelessPhase.WAITING_FOR_SCAN), false).second)
        assertEquals(BadgeTone.ACCENT, resolveTopStatusBadge(ConnectionUiState(), WirelessUiState(phase = WirelessPhase.CONNECTING), false).second)
        assertEquals(BadgeTone.POSITIVE, resolveTopStatusBadge(ConnectionUiState(), WirelessUiState(phase = WirelessPhase.PROJECTING), false).second)
        assertEquals(BadgeTone.NEUTRAL, resolveTopStatusBadge(ConnectionUiState(), WirelessUiState(phase = WirelessPhase.STOPPING), false).second)
        assertEquals(
            BadgeTone.WARN,
            resolveTopStatusBadge(
                ConnectionUiState(),
                WirelessUiState(recoveryStatus = WirelessRecoveryStatus.RECOVERING),
                false,
            ).second,
        )
        assertEquals(BadgeTone.NEUTRAL, resolveTopStatusBadge(ConnectionUiState(phase = Phase.WAITING_FOR_PHONE), WirelessUiState(), false).second)
        assertEquals(BadgeTone.WARN, resolveTopStatusBadge(ConnectionUiState(phase = Phase.WAITING_USB_PERMISSION), WirelessUiState(), false).second)
        assertEquals(BadgeTone.WARN, resolveTopStatusBadge(ConnectionUiState(phase = Phase.CONFIRM_ON_PHONE), WirelessUiState(), false).second)
        assertEquals(BadgeTone.WARN, resolveTopStatusBadge(ConnectionUiState(phase = Phase.PAIRING), WirelessUiState(), false).second)
        assertEquals(BadgeTone.POSITIVE, resolveTopStatusBadge(ConnectionUiState(phase = Phase.PROJECTING), WirelessUiState(), false).second)
        assertEquals(BadgeTone.WARN, resolveTopStatusBadge(ConnectionUiState(phase = Phase.USB_DEBUGGING_ON), WirelessUiState(), false).second)
        assertEquals(BadgeTone.WARN, resolveTopStatusBadge(ConnectionUiState(phase = Phase.REPLUG_REQUIRED), WirelessUiState(), false).second)
    }

    @Test
    fun extensionProtocolStatesReuseBridgeScenesIsomorphically() {
        val protocol = ProjectionProtocol(
            id = "carplay",
            displayName = "Apple CarPlay",
            summary = "CarPlay 无线与有线投屏",
            transports = setOf(ProjectionTransport.WIRELESS, ProjectionTransport.WIRED),
        )
        val wirelessMode = ProjectionModeOption("wireless", "无线", transport = ProjectionTransport.WIRELESS)
        val wiredMode = ProjectionModeOption("wired", "有线", transport = ProjectionTransport.WIRED)
        fun snap(
            phase: ProjectionPhase = ProjectionPhase.IDLE,
            mode: ProjectionModeOption = wirelessMode,
            credentialsReady: Boolean = true,
            error: String? = null,
        ) = ExtensionUiSnapshot(
            protocol = protocol,
            enabled = true,
            credentialsReady = credentialsReady,
            credentialsSummary = null,
            selectedModeId = mode.id,
            state = ProjectionBackendState(protocolId = protocol.id, phase = phase, errorMessage = error),
            modes = listOf(wirelessMode, wiredMode),
        )

        assertEquals(BridgeScene.IDLE, extensionBridgeSpec(snap(ProjectionPhase.IDLE)).scene)
        assertEquals(BridgeScene.WAIT_PLUG, extensionBridgeSpec(snap(ProjectionPhase.IDLE, mode = wiredMode), applePlugged = false).scene)
        assertEquals(BridgeScene.IDLE, extensionBridgeSpec(snap(ProjectionPhase.IDLE, mode = wiredMode), applePlugged = true).scene)
        assertEquals(BridgeScene.WARN_REPLUG, extensionBridgeSpec(snap(credentialsReady = false)).scene)
        assertEquals(BridgeScene.PREPARING, extensionBridgeSpec(snap(ProjectionPhase.PREPARING)).scene)
        assertEquals(BridgeScene.WAITING_FOR_SCAN, extensionBridgeSpec(snap(ProjectionPhase.WAITING)).scene)
        assertEquals(BridgeScene.WAIT_PLUG, extensionBridgeSpec(snap(ProjectionPhase.WAITING, mode = wiredMode)).scene)
        assertEquals(BridgeScene.PAIRING, extensionBridgeSpec(snap(ProjectionPhase.PAIRING)).scene)
        assertEquals(BridgeScene.CONNECTING, extensionBridgeSpec(snap(ProjectionPhase.CONNECTING)).scene)
        assertEquals(BridgeScene.PROJECTING, extensionBridgeSpec(snap(ProjectionPhase.PROJECTING)).scene)
        assertEquals(BridgeScene.WIRED_PROJECTING, extensionBridgeSpec(snap(ProjectionPhase.PROJECTING, mode = wiredMode)).scene)
        assertEquals(BridgeScene.STOPPING, extensionBridgeSpec(snap(ProjectionPhase.STOPPING)).scene)
        assertEquals(BridgeScene.WARN_REPLUG, extensionBridgeSpec(snap(ProjectionPhase.CONNECTING, error = "链路异常")).scene)
    }
}
