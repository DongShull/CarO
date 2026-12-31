package org.caro.receiver.contract.host

/** 通用投屏画面参数（只含中性尺寸/帧率/触摸能力）。 */
data class HostVideoInfo(
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val touchInput: Boolean = false,
)

/** 通用连接提示（不含具体协议原因对象，只保留可前端展示的类别与文字）。 */
sealed class HostConnectionNotice {
    object IdentityMissing : HostConnectionNotice()
    data class IdentityInvalid(val reason: String) : HostConnectionNotice()
    object ConsentRequired : HostConnectionNotice()
    data class ConsentUnavailable(val reason: String) : HostConnectionNotice()
    data class TrustStoreCorrupt(val reason: String) : HostConnectionNotice()
    data class TrustStoreUnavailable(val reason: String) : HostConnectionNotice()
    data class StartFailed(val reason: String) : HostConnectionNotice()
    data class Ended(val cause: HostEndCause) : HostConnectionNotice()
}

/** 通用连接结束原因。 */
sealed class HostEndCause {
    object UserStop : HostEndCause() {
        override fun toString() = "已停止"
    }
    data class TransportFailed(val category: String, val detail: String?) : HostEndCause()
    data class SessionFailed(val category: String, val detail: String? = null) : HostEndCause()
    data class Failure(val message: String) : HostEndCause()
}

/** 通用有线连接状态（界面使用；由协议宿主适配器从私有状态翻译）。 */
data class HostConnectionUiState(
    val phase: HostWiredPhase = HostWiredPhase.IDLE,
    val step: String? = null,
    val pinCode: String? = null,
    val phoneConnected: Boolean = false,
    val video: HostVideoInfo? = null,
    val firstFrame: Boolean = false,
    val inputReady: Boolean = false,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val decoderProblem: String? = null,
    val notice: HostConnectionNotice? = null,
    val attempt: Int = 0,
    val active: Boolean = false,
) {
    override fun toString(): String =
        "HostConnectionUiState(phase=$phase, step=$step, attempt=$attempt, active=$active, " +
            "firstFrame=$firstFrame, inputReady=$inputReady, notice=$notice, 连接码=${if (pinCode != null) "有" else "无"})"
}

/** 通用无线连接提示。 */
sealed class HostWirelessNotice {
    object IdentityMissing : HostWirelessNotice()
    data class IdentityInvalid(val reason: String) : HostWirelessNotice()
    object BluetoothAddressMissing : HostWirelessNotice()
    object BluetoothUnsupported : HostWirelessNotice()
    object BluetoothOff : HostWirelessNotice()
    object HotspotUnsupported : HostWirelessNotice()
    data class PermissionsDenied(
        val missing: List<String>,
        val permanently: Boolean,
        val approximateOnly: Boolean = false,
    ) : HostWirelessNotice()
    object WiredActive : HostWirelessNotice()
    object WiredOnly : HostWirelessNotice()
    data class TrustStoreCorrupt(val reason: String) : HostWirelessNotice()
    data class TrustStoreUnavailable(val reason: String) : HostWirelessNotice()
    data class StartFailed(val reason: String) : HostWirelessNotice()
    data class Ended(val cause: HostEndCause, val direct: Boolean = false) : HostWirelessNotice()
}

/** 通用无线连接状态（界面使用）。 */
data class HostWirelessUiState(
    val phase: HostWirelessPhase = HostWirelessPhase.IDLE,
    val step: HostWirelessStep? = null,
    val qrCode: String? = null,
    val pinCode: String? = null,
    val projection: HostConnectionUiState = HostConnectionUiState(),
    val notice: HostWirelessNotice? = null,
    val attempt: Int = 0,
    val active: Boolean = false,
    val addressMismatch: Boolean = false,
    val autoReconnect: Boolean = false,
    val beaconLabel: String? = null,
    val autoHoldLabel: String? = null,
    val phoneConnected: Boolean = false,
    val direct: Boolean = false,
) {
    val inputReady: Boolean get() = projection.inputReady
    val waitingForReconnect: Boolean get() = active && autoReconnect && !phoneConnected
    override fun toString(): String =
        "HostWirelessUiState(phase=$phase, step=$step, attempt=$attempt, active=$active, notice=$notice, " +
            "二维码=${if (qrCode != null) "有" else "无"}, 连接码=${if (pinCode != null) "有" else "无"}, 自动回连=$autoReconnect, 直连=$direct)"
}
