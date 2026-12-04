package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.platform.usb.WiredEndReason
import io.github.gcbond.openhc.projection.api.ProjectionViewState

/** 首页显示的连接阶段。 */
enum class Phase {
    IDLE,
    PREPARING,
    WAITING_FOR_PHONE,
    USB_DEBUGGING_ON,
    WAITING_USB_PERMISSION,
    CONFIRM_ON_PHONE,
    CONNECTING,
    PAIRING,
    PROJECTING,
    STOPPING,
    REPLUG_REQUIRED,
}

/** 阶段里更细的一步，界面上作为一行说明。 */
enum class Step {
    USB_PERMISSION_PHONE,
    USB_PERMISSION_NETWORK,
    SENDING_CAR_INFO,
    PHONE_SWITCH,
    PHONE_SWITCH_SLOW,
    OPENING_NETWORK,
    WAITING_PHONE_LINK,
    HANDSHAKE,
    WAITING_AUTH,
    AUTHENTICATING,
    DEVICE_SESSION,
    WAITING_PROJECTION,
    NEGOTIATING,
    REPLUG_UNPLUG,
    REPLUG_WAIT,
}

/** 手机选定的投屏参数。 */
data class VideoInfo(val width: Int, val height: Int, val fps: Int, val touchInput: Boolean)

/** 协议无关的会话结束原因快照（零 `:core:session` / `:core:auth` / `:core:hisight` 依赖）。 */
sealed class SessionEndReason {
    object LocalStop : SessionEndReason() {
        override fun toString() = "LocalStop"
    }

    object ControlHandshakeTimeout : SessionEndReason() {
        override fun toString() = "ControlHandshakeTimeout"
    }

    object AuthConnectionClosed : SessionEndReason() {
        override fun toString() = "AuthConnectionClosed"
    }

    object AuthNotTrusted : SessionEndReason() {
        override fun toString() = "AuthNotTrusted"
    }

    data class AuthFailed(val detail: String) : SessionEndReason()

    object KeepAliveTimeout : SessionEndReason() {
        override fun toString() = "KeepAliveTimeout"
    }

    object ProjectionLocalShutdown : SessionEndReason() {
        override fun toString() = "ProjectionLocalShutdown"
    }

    object ProjectionPeerTeardown : SessionEndReason() {
        override fun toString() = "ProjectionPeerTeardown"
    }

    object ProjectionControlClosed : SessionEndReason() {
        override fun toString() = "ProjectionControlClosed"
    }

    object ProjectionVideoClosed : SessionEndReason() {
        override fun toString() = "ProjectionVideoClosed"
    }

    object ProjectionRemoteControlClosed : SessionEndReason() {
        override fun toString() = "ProjectionRemoteControlClosed"
    }

    data class Other(val message: String) : SessionEndReason() {
        override fun toString() = message
    }
}

/** 一次连接为什么结束。 */
sealed class EndCause {
    object UserStop : EndCause() {
        override fun toString() = "已停止"
    }

    data class Wired(val reason: WiredEndReason, val detail: String?) : EndCause()

    data class Session(val reason: SessionEndReason) : EndCause() {
        override fun toString() = "Session($reason)"
    }

    data class Failure(val message: String) : EndCause()
}

/** 首页要提示给用户的问题或上次结束的原因。 */
sealed class Notice {
    object IdentityMissing : Notice() {
        override fun toString() = "IdentityMissing"
    }

    data class IdentityInvalid(val reason: String) : Notice()

    object VpnConsentRequired : Notice() {
        override fun toString() = "VpnConsentRequired"
    }

    data class VpnUnavailable(val reason: String) : Notice()

    data class TrustStoreCorrupt(val reason: String) : Notice()

    data class TrustStoreUnavailable(val reason: String) : Notice()

    data class StartFailed(val reason: String) : Notice()

    data class Ended(val cause: EndCause) : Notice()
}

/** 界面看的连接状态（与具体 HiCar 协议引擎彻底解耦）。 */
data class ConnectionUiState(
    val phase: Phase = Phase.IDLE,
    val step: Step? = null,
    val pinCode: String? = null,
    val phoneConnected: Boolean = false,
    val video: VideoInfo? = null,
    val firstFrame: Boolean = false,
    val inputReady: Boolean = false,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val decoderProblem: String? = null,
    val notice: Notice? = null,
    val attempt: Int = 0,
    val active: Boolean = false,
) {
    fun toProjectionViewState(fullScreen: Boolean = true): ProjectionViewState = ProjectionViewState(
        videoWidth = videoWidth,
        videoHeight = videoHeight,
        firstFrame = firstFrame,
        decoderProblem = decoderProblem,
        fullScreen = fullScreen,
    )

    override fun toString(): String =
        "ConnectionUiState(phase=$phase, step=$step, attempt=$attempt, active=$active, video=$video, " +
            "firstFrame=$firstFrame, inputReady=$inputReady, notice=$notice, 连接码=${if (pinCode != null) "有" else "无"})"
}
