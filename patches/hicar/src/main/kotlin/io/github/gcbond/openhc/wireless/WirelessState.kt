package io.github.gcbond.openhc.wireless

import io.github.gcbond.openhc.connection.ConnectionReducer
import io.github.gcbond.openhc.connection.ConnectionSignal
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.toHostReason
import io.github.gcbond.openhc.core.auth.AuthMode
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.WirelessEndReason
import io.github.gcbond.openhc.core.session.WirelessEvent

// 无线连接状态归并（纯逻辑，留在 hicar 独立补丁包中；界面共享的数据模型位于 :core:host-api/WirelessUiModels.kt）。

sealed class WirelessSignal {
    data class AttemptStarted(
        val attempt: Int,
        val addressMismatch: Boolean = false,
        val autoReconnect: Boolean = false,
        val direct: Boolean = false,
    ) : WirelessSignal()

    data class Blocked(val notice: WirelessNotice) : WirelessSignal()
    object StopRequested : WirelessSignal()
    class Wireless(val event: WirelessEvent) : WirelessSignal()
    class Session(val event: SessionEvent) : WirelessSignal()
    data class VideoSize(val width: Int, val height: Int) : WirelessSignal()
    data class DecoderProblem(val detail: String) : WirelessSignal()
    data class AttemptFinished(val cause: WirelessEndCause) : WirelessSignal()
    data class Beacon(val status: BeaconStatus) : WirelessSignal()
    data class AutoHoldChanged(val hold: AutoHold?) : WirelessSignal()
}

/** 状态归并：纯函数。 */
object WirelessReducer {

    private val ATTEMPT_PHASES = setOf(
        WirelessPhase.PREPARING, WirelessPhase.WAITING_FOR_SCAN, WirelessPhase.CONNECTING, WirelessPhase.PROJECTING,
        WirelessPhase.STOPPING,
    )

    fun reduce(state: WirelessUiState, signal: WirelessSignal): WirelessUiState = when (signal) {
        is WirelessSignal.AttemptStarted -> WirelessUiState(
            phase = WirelessPhase.PREPARING,
            attempt = signal.attempt,
            active = true,
            addressMismatch = signal.addressMismatch,
            projection = ConnectionReducer.reduce(ConnectionUiState(), ConnectionSignal.AttemptStarted(signal.attempt)),
            autoReconnect = signal.autoReconnect,
            direct = signal.direct,
            notice = if (signal.autoReconnect) state.notice else null,
        )

        is WirelessSignal.Blocked -> WirelessUiState(notice = signal.notice, attempt = state.attempt, autoHold = state.autoHold)

        WirelessSignal.StopRequested -> if (state.phase == WirelessPhase.IDLE) state else stopping(state)

        is WirelessSignal.Wireless -> onWireless(state, signal.event)

        is WirelessSignal.Session -> onSession(state, signal.event)

        is WirelessSignal.VideoSize -> if (state.phase in ATTEMPT_PHASES) {
            state.copy(projection = ConnectionReducer.reduce(state.projection, ConnectionSignal.VideoSize(signal.width, signal.height)))
        } else {
            state
        }

        is WirelessSignal.DecoderProblem -> if (state.phase in ATTEMPT_PHASES) {
            state.copy(projection = ConnectionReducer.reduce(state.projection, ConnectionSignal.DecoderProblem(signal.detail)))
        } else {
            state
        }

        is WirelessSignal.AttemptFinished -> WirelessUiState(
            notice = if (signal.cause is WirelessEndCause.UserStop) null else WirelessNotice.Ended(signal.cause, state.direct),
            attempt = state.attempt,
            autoHold = state.autoHold,
        )

        is WirelessSignal.Beacon -> if (state.phase in ATTEMPT_PHASES) state.copy(beacon = signal.status) else state

        is WirelessSignal.AutoHoldChanged -> state.copy(autoHold = signal.hold)
    }

    private fun live(state: WirelessUiState) = state.phase in ATTEMPT_PHASES && state.phase != WirelessPhase.STOPPING

    private fun onWireless(state: WirelessUiState, event: WirelessEvent): WirelessUiState {
        if (!live(state)) return state
        return when (event) {
            is WirelessEvent.PairingReady ->
                state.copy(phase = WirelessPhase.WAITING_FOR_SCAN, step = null, qrCode = event.qrCode, pinCode = event.pinCode)
            is WirelessEvent.PhoneBluetoothConnected ->
                connecting(state, WirelessStep.BLUETOOTH_HANDSHAKE).copy(qrCode = null, phoneConnected = true)
            is WirelessEvent.BluetoothHandshakeCompleted -> connecting(state, WirelessStep.WAITING_AUTH)
            is WirelessEvent.ReconnectAwaitingPhone -> connecting(state, WirelessStep.CONFIRM_ON_PHONE)
            is WirelessEvent.DataChannelNegotiated -> connecting(state, WirelessStep.SENDING_NETWORK)
            is WirelessEvent.WifiNetworkReady -> state
            is WirelessEvent.ConnectionInfoSent -> connecting(state, WirelessStep.WAITING_PHONE_JOIN)
            is WirelessEvent.Ended -> stopping(state)
        }
    }

    private fun onSession(state: WirelessUiState, event: SessionEvent): WirelessUiState {
        if (!live(state)) return state
        val projection = if (feedsProjection(event)) {
            ConnectionReducer.reduce(state.projection, ConnectionSignal.Session(event))
        } else {
            state.projection
        }
        val next = state.copy(projection = projection)
        return when (event) {
            is SessionEvent.AuthStarted -> connecting(
                next,
                if (event.mode == AuthMode.PIN_PAIRING) WirelessStep.AUTH_PAIRING else WirelessStep.AUTH_TRUSTED,
            )
            is SessionEvent.Authenticated -> connecting(next, WirelessStep.NEGOTIATING_WIFI).copy(qrCode = null, pinCode = null)
            is SessionEvent.PhoneConnected -> connecting(next, WirelessStep.WIFI_HANDSHAKE).copy(qrCode = null, pinCode = null)
            is SessionEvent.ControlHandshakeCompleted -> connecting(next, WirelessStep.DEVICE_SESSION)
            is SessionEvent.DeviceSessionReady -> connecting(next, WirelessStep.WAITING_PROJECTION)
            is SessionEvent.ProjectionRequested -> connecting(next, WirelessStep.NEGOTIATING_PROJECTION)
            is SessionEvent.VideoNegotiated, is SessionEvent.VideoStarted -> next.copy(phase = WirelessPhase.PROJECTING, step = null)
            else -> next
        }
    }

    private fun feedsProjection(event: SessionEvent): Boolean = when (event) {
        is SessionEvent.AuthStarted, is SessionEvent.Authenticated, is SessionEvent.ShowPinCode,
        is SessionEvent.ControlListening, is SessionEvent.Ended,
        -> false
        else -> true
    }

    private fun connecting(state: WirelessUiState, step: WirelessStep) = state.copy(phase = WirelessPhase.CONNECTING, step = step)

    private fun stopping(state: WirelessUiState) = state.copy(
        phase = WirelessPhase.STOPPING,
        step = null,
        qrCode = null,
        pinCode = null,
        projection = ConnectionReducer.reduce(state.projection, ConnectionSignal.StopRequested),
    )
}

class WirelessEndTracker {
    private var first: WirelessEndCause? = null

    @Synchronized
    fun onUserStop() {
        if (first == null) first = WirelessEndCause.UserStop
    }

    @Synchronized
    fun onSessionEnded(reason: WirelessEndReason) {
        if (first == null && reason !is WirelessEndReason.LocalStop) first = WirelessEndCause.Session(reason.toHostReason())
    }

    @Synchronized
    fun onFailure(message: String) {
        if (first == null) first = WirelessEndCause.Failure(message)
    }

    @Synchronized
    fun result(): WirelessEndCause = first ?: WirelessEndCause.UserStop
}
