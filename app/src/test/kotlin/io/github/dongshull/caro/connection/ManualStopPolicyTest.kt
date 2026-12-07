package io.github.dongshull.caro.connection

import io.github.dongshull.caro.settings.WiredNetworkMode
import io.github.dongshull.caro.settings.WiredRoutePolicy
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ManualStopPolicyTest {

    @Test
    fun clearsSuppressionOnlyOnUserColdStartInNewProcess() {
        assertTrue(
            ManualStopPolicy.shouldClearOnLaunch(
                userStopped = true,
                isNewProcess = true,
                source = ManualStopPolicy.LaunchSource.USER_COLD_START,
            ),
        )
        // 同进程回前台不算重启 App，绝不清除
        assertFalse(
            ManualStopPolicy.shouldClearOnLaunch(
                userStopped = true,
                isNewProcess = false,
                source = ManualStopPolicy.LaunchSource.SAME_PROCESS_RESUME,
            ),
        )
        assertFalse(
            ManualStopPolicy.shouldClearOnLaunch(
                userStopped = true,
                isNewProcess = false,
                source = ManualStopPolicy.LaunchSource.USER_COLD_START,
            ),
        )
        // 蓝牙哨兵拉活、开机广播、USB 接入、自动弹前台均不清除抑制
        for (source in listOf(
            ManualStopPolicy.LaunchSource.SENTINEL_WAKE,
            ManualStopPolicy.LaunchSource.BOOT_LAUNCH,
            ManualStopPolicy.LaunchSource.USB_ATTACH,
            ManualStopPolicy.LaunchSource.SHOW_PROJECTION,
        )) {
            assertFalse(
                ManualStopPolicy.shouldClearOnLaunch(
                    userStopped = true,
                    isNewProcess = true,
                    source = source,
                ),
            )
        }
        assertTrue(ManualStopPolicy.isSentinelIntent(caroSentinelWake = true, fromSentinel = false))
        assertTrue(ManualStopPolicy.isSentinelIntent(caroSentinelWake = false, fromSentinel = true))
        assertFalse(ManualStopPolicy.isSentinelIntent(caroSentinelWake = false, fromSentinel = false))
    }

    @Test
    fun wiredAutoModeFallsBackToUserStackWhenTunFailsOrUnavailable() {
        val autoOk = WiredRoutePolicy.decide(WiredNetworkMode.AUTO, vpnGranted = true, tunUnavailableOrFailed = false)
        assertFalse(autoOk.userStack)

        val autoFallback = WiredRoutePolicy.decide(WiredNetworkMode.AUTO, vpnGranted = true, tunUnavailableOrFailed = true)
        assertTrue(autoFallback.userStack)

        val forcedTun = WiredRoutePolicy.decide(WiredNetworkMode.TUN, vpnGranted = true, tunUnavailableOrFailed = true)
        assertFalse(forcedTun.userStack)

        val forcedUserStack = WiredRoutePolicy.decide(WiredNetworkMode.USER_STACK, vpnGranted = true, tunUnavailableOrFailed = false)
        assertTrue(forcedUserStack.userStack)
    }
}
