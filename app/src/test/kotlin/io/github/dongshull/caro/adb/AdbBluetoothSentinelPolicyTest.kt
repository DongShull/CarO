package io.github.dongshull.caro.adb

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdbBluetoothSentinelPolicyTest {
    @Test
    fun refusesToBuildAWatcherWithoutAValidMac() {
        assertFailsWith<IllegalArgumentException> {
            AdbBluetoothSentinelPolicy.buildScript(emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            AdbBluetoothSentinelPolicy.buildScript(listOf("invalid"))
        }
    }

    @Test
    fun limitsPollingToKnownPhonesAndBoundsTheScriptLifetime() {
        val script = AdbBluetoothSentinelPolicy.buildScript(listOf("a1:b2:c3:d4:e5:f6"))
        assertTrue(script.contains("grep -iE 'A1:B2:C3:D4:E5:F6'"))
        assertFalse(script.contains("ConnectionState: CONNECTED"))
        assertTrue(script.contains("START + 86400"))
        assertTrue(script.contains("-lt \"\$DEADLINE\""))
        assertTrue(script.contains("pm path \"\$PKG\""))
        assertTrue(script.contains("rm -f \"\$SCRIPT_FILE\" \"\$PID_FILE\""))
    }

    @Test
    fun stoppingAVariantChecksItsExactScriptPathAndRemovesItsFiles() {
        val pkg = "io.github.dongshull.caro.beta"
        val stop = AdbBluetoothSentinelPolicy.buildStopCommand(pkg)
        val scriptPath = AdbBluetoothSentinelPolicy.scriptPath(pkg)
        assertTrue(stop.contains("grep -Fxq '$scriptPath'"))
        assertTrue(stop.contains("kill -KILL"))
        assertTrue(stop.contains("rm -f '$scriptPath' '$scriptPath.new' '${AdbBluetoothSentinelPolicy.pidPath(pkg)}'"))
    }
}
