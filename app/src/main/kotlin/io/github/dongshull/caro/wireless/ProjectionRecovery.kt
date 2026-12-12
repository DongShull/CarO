package io.github.dongshull.caro.wireless

import io.github.dongshull.caro.core.hisight.HiSightEndReason
import io.github.dongshull.caro.core.session.EndReason
import io.github.dongshull.caro.core.session.WirelessEndReason

internal object ProjectionRecovery {
    private val delays = listOf(2_000L, 5_000L, 10_000L)

    fun delayAfter(projected: Boolean, recoveryAttempt: Int, reason: WirelessEndReason?): Long? {
        val projectionTimeout = (reason as? WirelessEndReason.Wired)?.reason is EndReason.ProjectionTimeout
        if (!projected && recoveryAttempt == 0 && !projectionTimeout) return null
        val retryable = when (reason) {
            is WirelessEndReason.Wired -> when (val end = reason.reason) {
                is EndReason.NetworkError, is EndReason.PeerClosed, is EndReason.KeepAliveTimeout,
                EndReason.ControlHandshakeTimeout, is EndReason.ProjectionTimeout -> true
                is EndReason.ProjectionEnded -> end.reason == HiSightEndReason.VIDEO_CLOSED ||
                    end.reason == HiSightEndReason.CONTROL_CLOSED ||
                    end.reason == HiSightEndReason.REMOTE_CONTROL_CLOSED
                else -> false
            }
            is WirelessEndReason.ReconnectFailed -> recoveryAttempt > 0 && !reason.needsPairing
            is WirelessEndReason.Failed -> recoveryAttempt > 0
            else -> false
        }
        return if (retryable) delays.getOrNull(if (projected) 0 else recoveryAttempt) else null
    }
}
