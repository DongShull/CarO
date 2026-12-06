package io.github.dongshull.caro.projection

import io.github.dongshull.caro.multidevice.MultiDeviceLogic
import io.github.dongshull.caro.settings.AppSettings
import kotlin.test.Test
import kotlin.test.assertEquals

class ProtocolSwitchPolicyTest {

    @Test
    fun protectsActiveProjectionAndAllowsImmediateSwitchWhenWaiting() {
        assertEquals(
            ProtocolSwitchPolicy.SwitchAction.NO_OP,
            ProtocolSwitchPolicy.decideSwitch("hicar", "hicar", outgoingProjecting = false, outgoingWaitingOrConnecting = false),
        )
        assertEquals(
            ProtocolSwitchPolicy.SwitchAction.IMMEDIATE_SWITCH,
            ProtocolSwitchPolicy.decideSwitch("hicar", "carplay", outgoingProjecting = false, outgoingWaitingOrConnecting = true),
        )
        assertEquals(
            ProtocolSwitchPolicy.SwitchAction.CONFIRM_ACTIVE_SESSION,
            ProtocolSwitchPolicy.decideSwitch("hicar", "carplay", outgoingProjecting = true, outgoingWaitingOrConnecting = false),
        )
    }

    @Test
    fun autoModeRoutesIphoneToCarPlayAndHuaweiToHiCarWhileManualOverrides() {
        val both = setOf(MultiDeviceLogic.PROTOCOL_HICAR, MultiDeviceLogic.PROTOCOL_CARPLAY)
        val hiCarOnly = setOf(MultiDeviceLogic.PROTOCOL_HICAR)

        // 自动模式：iPhone（按名称或 iAP2 UUID）进 CarPlay，华为进 HiCar
        assertEquals(
            MultiDeviceLogic.PROTOCOL_CARPLAY,
            ProtocolSwitchPolicy.resolveBluetoothProtocol(
                protocolMode = AppSettings.PROTOCOL_MODE_AUTO,
                deviceName = "小明's iPhone",
                hasIap2Uuid = false,
                isKnownHiCarPhone = false,
                availableProtocols = both,
            ),
        )
        assertEquals(
            MultiDeviceLogic.PROTOCOL_CARPLAY,
            ProtocolSwitchPolicy.resolveBluetoothProtocol(
                protocolMode = AppSettings.PROTOCOL_MODE_AUTO,
                deviceName = "MyPhone",
                hasIap2Uuid = true,
                isKnownHiCarPhone = false,
                availableProtocols = both,
            ),
        )
        assertEquals(
            MultiDeviceLogic.PROTOCOL_HICAR,
            ProtocolSwitchPolicy.resolveBluetoothProtocol(
                protocolMode = AppSettings.PROTOCOL_MODE_AUTO,
                deviceName = "HUAWEI Mate 60 Pro",
                hasIap2Uuid = false,
                isKnownHiCarPhone = false,
                availableProtocols = both,
            ),
        )
        // CarPlay 被裁剪/关闭时自动安全回退 HiCar
        assertEquals(
            MultiDeviceLogic.PROTOCOL_HICAR,
            ProtocolSwitchPolicy.resolveBluetoothProtocol(
                protocolMode = AppSettings.PROTOCOL_MODE_AUTO,
                deviceName = "iPhone 16",
                hasIap2Uuid = true,
                isKnownHiCarPhone = false,
                availableProtocols = hiCarOnly,
            ),
        )
        // 手动指定模式覆盖自动判定
        assertEquals(
            MultiDeviceLogic.PROTOCOL_HICAR,
            ProtocolSwitchPolicy.resolveBluetoothProtocol(
                protocolMode = AppSettings.DEFAULT_PROTOCOL_HICAR,
                deviceName = "iPhone 16",
                hasIap2Uuid = true,
                isKnownHiCarPhone = false,
                availableProtocols = both,
            ),
        )
        assertEquals(
            MultiDeviceLogic.PROTOCOL_CARPLAY,
            ProtocolSwitchPolicy.resolveBluetoothProtocol(
                protocolMode = AppSettings.PROTOCOL_MODE_CARPLAY,
                deviceName = "HUAWEI Mate 60",
                hasIap2Uuid = false,
                isKnownHiCarPhone = true,
                availableProtocols = both,
            ),
        )
    }
}
