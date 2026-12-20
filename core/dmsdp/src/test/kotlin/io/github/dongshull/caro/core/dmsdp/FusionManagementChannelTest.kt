package io.github.dongshull.caro.core.dmsdp

import io.github.dongshull.caro.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FusionManagementChannelTest {

    private fun fusionSession(
        plugged: (Int) -> Boolean = { true },
        traces: MutableList<String> = mutableListOf(),
        hardwareProfile: DmsdpConfig.HardwareProfile = DmsdpConfig.HardwareProfile(
            carModel = "BYD DiLink3.0",
            manufacturer = "BYD AUTO",
            centralControlModel = "DiLink3.0 For BYD AUTO",
            osVersion = "10",
            cpu = "qcom",
            ram = "8.0GB",
            rom = "128.0GB",
            compileOsTime = "2026-01-01 00:00:00",
            screenSize = "12.8",
            screenMetrics = "1920x990",
            linuxKernel = "4.14.117",
        ),
    ): Pair<DmsdpSession, Phone> {
        val config = DmsdpConfig(
            host = Synthetic.host(),
            deviceId = Synthetic.SELF_ID,
            bluetoothMac = Synthetic.MAC,
            localIp = Synthetic.LOCAL_IP,
            phoneIp = Synthetic.PHONE_IP,
            display = Synthetic.DISPLAY,
            fusionManagement = true,
            hardwareProfile = hardwareProfile,
            traceHiCar = { traces += it },
            isDataTypePlugged = plugged,
        )
        return encryptedSession(config = config).first to Phone()
    }

    @Test
    fun fusionCmdId1RepliesExactFiveMessageBundleOnce() {
        val traces = mutableListOf<String>()
        val (session, phone) = fusionSession(traces = traces)

        val out1 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, "1".encodeToByteArray()),
        )
        assertTrue(out1.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().replyQueued)
        val sentRecords = out1.filterIsInstance<DmsdpAction.Send>()
            .flatMap { DeviceRecords.parseAll(phone.openControlFrame(it.bytes)) }
        assertEquals(5, sentRecords.size, "cmdId=1 须按 SDK 顺序回 5 条：1(硬件)/6/9/10(裸壁纸)/10(融合)")
        assertTrue(sentRecords.all { it.module == 1L && it.type == 17 })

        val payloads = sentRecords.map { JsonCodec.parseObject(it.data.decodeToString(), "reply") }

        // 1. 硬件信息：17 键扁平全字符串，无 version/info 包装
        val hw = payloads[0]
        val expectedKeys = setOf(
            "cmdId", "hardwareVersion", "fingerprintVersion",
            "carModel", "manufacturer", "centralControlModel", "osVersion",
            "cpu", "ram", "rom", "compileOsTime", "screenSize", "screenMetrics",
            "linuxKernel", "btChip", "wifiChip", "hash",
        )
        assertEquals(expectedKeys, hw.keys, "cmdId=1 硬件信息必须正好包含 17 个扁平键")
        assertTrue(hw.values.all { it is JsonPrimitive && it.isString }, "17 个键的值必须全为字符串")
        assertEquals("1", (hw["cmdId"] as JsonPrimitive).content)
        assertEquals("4.0", (hw["hardwareVersion"] as JsonPrimitive).content)
        assertEquals("1.0", (hw["fingerprintVersion"] as JsonPrimitive).content)
        assertEquals("BYD AUTO", (hw["manufacturer"] as JsonPrimitive).content)
        assertEquals("", (hw["btChip"] as JsonPrimitive).content)
        val hash = (hw["hash"] as JsonPrimitive).content
        assertEquals(64, hash.length, "hash 必须为 64 字符")
        assertTrue(hash.all { it in '0'..'9' || it in 'A'..'F' }, "hash 必须为全大写 HEX，实际: $hash")
        assertEquals("", FusionManagementChannel.sha256Hex(""), "空串必须返回空串")

        // 2. cmdId=6
        assertEquals("""{"cmdId":"6"}""", sentRecords[1].data.decodeToString())
        // 3. cmdId=9
        assertEquals("""{"cmdId":"9"}""", sentRecords[2].data.decodeToString())
        // 4. cmdId=10 裸壁纸包
        assertEquals("""{"cmdId":"10"}""", sentRecords[3].data.decodeToString())
        // 5. cmdId=10 融合包（布尔 true，无 version/info）
        assertEquals(setOf("cmdId", "isSupportBackEvent", "isSupportInCallEvent"), payloads[4].keys)
        assertEquals("10", (payloads[4]["cmdId"] as JsonPrimitive).content)
        assertEquals(true, (payloads[4]["isSupportBackEvent"] as JsonPrimitive).booleanOrNull)
        assertEquals(true, (payloads[4]["isSupportInCallEvent"] as JsonPrimitive).booleanOrNull)
        assertEquals("1", out1.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().cmdId)

        // 手机紧接着再发 {"cmdId":"1","version":"2.0"} 不应重复回五包
        val outDup = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"1","version":"2.0"}""".encodeToByteArray()),
        )
        assertTrue(outDup.filterIsInstance<DmsdpAction.Send>().isEmpty())
        assertTrue(!outDup.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().replyQueued)
    }

    @Test
    fun fusionCmdId2RepliesNetworkInfoWithVerifiedCarAndPhoneIps() {
        val (session, phone) = fusionSession()

        val out2 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"2","version":"2.0"}""".encodeToByteArray()),
        )
        assertTrue(out2.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().replyQueued)
        val sent2 = out2.filterIsInstance<DmsdpAction.Send>()
            .flatMap { DeviceRecords.parseAll(phone.openControlFrame(it.bytes)) }
        assertEquals(1, sent2.size)
        val netObj = JsonCodec.parseObject(sent2.single().data.decodeToString(), "net")
        assertEquals("2", (netObj["cmdId"] as JsonPrimitive).content)
        assertEquals("4.0", (netObj["version"] as JsonPrimitive).content)
        val info = assertIs<JsonObject>(netObj["info"])
        assertEquals(Synthetic.LOCAL_IP, (info["carIp"] as JsonPrimitive).content)
        assertEquals(Synthetic.PHONE_IP, (info["phoneIp"] as JsonPrimitive).content)

        // cmdId=5 是 528 列表 socket，顶层 port 必须解析为 FusionSocketPortAnnounced
        val out5 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"5","port":45125}""".encodeToByteArray()),
        )
        val announced5 = out5.filterIsInstance<DmsdpEvent.FusionSocketPortAnnounced>().single()
        assertEquals("5", announced5.cmdId)
        assertEquals(45125, announced5.port)

        // cmdId=3/4 是 HiLog/HiEvent 日志通道，cmdId=9 是文件共享确认：均只记日志，不触发列表 socket 端口通告
        val out3 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"3","version":"2.0","info":{"port":45123}}""".encodeToByteArray()),
        )
        assertTrue(out3.filterIsInstance<DmsdpEvent.FusionSocketPortAnnounced>().isEmpty())
        assertEquals("3", out3.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().cmdId)

        val out9 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"9"}""".encodeToByteArray()),
        )
        assertTrue(out9.filterIsInstance<DmsdpEvent.FusionSocketPortAnnounced>().isEmpty())
        assertEquals("9", out9.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().cmdId)
    }

    @Test
    fun unplugged528BlocksFusionManagementReplies() {
        val (session, phone) = fusionSession(plugged = { it != DmsdpSession.TYPE_APPS_LIST })
        val out = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"1","version":"2.0"}""".encodeToByteArray()),
        )
        assertTrue(out.filterIsInstance<DmsdpAction.Send>().isEmpty(), "528 插头拔出时必须阻断融合 type=17 五包应答")
        assertEquals("1", out.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().cmdId)
        assertTrue(!out.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().replyQueued)
    }

    @Test
    fun disabledFusionManagementLeavesClassicAndMirrorType17Untouched() {
        val (session, _) = encryptedSession()
        val phone = Phone()
        val out = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"1","version":"2.0"}""".encodeToByteArray()),
        )
        assertTrue(out.filterIsInstance<DmsdpAction.Send>().isEmpty())
        assertEquals(1, out.filterIsInstance<DmsdpEvent.UnhandledDeviceData>().size)
    }
}
