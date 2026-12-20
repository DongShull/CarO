package io.github.dongshull.caro.byd

import io.github.dongshull.caro.core.session.DesktopMode
import io.github.dongshull.caro.core.session.DesktopSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FusionProbeLoggerTest {
    @Test
    fun appsListTriggerIsolatesClassicAndMirror() {
        val classic = DesktopSession(DesktopMode.CLASSIC, { null }, { _, _ -> })
        assertNull(FusionProbeLogger.appsListTrigger(classic, classicProbe = false))
        assertEquals("经典档528探针", FusionProbeLogger.appsListTrigger(classic, classicProbe = true))

        val mirror = DesktopSession(DesktopMode.MIRROR, { null }, { _, _ -> })
        assertNull(FusionProbeLogger.appsListTrigger(mirror, classicProbe = true))

        // 融合档尚未协商出 currentDesktop=2 时不发 528
        val fusionPending = DesktopSession(DesktopMode.FUSION, { null }, { _, _ -> })
        assertNull(FusionProbeLogger.appsListTrigger(fusionPending, classicProbe = false))
        assertNull(FusionProbeLogger.appsListTrigger(fusionPending, classicProbe = true))
    }

    @Test
    fun observeAppsListPayloadSummarizesObjectArrayAndBinaryWithoutFabricatingFields() {
        val obj = """{"Apps":[{"pkg":"a"},{"pkg":"b"}],"Meta":{"ver":1}}""".toByteArray()
        val objSummary = FusionProbeLogger.observeAppsListPayload(obj)
        assertTrue("Apps:array(2)" in objSummary)
        assertTrue("Meta:obj(ver)" in objSummary)

        val arr = """[1,2,3]""".toByteArray()
        assertTrue("JSON数组" in FusionProbeLogger.observeAppsListPayload(arr))

        val bin = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0x01, 0x02, 0x03)
        assertTrue("疑似二进制" in FusionProbeLogger.observeAppsListPayload(bin))
        assertEquals("空载荷(0B)", FusionProbeLogger.observeAppsListPayload(ByteArray(0)))
    }

    @Test
    fun chunkTextPreservesFullPayloadWithoutLoss() {
        val longPayload = "0123456789".repeat(700)
        val chunks = FusionProbeLogger.chunkText(longPayload, chunkSize = 2800)
        assertEquals(3, chunks.size)
        assertEquals(longPayload, chunks.joinToString(""))
    }

    @Test
    fun payloadBuildersAndDescriptionsMatchSpecWithoutSelfRedaction() {
        assertEquals(
            """{"RequestData":"all","RequestCaller":"ABCDEF01","RequestCode":-57}""",
            FusionProbeLogger.build528PayloadJson("ABCDEF01"),
        )
        assertEquals(
            """{"RequestData":"all","RequestCaller":"ABCDEF01"}""",
            FusionProbeLogger.build528PayloadJson("ABCDEF01", requestCode = null),
        )
        assertEquals(
            """{"RequestApp":{"Action":"start","AppPackage":"com.example.demo"}}""",
            FusionProbeLogger.build529PayloadJson("com.example.demo"),
        )
        assertTrue("成功" in FusionProbeLogger.describe529RespCode(100000))
        assertTrue("失败" in FusionProbeLogger.describe529RespCode(100001))
        assertTrue("失败" in FusionProbeLogger.describe529RespCode(100002))
        assertNotNull(FusionProbeLogger.describe532Background(true))
        assertNotNull(FusionProbeLogger.describe532Background(false))
    }
}
