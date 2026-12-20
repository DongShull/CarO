package io.github.dongshull.caro.core.dmsdp

import io.github.dongshull.caro.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FusionManagementChannelTest {

    private fun fusionSession(
        plugged: (Int) -> Boolean = { true },
        traces: MutableList<String> = mutableListOf(),
    ): Pair<DmsdpSession, Phone> {
        val config = DmsdpConfig(
            host = Synthetic.host(),
            deviceId = Synthetic.SELF_ID,
            bluetoothMac = Synthetic.MAC,
            localIp = Synthetic.LOCAL_IP,
            phoneIp = Synthetic.PHONE_IP,
            display = Synthetic.DISPLAY,
            fusionManagement = true,
            traceHiCar = { traces += it },
            isDataTypePlugged = plugged,
        )
        return encryptedSession(config = config).first to Phone()
    }

    @Test
    fun fusionCmdId1RepliesHardwareInfoCmd6Cmd9Cmd10Once() {
        val traces = mutableListOf<String>()
        val (session, phone) = fusionSession(traces = traces)

        val out1 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"1","version":"2.0"}""".encodeToByteArray()),
        )
        val sentRecords = out1.filterIsInstance<DmsdpAction.Send>()
            .flatMap { DeviceRecords.parseAll(phone.openControlFrame(it.bytes)) }
        assertEquals(4, sentRecords.size, "cmdId=1 应回硬件信息/cmdId=6/cmdId=9/cmdId=10 四条管理消息")
        assertTrue(sentRecords.all { it.module == 1L && it.type == 17 })

        val payloads = sentRecords.map { JsonCodec.parseObject(it.data.decodeToString(), "reply") }
        assertEquals("1", (payloads[0]["cmdId"] as JsonPrimitive).content)
        val info = assertIs<JsonObject>(payloads[0]["info"])
        assertEquals(1920, (info["width"] as JsonPrimitive).content.toInt())
        assertEquals("6", (payloads[1]["cmdId"] as JsonPrimitive).content)
        assertEquals("9", (payloads[2]["cmdId"] as JsonPrimitive).content)
        assertEquals("10", (payloads[3]["cmdId"] as JsonPrimitive).content)
        assertEquals(true, (payloads[3]["isSupportBackEvent"] as JsonPrimitive).booleanOrNull)
        assertEquals(true, (payloads[3]["isSupportInCallEvent"] as JsonPrimitive).booleanOrNull)
        assertEquals("1", out1.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().cmdId)

        // 手机紧接着发单字节 '1' 不应重复回包
        val outDup = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 17, "1".encodeToByteArray()))
        assertTrue(outDup.filterIsInstance<DmsdpAction.Send>().isEmpty())
    }

    @Test
    fun fusionCmdId2RepliesNetworkInfoAndCmd3Cmd4AnnouncePorts() {
        val (session, phone) = fusionSession()

        val out2 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"2","version":"2.0"}""".encodeToByteArray()),
        )
        val sent2 = out2.filterIsInstance<DmsdpAction.Send>()
            .flatMap { DeviceRecords.parseAll(phone.openControlFrame(it.bytes)) }
        assertEquals(1, sent2.size)
        val netObj = JsonCodec.parseObject(sent2.single().data.decodeToString(), "net")
        assertEquals("2", (netObj["cmdId"] as JsonPrimitive).content)
        assertEquals("4.0", (netObj["version"] as JsonPrimitive).content)

        val out3 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"3","port":45123}""".encodeToByteArray()),
        )
        val announced3 = out3.filterIsInstance<DmsdpEvent.FusionSocketPortAnnounced>().single()
        assertEquals("3", announced3.cmdId)
        assertEquals(45123, announced3.port)

        val out4 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":4,"info":{"serverPort":"45124"}}""".encodeToByteArray()),
        )
        val announced4 = out4.filterIsInstance<DmsdpEvent.FusionSocketPortAnnounced>().single()
        assertEquals("4", announced4.cmdId)
        assertEquals(45124, announced4.port)

        val outMissing = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"3"}""".encodeToByteArray()),
        )
        assertNull(outMissing.filterIsInstance<DmsdpEvent.FusionSocketPortAnnounced>().single().port)
    }

    @Test
    fun unplugged528BlocksFusionManagementReplies() {
        val (session, phone) = fusionSession(plugged = { it != DmsdpSession.TYPE_APPS_LIST })
        val out = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"1","version":"2.0"}""".encodeToByteArray()),
        )
        assertTrue(out.filterIsInstance<DmsdpAction.Send>().isEmpty(), "528 插头拔出时必须阻断融合 type=17 应答")
        assertEquals("1", out.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().cmdId)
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
