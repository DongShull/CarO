package io.github.gcbond.openhc.wireless

import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.SessionEndReason

/** 无线连接页显示的阶段。 */
enum class WirelessPhase {
    IDLE,
    PREPARING,
    WAITING_FOR_SCAN,
    CONNECTING,
    PROJECTING,
    STOPPING,
}

/** [WirelessPhase.CONNECTING] 里更细的一步。 */
enum class WirelessStep {
    BLUETOOTH_HANDSHAKE,
    WAITING_AUTH,
    CONFIRM_ON_PHONE,
    AUTH_PAIRING,
    AUTH_TRUSTED,
    NEGOTIATING_WIFI,
    SENDING_NETWORK,
    WAITING_PHONE_JOIN,
    WIFI_HANDSHAKE,
    DEVICE_SESSION,
    WAITING_PROJECTION,
    NEGOTIATING_PROJECTION,
}

/** 无线连接失败步骤标识（与 `:core:session.WirelessStep` 一一对应）。 */
enum class WirelessFailStep {
    BLUETOOTH,
    AUTH,
    NEGOTIATION,
    WIFI_NETWORK,
    PHONE_JOIN,
}

/** 协议无关的无线会话结束原因快照。 */
sealed class WirelessSessionEndReason {
    object LocalStop : WirelessSessionEndReason() {
        override fun toString() = "LocalStop"
    }

    data class Wired(val reason: SessionEndReason) : WirelessSessionEndReason()

    object AuthConnectionClosed : WirelessSessionEndReason() {
        override fun toString() = "AuthConnectionClosed"
    }

    object AuthNotTrusted : WirelessSessionEndReason() {
        override fun toString() = "AuthNotTrusted"
    }

    data class AuthFailed(val detail: String) : WirelessSessionEndReason()

    data class Failed(val step: WirelessFailStep, val detail: String) : WirelessSessionEndReason()

    data class ReconnectFailed(val needsPairing: Boolean, val detail: String) : WirelessSessionEndReason()

    data class InternalError(val message: String) : WirelessSessionEndReason()
}

/** 一次无线连接为什么结束。 */
sealed class WirelessEndCause {
    object UserStop : WirelessEndCause() {
        override fun toString() = "已停止"
    }

    data class Session(val reason: WirelessSessionEndReason) : WirelessEndCause() {
        override fun toString() = "Session($reason)"
    }

    data class Failure(val message: String) : WirelessEndCause()
}

/** 无线连接页要提示给用户的问题或上次结束的原因。 */
sealed class WirelessNotice {
    object IdentityMissing : WirelessNotice() {
        override fun toString() = "IdentityMissing"
    }

    data class IdentityInvalid(val reason: String) : WirelessNotice()

    object BluetoothAddressMissing : WirelessNotice() {
        override fun toString() = "BluetoothAddressMissing"
    }

    object BluetoothUnsupported : WirelessNotice() {
        override fun toString() = "BluetoothUnsupported"
    }

    object BluetoothOff : WirelessNotice() {
        override fun toString() = "BluetoothOff"
    }

    object HotspotUnsupported : WirelessNotice() {
        override fun toString() = "HotspotUnsupported"
    }

    data class PermissionsDenied(
        val missing: List<String>,
        val permanently: Boolean,
        val approximateOnly: Boolean = false,
    ) : WirelessNotice()

    object WiredActive : WirelessNotice() {
        override fun toString() = "WiredActive"
    }

    object WiredOnly : WirelessNotice() {
        override fun toString() = "WiredOnly"
    }

    data class TrustStoreCorrupt(val reason: String) : WirelessNotice()

    data class TrustStoreUnavailable(val reason: String) : WirelessNotice()

    data class StartFailed(val reason: String) : WirelessNotice()

    data class Ended(val cause: WirelessEndCause, val direct: Boolean = false) : WirelessNotice()
}

/** 自动回连当前未处于等待态的原因。 */
enum class AutoHold {
    READY,
    WIRED_ONLY,
    DISABLED,
    PAUSED_BY_USER,
    WIRED_ACTIVE,
    HOTSPOT_UNSUPPORTED,
    IDENTITY_MISSING,
    NO_PAIRED_PHONE,
    NO_KNOWN_PHONE,
    BLUETOOTH_OFF,
    PERMISSIONS_MISSING,
    ADVERTISING_UNSUPPORTED,
    BLUETOOTH_ADDRESS_MISSING,
    OVERLAY_MISSING,
    UI_NOT_SHOWN,
    FOREGROUND_UNAVAILABLE,
    START_FAILED,
}

/** 这次连接里 BLE 广播的运行状态。 */
sealed class BeaconStatus {
    object Starting : BeaconStatus() {
        override fun toString() = "Starting"
    }

    data class Advertising(val publishes: Int) : BeaconStatus()

    data class Retrying(val reason: String, val retryInMillis: Long) : BeaconStatus()

    data class Failed(val reason: String) : BeaconStatus()

    object Stopped : BeaconStatus() {
        override fun toString() = "Stopped"
    }
}

/** 无线连接页看的状态（与具体 HiCar 协议引擎彻底解耦）。 */
data class WirelessUiState(
    val phase: WirelessPhase = WirelessPhase.IDLE,
    val step: WirelessStep? = null,
    val qrCode: String? = null,
    val pinCode: String? = null,
    val projection: ConnectionUiState = ConnectionUiState(),
    val notice: WirelessNotice? = null,
    val attempt: Int = 0,
    val active: Boolean = false,
    val addressMismatch: Boolean = false,
    val autoReconnect: Boolean = false,
    val beacon: BeaconStatus? = null,
    val autoHold: AutoHold? = null,
    val phoneConnected: Boolean = false,
    val direct: Boolean = false,
) {
    val inputReady: Boolean get() = projection.inputReady

    val waitingForReconnect: Boolean
        get() = active && autoReconnect && !phoneConnected

    override fun toString(): String =
        "WirelessUiState(phase=$phase, step=$step, attempt=$attempt, active=$active, notice=$notice, " +
            "二维码=${if (qrCode != null) "有" else "无"}, 连接码=${if (pinCode != null) "有" else "无"}, 投屏=${projection.phase}, " +
            "自动回连=$autoReconnect, 直连=$direct, 广播=$beacon, 不等的原因=$autoHold)"
}
