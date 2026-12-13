package io.github.dongshull.caro.diagnostics

import io.github.dongshull.caro.projection.HiCarProjectionBackend
import io.github.dongshull.caro.projection.api.ProjectionLogProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsLogPipelineTest {
    @kotlin.test.Test
    fun periodicAudioStatsDoNotRepeatOldAnomalies() {
        val stats = "[12] 通话已送进播放器 500 包（静音 0）；延迟 54ms；突发超限丢 40ms，放空 2 次，音轨欠载 3 次"
        kotlin.test.assertEquals(DiagnosticsLogPipeline.AnomalyLevel.NONE,
            DiagnosticsLogPipeline.detectAnomaly('I', stats, stats))
        kotlin.test.assertEquals(DiagnosticsLogPipeline.AnomalyLevel.WARN,
            DiagnosticsLogPipeline.detectAnomaly('W', stats, stats))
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
    fun redactionMasksIpv6HyphenatedMacAndEmail() {
        val raw = "peer=[2001:0db8:85a3:12:34:8a2e:0370:7334]:8080 " +
            "link=fe80:abcd::1234%wlan0 mapped=::ffff:192.168.1.42 " +
            "mac=3C-4D-5E-6F-9A-0B email=driver+test@example.com"
        val masked = "peer=[2001::****]:8080 link=fe80::**** mapped=::**** " +
            "mac=3C-**-**-**-9A-0B email=<已脱敏邮箱>"
        assertEquals(masked, DiagnosticsLogPipeline.redactSensitive(raw))
        assertEquals(masked, DiagnosticsLogPipeline.redactSensitive(masked))
        assertEquals(
            "12:34:56 2026-12-12 00-00-00-00-00-00",
            DiagnosticsLogPipeline.redactSensitive("12:34:56 2026-12-12 00-00-00-00-00-00"),
        )
    }

    @Test
    fun redactionMasksQuotedCredentialsAndShortSerialNumbers() {
        val raw = """SSID="My Car Wi-Fi" password='contains spaces' serial=abc42 ip=192.168.1.45 {"access_token":"abc-def"}"""
        val masked = DiagnosticsLogPipeline.redactSensitive(raw)
        assertFalse("My Car Wi-Fi" in masked)
        assertFalse("contains spaces" in masked)
        assertFalse("abc42" in masked)
        assertFalse("abc-def" in masked)
        assertTrue("192.168.*.*" in masked)
    }

    @Test
    fun liveLogBufferExposesDualFormattedDisplayAndChannels() {
        val buf = LiveLogBuffer(profiles = allProfiles)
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
    fun demotesAnonymousBluetoothServiceAccessButKeepsCallbackTimeout() {
        val notice = DiagnosticsLogPipeline.parseLine(
            "12-11 19:58:10.874  3210  3250 W BluetoothAdapter: getBluetoothService() called with no BluetoothManagerCallback",
            allProfiles,
        )
        assertEquals('D', notice.level)
        assertTrue(notice.isEnvNoise)
        assertFalse(notice.isAnomaly)
        val timeout = DiagnosticsLogPipeline.parseLine(
            "12-11 19:58:11.874  3210  3250 W BluetoothAdapter: BluetoothManagerCallback timed out",
            allProfiles,
        )
        assertEquals('W', timeout.level)
        assertTrue(timeout.isAnomaly)
    }

    @Test
    fun demotesVendorTrackSessionNoticesButKeepsActualErrors() {
        for (operation in listOf("start", "pause", "stop")) {
            val line = DiagnosticsLogPipeline.parseLine(
                "12-11 20:36:29.698  3210  3250 E AudioTrack: $operation():  notifyTrackSessionId 209",
                allProfiles,
            )
            assertEquals('D', line.level)
            assertTrue(line.isEnvNoise)
        }
        val failed = DiagnosticsLogPipeline.parseLine(
            "12-11 20:36:29.698  3210  3250 E AudioTrack: start(): notifyTrackSessionId failed",
            allProfiles,
        )
        assertEquals('E', failed.level)
        assertTrue(failed.isAnomaly)
    }

    @Test
    fun demotionRuleIsConsistentAcrossLevelsAndNonThreadtimeLines() {
        // 蓝牙无回调通知无论 W 还是 E 均一致降为 D；TrackSession 原本 V 级不被错升为 D。
        val btError = DiagnosticsLogPipeline.parseLine(
            "12-11 19:58:10.874  3210  3250 E BluetoothAdapter: getBluetoothService() called with no BluetoothManagerCallback",
            allProfiles,
        )
        assertEquals('D', btError.level)
        assertTrue(btError.isEnvNoise)

        val verboseTrack = DiagnosticsLogPipeline.parseLine(
            "12-11 20:36:29.698  3210  3250 V AudioTrack: start(): notifyTrackSessionId 209",
            allProfiles,
        )
        assertEquals('V', verboseTrack.level)
        assertTrue(verboseTrack.isEnvNoise)

        // 非 threadtime 简式日志同样遵循降级与噪声归类规则。
        val briefTrack = DiagnosticsLogPipeline.parseLine(
            "E/AudioTrack( 3210): start(): notifyTrackSessionId 209",
            allProfiles,
        )
        assertEquals('D', briefTrack.level)
        assertTrue(briefTrack.isEnvNoise)
        assertFalse(briefTrack.isAnomaly)
        assertTrue(briefTrack.formatted(true).contains("D/AudioTrack"))

        val briefBt = DiagnosticsLogPipeline.parseLine(
            "W/BluetoothAdapter: getBluetoothService() called with no BluetoothManagerCallback",
            allProfiles,
        )
        assertEquals('D', briefBt.level)
        assertTrue(briefBt.isEnvNoise)
        assertFalse(briefBt.isAnomaly)
    }

    @Test
    fun classifiesLogcatEofAndAudioFrameworkRoutineNoticesAsEnvNoise() {
        val eofMarker = DiagnosticsLogPipeline.parseLine(
            "===== 12-06 18:30:00.000 CarO 诊断记录：读系统日志的 logcat 退出了（系统日志管道中断（EOF）），5 秒后重连 =====",
            allProfiles,
        )
        assertFalse(eofMarker.isAnomaly)
        assertTrue(eofMarker.isEnvNoise)
        assertEquals(DiagnosticsLogPipeline.AnomalyCategory.ENV_NOISE, eofMarker.anomalyCategory)

        val audioTrackNotice = DiagnosticsLogPipeline.parseLine(
            "12-05 18:41:12.100  3210  3250 E AudioTrack: notifyTrackSessionId: sessionId=48",
            allProfiles,
        )
        assertFalse(audioTrackNotice.isAnomaly)
        assertTrue(audioTrackNotice.isEnvNoise)
        assertEquals(DiagnosticsReport.LineKind.NORMAL, audioTrackNotice.kind)

        val audioRecordNotice = DiagnosticsLogPipeline.parseLine(
            "12-05 18:42:05.200  3210  3251 E AudioRecord: createRecord_l isKaraokeUsbMicDisable=0",
            allProfiles,
        )
        assertFalse(audioRecordNotice.isAnomaly)
        assertTrue(audioRecordNotice.isEnvNoise)

        // 真正的 AudioTrack 报错仍然归类为应用异常，不能被误过滤。
        val realAudioError = DiagnosticsLogPipeline.parseLine(
            "12-05 18:43:00.300  3210  3252 E AudioTrack: obtainBuffer timed out (is the CPU pegged?)",
            allProfiles,
        )
        assertTrue(realAudioError.isAnomaly)
        assertFalse(realAudioError.isEnvNoise)
        assertEquals(DiagnosticsLogPipeline.AnomalyCategory.APP, realAudioError.anomalyCategory)
    }
}
