package io.github.dongshull.caro.ui

import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.connection.Step
import io.github.dongshull.caro.projection.api.ProjectionPhase
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessRecoveryStatus
import io.github.dongshull.caro.wireless.WirelessStep
import io.github.dongshull.caro.wireless.WirelessUiState
import kotlin.test.Test
import kotlin.test.assertEquals

/** 首页连接卡 0.3.40 八态：状态机 → 三步进度 / 顶栏徽章的纯逻辑映射单测。 */
class HomeLinkMappingTest {

    @Test
    fun wirelessConnectingStepsMapAcrossThreeStages() {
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
            assertEquals(0, wirelessStepIndex(state), "step=$step 应落在①握手认证")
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
            assertEquals(1, wirelessStepIndex(state), "step=$step 应落在②建立通道")
        }

        val stage2 = listOf(
            WirelessStep.WAITING_PROJECTION,
            WirelessStep.NEGOTIATING_PROJECTION,
            WirelessStep.WAITING_FIRST_FRAME,
        )
        for (step in stage2) {
            val state = WirelessUiState(phase = WirelessPhase.CONNECTING, step = step, active = true)
            assertEquals(2, wirelessStepIndex(state), "step=$step 应落在③准备投屏")
        }

        assertEquals(0, wirelessStepIndex(WirelessUiState(phase = WirelessPhase.PREPARING)))
        assertEquals(-1, wirelessStepIndex(WirelessUiState(phase = WirelessPhase.PROJECTING)))
        assertEquals(-1, wirelessStepIndex(WirelessUiState(phase = WirelessPhase.STOPPING)))
    }

    @Test
    fun wiredPhasesMapToThreeStagesAndHideInTerminalStates() {
        assertEquals(0, wiredStepIndex(ConnectionUiState(phase = Phase.PREPARING)))
        assertEquals(0, wiredStepIndex(ConnectionUiState(phase = Phase.WAITING_USB_PERMISSION)))
        assertEquals(0, wiredStepIndex(ConnectionUiState(phase = Phase.CONFIRM_ON_PHONE)))
        assertEquals(0, wiredStepIndex(ConnectionUiState(phase = Phase.PAIRING, pinCode = "123456")))
        assertEquals(1, wiredStepIndex(ConnectionUiState(phase = Phase.CONNECTING, step = Step.OPENING_NETWORK)))
        assertEquals(1, wiredStepIndex(ConnectionUiState(phase = Phase.CONNECTING, step = Step.HANDSHAKE)))
        assertEquals(2, wiredStepIndex(ConnectionUiState(phase = Phase.CONNECTING, step = Step.NEGOTIATING)))
        assertEquals(-1, wiredStepIndex(ConnectionUiState(phase = Phase.WAITING_FOR_PHONE)))
        assertEquals(-1, wiredStepIndex(ConnectionUiState(phase = Phase.PROJECTING)))
        assertEquals(-1, wiredStepIndex(ConnectionUiState(phase = Phase.STOPPING)))
        assertEquals(-1, wiredStepIndex(ConnectionUiState(phase = Phase.USB_DEBUGGING_ON)))
    }

    @Test
    fun topStatusBadgeTonesRemainUnchangedAcrossStates() {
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
    fun extensionThreeStageProgressMatchesSharedCard() {
        assertEquals(0, extensionStepIndex(ProjectionPhase.PREPARING))
        assertEquals(0, extensionStepIndex(ProjectionPhase.WAITING))
        assertEquals(0, extensionStepIndex(ProjectionPhase.PAIRING))
        assertEquals(1, extensionStepIndex(ProjectionPhase.CONNECTING))
        assertEquals(-1, extensionStepIndex(ProjectionPhase.PROJECTING))
        assertEquals(-1, extensionStepIndex(ProjectionPhase.STOPPING))
        assertEquals(-1, extensionStepIndex(ProjectionPhase.IDLE))
    }
}
