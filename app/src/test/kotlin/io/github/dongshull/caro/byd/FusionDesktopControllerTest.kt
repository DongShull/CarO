package io.github.dongshull.caro.byd

import io.github.dongshull.caro.core.auth.PhoneHandshake
import io.github.dongshull.caro.core.common.Base64
import io.github.dongshull.caro.core.dmsdp.FusionAppSocketProbe
import io.github.dongshull.caro.core.session.DesktopMode
import io.github.dongshull.caro.core.session.DesktopSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FusionDesktopControllerTest {

    private fun activeFusionDesktop(): DesktopSession {
        val desktop = DesktopSession(DesktopMode.FUSION, { null }, { _, _ -> }, enableIntegration = true)
        val phone = PhoneHandshake(
            deviceId = "p",
            hasPin = false,
            usbConnection = false,
            version = "15.2",
            data = Json.parseToJsonElement("""{"deviceParams":{"supportDesktops":[1,2,3]}}""").jsonObject,
        )
        desktop.declare(phone, linkedMapOf()) {}
        return desktop
    }

    @Test
    fun classicAndMirrorNeverActivateFusionPresentation() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val classic = DesktopSession(DesktopMode.CLASSIC, { null }, { _, _ -> })
        val ctrl = FusionDesktopController(1, classic, flow)
        ctrl.activateIfFusion()
        ctrl.onType17Message("1")
        ctrl.onCmd5PortAnnounced("5", 45125)
        assertNull(flow.value)
    }

    @Test
    fun parsesRealDecryptedAppListsWithoutFabricatingDefaults() {
        val sampleIcon = ByteArray(24) { (it + 1).toByte() }
        val b64 = Base64.encode(sampleIcon)
        val json = """
            {
              "RequestAppResp": {
                "AppInfoList": [
                  {"packageName": "com.huawei.hmos.maps.app", "appName": "花瓣地图", "icon": "$b64"},
                  {"packageName": "com.netease.cloudmusic", "appName": "网易云音乐"}
                ]
              }
            }
        """.trimIndent()
        val parsed = FusionAppListParser.parse(json)
        assertEquals(2, parsed.apps.size)
        assertEquals("com.huawei.hmos.maps.app", parsed.apps[0].packageName)
        assertEquals("花瓣地图", parsed.apps[0].name)
        assertTrue(parsed.apps[0].iconPngBytes?.contentEquals(sampleIcon) == true)
        assertEquals("com.netease.cloudmusic", parsed.apps[1].packageName)
        assertNull(parsed.apps[1].iconPngBytes)

        // 空/非应用结构绝不伪造应用条目
        assertTrue(FusionAppListParser.parse("""{"ReceiptAction":"ok"}""").apps.isEmpty())
    }

    @Test
    fun overlayToggleLaunch529And532WorkLocallyWithoutReconnect() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val ctrl = FusionDesktopController(7, activeFusionDesktop(), flow)
        ctrl.activateIfFusion()
        assertNotNull(flow.value)
        assertTrue(flow.value!!.overlayVisible)

        ctrl.onType17Message("1")
        assertTrue(flow.value!!.type17FiveBundleSent)

        ctrl.onCmd5PortAnnounced("5", 45125)
        assertEquals(45125, flow.value!!.cmd5Port)

        ctrl.onSocketDiagnostic("融合列表加密 socket 已连上 (cmdId=5, carPort=35000 -> phonePort=45125)")
        assertTrue(flow.value!!.socketConnected)

        val attempt = FusionAppSocketProbe.DecryptAttempt(
            mode = FusionAppSocketProbe.CipherMode.AES_GCM_128,
            succeeded = true,
            looksLikeText = true,
            plaintextText = """[{"packageName":"com.example.nav","name":"导航"}]""",
            plaintextBase64 = "",
            jsonObservation = "JSON数组 size=1",
            error = null,
        )
        val frame = FusionAppSocketProbe.FrameReport(
            seq = 1,
            frameType = 528,
            frameLen = 64,
            endian = "BE",
            lenMeaning = "仅密文",
            ivBase64 = "",
            ciphertextBytes = 64,
            ciphertextBase64 = "",
            rawFrameBase64 = "",
            attempts = listOf(attempt),
        )
        ctrl.onSocketData(FusionAppSocketProbe.FeedReport(84, "", listOf(frame), 0))
        assertEquals(1, flow.value!!.apps.size)
        assertEquals("导航", flow.value!!.apps.single().name)

        // 点应用发 529 后自动切到投屏画面；点悬浮按钮可切回融合网格
        ctrl.on529Queued("com.example.nav", sent = true, plugged = true)
        assertFalse(flow.value!!.overlayVisible)
        ctrl.showOverlay(7)
        assertTrue(flow.value!!.overlayVisible)
        ctrl.showProjection(7)
        assertFalse(flow.value!!.overlayVisible)

        // 532 Background=true 切回融合覆盖层，false 切投屏面
        ctrl.on532BackgroundChanged(true)
        assertTrue(flow.value!!.overlayVisible)
        ctrl.on532BackgroundChanged(false)
        assertFalse(flow.value!!.overlayVisible)

        ctrl.clear()
        assertNull(flow.value)
    }
}
