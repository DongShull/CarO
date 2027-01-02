package org.caro.receiver.core.session

import org.caro.receiver.core.auth.PhoneHandshake
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal fun mirrorHandshake(fields: String = """{"supportDesktops":[2,3],"deviceWidth":"600","deviceHeight":1200}""") =
    PhoneHandshake("sample", false, false, null, Json.parseToJsonElement(fields).jsonObject)

class DesktopSessionTest {
    @Test fun firstMirrorHandshakeAndFallbackUseTheSameCanvasThroughoutBothLinks() {
        for (wireless in listOf(false, true)) {
            val desktop = DesktopSession(DesktopMode.MIRROR, { null }, { _, _ -> })
            val bt = WirelessSynthetic.config(desktop = desktop)
            val receiver = if (wireless) bt.wifiPhaseConfig(Synthetic.LOCAL_IP) else Synthetic.config(desktop = desktop)
            for ((handshake, width, height) in listOf(
                Triple(mirrorHandshake(), 1600, 900),
                Triple(mirrorHandshake("{}"), 1280, 720),
            )) {
                val detail = if (wireless) bt.authDeviceInfo(handshake) else receiver.authDeviceInfo(handshake)
                val display = checkNotNull(receiver.dmsdpConfig("192.168.66.101").display)
                val video = receiver.hisightConfig()
                for (key in listOf("WIDTH", "SCREEN_WIDTH")) assertEquals(width.toString(), detail[key])
                for (key in listOf("HEIGHT", "SCREEN_HEIGHT")) assertEquals(height.toString(), detail[key])
                assertEquals(width, display.width)
                assertEquals(height, display.height)
                assertEquals(width, video.videoWidth)
                assertEquals(height, video.videoHeight)
            }
        }
    }

    @Test fun unsupportedHandshakeClearsStaleMirrorAndKeepsClassicCanvas() {
        val desktop = DesktopSession(DesktopMode.MIRROR, { null }, { _, _ -> })
        val config = Synthetic.config(desktop = desktop)
        for (bad in listOf(
            """{"supportDesktops":[2,3],"deviceWidth":600}""",
            """{"supportDesktops":[2,3],"deviceWidth":0,"deviceHeight":1200}""",
            """{"supportDesktops":[3],"deviceWidth":600,"deviceHeight":1200}""",
        )) {
            config.authDeviceInfo(mirrorHandshake())
            assertTrue(desktop.mirrorActive)
            assertNull(config.authDeviceInfo(mirrorHandshake(bad))["DESKTOP_INFO_KEY"])
            assertFalse(desktop.mirrorActive)
            assertNull(config.mirror)
            assertEquals(config.display.width, config.hisightConfig().videoWidth)
        }
    }

    private val phone = PhoneHandshake(
        "private-id", false, false, null,
        Json.parseToJsonElement("""{"deviceId":"private-id","deviceParams":{"supportDesktops":[1,2,3],"deviceWidth":1080,"deviceHeight":2400}}""").jsonObject,
    )

    @Test fun classicPreservesOrderedEntriesOnBothLinks() {
        val desktop = DesktopSession(
            DesktopMode.CLASSIC,
            { error("经典档不读记忆") },
            { _, _ -> error("经典档不写记忆") },
            enableIntegration = true,
        )
        desktop.onPhoneAddress("02:66:77:88:99:AA")
        val base = WirelessSynthetic.config()
        val wired = ReceiverConfig(
            Synthetic.IDENTITY, Synthetic.BLUETOOTH, Synthetic.LOCAL_IP, Synthetic.PORT,
            base.display, base.authEnvelopeVersion, base.trustStore,
            onlyParkAllow = true, initialDayNightMode = "day", desktop = desktop,
        )
        val wireless = WirelessReceiverConfig(
            Synthetic.IDENTITY, Synthetic.BLUETOOTH, base.display, base.trustStore,
            onlyParkAllow = false, initialDayNightMode = "night", desktop = desktop,
        )
        assertEquals(wired.authDeviceInfo().toList(), wired.authDeviceInfo(phone).toList())
        assertEquals(wireless.authDeviceInfo().toList(), wireless.authDeviceInfo(phone).toList())
        assertEquals("true", wired.authDeviceInfo(phone)["ENABLE_INTEGRATION"])
        assertEquals("1", wired.authDeviceInfo(phone)["isSupportRoundCorner"])
        assertEquals("true", wireless.authDeviceInfo(phone)["ENABLE_INTEGRATION"])
        assertEquals("1", wireless.authDeviceInfo(phone)["isSupportRoundCorner"])
        assertNull(wired.authDeviceInfo(phone)["DESKTOP_INFO_KEY"])
        assertNull(wireless.authDeviceInfo(phone)["DESKTOP_INFO_KEY"])
        assertFalse(desktop.mirrorActive)
        assertEquals(DesktopMode.CLASSIC, desktop.entryMode)
        assertFalse(desktop.fusionActive)
        assertFalse(desktop.integrationDeclared)
        desktop.onVideoStarted {}
    }

    @Test fun mirrorPrefersPhoneDesktopAndValidatesPhoneDimensions() {
        val writes = mutableMapOf<String, Int>()
        val logs = mutableListOf<String>()
        val desktop = DesktopSession(
            DesktopMode.MIRROR,
            { if (it == "02:66:77:88:99:AA") 2 else null },
            { mac, id -> writes[mac] = id },
            enableIntegration = true,
        )
        desktop.onPhoneAddress("02:66:77:88:99:aa")
        val info = linkedMapOf<String, String>()
        desktop.declare(phone, info) { logs.add(it) }
        assertEquals("""{"currentDesktop":3,"allDesktop":[3,2]}""", info["DESKTOP_INFO_KEY"])
        assertEquals("true", info["ENABLE_INTEGRATION"])
        assertTrue(desktop.mirrorActive)
        assertEquals(DesktopMode.MIRROR, desktop.entryMode)
        assertFalse(desktop.fusionActive)
        assertFalse(desktop.integrationDeclared)
        assertTrue(writes.isEmpty())
        desktop.onVideoStarted { logs.add(it) }
        assertEquals(3, writes["02:66:77:88:99:AA"])
        assertTrue(logs.none { "private-id" in it })
    }

    @Test fun fusionDeclaresCurrent2OverridesRememberedMirrorAndTogglesEnableIntegration() {
        val writes = mutableMapOf<String, Int>()
        val logsOff = mutableListOf<String>()
        val fusionOff = DesktopSession(
            DesktopMode.FUSION,
            { if (it == "02:66:77:88:99:AA") 3 else null },
            { mac, id -> writes[mac] = id },
            enableIntegration = false,
        )
        fusionOff.onPhoneAddress("02:66:77:88:99:aa")
        val infoOff = linkedMapOf<String, String>()
        fusionOff.declare(phone, infoOff) { logsOff.add(it) }
        assertEquals("""{"currentDesktop":2,"allDesktop":[1,2,3]}""", infoOff["DESKTOP_INFO_KEY"])
        assertEquals("true", infoOff["ENABLE_INTEGRATION"])
        assertTrue(fusionOff.fusionActive)
        assertEquals(DesktopMode.FUSION, fusionOff.entryMode)
        assertFalse(fusionOff.mirrorActive)
        assertFalse(fusionOff.integrationDeclared)
        assertTrue(writes.isEmpty())
        fusionOff.onVideoStarted { logsOff.add(it) }
        assertEquals(2, writes["02:66:77:88:99:AA"])
        assertTrue(logsOff.none { "private-id" in it })

        val fusionOn = DesktopSession(
            DesktopMode.FUSION,
            { null },
            { _, _ -> },
            enableIntegration = true,
        )
        val infoOn = linkedMapOf<String, String>()
        fusionOn.declare(phone, infoOn) {}
        assertEquals("""{"currentDesktop":2,"allDesktop":[1,2,3]}""", infoOn["DESKTOP_INFO_KEY"])
        assertEquals("true", infoOn["ENABLE_INTEGRATION"])
        assertTrue(fusionOn.fusionActive)
        assertTrue(fusionOn.integrationDeclared)

        val base = WirelessSynthetic.config()
        val wireless = WirelessReceiverConfig(
            Synthetic.IDENTITY, Synthetic.BLUETOOTH, base.display, base.trustStore,
            fusionDesktop = true, desktop = fusionOn,
        )
        val wirelessAuthInfo = wireless.authDeviceInfo(phone)
        assertEquals("1", wirelessAuthInfo["CONNECT_ABILITY_KEY"], "融合无线 CONNECT_ABILITY_KEY 应为 1")
        assertEquals("1", wirelessAuthInfo["isSupportRoundCorner"])
        assertEquals(base.display.fps.toString(), wirelessAuthInfo["FPS"])
        assertEquals(base.display.width.toString(), wirelessAuthInfo["WIDTH"])
        assertEquals(base.display.height.toString(), wirelessAuthInfo["HEIGHT"])
        assertEquals("170", wirelessAuthInfo["DPI"])
        assertEquals("1", wirelessAuthInfo["CODECS"])
        assertEquals(base.display.width.toString(), wirelessAuthInfo["SCREEN_WIDTH"])
        assertEquals(base.display.height.toString(), wirelessAuthInfo["SCREEN_HEIGHT"])
        assertTrue(wireless.authConfig("123456").fusionEnvelopeFields)

        val wifiInfo = wireless.wifiPhaseConfig("192.168.66.100").authDeviceInfo(phone)
        assertEquals("""{"currentDesktop":2,"allDesktop":[1,2,3]}""", wifiInfo["DESKTOP_INFO_KEY"])
        assertEquals("true", wifiInfo["ENABLE_INTEGRATION"])
        assertEquals("1", wifiInfo["isSupportRoundCorner"])

        val traces = mutableListOf<String>()
        val phoneWithLauncher = PhoneHandshake(
            deviceId = "phone",
            hasPin = false,
            usbConnection = false,
            version = "15.2",
            data = Json.parseToJsonElement("""{"deviceId":"private-id","_launcher":true,"deviceParams":{"supportDesktops":[1,2,3]}}""").jsonObject,
            envelope = Json.parseToJsonElement("""{"oper_type":1,"_launcher":true,"custom_ability":7}""").jsonObject,
        )
        fusionOn.declare(phoneWithLauncher, linkedMapOf()) { traces += it }
        assertTrue(traces.any { "oper1._launcher(outer=true,data=true)" in it && "custom_ability(outer=7" in it })
    }

    @Test fun sharedDpiReachesClassicAndFusionOnWiredAndWirelessLinks() {
        for (mode in listOf(DesktopMode.CLASSIC, DesktopMode.FUSION)) {
            for (dpi in listOf(120, 310, 640)) {
                val canvas = DisplaySettings(1280, 720, 30, dpi, dpi / 160.0)
                val desktop = DesktopSession(mode, { null }, { _, _ -> }, fusionDpi = dpi)
                val wired = Synthetic.config(display = canvas, desktop = desktop)
                val wireless = WirelessReceiverConfig(
                    Synthetic.IDENTITY, Synthetic.BLUETOOTH, canvas, wired.trustStore, desktop = desktop,
                )
                assertEquals(dpi.toString(), wireless.authDeviceInfo(phone)["DPI"])
                for (receiver in listOf(wired, wireless.wifiPhaseConfig(Synthetic.LOCAL_IP))) {
                    assertEquals(dpi.toString(), receiver.authDeviceInfo(phone)["DPI"])
                    val display = checkNotNull(receiver.dmsdpConfig(Synthetic.PHONE_IP).display)
                    assertEquals(dpi, display.dpi)
                    assertEquals(dpi / 160.0, display.density)
                    assertEquals(dpi, receiver.hisightConfig().dpi)
                }
            }
        }
    }

    @Test fun fusionDpiSnapshotMatchesBothTransportsAndLeavesOtherModesAlone() {
        val base = WirelessSynthetic.config()
        for (mode in DesktopMode.entries) {
            for ((input, expected) in listOf(90 to 120, 321 to 321, 700 to 640)) {
                val session = DesktopSession(mode, { null }, { _, _ -> }, fusionDpi = input)
                val wireless = WirelessReceiverConfig(
                    Synthetic.IDENTITY, Synthetic.BLUETOOTH, base.display, base.trustStore, desktop = session,
                )
                val receiver = wireless.wifiPhaseConfig(Synthetic.LOCAL_IP)
                val expectedDpi = if (mode == DesktopMode.FUSION) expected else base.display.dpi
                assertEquals(expectedDpi.toString(), wireless.authDeviceInfo(phone)["DPI"])
                assertEquals(expectedDpi.toString(), receiver.authDeviceInfo(phone)["DPI"])
                val dmsdpDisplay = receiver.dmsdpConfig("192.168.66.101").display
                assertEquals(expectedDpi, dmsdpDisplay?.dpi)
                val rates = dmsdpDisplay!!.resolvedBitrates()
                val detail = receiver.authDeviceInfo(phone)
                assertEquals(rates.defaultBitrate.toString(), detail["BITRATE"])
                assertEquals(rates.minBitrate.toString(), detail["MIN_BITRATE"])
                assertEquals(rates.maxBitrate.toString(), detail["MAX_BITRATE"])
                assertEquals(dmsdpDisplay.codec.toString(), detail["CODECS"])
                assertEquals(dmsdpDisplay.fps.toString(), detail["FPS"])
                assertEquals(dmsdpDisplay.videoWidth.toString(), detail["WIDTH"])
                assertEquals(dmsdpDisplay.videoHeight.toString(), detail["HEIGHT"])
                assertEquals(dmsdpDisplay.width.toString(), detail["SCREEN_WIDTH"])
                assertEquals(dmsdpDisplay.height.toString(), detail["SCREEN_HEIGHT"])
                assertEquals("1", detail["isSupportRoundCorner"])
                assertEquals("true", detail["ENABLE_INTEGRATION"])
                assertEquals(
                    if (mode == DesktopMode.FUSION) expected / 160.0 else base.display.density,
                    dmsdpDisplay?.density,
                )
                assertEquals(
                    if (mode == DesktopMode.FUSION) expected else base.display.dpi,
                    receiver.hisightConfig().dpi,
                )
            }
        }
    }

    @Test fun fusionHisightConfigDisablesZeroFrameSetupRenegotiation() {
        // 回归：0.3.71 实车证实零帧重复 SETUP 会触发手机 PEER_TEARDOWN，三档桌面都默认关闭。
        val base = WirelessSynthetic.config()
        for (mode in DesktopMode.entries) {
            val session = DesktopSession(mode, { null }, { _, _ -> })
            val wired = ReceiverConfig(
                Synthetic.IDENTITY, Synthetic.BLUETOOTH, Synthetic.LOCAL_IP, Synthetic.PORT,
                base.display, base.authEnvelopeVersion, base.trustStore, desktop = session,
            )
            assertFalse(wired.hisightConfig().allowZeroFrameSetupRenegotiation, "有线 $mode")
            val wireless = WirelessReceiverConfig(
                Synthetic.IDENTITY, Synthetic.BLUETOOTH, base.display, base.trustStore, desktop = session,
            )
            assertFalse(
                wireless.wifiPhaseConfig(Synthetic.LOCAL_IP).hisightConfig().allowZeroFrameSetupRenegotiation,
                "无线 $mode",
            )
        }
    }

    @Test fun phoneLauncherCapabilityIsSeparateFromLocalDesktopChoice() {
        val session = DesktopSession(DesktopMode.FUSION, { null }, { _, _ -> })
        for (value in listOf(true, false, null)) {
            val data = if (value == null) phone.data else Json.parseToJsonElement(
                """{"_launcher":$value,"deviceParams":{"supportDesktops":[1,2,3]}}""",
            ).jsonObject
            session.declare(PhoneHandshake("id", false, false, null, data), linkedMapOf()) {}
            assertEquals(value, session.phoneLauncherSupport)
            assertEquals(2, session.activeDesktop)
        }
    }

    @Test fun singleDesktopRequiresLauncherSupportAndPreservesMultiDesktopHistory() {
        val session = DesktopSession(
            DesktopMode.FUSION, { error("单桌面不读多桌面历史") }, { _, _ -> error("不写历史") },
            enableIntegration = true, fusionOnly = true,
        )
        session.onPhoneAddress("02:66:77:88:99:AA")
        for ((launcher, desktops, supported) in listOf(
            Triple(true, "[1,2,3]", true), Triple(false, "[1,2,3]", false),
            Triple(true, "[1,3]", false), Triple(true, "[2]", true),
        )) {
            val data = Json.parseToJsonElement(
                """{"_launcher":$launcher,"deviceParams":{"supportDesktops":$desktops}}""",
            ).jsonObject
            val info = linkedMapOf<String, String>()
            val logs = mutableListOf<String>()
            session.declare(PhoneHandshake("id", false, false, null, data), info) { logs += it }
            assertEquals(supported, session.fusionActive)
            // 单桌面模式必须省略 DESKTOP_INFO_KEY，不能发送空字符串。
            assertNull(info["DESKTOP_INFO_KEY"])
            assertTrue(info.values.none { it.isEmpty() }, "carDetail 不得包含任何空字符串值")
            assertEquals("true", info["ENABLE_INTEGRATION"])
            assertTrue(logs.any { "DESKTOP_INFO_KEY=缺席" in it && "currentDesktop=" in it }, "日志必须含 DESKTOP_INFO_KEY 与 currentDesktop")
            session.onVideoStarted {}
        }
    }
}
