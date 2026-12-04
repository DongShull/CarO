package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.core.auth.AuthMode
import io.github.gcbond.openhc.core.session.EndReason
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.platform.usb.WiredEndReason

// 连接状态归并（纯逻辑，留在 hicar 独立补丁包中；界面共享的数据模型位于 :core:host-api/ConnectionUiModels.kt）。

sealed class WiredProgress {
    object WaitingForPhone : WiredProgress()
    object UsbDebuggingOn : WiredProgress()
    data class WaitingForUsbPermission(val forNetwork: Boolean) : WiredProgress()
    object SendingCarInfo : WiredProgress()
    data class WaitingForPhoneSwitch(val slow: Boolean) : WiredProgress()
    object OpeningNetwork : WiredProgress()
    object NetworkReady : WiredProgress()
    data class Ended(val reason: WiredEndReason, val replugRequired: Boolean, val detail: String?) : WiredProgress()
}

sealed class ConnectionSignal {
    data class AttemptStarted(val attempt: Int) : ConnectionSignal()
    data class Blocked(val notice: Notice) : ConnectionSignal()
    data class ReplugWaiting(val unplugged: Boolean) : ConnectionSignal()
    object StopRequested : ConnectionSignal()
    data class Wired(val progress: WiredProgress) : ConnectionSignal()
    class Session(val event: SessionEvent) : ConnectionSignal()
    data class VideoSize(val width: Int, val height: Int) : ConnectionSignal()
    data class DecoderProblem(val detail: String) : ConnectionSignal()
    data class AttemptFinished(
        val cause: EndCause,
        val replugRequired: Boolean,
        val keepConnecting: Boolean,
    ) : ConnectionSignal()
}

/** 状态归并：纯函数。 */
object ConnectionReducer {

    private val ATTEMPT_PHASES = setOf(
        Phase.PREPARING, Phase.WAITING_FOR_PHONE, Phase.USB_DEBUGGING_ON, Phase.WAITING_USB_PERMISSION,
        Phase.CONFIRM_ON_PHONE, Phase.CONNECTING, Phase.PAIRING, Phase.PROJECTING, Phase.STOPPING,
    )

    fun reduce(state: ConnectionUiState, signal: ConnectionSignal): ConnectionUiState = when (signal) {
        is ConnectionSignal.AttemptStarted ->
            ConnectionUiState(phase = Phase.PREPARING, attempt = signal.attempt, active = true)

        is ConnectionSignal.Blocked ->
            ConnectionUiState(phase = Phase.IDLE, notice = signal.notice, attempt = state.attempt, active = false)

        is ConnectionSignal.ReplugWaiting -> ConnectionUiState(
            phase = Phase.REPLUG_REQUIRED,
            step = if (signal.unplugged) Step.REPLUG_WAIT else Step.REPLUG_UNPLUG,
            notice = state.notice,
            attempt = state.attempt,
            active = true,
        )

        ConnectionSignal.StopRequested -> when (state.phase) {
            Phase.IDLE -> state
            Phase.REPLUG_REQUIRED -> ConnectionUiState(phase = Phase.IDLE, attempt = state.attempt, active = false)
            else -> state.copy(phase = Phase.STOPPING, step = null, pinCode = null, inputReady = false)
        }

        is ConnectionSignal.Wired -> onWired(state, signal.progress)

        is ConnectionSignal.Session -> onSession(state, signal.event)

        is ConnectionSignal.VideoSize ->
            if (state.phase in ATTEMPT_PHASES) state.copy(videoWidth = signal.width, videoHeight = signal.height) else state

        is ConnectionSignal.DecoderProblem ->
            if (state.phase in ATTEMPT_PHASES) state.copy(decoderProblem = signal.detail) else state

        is ConnectionSignal.AttemptFinished -> onFinished(state, signal)
    }

    private fun onWired(state: ConnectionUiState, progress: WiredProgress): ConnectionUiState {
        if (state.phase !in ATTEMPT_PHASES || state.phase == Phase.STOPPING) return state
        if (progress is WiredProgress.Ended) return stopping(state)
        if (state.phoneConnected) return state
        return when (progress) {
            WiredProgress.WaitingForPhone -> state.copy(phase = Phase.WAITING_FOR_PHONE, step = null)
            WiredProgress.UsbDebuggingOn -> state.copy(phase = Phase.USB_DEBUGGING_ON, step = null)
            is WiredProgress.WaitingForUsbPermission -> state.copy(
                phase = Phase.WAITING_USB_PERMISSION,
                step = if (progress.forNetwork) Step.USB_PERMISSION_NETWORK else Step.USB_PERMISSION_PHONE,
            )
            WiredProgress.SendingCarInfo -> state.copy(phase = Phase.CONNECTING, step = Step.SENDING_CAR_INFO)
            is WiredProgress.WaitingForPhoneSwitch -> state.copy(
                phase = Phase.CONFIRM_ON_PHONE,
                step = if (progress.slow) Step.PHONE_SWITCH_SLOW else Step.PHONE_SWITCH,
            )
            WiredProgress.OpeningNetwork -> state.copy(phase = Phase.CONNECTING, step = Step.OPENING_NETWORK)
            WiredProgress.NetworkReady -> state.copy(phase = Phase.CONNECTING, step = Step.WAITING_PHONE_LINK)
            is WiredProgress.Ended -> stopping(state)
        }
    }

    private fun onSession(state: ConnectionUiState, event: SessionEvent): ConnectionUiState {
        if (state.phase !in ATTEMPT_PHASES || state.phase == Phase.STOPPING) return state
        return when (event) {
            is SessionEvent.ControlListening -> state
            is SessionEvent.PhoneConnected ->
                state.copy(phase = Phase.CONNECTING, step = Step.HANDSHAKE, phoneConnected = true)
            is SessionEvent.ControlHandshakeCompleted -> state.copy(phase = Phase.CONNECTING, step = Step.WAITING_AUTH)
            is SessionEvent.AuthStarted -> if (event.mode == AuthMode.PIN_PAIRING) {
                state.copy(phase = Phase.PAIRING, step = null)
            } else {
                state.copy(phase = Phase.CONNECTING, step = Step.AUTHENTICATING)
            }
            is SessionEvent.ShowPinCode -> state.copy(phase = Phase.PAIRING, step = null, pinCode = event.pinCode)
            is SessionEvent.Authenticated ->
                state.copy(phase = Phase.CONNECTING, step = Step.DEVICE_SESSION, pinCode = null)
            is SessionEvent.DeviceSessionReady -> state.copy(phase = Phase.CONNECTING, step = Step.WAITING_PROJECTION)
            is SessionEvent.ProjectionRequested -> state.copy(phase = Phase.CONNECTING, step = Step.NEGOTIATING)
            is SessionEvent.VideoNegotiated ->
                state.copy(phase = Phase.PROJECTING, step = null, pinCode = null, video = event.video.toVideoInfo())
            SessionEvent.PlayAccepted -> state.copy(inputReady = state.video?.touchInput == true)
            is SessionEvent.VideoStarted -> state.copy(
                phase = Phase.PROJECTING,
                step = null,
                firstFrame = true,
                video = event.video?.toVideoInfo() ?: state.video,
            )
            is SessionEvent.Diagnostic -> state
            SessionEvent.ProjectionPaused -> state
            is SessionEvent.Ended -> stopping(state)
        }
    }

    private fun stopping(state: ConnectionUiState) =
        state.copy(phase = Phase.STOPPING, step = null, pinCode = null, inputReady = false)

    private fun onFinished(state: ConnectionUiState, signal: ConnectionSignal.AttemptFinished): ConnectionUiState {
        val cause = signal.cause
        val userStopped = cause is EndCause.UserStop
        val next = if (!userStopped && signal.replugRequired && signal.keepConnecting) Phase.REPLUG_REQUIRED else Phase.IDLE
        val notice = when {
            userStopped -> null
            cause is EndCause.Wired && cause.reason == WiredEndReason.VPN_CONSENT_REQUIRED -> Notice.VpnConsentRequired
            else -> Notice.Ended(cause)
        }
        return ConnectionUiState(
            phase = next,
            step = if (next == Phase.REPLUG_REQUIRED) Step.REPLUG_UNPLUG else null,
            notice = notice,
            attempt = state.attempt,
            active = next == Phase.REPLUG_REQUIRED,
        )
    }
}

class EndCauseTracker {
    private var first: EndCause? = null

    @Synchronized
    fun onUserStop() {
        if (first == null) first = EndCause.UserStop
    }

    @Synchronized
    fun onSessionEnded(reason: EndReason) {
        if (first == null && reason !is EndReason.LocalStop) first = EndCause.Session(reason.toHostReason())
    }

    @Synchronized
    fun onWiredEnded(reason: WiredEndReason, detail: String?) {
        if (first == null && reason != WiredEndReason.STOPPED) first = EndCause.Wired(reason, detail)
    }

    @Synchronized
    fun onFailure(message: String) {
        if (first == null) first = EndCause.Failure(message)
    }

    @Synchronized
    fun result(): EndCause = first ?: EndCause.UserStop
}
