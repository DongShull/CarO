package org.caro.receiver.contract.host

/**
 * 通用宿主 UI 状态模型（纯 JVM）：承载首页/无线页/设置页需要的连接阶段、设备信息、
 * 无线阶段与提示文本；不包含任何具体协议的状态机类型或报文语义。
 */
enum class HostWiredPhase {
    IDLE,
    PREPARING,
    WAITING_FOR_DEVICE,
    DEBUGGING_ON,
    WAITING_PERMISSION,
    CONFIRM_ON_DEVICE,
    CONNECTING,
    PAIRING,
    PROJECTING,
    STOPPING,
    REPLUG_REQUIRED,
}

enum class HostWirelessPhase {
    IDLE,
    PREPARING,
    WAITING_FOR_SCAN,
    CONNECTING,
    PROJECTING,
    STOPPING,
}

enum class HostWirelessStep {
    UNKNOWN,
    HANDSHAKE,
    WAITING_AUTH,
    CONFIRM_ON_DEVICE,
    AUTH_PAIRING,
    AUTH_TRUSTED,
    NEGOTIATING_NETWORK,
    SENDING_NETWORK,
    WAITING_DEVICE_JOIN,
    NETWORK_HANDSHAKE,
    DEVICE_SESSION,
    WAITING_PROJECTION,
    NEGOTIATING_PROJECTION,
}

/** 通用设备展示信息（只放脱敏后的展示字段，不放原始标识）。 */
data class HostDeviceInfo(
    val name: String? = null,
    val model: String? = null,
    val addressLabel: String? = null,
    val connected: Boolean = false,
)

/** 首页/无线页/设置页共用的通用状态快照。 */
data class HostUiState(
    val connection: HostConnectionState = HostConnectionState(),
    val wiredPhase: HostWiredPhase = HostWiredPhase.IDLE,
    val wirelessPhase: HostWirelessPhase = HostWirelessPhase.IDLE,
    val wirelessStep: HostWirelessStep = HostWirelessStep.UNKNOWN,
    val attempt: Int = 0,
    val desktopMode: HostDesktopMode? = null,
    val device: HostDeviceInfo = HostDeviceInfo(),
    val pinCode: String? = null,
    val notice: String? = null,
    val projecting: Boolean = false,
    val canStart: Boolean = true,
    val canStop: Boolean = false,
) {
    val active: Boolean
        get() = wiredPhase != HostWiredPhase.IDLE || wirelessPhase != HostWirelessPhase.IDLE
}

/** UI 状态订阅与动作回调（底座界面只依赖本接口）。 */
interface HostUiStateSource {
    fun current(): HostUiState
    fun subscribe(listener: (HostUiState) -> Unit): () -> Unit
    fun start()
    fun stop()
}
