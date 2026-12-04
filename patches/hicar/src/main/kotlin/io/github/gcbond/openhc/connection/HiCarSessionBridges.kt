package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.core.auth.AuthFailure
import io.github.gcbond.openhc.core.hisight.AccessUnit
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightEndReason
import io.github.gcbond.openhc.core.session.DisplaySettings
import io.github.gcbond.openhc.core.session.EndReason
import io.github.gcbond.openhc.core.session.VideoParameters
import io.github.gcbond.openhc.core.session.WirelessEndReason
import io.github.gcbond.openhc.core.session.WirelessStep as SessionWirelessStep
import io.github.gcbond.openhc.core.session.WirelessTimeouts
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.wireless.WirelessFailStep
import io.github.gcbond.openhc.wireless.WirelessNetworkPlan
import io.github.gcbond.openhc.wireless.WirelessSessionEndReason

internal fun VideoDecoder.asAccessUnitSink(): AccessUnitSink = AccessUnitSink { unit: AccessUnit ->
    queueAccessUnit(
        data = unit.data,
        offset = unit.offset,
        length = unit.length,
        streamPtsUs = unit.presentationTimeUs,
        afterGap = unit.gapBefore != null,
    )
}

internal fun ResolvedDisplay.toSessionSettings(): DisplaySettings = DisplaySettings(
    width = width,
    height = height,
    fps = fps,
    dpi = dpi,
    density = density,
    gop = gop,
    bitrate = bitrate,
)

internal fun WirelessNetworkPlan.timeouts(): WirelessTimeouts =
    WirelessTimeouts(networkStartMillis = WirelessNetworkPlan.HOTSPOT_NETWORK_START_MILLIS)

internal fun VideoParameters.toVideoInfo(): VideoInfo =
    VideoInfo(width = width, height = height, fps = fps, touchInput = touchInput)

internal fun EndReason.toHostReason(): SessionEndReason = when (this) {
    EndReason.LocalStop -> SessionEndReason.LocalStop
    EndReason.ControlHandshakeTimeout -> SessionEndReason.ControlHandshakeTimeout
    is EndReason.AuthFailed -> when (failure) {
        is AuthFailure.ConnectionClosed -> SessionEndReason.AuthConnectionClosed
        AuthFailure.NotTrusted -> SessionEndReason.AuthNotTrusted
        else -> SessionEndReason.AuthFailed(failure.toString())
    }
    is EndReason.KeepAliveTimeout -> SessionEndReason.KeepAliveTimeout
    is EndReason.ProjectionEnded -> when (reason) {
        HiSightEndReason.LOCAL_SHUTDOWN -> SessionEndReason.ProjectionLocalShutdown
        HiSightEndReason.PEER_TEARDOWN -> SessionEndReason.ProjectionPeerTeardown
        HiSightEndReason.CONTROL_CLOSED -> SessionEndReason.ProjectionControlClosed
        HiSightEndReason.VIDEO_CLOSED -> SessionEndReason.ProjectionVideoClosed
        HiSightEndReason.REMOTE_CONTROL_CLOSED -> SessionEndReason.ProjectionRemoteControlClosed
    }
    is EndReason.ProtocolError,
    is EndReason.PeerClosed,
    is EndReason.NetworkError,
    is EndReason.VideoSinkFailed,
    is EndReason.InternalError,
    -> SessionEndReason.Other(toString())
}

internal fun WirelessEndReason.toHostReason(): WirelessSessionEndReason = when (this) {
    WirelessEndReason.LocalStop -> WirelessSessionEndReason.LocalStop
    is WirelessEndReason.Wired -> WirelessSessionEndReason.Wired(reason.toHostReason())
    is WirelessEndReason.AuthFailed -> when (failure) {
        is AuthFailure.ConnectionClosed -> WirelessSessionEndReason.AuthConnectionClosed
        AuthFailure.NotTrusted -> WirelessSessionEndReason.AuthNotTrusted
        else -> WirelessSessionEndReason.AuthFailed(failure.toString())
    }
    is WirelessEndReason.Failed -> WirelessSessionEndReason.Failed(
        step = when (step) {
            SessionWirelessStep.BLUETOOTH -> WirelessFailStep.BLUETOOTH
            SessionWirelessStep.AUTH -> WirelessFailStep.AUTH
            SessionWirelessStep.NEGOTIATION -> WirelessFailStep.NEGOTIATION
            SessionWirelessStep.WIFI_NETWORK -> WirelessFailStep.WIFI_NETWORK
            SessionWirelessStep.PHONE_JOIN -> WirelessFailStep.PHONE_JOIN
        },
        detail = detail,
    )
    is WirelessEndReason.ReconnectFailed -> WirelessSessionEndReason.ReconnectFailed(needsPairing, detail)
    is WirelessEndReason.InternalError -> WirelessSessionEndReason.InternalError(message)
}
