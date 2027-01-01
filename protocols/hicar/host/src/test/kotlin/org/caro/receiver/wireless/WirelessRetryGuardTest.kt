package org.caro.receiver.wireless

import org.caro.receiver.core.auth.AuthFailure
import org.caro.receiver.core.session.WirelessEndReason
import org.caro.receiver.core.session.WirelessStep
import org.caro.receiver.diagnostics.RetryCounter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WirelessRetryGuardTest {
    @Test fun missingRecordBlocksRebroadcastUntilManualScan() {
        val guard = WirelessRetryGuard(log = {})
        val reason = WirelessEndReason.ReconnectFailed("免码回连缺少配对记录", needsPairing = true)
        val decision = guard.onAttemptEnded(reason, false, false, false, 0)
        assertNull(guard.retryDelay(decision, 200))
        guard.onBluetoothDisconnected()
        assertTrue(guard.requiresManualPairing())
        guard.onManualStart()
        assertTrue(!guard.requiresManualPairing())
    }


    @Test
    fun authFailuresHitLimitStopAutoReconnectAndRequireManualRescan() {
        val logs = mutableListOf<String>()
        val guard = WirelessRetryGuard(log = { logs += it }, authMaxRetries = 2)

        assertIs<RetryCounter.Decision.Retry>(
            guard.onAttemptEnded(
                reason = WirelessEndReason.AuthFailed(AuthFailure.ConnectionClosed(incompleteMessage = false)),
                projected = false,
                stoppedByUser = false,
                automatic = true,
                nowMillis = 1_000L,
            ),
        )
        assertNull(guard.activeHold())
        // 退避期内拦住自动回连
        assertIs<WirelessRetryGuard.CheckResult.Blocked>(guard.canAutoReconnect(2_000L))
        // 退避结束后允许再次尝试
        assertIs<WirelessRetryGuard.CheckResult.Allowed>(guard.canAutoReconnect(7_000L))

        assertIs<RetryCounter.Decision.Retry>(
            guard.onAttemptEnded(
                reason = WirelessEndReason.AuthFailed(AuthFailure.ConnectionClosed(incompleteMessage = false)),
                projected = false,
                stoppedByUser = false,
                automatic = true,
                nowMillis = 7_000L,
            ),
        )
        // 第三次认证失败到达上限，停自动回连并提示重新扫码
        assertIs<RetryCounter.Decision.Exhausted>(
            guard.onAttemptEnded(
                reason = WirelessEndReason.AuthFailed(AuthFailure.ConnectionClosed(incompleteMessage = false)),
                projected = false,
                stoppedByUser = false,
                automatic = true,
                nowMillis = 20_000L,
            ),
        )
        assertEquals(AutoHold.AUTH_RETRY_EXHAUSTED, guard.activeHold())
        val blocked = assertIs<WirelessRetryGuard.CheckResult.Blocked>(guard.canAutoReconnect(999_999L))
        assertEquals(AutoHold.AUTH_RETRY_EXHAUSTED, blocked.hold)
        assertTrue(logs.any { "重新扫码" in it })

        // 蓝牙断开重连不应解除认证熔断（防止每次上车循环失败）
        guard.onBluetoothDisconnected()
        assertEquals(AutoHold.AUTH_RETRY_EXHAUSTED, guard.activeHold())

        // 用户手动点击「开始连接」重新扫码时清零熔断
        guard.onManualStart()
        assertNull(guard.activeHold())
        assertIs<WirelessRetryGuard.CheckResult.Allowed>(guard.canAutoReconnect(999_999L))
    }

    @Test
    fun needsPairingOrNotTrustedImmediatelyHaltsAutoReconnect() {
        val guard = WirelessRetryGuard(log = {})
        assertIs<RetryCounter.Decision.Exhausted>(
            guard.onAttemptEnded(
                reason = WirelessEndReason.ReconnectFailed("手机要求输码配对", needsPairing = true),
                projected = false,
                stoppedByUser = false,
                automatic = true,
                nowMillis = 1_000L,
            ),
        )
        assertEquals(AutoHold.AUTH_RETRY_EXHAUSTED, guard.activeHold())

        guard.onManualStart()
        assertIs<RetryCounter.Decision.Exhausted>(
            guard.onAttemptEnded(
                reason = WirelessEndReason.AuthFailed(AuthFailure.NotTrusted),
                projected = false,
                stoppedByUser = false,
                automatic = true,
                nowMillis = 2_000L,
            ),
        )
        assertEquals(AutoHold.AUTH_RETRY_EXHAUSTED, guard.activeHold())
    }

    @Test
    fun hotspotFailuresReachCapAndResetWhenHotspotBecomesReady() {
        val guard = WirelessRetryGuard(log = {}, hotspotMaxRetries = 2)
        val fail = WirelessEndReason.Failed(WirelessStep.WIFI_NETWORK, "热点启动超时")
        assertIs<RetryCounter.Decision.Retry>(guard.onAttemptEnded(fail, false, false, true, 1_000L))
        assertIs<RetryCounter.Decision.Retry>(guard.onAttemptEnded(fail, false, false, true, 10_000L))
        assertIs<RetryCounter.Decision.Exhausted>(guard.onAttemptEnded(fail, false, false, true, 30_000L))
        assertEquals(AutoHold.HOTSPOT_RETRY_EXHAUSTED, guard.activeHold())

        guard.onWifiNetworkReady()
        assertEquals(0, guard.hotspotCounter.failures)
        assertNull(guard.activeHold())
    }

    @Test
    fun bluetoothDialAndAutoReconnectFailuresResetOnConnectOrProjectionOrDisconnect() {
        val guard = WirelessRetryGuard(log = {}, dialMaxRetries = 1, autoReconnectMaxRetries = 2)
        val dialFail = WirelessEndReason.ReconnectFailed("连接超时", needsPairing = false)

        assertIs<RetryCounter.Decision.Retry>(guard.onAttemptEnded(dialFail, false, false, true, 1_000L))
        assertEquals(1, guard.dialCounter.failures)
        assertEquals(1, guard.autoReconnectCounter.failures)

        // 蓝牙连上清零蓝牙拨号失败计数
        guard.onPhoneBluetoothConnected()
        assertEquals(0, guard.dialCounter.failures)

        // 连续拨号失败达上限触发 RETRY_EXHAUSTED
        guard.onAttemptEnded(dialFail, false, false, true, 20_000L)
        guard.onAttemptEnded(dialFail, false, false, true, 50_000L)
        assertEquals(AutoHold.RETRY_EXHAUSTED, guard.activeHold())

        // 手机蓝牙断开后新周期清零拨号与自动回连计数
        guard.onBluetoothDisconnected()
        assertNull(guard.activeHold())
        assertEquals(0, guard.dialCounter.failures)
        assertEquals(0, guard.autoReconnectCounter.failures)

        // 投屏成功清零全部计数
        guard.onAttemptEnded(dialFail, false, false, true, 60_000L)
        guard.onAttemptEnded(null, projected = true, stoppedByUser = false, automatic = true, nowMillis = 70_000L)
        assertEquals(0, guard.dialCounter.failures)
        assertEquals(0, guard.autoReconnectCounter.failures)
        assertEquals(0, guard.authCounter.failures)
        assertEquals(0, guard.hotspotCounter.failures)
    }

    @Test
    fun foregroundAuthenticationFailureSchedulesRetryAfterFiveSecondsUnlessStopped() {
        val guard = WirelessRetryGuard(log = {})
        val failure = WirelessEndReason.AuthFailed(AuthFailure.Peer(-2147483646))
        fun delay(stopped: Boolean) = guard.retryDelay(
            guard.onAttemptEnded(failure, false, stopped, true, 1000), 1000,
        )
        assertNull(delay(true))
        assertEquals(5000L, delay(false))
        assertEquals(10000L, delay(false))
        assertNull(delay(false))
    }
}
