package org.caro.receiver.byd

import org.caro.receiver.vehicle.api.OutputResult
import org.caro.receiver.wifi.AdbSwitchResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 车辆输出的结果必须如实：没做成的不能报成接受。 */
class OutputResultMappingTest {

    @Test
    fun successfulAdbResultsAreAccepted() {
        assertEquals(OutputResult.Accepted, AdbSwitchResult.DONE.toOutputResult(""))
        assertEquals(OutputResult.Accepted, AdbSwitchResult.READY.toOutputResult(""))
        assertEquals(OutputResult.Accepted, AdbSwitchResult.ALREADY_ON.toOutputResult(""))
    }

    @Test
    fun missingInterfaceIsReportedAsUnsupported() {
        val unsupported = AdbSwitchResult.UNSUPPORTED.toOutputResult("")
        assertTrue(unsupported is OutputResult.Unsupported)
        assertEquals("UNSUPPORTED", (unsupported as OutputResult.Unsupported).reason)
        assertTrue(AdbSwitchResult.DENIED.toOutputResult("") is OutputResult.Unsupported)
    }

    @Test
    fun otherFailuresAreReportedAsFailedWithReason() {
        val failed = AdbSwitchResult.ADB_OFF.toOutputResult("") as OutputResult.Failed
        assertEquals("ADB_OFF", failed.reason)
        val detailed = AdbSwitchResult.FAILED.toOutputResult("握手超时") as OutputResult.Failed
        assertEquals("FAILED：握手超时", detailed.reason)
    }
}
