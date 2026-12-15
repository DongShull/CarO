package io.github.dongshull.caro.platform.log

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 验证 CarO Log 统一入口同时写系统 logcat 与诊断 sink，且源头不做私自脱敏。 */
class LogDualDispatchTest {
    @AfterTest
    fun tearDown() {
        Log.systemWriter = null
        Log.sink = null
    }

    @Test
    fun emitsToBothSystemLogcatAndDiagnosticsSinkWithoutSourceRedaction() {
        val logcatLines = mutableListOf<String>()
        val sinkLines = mutableListOf<String>()
        Log.systemWriter = { priority, tag, body ->
            logcatLines += "$priority/$tag:$body"
            body.length
        }
        Log.sink = Log.Sink { priority, tag, message, _ ->
            sinkLines += "$priority/$tag:$message"
        }

        val raw = "peer=AA:BB:CC:DD:EE:FF ip=192.168.43.18 drivingMode=0"
        Log.i("CarO-Test", raw)
        Log.w("CarO-Test", "warn $raw")

        assertEquals(2, logcatLines.size)
        assertEquals(2, sinkLines.size)
        assertTrue(logcatLines[0].contains("AA:BB:CC:DD:EE:FF"))
        assertTrue(sinkLines[0].contains("AA:BB:CC:DD:EE:FF"))
        assertTrue(logcatLines[0].contains("CarO-Test"))
        assertTrue(sinkLines[1].contains("warn $raw"))
    }
}
