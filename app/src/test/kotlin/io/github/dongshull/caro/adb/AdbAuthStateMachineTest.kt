package io.github.dongshull.caro.adb

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AdbAuthStateMachineTest {

    @Test
    fun detectsInstallFingerprintChangeAsKeyStale() {
        val sm = AdbAuthStateMachine()
        assertFalse(sm.evaluateInstallFingerprint(null, "pkg:abc:100", 1_000L))
        assertFalse(sm.evaluateInstallFingerprint("pkg:abc:100", "pkg:abc:100", 1_000L))
        assertTrue(sm.evaluateInstallFingerprint("old.pkg:abc:100", "io.github.dongshull.caro:def:200", 2_000L))
        assertEquals(AdbAuthState.KEY_STALE, sm.snapshot(2_000L).state)
    }

    @Test
    fun enforcesRekeyDebounceAndMaxTwoAttemptsPerSession() {
        val sm = AdbAuthStateMachine()
        val first = sm.decideAutoRekey(10_000L)
        assertIs<AdbRekeyDecision.RekeyAndRetry>(first)
        assertEquals(1, first.attempt)

        val tooSoon = sm.decideAutoRekey(25_000L)
        assertIs<AdbRekeyDecision.Cooldown>(tooSoon)
        assertEquals(15_000L, tooSoon.waitMs)

        val second = sm.decideAutoRekey(45_000L)
        assertIs<AdbRekeyDecision.RekeyAndRetry>(second)
        assertEquals(2, second.attempt)

        val third = sm.decideAutoRekey(100_000L)
        assertEquals(AdbRekeyDecision.Exhausted, third)

        sm.resetSessionRekeyBudget()
        assertIs<AdbRekeyDecision.RekeyAndRetry>(sm.decideAutoRekey(101_000L))
    }

    @Test
    fun tracksKeepaliveIntervalAndConsecutiveFailureThreshold() {
        val t0 = 1_000_000_000L
        val sm = AdbAuthStateMachine()
        assertTrue(sm.onApproved(t0, "aabbcc112233"))
        assertFalse(sm.onApproved(t0 + 1_000L, "aabbcc112233"), "已在 APPROVED 状态不重复触发跃迁")
        assertTrue(sm.shouldRunKeepalive(t0))

        assertFalse(sm.onKeepaliveResult(ok = true, adbOff = false, nowMs = t0))
        assertFalse(sm.shouldRunKeepalive(t0 + AdbAuthStateMachine.KEEPALIVE_INTERVAL_MS - 1_000L))
        assertTrue(sm.shouldRunKeepalive(t0 + AdbAuthStateMachine.KEEPALIVE_INTERVAL_MS))

        // 连续失败 3 次才建议重配
        assertFalse(sm.onKeepaliveResult(ok = false, adbOff = false, nowMs = t0 + AdbAuthStateMachine.ONE_DAY_MS))
        assertFalse(sm.onKeepaliveResult(ok = false, adbOff = false, nowMs = t0 + 2 * AdbAuthStateMachine.ONE_DAY_MS))
        assertTrue(sm.onKeepaliveResult(ok = false, adbOff = false, nowMs = t0 + 3 * AdbAuthStateMachine.ONE_DAY_MS))
        assertEquals(AdbAuthState.NOT_APPROVED, sm.snapshot(t0 + 3 * AdbAuthStateMachine.ONE_DAY_MS).state)
    }

    @Test
    fun sentinelPolicySanitizesMacsAndBuildsSafeScriptAndParsesPid() {
        val macs = AdbBluetoothSentinelPolicy.sanitizeMacs(
            listOf("70:aa:bb:cc:b3:bf", "70:AA:BB:CC:B3:BF", "bad; rm -rf /", "11:22:33:44:55:66"),
        )
        assertEquals(listOf("70:AA:BB:CC:B3:BF", "11:22:33:44:55:66"), macs)

        val script = AdbBluetoothSentinelPolicy.buildScript(macs, pollSeconds = 7)
        assertTrue(script.startsWith("#!/system/bin/sh\n"))
        assertTrue("trap '' HUP" in script)
        assertTrue("70:AA:BB:CC:B3:BF|11:22:33:44:55:66" in script)
        assertTrue("grep -ivE 'DISCONNECTED|ACL_DISCONNECTED" in script)
        assertTrue("am start -n \"\$COMP\" --ez caro_sentinel_wake true --ez from_sentinel true" in script)
        assertTrue("BYD_ACCESSIBILITY" in script)
        val nonBydScript = AdbBluetoothSentinelPolicy.buildScript(macs, launchBydA11yIfMissing = false)
        assertFalse("BYD_ACCESSIBILITY" in nonBydScript)
        assertFalse("rm -rf" in script)

        val statusCmd = AdbBluetoothSentinelPolicy.buildStatusCheckCommand()
        assertTrue("tr '\\0' ' '" in statusCmd)
        val betaScript = AdbBluetoothSentinelPolicy.buildScript(macs, packageName = "io.github.dongshull.caro.beta")
        assertTrue("io.github.dongshull.caro.beta/.MainActivity" in betaScript)
        assertTrue("caro-bt-sentinel-io.github.dongshull.caro.beta.pid" in betaScript)

        assertEquals(4321, AdbBluetoothSentinelPolicy.parseRunningPid("RUNNING:4321\n"))
        assertEquals(null, AdbBluetoothSentinelPolicy.parseRunningPid("STOPPED\n"))
    }
}
