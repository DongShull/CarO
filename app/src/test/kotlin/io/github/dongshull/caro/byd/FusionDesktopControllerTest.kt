package io.github.dongshull.caro.byd

import io.github.dongshull.caro.core.common.Base64
import io.github.dongshull.caro.core.dmsdp.FusionAppSocketProbe
import io.github.dongshull.caro.core.session.DesktopMode
import io.github.dongshull.caro.core.session.DesktopSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FusionDesktopControllerTest {

    @Test
    fun classicAndMirrorNeverActivateFusionPresentation() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val classic = DesktopSession(DesktopMode.CLASSIC, { null }, { _, _ -> })
        val ctrl = FusionDesktopController(1, classic, flow)
        ctrl.activateIfFusion()
        ctrl.onReplyQueued("1")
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
    fun launchWaitsForForegroundAndFreshFrameWithoutReconnect() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        var clock = 10L
        var frameTime = 0L
        var tick: () -> Unit = {}
        val ctrl = FusionDesktopController(
            7, null, flow, schedule = { _, task -> tick = task },
            renderedNanos = { frameTime }, now = { clock }, isFusionActive = { true },
        )
        ctrl.activateIfFusion()
        assertNotNull(flow.value)
        assertNull(flow.value!!.projectionSource)

        ctrl.onReplyQueued("1")
        assertTrue(flow.value!!.featuresQueued)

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

        assertNull(flow.value!!.projectionSource)
        ctrl.on532BackgroundChanged(true)
        assertNull(flow.value!!.projectionSource)

        val id = ctrl.beginLaunch("com.example.nav")
        ctrl.on529Queued(id, sent = true, plugged = true)
        frameTime = 11L
        tick()
        assertNull(flow.value!!.projectionSource)
        clock = 12L
        ctrl.on532BackgroundChanged(false)
        tick()
        assertNull(flow.value!!.projectionSource)
        frameTime = 13L
        tick()
        assertEquals("com.example.nav", flow.value!!.projectionSource)
        ctrl.onProjectionPaused()
        assertNull(flow.value!!.projectionSource)
        val home = FusionDesktopController.HICAR_DESKTOP_PACKAGE
        clock = 20L
        ctrl.on529Queued(ctrl.beginLaunch(home), true, true)
        ctrl.on529Result("other", 100000, "success")
        frameTime = 21L
        tick()
        assertNull(flow.value!!.projectionSource)
        clock = 22L
        ctrl.on529Result(home, 100000, "success")
        tick()
        assertNull(flow.value!!.projectionSource)
        frameTime = 23L
        tick()
        assertEquals(home, flow.value!!.projectionSource)
        ctrl.onProjectionPaused()
        assertNull(flow.value!!.projectionSource)
        ctrl.on529Queued(ctrl.beginLaunch(home), true, true)
        ctrl.on532BackgroundChanged(true)
        ctrl.on532BackgroundChanged(false)
        assertNull(flow.value!!.projectionSource)

        ctrl.on529Queued(ctrl.beginLaunch("a"), true, true)
        ctrl.on532BackgroundChanged(true)
        clock += 3_000_000_000L
        tick()
        assertNull(flow.value!!.projectionSource)
        ctrl.on529Queued(ctrl.beginLaunch("b"), true, true)
        clock += 3_000_000_000L
        tick()
        assertEquals("b", flow.value!!.projectionSource)
        ctrl.on529Result("b", 100002, "不存在")
        assertNull(flow.value!!.projectionSource)
        assertNotNull(flow.value!!.launchNotice)

        ctrl.clear()
        assertNull(flow.value)
    }

    @Test fun earlyBackgroundKeepsWaitingPageAndListDoesNotCoverHiCar() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val ctrl = FusionDesktopController(8, null, flow) { true }
        ctrl.on532BackgroundChanged(true)
        ctrl.activateIfFusion()
        ctrl.onDmsdp528Received("""{"ReceiptAction":"ok"}""".encodeToByteArray(), "ok")
        assertFalse(ctrl.hasApps)
        assertNull(flow.value!!.projectionSource)
        val apps = """[{"packageName":"com.example.map","name":"地图"}]"""
        ctrl.onDmsdp528Received(apps.encodeToByteArray(), null)
        assertTrue(ctrl.hasApps)
        assertNull(flow.value!!.projectionSource)
        flow.value = flow.value!!.copy(projectionSource = FusionDesktopController.HICAR_DESKTOP_PACKAGE)
        ctrl.onDmsdp528Received(apps.encodeToByteArray(), null)
        assertEquals(FusionDesktopController.HICAR_DESKTOP_PACKAGE, flow.value!!.projectionSource)
        ctrl.on532BackgroundChanged(false)
        ctrl.on532BackgroundChanged(null)
        assertEquals(false, flow.value!!.last532Background)
        ctrl.clear()
        assertFalse(ctrl.hasApps)
    }

    @Test fun foregroundAndInvalidPackagesNeverOpenProjection() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val ctrl = FusionDesktopController(1, null, flow) { true }
        ctrl.on532BackgroundChanged(true)
        ctrl.onDmsdp528Received("""[{"package":123}]""".encodeToByteArray(), null)
        assertFalse(ctrl.hasApps)
        ctrl.on532BackgroundChanged(false)
        ctrl.onDmsdp528Received("""[{"packageName":"com.example.nav"}]""".encodeToByteArray(), null)
        assertNull(flow.value!!.projectionSource)
        flow.value = flow.value!!.copy(projectionSource = FusionDesktopController.HICAR_DESKTOP_PACKAGE)
        ctrl.showOverlay(2)
        assertEquals(FusionDesktopController.HICAR_DESKTOP_PACKAGE, flow.value!!.projectionSource)
        ctrl.showOverlay(1)
        assertNull(flow.value!!.projectionSource)
    }

    @Test fun longDmsdpListUsesFullPayloadEvenWhenPreviewIsTruncated() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val ctrl = FusionDesktopController(9, null, flow) { true }
        val entries = (1..40).joinToString(",") { """{"packageName":"org.example.app$it"}""" }
        val data = """{"AppInfoList":[$entries]}""".encodeToByteArray()
        assertTrue(data.size > 500)
        ctrl.onDmsdp528Received(data, null)
        assertEquals(40, flow.value!!.apps.size)
        assertEquals("org.example.app40", flow.value!!.apps.last().packageName)
        assertNull(flow.value!!.projectionSource)
    }

    @Test fun sdkListIsValidatedAndUpdatesAreMergedByPackage() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val ctrl = FusionDesktopController(7, null, flow) { true }
        fun receive(json: String) = ctrl.onDmsdp528Received(json.encodeToByteArray(), null)
        fun change(action: String, pkg: String, name: String) = receive(
            """{"AppDataUpdate":{"Action":"$action","TotalNum":1,"App":[{"AppPackage":"$pkg","AppName":"$name"}]}}""",
        )
        assertNull(change("add", "a", "提前"))
        assertFalse(ctrl.listLoaded)
        assertEquals("all", receive("""{"RequestAppResp":{"TotalNum":1,"App":[{"AppPackage":"a","AppType":4,"AppName":"地图"}]}}"""))
        assertEquals("4", flow.value!!.apps.single().category)
        assertEquals("add", change("add", "b", "音乐"))
        assertEquals("update", change("update", "a", "导航"))
        assertEquals(listOf("导航", "音乐"), flow.value!!.apps.map { it.name })
        assertNull(change("unknown", "b", "无效"))
        assertNull(receive("""{"RequestAppResp":{"TotalNum":2,"App":[{"AppPackage":"c"}]}}"""))
        assertNull(receive("""{"RequestAppResp":{"TotalNum":2,"App":[{"AppPackage":"c"},{"AppPackage":"c"}]}}"""))
        assertNull(receive("""{"RequestAppResp":{"TotalNum":1,"App":[{"AppName":"无包名"}]}}"""))
        assertEquals(listOf("a", "b"), flow.value!!.apps.map { it.packageName })
        assertEquals("del", change("del", "a", "导航"))
        assertEquals("b", flow.value!!.apps.single().packageName)
        assertEquals("all", receive("""{"RequestAppResp":{"TotalNum":0,"App":[]}}"""))
        assertTrue(ctrl.listLoaded)
        assertFalse(ctrl.hasApps)
        assertEquals(
            """{"RequestData":"all","RequestCaller":"unit","RequestCode":0,"ReceiptAction":"del"}""",
            ctrl.receiptPayload("unit", "del").decodeToString(),
        )
    }

    @Test fun onlyVerifiedSocketListsProduceReceipts() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val ctrl = FusionDesktopController(8, null, flow) { true }
        val content = """{"RequestAppResp":{"TotalNum":1,"App":[{"AppPackage":"com.example.map"}]}}"""
        val valid = FusionAppSocketProbe.DecryptAttempt(
            FusionAppSocketProbe.CipherMode.AES_GCM_128, true, true, content, "", null, null,
        )
        val frame = FusionAppSocketProbe.FrameReport(1, 528, 64, "BE", "", "", 64, "", "", listOf(valid))
        fun feed(f: FusionAppSocketProbe.FrameReport) =
            ctrl.onSocketData(FusionAppSocketProbe.FeedReport(84, "", listOf(f), 0))
        assertTrue(feed(frame.copy(attempts = listOf(valid.copy(succeeded = false)))).isEmpty())
        assertTrue(feed(frame.copy(frameType = 529)).isEmpty())
        assertTrue(feed(frame.copy(frameType = 515)).isEmpty())
        assertTrue(flow.value!!.receivedMedia)
        assertFalse(ctrl.hasApps)
        assertFalse(ctrl.listLoaded)
        assertEquals(listOf("all"), feed(frame))
        assertTrue(ctrl.listLoaded)
        assertTrue(ctrl.hasApps)
    }

    @Test fun parsesAppIconFromJsonByteArrayAndStringifiedArray() {
        val pngHeader = byteArrayOf(
            -119, 80, 78, 71, 13, 10, 26, 10,
            0, 0, 0, 13, 73, 72, 68, 82, 0, 0,
        )
        val signedArray = pngHeader.joinToString(",") { it.toInt().toString() }
        val unsignedArray = pngHeader.joinToString(",") { (it.toInt() and 0xFF).toString() }
        val json = """
            {
              "RequestAppResp": {
                "TotalNum": 3,
                "App": [
                  {"AppPackage": "com.huawei.maps", "AppName": "地图", "AppType": 1, "AppIcon": [$signedArray]},
                  {"AppPackage": "com.kugou.hmmusic", "AppName": "酷狗音乐", "AppType": 2, "AppIcon": [$unsignedArray]},
                  {"AppPackage": "com.huawei.music", "AppName": "音乐", "AppType": 2, "AppIcon": "[$signedArray]"}
                ]
              }
            }
        """.trimIndent()
        val parsed = FusionAppListParser.parse(json)
        assertEquals(3, parsed.apps.size)
        for (app in parsed.apps) {
            assertNotNull(app.iconPngBytes)
            assertTrue(app.iconPngBytes!!.contentEquals(pngHeader))
        }
    }

    @Test fun stripsTrailingHuaweiHiCarSuffixFromAppNames() {
        assertEquals("高德地图", FusionAppListParser.cleanDisplayName("高德地图 HUAWEI HiCar"))
        assertEquals("QQ", FusionAppListParser.cleanDisplayName("QQ HUAWEI HiCar"))
        assertEquals("酷狗音乐", FusionAppListParser.cleanDisplayName("酷狗音乐 HiCar"))
        assertEquals("红果免费短剧", FusionAppListParser.cleanDisplayName("红果免费短剧  huawei hicar"))
        assertEquals("HUAWEI HiCar", FusionAppListParser.cleanDisplayName("HUAWEI HiCar"))
        assertEquals("微信", FusionAppListParser.cleanDisplayName("微信"))
    }

    @Test fun cachedClicksWaitForEncryptionKeepLastAndExpire() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val tasks = mutableListOf<() -> Unit>()
        val ctrl = FusionDesktopController(5, null, flow, schedule = { _, task -> tasks += task }) { true }
        val sent = mutableListOf<String>()
        ctrl.requestLaunch("expired") { sent += "expired" }
        tasks.last().invoke()
        assertTrue(flow.value!!.launchNotice!!.contains("超时"))
        ctrl.requestLaunch("first") { sent += "first" }
        ctrl.requestLaunch("last") { sent += "last" }
        assertTrue(sent.isEmpty())
        ctrl.on532BackgroundChanged(true)
        ctrl.onControlReady()
        ctrl.onControlReady()
        assertEquals(listOf("last"), sent)
        ctrl.requestLaunch("ready") { sent += "ready" }
        assertEquals(listOf("last", "ready"), sent)
        ctrl.clear()
        tasks.forEach { it() }
        assertNull(flow.value)
    }

    @Test fun savedOrderSurvivesRefreshAndOnlyRanksInstalledApps() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        var saved = listOf("removed", "b", "a")
        val ctrl = FusionDesktopController(
            6, null, flow, readOrder = { saved }, writeOrder = { saved = it },
        ) { true }
        fun receive(vararg packages: String): List<String> {
            val json = packages.joinToString(",", "[", "]") { """{"packageName":"$it"}""" }
            ctrl.onDmsdp528Received(json.encodeToByteArray(), null)
            return flow.value!!.apps.map { it.packageName }
        }
        assertEquals(listOf("b", "a", "c", "d"), receive("c", "a", "d", "b"))
        ctrl.saveOrder(5, listOf("a", "b"))
        assertEquals("removed", saved.first())
        ctrl.saveOrder(6, listOf("d", "b", "c", "a"))
        assertEquals(listOf("d", "b", "c", "a"), saved)
        assertEquals(listOf("d", "b", "a", "e", "f"), receive("e", "b", "a", "f", "d"))
    }
}
