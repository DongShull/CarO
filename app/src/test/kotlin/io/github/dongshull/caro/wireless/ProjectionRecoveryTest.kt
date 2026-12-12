package io.github.dongshull.caro.wireless

import io.github.dongshull.caro.core.hisight.HiSightEndReason
import io.github.dongshull.caro.core.session.EndReason
import io.github.dongshull.caro.core.session.SessionChannel
import io.github.dongshull.caro.core.session.WirelessEndReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProjectionRecoveryTest {
    private val lost = WirelessEndReason.Wired(EndReason.NetworkError(SessionChannel.CONTROL, "reset"))

    @Test
    fun recoversAfterProjectionAndStopsAfterThreeAttempts() {
        assertEquals(2_000L, ProjectionRecovery.delayAfter(true, 0, lost))
        assertEquals(5_000L, ProjectionRecovery.delayAfter(false, 1, lost))
        assertEquals(10_000L, ProjectionRecovery.delayAfter(false, 2, lost))
        assertNull(ProjectionRecovery.delayAfter(false, 3, lost))
        assertNull(ProjectionRecovery.delayAfter(false, 0, lost))
    }

    @Test
    fun doesNotRetryExplicitTeardownOrPairingRequest() {
        val teardown = WirelessEndReason.Wired(EndReason.ProjectionEnded(HiSightEndReason.PEER_TEARDOWN))
        assertNull(ProjectionRecovery.delayAfter(true, 0, teardown))
        assertNull(ProjectionRecovery.delayAfter(true, 0, WirelessEndReason.LocalStop))
        assertNull(ProjectionRecovery.delayAfter(false, 1, WirelessEndReason.ReconnectFailed("配对", needsPairing = true)))
    }

    @Test
    fun recoversFromProjectionTimeoutBeforeFirstFrameAndCapsAtThreeAttempts() {
        val timeout = WirelessEndReason.Wired(EndReason.ProjectionTimeout("等待首帧"))
        assertEquals(2_000L, ProjectionRecovery.delayAfter(false, 0, timeout))
        assertEquals(5_000L, ProjectionRecovery.delayAfter(false, 1, timeout))
        assertEquals(10_000L, ProjectionRecovery.delayAfter(false, 2, timeout))
        assertNull(ProjectionRecovery.delayAfter(false, 3, timeout))
    }
}
