package io.github.dongshull.caro.projection

import io.github.dongshull.caro.multidevice.MultiDeviceLogic
import io.github.dongshull.caro.settings.AppSettings

/**
 * HiCar / CarPlay 协议平权与一键互切的纯决策逻辑（改进 9，纯 JVM 单测全覆盖）：
 * - 区分等待态即时切换与活跃投屏保护弹窗，防止误触直接切断正在进行的导航/投屏；
 * - 在「自动」模式下按手机特征（蓝牙 iAP2 UUID / 设备名称）自动路由 iPhone → CarPlay、华为/荣耀 → HiCar；
 * - 手动指定协议（HiCar / CarPlay）作为显式覆盖优先于自动识别。
 */
internal object ProtocolSwitchPolicy {
    enum class SwitchAction {
        /** 无需切换（目标已在当前选中且无需切模式）。 */
        NO_OP,
        /** 当前无活跃投屏（空闲或等待连接态），可直接停止旧协议等待并切换目标协议。 */
        IMMEDIATE_SWITCH,
        /** 当前正在投屏画面中，必须先弹确认框再断开切换。 */
        CONFIRM_ACTIVE_SESSION,
    }

    fun decideSwitch(
        currentProtocolId: String,
        targetProtocolId: String,
        outgoingProjecting: Boolean,
        outgoingWaitingOrConnecting: Boolean,
    ): SwitchAction {
        if (currentProtocolId == targetProtocolId) return SwitchAction.NO_OP
        if (outgoingProjecting) return SwitchAction.CONFIRM_ACTIVE_SESSION
        return SwitchAction.IMMEDIATE_SWITCH
    }

    /**
     * 蓝牙连上时决定应路由到哪条协议（`hicar` 或 `carplay`）：
     * - 手动指定模式优先覆盖自动识别；
     * - 「自动」模式（默认）：识别到 iPhone（iAP2 UUID 或苹果名称特征）且 CarPlay 可用时走 CarPlay，
     *   识别到华为/荣耀或已知 HiCar 手机时走 HiCar。
     */
    fun resolveBluetoothProtocol(
        protocolMode: String,
        deviceName: String?,
        hasIap2Uuid: Boolean,
        isKnownHiCarPhone: Boolean,
        availableProtocols: Set<String>,
        fallbackProtocolId: String = MultiDeviceLogic.PROTOCOL_HICAR,
    ): String {
        val carplayReady = MultiDeviceLogic.PROTOCOL_CARPLAY in availableProtocols
        when (protocolMode) {
            AppSettings.PROTOCOL_MODE_CARPLAY ->
                return if (carplayReady) MultiDeviceLogic.PROTOCOL_CARPLAY else MultiDeviceLogic.PROTOCOL_HICAR
            AppSettings.DEFAULT_PROTOCOL_HICAR ->
                return MultiDeviceLogic.PROTOCOL_HICAR
        }
        // 自动模式
        if (carplayReady && !isKnownHiCarPhone && (hasIap2Uuid || MultiDeviceLogic.isLikelyAppleDevice(deviceName))) {
            return MultiDeviceLogic.PROTOCOL_CARPLAY
        }
        if (isKnownHiCarPhone) {
            return MultiDeviceLogic.PROTOCOL_HICAR
        }
        return MultiDeviceLogic.guessProtocolId(
            deviceName = deviceName,
            availableProtocols = availableProtocols,
            fallbackProtocolId = fallbackProtocolId,
            hasIap2Uuid = hasIap2Uuid,
        )
    }
}
