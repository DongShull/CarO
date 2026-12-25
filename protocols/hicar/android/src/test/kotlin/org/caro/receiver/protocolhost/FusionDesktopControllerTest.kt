package org.caro.receiver.protocolhost

import org.caro.receiver.platform.vehicleui.ProjectionDrivingMode

import org.caro.receiver.core.common.Base64
import org.caro.receiver.core.dmsdp.FusionAppSocketProbe
import org.caro.receiver.core.session.DesktopMode
import org.caro.receiver.core.session.DesktopSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.caro.receiver.protocolhost.ProjectionDrivingMode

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
        assertNull(flow.value!!.launchNotice)
        ctrl.on529Queued(id, sent = true, plugged = true)
        frameTime = 11L
        tick()
        assertNull(flow.value!!.projectionSource)
        clock = 12L
        ctrl.on532BackgroundChanged(false)
        tick()
        assertNull(flow.value!!.projectionSource)
        frameTime = 13L
        clock = 13L
        tick()
        // 非智慧桌面应用在首帧后需遮住过渡动画，未满等待期不揭幕
        assertNull(flow.value!!.projectionSource)
        clock = 13L + FusionDesktopController.APP_TRANSITION_SETTLE_MS * 1_000_000L
        tick()
        assertNull(flow.value!!.projectionSource)
        clock = 12L + FusionDesktopController.MIN_CONFIRM_SETTLE_MS * 1_000_000L
        tick()
        assertEquals("com.example.nav", flow.value!!.projectionSource)
        ctrl.onProjectionPaused()
        assertNull(flow.value!!.projectionSource)
        val home = FusionDesktopController.HICAR_DESKTOP_PACKAGE
        clock = 2_000_000_000L
        ctrl.on529Queued(ctrl.beginLaunch(home), true, true)
        ctrl.on529Result("other", 100000, "success")
        frameTime = 2_000_000_001L
        tick()
        assertNull(flow.value!!.projectionSource)
        clock = 2_000_000_002L
        ctrl.on529Result(home, 100000, "success")
        tick()
        assertNull(flow.value!!.projectionSource)
        frameTime = 2_000_000_003L
        tick()
        // 智慧桌面本身无旧页过渡，确认后首帧立即揭幕
        assertEquals(home, flow.value!!.projectionSource)
        ctrl.onProjectionPaused()
        assertNull(flow.value!!.projectionSource)
        // 532 Background=true 取消本次 529 启动回到融合页；随后无 529 启动时收到 532 Background=false 应无条件揭开投屏层
        ctrl.on529Queued(ctrl.beginLaunch(home), true, true)
        ctrl.on532BackgroundChanged(true)
        assertNull(flow.value!!.projectionSource)
        ctrl.on532BackgroundChanged(false)
        assertEquals(FusionDesktopController.EXTERNAL_FOREGROUND_SOURCE, flow.value!!.projectionSource)
        ctrl.on532BackgroundChanged(true)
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

    @Test fun foreground532AndShakeToCastRevealProjectionWhileInvalidListDoesNot() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val ctrl = FusionDesktopController(1, null, flow) { true }
        ctrl.on532BackgroundChanged(true)
        ctrl.onDmsdp528Received("""[{"package":123}]""".encodeToByteArray(), null)
        assertFalse(ctrl.hasApps)
        assertNull(flow.value!!.projectionSource)
        // 532 AuthorizedData：Authorized=false（未授权）拉起投屏页，Authorized=true（已授权）回融合页
        ctrl.on532BackgroundChanged(
            background = false,
            rawPayload = """{"AuthorizedData":"{\"Authorized\":false}"}""",
            form = "AuthorizedData",
            authorized = false,
        )
        assertEquals(FusionDesktopController.EXTERNAL_FOREGROUND_SOURCE, flow.value!!.projectionSource)
        ctrl.on532BackgroundChanged(
            background = true,
            rawPayload = """{"AuthorizedData":"{\"Authorized\":true}"}""",
            form = "AuthorizedData",
            authorized = true,
        )
        assertNull(flow.value!!.projectionSource)
        // 532 Background=false 无条件揭开投屏层
        ctrl.on532BackgroundChanged(false, """{"ProjectAction":{"Background":false}}""")
        assertEquals(FusionDesktopController.EXTERNAL_FOREGROUND_SOURCE, flow.value!!.projectionSource)
        // Background=true 保留回融合页逻辑
        ctrl.on532BackgroundChanged(true, """{"ProjectAction":{"Background":true}}""")
        assertNull(flow.value!!.projectionSource)
        // 摇一摇流转：手机侧直接把高德推到前台（533/537）无条件揭开投屏层
        ctrl.onExternalForegroundApp("com.amap.hmapp", source = "533", enteringForeground = true)
        assertEquals("com.amap.hmapp", flow.value!!.projectionSource)
        ctrl.onDmsdp528Received("""[{"packageName":"com.example.nav"}]""".encodeToByteArray(), null)
        assertEquals("com.amap.hmapp", flow.value!!.projectionSource)
        ctrl.returnHomeIfShowing("com.example.old", "旧 Home 超时")
        assertEquals("com.amap.hmapp", flow.value!!.projectionSource)
        ctrl.returnHomeIfShowing("com.amap.hmapp", "550 Home 超时")
        assertNull(flow.value!!.projectionSource)
        ctrl.onExternalForegroundApp("com.amap.hmapp", source = "533", enteringForeground = true)
        ctrl.showOverlay(2)
        assertEquals("com.amap.hmapp", flow.value!!.projectionSource)
        ctrl.showOverlay(1)
        assertNull(flow.value!!.projectionSource)
        // 537 前台应用切换 JSON 解析与揭层
        val (pkg537, entering537) = FusionDesktopController.parse537ForegroundChange("""{"AppPackage":"com.amap.hmapp","Status":1}""")
        assertEquals("com.amap.hmapp", pkg537)
        assertTrue(entering537)
        ctrl.onExternalForegroundApp(pkg537, source = "537", enteringForeground = entering537)
        assertEquals("com.amap.hmapp", flow.value!!.projectionSource)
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
        assertTrue(feed(frame.copy(attempts = listOf(valid.copy(succeeded = false)))).receipts528.isEmpty())
        assertTrue(feed(frame.copy(frameType = 529)).receipts528.isEmpty())
        assertTrue(feed(frame.copy(frameType = 515)).receipts528.isEmpty())
        assertTrue(flow.value!!.receivedMedia)
        assertFalse(ctrl.hasApps)
        assertFalse(ctrl.listLoaded)
        assertEquals(listOf("all"), feed(frame).receipts528)
        assertTrue(ctrl.listLoaded)
        assertTrue(ctrl.hasApps)
    }

    @Test fun parsesFusionSocket515MediaWithIncrementalProgressAndCover() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val ctrl = FusionDesktopController(12, null, flow) { true }
        ctrl.activateIfFusion()
        assertNull(flow.value!!.media)

        fun feed515(seq: Int, json: String): FusionSocketDispatch {
            val dec = FusionAppSocketProbe.DecryptAttempt(
                FusionAppSocketProbe.CipherMode.AES_GCM_128, true, true, json, "", null, null,
            )
            val frame = FusionAppSocketProbe.FrameReport(seq, 515, json.length, "BE", "", "", json.length, "", "", listOf(dec))
            return ctrl.onSocketData(FusionAppSocketProbe.FeedReport(json.length + 20, "", listOf(frame), 0))
        }

        // 首帧曲目：Status=3 播放中
        val r1 = feed515(1, """{"MediaData":{"Name":"晴天","Artist":"周杰伦","Status":3,"TotalTime":269,"ElapsedTime":12,"AppName":"华为音乐"}}""")
        assertEquals(1, r1.media515.size)
        assertTrue(r1.media515.single().trackChanged)
        assertTrue(r1.media515.single().trackOrStatusChanged)
        val m1 = flow.value!!.media!!
        assertEquals("晴天", m1.name)
        assertEquals("周杰伦", m1.artist)
        assertEquals(3, m1.status)
        assertTrue(m1.playing)
        assertEquals(12, m1.elapsedSec)
        assertEquals(269, m1.totalSec)
        assertNull(m1.coverBytes)

        // 第二帧封面（Base64）+ 进度，保留歌名/歌手/总时长
        val fakeCover = ByteArray(32) { (it + 7).toByte() }
        val coverB64 = Base64.encode(fakeCover)
        val r2 = feed515(2, """{"MediaData":{"ElapsedTime":13,"AlbumArtIcon":"$coverB64"}}""")
        assertFalse(r2.media515.single().trackChanged)
        val m2 = flow.value!!.media!!
        assertEquals("晴天", m2.name)
        assertEquals(13, m2.elapsedSec)
        assertEquals(269, m2.totalSec)
        assertTrue(m2.coverBytes?.contentEquals(fakeCover) == true)

        // 第三帧纯进度，保留封面
        feed515(3, """{"MediaData":{"ElapsedTime":14}}""")
        assertEquals(14, flow.value!!.media!!.elapsedSec)
        assertTrue(flow.value!!.media!!.coverBytes?.contentEquals(fakeCover) == true)

        // 复现实测酷狗场景：同曲后续状态帧带全量键但 AlbumArtIcon=[]（0字节），绝不能把已收到封面清成 null
        feed515(
            4,
            """{"MediaData":{"Name":"晴天","Artist":"周杰伦","AlbumName":"叶惠美","AlbumArtURL":"https://img.example/cover.jpg","Status":3,"TotalTime":269,"ElapsedTime":15,"AppName":"酷狗音乐","AppPackageName":"com.kugou.hmmusic","AlbumArtIcon":[],"AppIcon":[]}}""",
        )
        assertTrue(flow.value!!.media!!.coverBytes?.contentEquals(fakeCover) == true)
        assertEquals("https://img.example/cover.jpg", flow.value!!.media!!.albumArtUrl)
        assertEquals("com.kugou.hmmusic", flow.value!!.media!!.appPackage)

        // 切新歌且新歌帧暂未带封面（AlbumArtIcon=[]）：清空旧歌封面，避免张冠李戴
        feed515(
            5,
            """{"MediaData":{"Name":"七里香","Artist":"周杰伦","Status":3,"TotalTime":299,"ElapsedTime":0,"AlbumArtIcon":[]}}""",
        )
        assertEquals("七里香", flow.value!!.media!!.name)
        assertNull(flow.value!!.media!!.coverBytes)

        // 停止：Status=1 -> playing=false
        val r6 = feed515(6, """{"MediaData":{"Status":1}}""")
        assertTrue(r6.media515.single().trackOrStatusChanged)
        assertFalse(flow.value!!.media!!.playing)
        assertEquals(1, flow.value!!.media!!.status)

        // 无任务：Status=0 -> 清空媒体栏不留假数据
        feed515(7, """{"MediaData":{"Status":0}}""")
        assertNull(flow.value!!.media)
    }

    @Test fun onlyIdentical531PhoneDataRequestsReuseConsentOnBothChannels() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        var granted = false
        val ctrl = FusionDesktopController(13, null, flow, hasPhoneDataGrant = { granted }) { true }
        ctrl.activateIfFusion()
        val scope = "允许后，HUAWEI HiCar连接中的设备 (如仪表/中控屏) 可访问手机通话、位置信息、日程日历数据。"
        fun receive(sub: String = scope, first: String = "允许", canReply: Boolean = true) =
            ctrl.onDmsdp531Message(
                1000, 2, 0, "HUAWEI HiCar", null, "是否允许访问手机数据？", sub, null,
                "com.huawei.hmos.hicar", first, "暂不", "不再提醒", canReply,
            )
        assertEquals(Message531Decision.ASK, receive())
        assertTrue(flow.value!!.messages.single().isPhoneDataRequest)
        granted = true
        assertEquals(Message531Decision.ALLOW_REMEMBERED, receive())
        assertTrue(flow.value!!.messages.isEmpty())
        assertEquals(Message531Decision.ASK, receive(sub = "请求新增权限"))
        assertEquals(Message531Decision.ASK, receive(first = "拒绝"))
        assertEquals(Message531Decision.ASK, receive(canReply = false))

        fun socket(pkg: String): FusionMessage531Event {
            val json = """{"MessageData":{"Status":0,"Type":2,"Id":1000,"AppName":"HUAWEI HiCar","AppPackage":"$pkg","MainText":"是否允许访问手机数据？","SubText":"$scope","Button1":"允许","Button2":"暂不","Button3":"不再提醒"}}"""
            val decoded = FusionAppSocketProbe.DecryptAttempt(
                FusionAppSocketProbe.CipherMode.AES_GCM_128, true, true, json, "", null, null,
            )
            val frame = FusionAppSocketProbe.FrameReport(1, 531, json.length, "BE", "", "", json.length, "", "", listOf(decoded))
            return ctrl.onSocketData(FusionAppSocketProbe.FeedReport(json.length + 20, "", listOf(frame), 0)).message531.single()
        }
        assertFalse(socket("other.app").remembered)
        assertTrue(socket("com.huawei.hmos.hicar").remembered)
        assertTrue(flow.value!!.messages.isEmpty())
        granted = false
        assertFalse(socket("com.huawei.hmos.hicar").remembered)
        assertTrue(flow.value!!.messages.single().needsUserConfirmation)
    }

    @Test fun parsesFusionSocket530SceneAnd531AuthDialog() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val ctrl = FusionDesktopController(13, null, flow) { true }
        ctrl.activateIfFusion()

        fun feedFrame(seq: Int, type: Int, json: String): FusionSocketDispatch {
            val dec = FusionAppSocketProbe.DecryptAttempt(
                FusionAppSocketProbe.CipherMode.AES_GCM_128, true, true, json, "", null, null,
            )
            val frame = FusionAppSocketProbe.FrameReport(seq, type, json.length, "BE", "", "", json.length, "", "", listOf(dec))
            return ctrl.onSocketData(FusionAppSocketProbe.FeedReport(json.length + 20, "", listOf(frame), 0))
        }

        // 530 天气场景创建 + 应答 JSON
        val s1 = feedFrame(
            1,
            530,
            """{"ScenceData":{"Type":2,"Status":0,"Id":7867,"AppName":"天气","AppPackage":"com.huawei.hicar","MainText":"26℃","SubText":"多云 28℃/19℃","OptText":"南山区","AppIcon":[1,2,3,4]}}""",
        )
        assertEquals(1, s1.scene530.size)
        assertEquals(1, flow.value!!.scenes.size)
        assertTrue(flow.value!!.scenes.single().hasDisplayInfo)
        assertEquals("26℃", flow.value!!.scenes.single().mainText)
        assertEquals("南山区", flow.value!!.scenes.single().optText)
        assertEquals(4, flow.value!!.scenes.single().appIconBytesLen)
        // 日历场景(Type=1) 与天气并存，移除天气后仅保留日历
        feedFrame(
            10,
            530,
            """{"ScenceData":{"Type":1,"Status":0,"Id":9001,"Title":"周例会","MainText":"周例会","SubText":"14:00-15:00","OptText":"A栋301"}}""",
        )
        assertEquals(2, flow.value!!.scenes.size)
        assertEquals(
            """{"ScenceDataResp":{"RespCode":100000,"Id":7867,"Type":2,"CardClick":false}}""",
            FusionScene530Parser.buildRespJson(7867, 2, cardClick = false),
        )
        // 530 Status=1 移除
        feedFrame(2, 530, """{"ScenceData":{"Type":2,"Status":1,"Id":7867}}""")
        assertEquals(1, flow.value!!.scenes.size)
        assertEquals(1, flow.value!!.scenes.single().type)

        // 531 Type=2 授权确认弹框（官方 String 按钮与对象按钮均兼容，兼容实测 Title 为空但带 AppName/AppIcon 场景）
        val m1 = feedFrame(
            3,
            531,
            """{"MessageData":{"Status":0,"Type":2,"Id":1020,"AppName":"HUAWEI HiCar","AppPackage":"com.huawei.hmos.hicar","MainText":"是否允许访问手机数据？","SubText":"允许后车机可显示通话信息","Button1":"允许","Button2":"暂不","Button3":"不再提醒"}}""",
        )
        assertEquals(1, m1.message531.size)
        val item = flow.value!!.messages.single()
        assertTrue(item.needsUserConfirmation)
        assertEquals("HUAWEI HiCar", item.appName)
        assertEquals("允许", item.button1)
        assertEquals("暂不", item.button2)
        assertEquals("不再提醒", item.button3)
        assertEquals(
            """{"MessageDataResp":{"RespCode":100000,"Id":1020,"Type":2,"Button1":true,"Button2":false,"Button3":false}}""",
            FusionMessage531Parser.buildRespJson(1020, 2, clickedButtonIndex = 1),
        )
        ctrl.dismissMessage531(1020)
        assertTrue(flow.value!!.messages.isEmpty())

        // 531 Type=1 普通通知或 Type=2 无按钮均不弹窗（needsUserConfirmation=false）
        feedFrame(
            4,
            531,
            """{"MessageData":{"Status":0,"Type":1,"Id":1021,"Title":"低电量提醒","MainText":"手机电量不足10%"}}""",
        )
        assertFalse(flow.value!!.messages.single().needsUserConfirmation)
        ctrl.dismissMessage531(1021)

        // DMSDP 531 确认弹框同步入队与 Status=1 移除
        assertEquals(
            Message531Decision.ASK,
            ctrl.onDmsdp531Message(
                id = 1022,
                msgType = 2,
                status = 0,
                appName = "HUAWEI HiCar",
                title = null,
                mainText = "是否允许访问手机数据？",
                subText = null,
                optText = null,
                appPackage = "com.huawei.hmos.hicar",
                button1 = "允许",
                button2 = "暂不",
                button3 = null,
            ),
        )
        assertEquals(1022, flow.value!!.messages.single().id)
        assertEquals(
            Message531Decision.IGNORE,
            ctrl.onDmsdp531Message(
                id = 1022,
                msgType = 2,
                status = 1,
                appName = null,
                title = null,
                mainText = null,
                subText = null,
                optText = null,
                appPackage = null,
                button1 = null,
                button2 = null,
                button3 = null,
            ),
        )
        assertTrue(flow.value!!.messages.isEmpty())
    }

    @Test fun policy533MatchesHiCarDesktopSdkBranches() {
        val mapsInstalled = Protocol533Policy.evaluate(status = 1, appType = "video", huaweiCarMapsInstalled = true)
        assertEquals(30, mapsInstalled.delayBuffer)
        assertTrue(mapsInstalled.huaweiCarMapsInstalled)

        val videoFg = Protocol533Policy.evaluate(status = 1, appType = "video", huaweiCarMapsInstalled = false)
        assertEquals(5, videoFg.delayBuffer)
        assertTrue(videoFg.isVideoForeground)

        val nonVideo = Protocol533Policy.evaluate(status = 1, appType = "music", huaweiCarMapsInstalled = false)
        assertEquals(20, nonVideo.delayBuffer)
        assertFalse(nonVideo.isVideoForeground)

        val videoExit = Protocol533Policy.evaluate(status = 0, appType = "video", huaweiCarMapsInstalled = false)
        assertEquals(20, videoExit.delayBuffer)
        assertFalse(videoExit.isVideoForeground)
    }

    @Test fun reset545ClearsAppsIconsAndTriggersRefresh() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val ctrl = FusionDesktopController(14, null, flow) { true }
        ctrl.activateIfFusion()
        ctrl.onDmsdp528Received("""{"RequestAppResp":{"TotalNum":2,"App":[{"AppPackage":"a","AppName":"甲"},{"AppPackage":"b","AppName":"乙"}]}}""".encodeToByteArray(), null)
        assertEquals(2, flow.value!!.apps.size)
        assertTrue(flow.value!!.listLoaded)

        var refreshed = false
        val (beforeApps, beforeIcons) = ctrl.onResetSdkData(
            clearMemoryIcons = { 7 },
            onRefreshApps = { refreshed = true },
        )
        assertEquals(2, beforeApps)
        assertEquals(7, beforeIcons)
        assertTrue(refreshed)
        assertTrue(flow.value!!.apps.isEmpty())
        assertFalse(flow.value!!.listLoaded)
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

    @Test fun drivingModeLocksParkOnlyAppsAndClearsOnParkOrUnplug() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val tasks = mutableListOf<() -> Unit>()
        var clock = 1_000_000L
        val ctrl = FusionDesktopController(
            10, null, flow,
            schedule = { _, task -> tasks += task },
            now = { clock },
            is506Plugged = { true },
            isFusionActive = { true },
        )
        ctrl.activateIfFusion()
        ctrl.onControlReady()
        val json = """
            {"RequestAppResp":{"TotalNum":2,"App":[
              {"AppPackage":"com.amap.hmapp","AppName":"高德地图","AppType":2},
              {"AppPackage":"yylx.danmaku.bili","AppName":"哔哩哔哩","AppType":6}
            ]}}
        """.trimIndent()
        assertEquals("all", ctrl.onDmsdp528Received(json.encodeToByteArray(), null))
        assertFalse(flow.value!!.apps[0].isParkOnly)
        assertTrue(flow.value!!.apps[1].isParkOnly)
        assertTrue(flow.value!!.drivingRestrictionEnabled)
        assertFalse(flow.value!!.isDrivingRestricted)

        val sent = mutableListOf<String>()
        // 行车中（506 插通 + D 档）：娱乐类被拦截并提示，导航类正常启动
        ctrl.onDrivingStateChanged(ProjectionDrivingMode.DRIVING, enabled506 = true)
        assertTrue(flow.value!!.isDrivingRestricted)
        ctrl.requestLaunch("yylx.danmaku.bili") { sent += "bili" }
        assertTrue(sent.isEmpty())
        assertEquals(FusionDesktopController.PARK_ONLY_NOTICE, flow.value!!.launchNotice)
        // 2.5s 后自动清掉提示
        tasks.last().invoke()
        assertNull(flow.value!!.launchNotice)

        ctrl.requestLaunch("com.amap.hmapp") { sent += "amap" }
        assertEquals(listOf("amap"), sent)
        // 切回 P 档：解锁并放行娱乐类
        ctrl.onDrivingStateChanged(ProjectionDrivingMode.DRIVING, enabled506 = true)
        ctrl.requestLaunch("yylx.danmaku.bili") { sent += "bili-blocked" }
        assertEquals(FusionDesktopController.PARK_ONLY_NOTICE, flow.value!!.launchNotice)
        ctrl.onDrivingStateChanged(ProjectionDrivingMode.PARKING, enabled506 = true)
        assertFalse(flow.value!!.isDrivingRestricted)
        assertNull(flow.value!!.launchNotice)
        ctrl.requestLaunch("yylx.danmaku.bili") { sent += "bili-park" }
        assertEquals(listOf("amap", "bili-park"), sent)

        // 拔出 506：即使仍在 D 档也解除限制与 P 标
        ctrl.onDrivingStateChanged(ProjectionDrivingMode.DRIVING, enabled506 = false)
        assertFalse(flow.value!!.drivingRestrictionEnabled)
        assertFalse(flow.value!!.isDrivingRestricted)
        clock += 5_000_000_000L
        ctrl.requestLaunch("yylx.danmaku.bili") { sent += "bili-unplugged" }
        assertEquals(listOf("amap", "bili-park", "bili-unplugged"), sent)
    }

    @Test fun earlyClicksWaitForBothControlAndVideoReadyAndErrorsAutoDismiss() {
        val flow = MutableStateFlow<FusionPresentation?>(null)
        val tasks = mutableListOf<() -> Unit>()
        val ctrl = FusionDesktopController(
            11, null, flow,
            schedule = { _, task -> tasks += task },
            requireVideoReady = true,
            isFusionActive = { true },
        )
        ctrl.activateIfFusion()
        val sent = mutableListOf<String>()
        ctrl.requestLaunch("com.amap.hmapp") { sent += "amap" }
        assertTrue(sent.isEmpty())
        ctrl.onControlReady()
        assertTrue(sent.isEmpty(), "仅有控制通道、视频尚未就绪时不应提前发 529")
        ctrl.onVideoReady()
        assertEquals(listOf("amap"), sent)

        // 529 失败应给出友好提示（不含内部 529 字样）并在 2.5s 后自动消失
        ctrl.on529Result("com.amap.hmapp", 100001, "busy")
        assertNotNull(flow.value!!.launchNotice)
        assertFalse("529" in flow.value!!.launchNotice!!)
        tasks.last().invoke()
        assertNull(flow.value!!.launchNotice)
    }
}
