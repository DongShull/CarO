package org.caro.receiver.hostadapter

import org.caro.receiver.connection.ConnectionUiState
import org.caro.receiver.connection.Phase
import org.caro.receiver.contract.host.HostConnectionNotice
import org.caro.receiver.contract.host.HostConnectionUiState
import org.caro.receiver.contract.host.HostVideoInfo
import org.caro.receiver.contract.host.HostWiredPhase
import org.caro.receiver.contract.host.HostWirelessNotice
import org.caro.receiver.contract.host.HostWirelessPhase
import org.caro.receiver.contract.host.HostWirelessStep
import org.caro.receiver.contract.host.HostWirelessUiState
import org.caro.receiver.wireless.WirelessPhase
import org.caro.receiver.wireless.WirelessUiState

/**
 * 批4a 过渡翻译：把既有 HiCar 连接/无线 UI 状态映射为通用契约模型。
 * 目前只翻译通用展示字段，后续批4/批5 逐字段补齐并在 HiCar 手指内继续持有原始状态机。
 */
internal fun ConnectionUiState.toHostConnectionUiState(): HostConnectionUiState = HostConnectionUiState(
    phase = when (phase) {
        Phase.IDLE -> HostWiredPhase.IDLE
        Phase.PREPARING -> HostWiredPhase.PREPARING
        Phase.WAITING_FOR_PHONE -> HostWiredPhase.WAITING_FOR_DEVICE
        Phase.USB_DEBUGGING_ON -> HostWiredPhase.DEBUGGING_ON
        Phase.WAITING_USB_PERMISSION -> HostWiredPhase.WAITING_PERMISSION
        Phase.CONFIRM_ON_PHONE -> HostWiredPhase.CONFIRM_ON_DEVICE
        Phase.CONNECTING -> HostWiredPhase.CONNECTING
        Phase.PAIRING -> HostWiredPhase.PAIRING
        Phase.PROJECTING -> HostWiredPhase.PROJECTING
        Phase.STOPPING -> HostWiredPhase.STOPPING
        Phase.REPLUG_REQUIRED -> HostWiredPhase.REPLUG_REQUIRED
    },
    step = step?.name,
    pinCode = pinCode,
    phoneConnected = phoneConnected,
    video = video?.let { HostVideoInfo(it.width, it.height, it.fps, it.touchInput) },
    firstFrame = firstFrame,
    inputReady = inputReady,
    videoWidth = videoWidth,
    videoHeight = videoHeight,
    decoderProblem = decoderProblem,
    notice = notice?.let { HostConnectionNotice.StartFailed(it.toString()) },
    attempt = attempt,
    active = active,
)

internal fun WirelessUiState.toHostWirelessUiState(): HostWirelessUiState = HostWirelessUiState(
    phase = when (phase) {
        WirelessPhase.IDLE -> HostWirelessPhase.IDLE
        WirelessPhase.PREPARING -> HostWirelessPhase.PREPARING
        WirelessPhase.WAITING_FOR_SCAN -> HostWirelessPhase.WAITING_FOR_SCAN
        WirelessPhase.CONNECTING -> HostWirelessPhase.CONNECTING
        WirelessPhase.PROJECTING -> HostWirelessPhase.PROJECTING
        WirelessPhase.STOPPING -> HostWirelessPhase.STOPPING
    },
    step = step?.name?.let { name ->
        runCatching { HostWirelessStep.valueOf(name) }.getOrNull()
    },
    qrCode = qrCode,
    pinCode = pinCode,
    projection = projection.toHostConnectionUiState(),
    notice = notice?.let { HostWirelessNotice.StartFailed(it.toString()) },
    attempt = attempt,
    active = active,
    addressMismatch = addressMismatch,
    autoReconnect = autoReconnect,
    phoneConnected = phoneConnected,
    direct = direct,
)
