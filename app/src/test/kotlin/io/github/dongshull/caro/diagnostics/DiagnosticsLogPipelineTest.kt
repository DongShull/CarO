package io.github.dongshull.caro.diagnostics

import io.github.dongshull.caro.projection.HiCarProjectionBackend
import io.github.dongshull.caro.projection.api.ProjectionLogProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsLogPipelineTest {

    private val carPlayProfile = ProjectionLogProfile(
        channelId = "carplay",
        badge = "CarPlay",
        tagPrefixes = setOf("CarO-CarPlay", "xcertplay", "DiPlay", "Ch341UsbHost"),
    )

    private val carLinkProfile = ProjectionLogProfile(
        channelId = "carlink",
        badge = "CarLink",
        tagPrefixes = setOf("CarO-CarLink", "ICCOA"),
    )

    private val allProfiles = listOf(HiCarProjectionBackend.LOG_PROFILE, carPlayProfile, carLinkProfile)

    @Test
    fun bluetoothProbeTimeoutIsInformational() {
        val parsed = DiagnosticsLogPipeline.parseLine(
            "11-30 09:00:01.001  1200  1201 I CarO-BtAddress: 蓝牙MAC探测：6 已授权 ADB dumpsys：超时，不计票",
            allProfiles,
        )
        assertFalse(parsed.isAnomaly)
        assertTrue(parsed.formatted(true).contains("超时，不计票"))
    }

    @Test
    fun hostHotspotProbeDenialAndFailureAreInformationalAndRedactSsid() {
        val denied = DiagnosticsLogPipeline.parseLine(
            "11-30 09:00:01.050  1200  1201 I CarO-HostHotspot: 设备热点探测：第5路 /data/misc/wifi/SoftAp.conf：无权限，密码状态未知",
            allProfiles,
        )
        assertFalse(denied.isAnomaly)

        val reuse = DiagnosticsLogPipeline.parseLine(
            "11-30 09:00:01.060  1200  1201 I CarO-HostHotspot: 设备热点探测：第1路 WifiManager 系统热点配置：有候选或状态，SSID=MyHomeAP，取得密码（14 字符）",
            allProfiles,
        )
        assertFalse(reuse.isAnomaly)
        assertFalse("MyHomeAP" in reuse.formatted(redact = true))
        assertTrue("MyHomeAP" in reuse.formatted(redact = false))
    }

    @Test
    fun diagnosticDecisionLogsAreInformationalAndNeverTriggerFalseAnomaly() {
        val perm = DiagnosticsLogPipeline.parseLine(
            "11-30 09:00:01.070  1200  1201 I CarO-Diag: 运行诊断：权限体检：已就绪 4/6，待处理=MICROPHONE(MISSING)，SDK=30",
            allProfiles,
        )
        assertFalse(perm.isAnomaly)
        assertEquals("app", perm.channelId)

        val decision = DiagnosticsLogPipeline.parseLine(
            "11-30 09:00:01.080  1200  1201 I CarO-Diag: 决策记录：无线权限申请回调：未全部授予（PermissionsDenied）",
            allProfiles,
        )
        assertFalse(decision.isAnomaly)
    }

    @Test
    fun channelTabsDynamicallyIncludeFutureProtocolsLikeCarLink() {
        val tabs = DiagnosticsLogPipeline.channelTabs(allProfiles)
        assertEquals(listOf("all", "app", "hicar", "carplay", "carlink"), tabs.map { it.id })
        assertEquals(listOf("全部", "App", "HiCar", "CarPlay", "CarLink"), tabs.map { it.badge })
        assertFalse(tabs[0].isConnectionProtocol)
        assertFalse(tabs[1].isConnectionProtocol)
        assertTrue(tabs[2].isConnectionProtocol)
        assertTrue(tabs[3].isConnectionProtocol)
        assertTrue(tabs[4].isConnectionProtocol)
    }

    @Test
    fun classifiesAppHiCarCarPlayAndFutureCarLinkCleanly() {
        val appLine = DiagnosticsLogPipeline.parseLine(
            "11-30 09:00:01.001  1200  1201 I CarO-App: 应用冷启动：CarO 0.3.30",
            allProfiles,
        )
        assertEquals("app", appLine.channelId)
        assertEquals("App", appLine.channelBadge)
        assertFalse(appLine.isConnectionLog)
        assertTrue(appLine.formatted(true).contains("[App] 应用冷启动"))

        val hiCarLine = DiagnosticsLogPipeline.parseLine(
            "11-30 09:00:02.002  1200  1201 I CarO-Wireless: 无线投屏就绪",
            allProfiles,
        )
        assertEquals("hicar", hiCarLine.channelId)
        assertEquals("HiCar", hiCarLine.channelBadge)
        assertTrue(hiCarLine.isConnectionLog)
        assertTrue(hiCarLine.formatted(true).contains("[HiCar] 无线投屏就绪"))

        val carPlayLine = DiagnosticsLogPipeline.parseLine(
            "11-30 09:00:03.003  1200  1201 I DiPlay-VideoStats: video stats rx=60.0fps shown=59.8fps kbps=4200 decode p50=8ms",
            allProfiles,
        )
        assertEquals("carplay", carPlayLine.channelId)
        assertEquals("CarPlay", carPlayLine.channelBadge)
        assertTrue(carPlayLine.isConnectionLog)
        assertTrue(carPlayLine.formatted(true).contains("[CarPlay] 视频实时统计：接收 60.0fps · 上屏 59.8fps · 码率 4200kbps · 解码延迟中位数 8ms"))

        val carLinkLine = DiagnosticsLogPipeline.parseLine(
            "11-30 09:00:04.004  1200  1201 I ICCOA-Auth: handshake ok",
            allProfiles,
            customTranslator = { channelId, _, msg ->
                if (channelId == "carlink" && msg == "handshake ok") "ICCOA 握手成功" else null
            },
        )
        assertEquals("carlink", carLinkLine.channelId)
        assertEquals("CarLink", carLinkLine.channelBadge)
        assertTrue(carLinkLine.isConnectionLog)
        assertTrue(carLinkLine.formatted(true).contains("[CarLink]"))
        assertTrue(carLinkLine.formatted(true).contains("ICCOA 握手成功"))
    }

    @Test
    fun translatesKnownEnglishLogsAndPreservesUnknownEnglishVerbatim() {
        val mfi = DiagnosticsLogPipeline.parseLine(
            "11-30 09:01:00.100  1200  1201 I xcertplay-usb: mfi local offline ready protocolMajor=3 certificateBytes=607",
            allProfiles,
        )
        assertTrue(mfi.formatted(true).contains("连接服务已就绪（协议版本 v3）"))

        val airplay = DiagnosticsLogPipeline.parseLine(
            "11-30 09:01:01.200  1200  1201 I xcertplay-usb: airplay rx POST /pair-verify",
            allProfiles,
        )
        assertTrue(airplay.formatted(true).contains("AirPlay 收到请求：会话密钥校验（pair-verify）"))

        val fatal = DiagnosticsLogPipeline.parseLine(
            "11-30 09:01:02.300  1200  1201 E AndroidRuntime: FATAL EXCEPTION: CarO-LanShareClient",
            allProfiles,
        )
        assertEquals(DiagnosticsReport.LineKind.WARN, fatal.kind)
        assertTrue(fatal.formatted(true).contains("【致命崩溃】线程 CarO-LanShareClient 发生未捕获异常"))

        val unknown = DiagnosticsLogPipeline.parseLine(
            "11-30 09:01:03.400  1200  1201 D CustomVendorTag: opaque vendor diagnostic code=0x7f12",
            allProfiles,
        )
        assertTrue(unknown.formatted(true).contains("opaque vendor diagnostic code=0x7f12"))
    }

    @Test
    fun redactionToggleMasksSensitiveFieldsAndRawPreservesOriginal() {
        val raw = "11-30 09:02:00.001  1200  1201 I CarO-CarPlay: peer=AA:BB:CC:DD:EE:FF ip=192.168.43.18 " +
            "SSID=MyCarHotspot passphrase=SuperSecret99 publicKey=0123456789abcdef0123456789abcdef " +
            "lat=31.230416 phone=13812345678 loopback=127.0.0.1"
        val parsed = DiagnosticsLogPipeline.parseLine(raw, allProfiles)

        val masked = parsed.formatted(redact = true)
        assertFalse("AA:BB:CC:DD:EE:FF" in masked)
        assertTrue("AA:**:**:**:EE:FF" in masked)
        assertFalse("192.168.43.18" in masked)
        assertTrue("192.168.*.*" in masked)
        assertTrue("127.0.0.1" in masked)
        assertFalse("MyCarHotspot" in masked)
        assertFalse("SuperSecret99" in masked)
        assertFalse("0123456789abcdef0123456789abcdef" in masked)
        assertFalse("31.230416" in masked)
        assertFalse("13812345678" in masked)
        assertTrue("138****5678" in masked)

        val unmasked = parsed.formatted(redact = false)
        assertTrue("AA:BB:CC:DD:EE:FF" in unmasked)
        assertTrue("192.168.43.18" in unmasked)
        assertTrue("MyCarHotspot" in unmasked)
        assertTrue("SuperSecret99" in unmasked)
        assertTrue("0123456789abcdef0123456789abcdef" in unmasked)
        assertTrue("31.230416" in unmasked)
        assertTrue("13812345678" in unmasked)
    }

    @Test
    fun liveLogBufferExposesDualFormattedDisplayAndChannels() {
        val buf = LiveLogBuffer(maxLines = 5, profiles = allProfiles)
        buf.enqueueInitial(
            listOf(
                "11-30 09:03:00.001  1200  1201 I CarO-App: 主界面创建 ip=10.20.30.40",
                "11-30 09:03:00.002  1200  1201 I CarO-CarPlay: first frame rendered",
            ),
        )
        val snap = buf.drainAndSnapshot()
        assertEquals(2, snap.size)
        assertEquals("app", snap[0].channelId)
        assertTrue(snap[0].displayText(redact = true).contains("10.20.*.*"))
        assertTrue(snap[0].displayText(redact = false).contains("10.20.30.40"))
        assertEquals("carplay", snap[1].channelId)
        assertTrue(snap[1].displayText(redact = true).contains("[CarPlay] 视频解码：首帧画面已上屏"))
    }
}
