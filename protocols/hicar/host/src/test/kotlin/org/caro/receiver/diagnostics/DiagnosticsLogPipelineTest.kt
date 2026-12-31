package org.caro.receiver.diagnostics

import org.caro.receiver.projection.HiCarProjectionBackend
import org.caro.receiver.projection.api.ProjectionLogProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsLogPipelineTest {
    @Test fun repeatedBroadcastsAndSystemAudioNoise() {
        val summary = org.caro.receiver.platform.log.BroadcastSummary()
        assertTrue(summary.record("demo", "a", 0) != null)
        assertEquals(null, summary.record("demo", "b", 100))
        assertEquals(null, summary.record("demo", "a", 1000))
        assertTrue("累计=3" in summary.record("demo", "b", 1100)!!)
        val line = "01-01 00:00:00.000  123  456 I AudioSystem: getLatency()"
        assertTrue(DiagnosticsLogPipeline.audioSystemNoise(line))
        assertFalse(DiagnosticsLogPipeline.audioSystemNoise(line.replace(" I ", " E ")))
    }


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
    fun redactsQuotedSsidPasswordChineseAndEscapedCharsCompletelyWithoutTailLeak() {
        val rawSsid = """东叔的 车机 "5G" 热点, (测试)\A"""
        val rawPass = """a b "c" \d, ); 密码=999"""
        val line = "12-14 00:35:00.123  1200  1201 I CarO-HostHotspot: 设备热点探测：第4路 SoftApConfiguration：" +
            "有候选或状态，SSID=${DiagnosticsLogPipeline.quoteFieldValue(rawSsid)}，" +
            "密码=${DiagnosticsLogPipeline.quoteFieldValue(rawPass)}，" +
            "安全类型=WPA2_PSK，5 GHz，BSSID=AA:BB:CC:DD:EE:FF，IP=192.168.43.1，接口=ap0"
        val parsed = DiagnosticsLogPipeline.parseLine(line, allProfiles)

        val redacted = parsed.formatted(redact = true)
        assertFalse("东叔的" in redacted)
        assertTrue("设备热点探测" in redacted)
        assertFalse("5G" in redacted)
        assertFalse("测试" in redacted)
        assertFalse("a b" in redacted)
        assertFalse("999" in redacted)
        assertFalse("AA:BB:CC:DD:EE:FF" in redacted)
        assertFalse("192.168.43.1" in redacted)
        assertTrue("""SSID="<已脱敏>"""" in redacted)
        assertTrue("""密码="<已脱敏>"""" in redacted)
        assertTrue("BSSID=AA:**:**:**:EE:FF" in redacted)
        assertTrue("IP=192.168.*.*" in redacted)
        assertTrue("安全类型=WPA2_PSK" in redacted)
        assertTrue("接口=ap0" in redacted)

        val raw = parsed.formatted(redact = false)
        assertTrue("东叔的" in raw)
        assertTrue("a b" in raw)
        assertTrue("AA:BB:CC:DD:EE:FF" in raw)
        assertTrue("192.168.43.1" in raw)
    }

    @Test
    fun redactsHyphenAndCompactMacChineseLabelsBracketSsidAndUnclosedQuote() {
        val line = "MAC=8c-11-22-33-44-55 原始MAC=8C1122334455 热点名称：\"车机 热点 2.4G\" 热点密码：\"sec ret!\" " +
            "已发现系统热点「客厅 投影仪」 未闭合SSID=\"broken tail secret"
        val redacted = DiagnosticsLogPipeline.redactSensitive(line)
        assertFalse("8c-11-22-33-44-55" in redacted)
        assertFalse("8C1122334455" in redacted)
        assertFalse("车机 热点" in redacted)
        assertFalse("sec ret" in redacted)
        assertFalse("客厅 投影仪" in redacted)
        assertFalse("broken" in redacted)
        assertFalse("secret" in redacted)
        assertTrue("MAC=8c:**:**:**:44:55" in redacted)
        assertTrue("原始MAC=8C:**:**:**:44:55" in redacted)
        assertTrue("已发现系统热点「<已脱敏>」" in redacted)
    }

    @Test
    fun preservesPlaceholderMacEmptySsidAndUnreadablePasswordStatus() {
        val line = "12-14 00:35:01.000  1200  1201 I CarO-BtAddress: 蓝牙MAC探测：1 BluetoothAdapter：" +
            "硬排除 MAC=02:00:00:00:00:00（系统占位），00:00:00:00:00:00，FF:FF:FF:FF:FF:FF；无SSID；已设密码（未取得明文）；密码状态未知"
        val parsed = DiagnosticsLogPipeline.parseLine(line, allProfiles)
        val redacted = parsed.formatted(redact = true)
        assertTrue("02:00:00:00:00:00" in redacted)
        assertTrue("00:00:00:00:00:00" in redacted)
        assertTrue("FF:FF:FF:FF:FF:FF" in redacted)
        assertTrue("无SSID" in redacted)
        assertTrue("已设密码（未取得明文）" in redacted)
        assertTrue("密码状态未知" in redacted)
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

    @Test
    fun redactsTruncatedCallMetaPhonesPinsQrKeysAndCompactBtMac() {
        val truncated516 = """RECV 516 {"CallData":{"ContactName":"张三丰","RemoteNumber":"+86-138-0013-8000"""
        val r516 = DiagnosticsLogPipeline.redactSensitive(truncated516)
        assertFalse("张三丰" in r516)
        assertFalse("138" in r516)
        assertFalse("8000" in r516)

        val secrets = """pin=135724 qr=hicar://devicename=CarO&mac=AA:BB:CC:DD:EE:FF&pin=135724 sessionKey=ABCDEF0123456789 btMac=AABBCCDDEEFF tel=0755-88886666 +86 139 1234 5678"""
        val rSec = DiagnosticsLogPipeline.redactSensitive(secrets)
        assertFalse("135724" in rSec)
        assertFalse("ABCDEF0123456789" in rSec)
        assertFalse("AABBCCDDEEFF" in rSec)
        assertFalse("88886666" in rSec)
        assertFalse("139 1234 5678" in rSec)
        assertTrue("hicar://<已脱敏>" in rSec)
    }

    @Test
    fun redactsDeviceNamesPlainPinCodesAndSignedUrlsWithoutMaskingCarODeviceName() {
        // 这些格式来自真实日志泄露行（按 SECURITY.md 使用合成值替代真实姓名/PIN/签名）。
        val deviceJson = """12-24 07:18:56.352 I [HiCar] RX payload={"batteryLevel":100,"device":{"deviceName":"测试用户的Mate 70 Pro+","modelName":"nova 9 Pro"}}"""
        val rJson = DiagnosticsLogPipeline.redactSensitive(deviceJson)
        assertFalse("测试用户" in rJson)
        assertTrue(""""deviceName":"***"""" in rJson)

        val btJson = """12-16 18:48:39.395 I [HiCar] TX payload={"deviceName":"测试用户的Mate 70 Pro+","btName":"测试用户的Mate 70 Pro+"}"""
        val rBtJson = DiagnosticsLogPipeline.redactSensitive(btJson)
        assertFalse("测试用户" in rBtJson)
        assertTrue(""""deviceName":"***"""" in rBtJson)
        assertTrue(""""btName":"***"""" in rBtJson)

        val escapedJson = """raw={"data":"{\"deviceName\":\"测试用户的Mate 70 Pro+\",\"btName\":\"测试用户的Mate 70 Pro+\"}"}"""
        val rEscaped = DiagnosticsLogPipeline.redactSensitive(escapedJson)
        assertFalse("测试用户" in rEscaped)
        assertTrue("""\"deviceName\":\"***\"""" in rEscaped)
        assertTrue("""\"btName\":\"***\"""" in rEscaped)

        val deviceKv = "12-24 07:18:33.852 I [HiCar] CAR_BRAND 初始化声明解析：source=default brand=CarO " +
            "deviceName=测试用户的Mate 70 Pro+ utf8Bytes=120 btName=测试用户的Mate 70 Pro+"
        val rKv = DiagnosticsLogPipeline.redactSensitive(deviceKv)
        assertFalse("测试用户" in rKv)
        assertTrue("deviceName=*** utf8Bytes=120" in rKv)
        assertTrue("btName=***" in rKv)
        val quotedKv = """deviceName="测试用户的Mate 70 Pro+" btName="测试用户的Mate 70 Pro+" """
        val rQuotedKv = DiagnosticsLogPipeline.redactSensitive(quotedKv)
        assertFalse("测试用户" in rQuotedKv)
        assertTrue("""deviceName="***"""" in rQuotedKv)
        assertTrue("""btName="***"""" in rQuotedKv)
        // 白名单：deviceName=CarO 必须保持原样。
        val caroKv = "CAR_BRAND 初始化声明解析：source=default brand=CarO deviceName=CarO utf8Bytes=4"
        assertEquals(caroKv, DiagnosticsLogPipeline.redactSensitive(caroKv))
        assertTrue(""""deviceName":"CarO"""" in DiagnosticsLogPipeline.redactSensitive("""{"deviceName":"CarO"}"""))
        assertTrue(""""btName":"***"""" in DiagnosticsLogPipeline.redactSensitive("""{"btName":"CarO"}"""))

        val pinPlain = """12-24 07:18:38.415 I [HiCar] raw={"usb_connection":false,"plain_pin_code":"246810"}"""
        val rPinPlain = DiagnosticsLogPipeline.redactSensitive(pinPlain)
        assertFalse("246810" in rPinPlain)
        assertTrue(""""plain_pin_code":"<已脱敏>"""" in rPinPlain)

        val pinCode = """12-24 07:18:38.415 I [HiCar] raw={"pin_code":"135790"}"""
        val rPinCode = DiagnosticsLogPipeline.redactSensitive(pinCode)
        assertFalse("135790" in rPinCode)
        assertTrue(""""pin_code":"<已脱敏>"""" in rPinCode)

        val pinEscaped = """raw={"is_manual_reconnect":false,\"plain_pin_code\":\"864209\"}"""
        val rPinEscaped = DiagnosticsLogPipeline.redactSensitive(pinEscaped)
        assertFalse("864209" in rPinEscaped)
        assertTrue("""\"plain_pin_code\":\"<已脱敏>\"""" in rPinEscaped)

        val signedUrl = "12-24 07:17:47.964 W [App] 检查更新尝试失败（GITEE GITEE_README）：拒绝不安全的更新地址或跨站重定向：" +
            "https://raw.giteeusercontent.com/Car_O/CarO/raw/master/%E6%B5%8B%E8%AF%95%E7%89%88/README.md?signature=TEST_SIGNATURE_VALUE&foo=1"
        val rSigned = DiagnosticsLogPipeline.redactSensitive(signedUrl)
        assertFalse("TEST_SIGNATURE_VALUE" in rSigned)
        assertTrue("?signature=***&foo=1" in rSigned)
        assertTrue("&signature=***" in DiagnosticsLogPipeline.redactSensitive("https://example.com/a?x=1&signature=TEST_SIGNATURE_VALUE"))
    }
}
