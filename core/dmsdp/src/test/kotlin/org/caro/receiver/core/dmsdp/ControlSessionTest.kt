package org.caro.receiver.core.dmsdp

import org.caro.receiver.core.common.MalformedMessageException
import org.caro.receiver.core.common.toHex
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 控制连接：分帧、明文加密协商、切换 CTR、时间同步、设备消息分派，以及整段会话的逐字节对照。 */
class ControlSessionTest {

    @Test
    fun absentMediaFieldsNeverBecomeLiteralNull() {
        val (session, _) = encryptedSession()
        val data = """{"MediaData":{"Name":null,"Artist":null,"Status":3}}""".encodeToByteArray()
        val out = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 515, data))
        val meta = out.filterIsInstance<DmsdpEvent.MediaMetadataUpdated>().single()
        assertNull(meta.title)
        assertNull(meta.artist)
    }


    @Test
    fun distinguishVehicleQueryControlAndUnknown() {
        val (session, _) = encryptedSession()
        fun reply(json: String): String? {
            val rx = phone.encryptedRecord(1, 500, json.encodeToByteArray())
            val tx = session.feed(DmsdpChannel.CONTROL, rx).filterIsInstance<DmsdpAction.Send>().singleOrNull() ?: return null
            return DeviceRecords.parseAll(phone.openControlFrame(tx.bytes)).single().data.decodeToString()
        }
        assertTrue(reply("""{"VehicleControlCapability":{}}""")!!.contains("VehicleControlCapabilityResp"))
        assertEquals("""{"VehicleControlResp":{"respCode":"fail"}}""", reply("""{"VehicleControl":{}}"""))
        assertNull(reply("{}"))
    }


    @Test
    fun brandRequestReturnsBinaryRecordWithoutJsonWrapping() {
        val (session, _) = encryptedSession()
        val request = """{"brandIconData":"PNG"}""".encodeToByteArray()
        session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 502, request)).only<DmsdpEvent.BrandIconRequested>()
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
        val send = session.sendBrandIconPng(png).only<DmsdpAction.Send>()
        val record = DeviceRecords.parseAll(phone.openControlFrame(send.bytes)).single()
        assertEquals(502, record.type)
        assertContentEquals(png, record.data)
    }


    private val phone = Phone()

    @Test
    fun drivingModeUsesNumericControlRecordAndExposesAck() {
        assertTrue(DmsdpSession(Synthetic.config(), Synthetic.KEY, SequenceRandom()).sendDrivingMode(1).isEmpty())
        val (session, _) = encryptedSession()
        for (mode in listOf(-1, 0, 1)) {
            val frame = session.sendDrivingMode(mode).only<DmsdpAction.Send>().bytes
            val record = DeviceRecords.parseAll(phone.openControlFrame(frame)).single()
            assertEquals(1L, record.module)
            assertEquals(506, record.type)
            assertEquals("""{"drivingMode":$mode}""", record.data.decodeToString())
        }
        assertFailsWith<IllegalArgumentException> { session.sendDrivingMode(2) }
        val ack = """{"errorCode":100000}""".toByteArray()
        val event = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 506, ack))
            .only<DmsdpEvent.UnhandledDeviceData>()
        assertContentEquals(ack, event.data)
    }

    /** 整段 TCP 保活会话：每个发出的字节都与另一份实现在同一随机数序列下的输出一致。 */
    @Test
    fun wholeTcpSessionMatchesCrossVectors() {
        val session = DmsdpSession(Synthetic.config(), Synthetic.KEY, SequenceRandom())
        assertIs<DmsdpAction.OpenControlListener>(
            session.feed(DmsdpChannel.SESSION, hex(CrossVectors.SESSION_NEG_REQUEST)).only<DmsdpAction>(),
        )
        assertEquals(CrossVectors.TCP_SESSION_REPLY, session.controlListenerReady(40001).only<DmsdpAction.Send>().bytes.toHex())
        assertEquals(CrossVectors.TCP_OPTIONS, session.onConnected(DmsdpChannel.CONTROL, 0).only<DmsdpAction.Send>().bytes.toHex())

        val select = session.feed(DmsdpChannel.CONTROL, phone.plainFrame(CRYPTO_SELECT + "\r\n"), 1_000_000)
        assertEquals(2, select.size)
        assertEquals(CrossVectors.TCP_CRYPTO_200, assertIs<DmsdpAction.Send>(select[0]).bytes.toHex())
        assertEquals(KeepAliveMode.TCP, assertIs<DmsdpEvent.EncryptionEnabled>(select[1]).keepAliveMode)
        assertEquals(1_001_000, session.nextTickAtMillis)

        val time = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedText(
                "SET_PARAMETER * DMSDP/1.0\r\nCSeq: 007\r\nTimeServerPort: 40002\r\n" +
                    "TimeUsHigh: 1\r\nTimeUsLow: 4294967295\r\n\r\n",
            ),
            1_000_100,
        )
        assertEquals(CrossVectors.TCP_TIME_200, time.sends(DmsdpChannel.CONTROL).single().toHex())
        val sync = time.events().single() as DmsdpEvent.TimeSyncRequested
        assertEquals(listOf("40002", "1", "4294967295"), listOf(sync.timeServerPort, sync.timeUsHigh, sync.timeUsLow))

        val device = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(3, -1, hex(CrossVectors.PHONE_101)), 1_000_200)
        assertEquals(CrossVectors.TCP_DEVICE_101, device.sends(DmsdpChannel.CONTROL).single().toHex())
        assertEquals(Synthetic.PEER_ID, (device.events().single() as DmsdpEvent.PeerDeviceInfo).deviceId)

        val services = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(3, -1, hex("e8") + hex("0027ffff")),
            1_000_300,
        )
        assertEquals(CrossVectors.TCP_DEVICE_102, services.sends(DmsdpChannel.CONTROL).single().toHex())
        assertEquals(listOf("display1"), (services.events().single() as DmsdpEvent.ServicesRequested).answeredServiceIds)

        val management = session.sendDeviceData(1, 17, "{\"cmdId\":\"9\"}".toByteArray())
        assertEquals(CrossVectors.TCP_MANAGEMENT_9, management.only<DmsdpAction.Send>().bytes.toHex())

        assertTrue(session.feed(DmsdpChannel.CONTROL, phone.encryptedText("GET_PARAMETER * DMSDP/1.0\r\nCSeq: 3\r\n\r\n"), 1_000_400).isEmpty())
        assertEquals(CrossVectors.TCP_KEEPALIVE_GET_2, session.onTick(1_001_000).only<DmsdpAction.Send>().bytes.toHex())
        assertEquals(CrossVectors.TCP_KEEPALIVE_GET_3, session.onTick(1_002_000).only<DmsdpAction.Send>().bytes.toHex())
    }

    /** 整段 UDP 保活会话：兼容格式双发和扩展格式都与另一份实现一致。 */
    @Test
    fun wholeUdpSessionMatchesCrossVectors() {
        val random = SequenceRandom()
        val session = DmsdpSession(Synthetic.config(), Synthetic.KEY, random)
        session.feed(DmsdpChannel.SESSION, hex(CrossVectors.SESSION_NEG_REQUEST))
        session.controlListenerReady(40001)
        session.onConnected(DmsdpChannel.CONTROL, 0)
        val select = session.feed(
            DmsdpChannel.CONTROL,
            phone.plainFrame(CRYPTO_SELECT + "UdpKA: 1\r\nUdpKAport: 52000\r\n\r\n"),
            1_000_000,
        )
        assertEquals(3, select.size)
        assertEquals(CrossVectors.TCP_CRYPTO_200, assertIs<DmsdpAction.Send>(select[0]).bytes.toHex())
        assertEquals(52000, assertIs<DmsdpAction.OpenKeepAliveSocket>(select[1]).remotePort)
        assertEquals(KeepAliveMode.UDP, assertIs<DmsdpEvent.EncryptionEnabled>(select[2]).keepAliveMode)

        session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedText("SET_PARAMETER * DMSDP/1.0\r\nCSeq: 007\r\nTimeServerPort: 40002\r\nTimeUsHigh: 1\r\nTimeUsLow: 4294967295\r\n\r\n"),
            1_000_100,
        )
        session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(3, -1, hex(CrossVectors.PHONE_101)), 1_000_200)
        session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(3, -1, hex("e80027ffff")), 1_000_300)
        session.sendDeviceData(1, 17, "{\"cmdId\":\"9\"}".toByteArray())
        assertEquals(64, random.index)

        assertTrue(session.onTick(1_001_000).isEmpty(), "第 1 轮是奇数轮，不发")
        val pair = session.onTick(1_002_000).map { assertIs<DmsdpAction.SendDatagram>(it).bytes.toHex() }
        assertEquals(listOf(CrossVectors.UDP_UDP_LEGACY_1, CrossVectors.UDP_UDP_LEGACY_2), pair)

        val extended = hex("00000000000a0ade0000001e00000000")
        assertIs<DmsdpEvent.KeepAlivePeriodChanged>(session.onDatagram(phone.datagram(extended), 1_002_500).single())
        assertTrue(session.onTick(1_003_000).isEmpty())
        assertEquals(1_018_000, session.nextTickAtMillis, "扩展周期每轮 15 秒")
        val next = session.onTick(1_018_000).map { assertIs<DmsdpAction.SendDatagram>(it).bytes }
        assertEquals(CrossVectors.UDP_UDP_EXTENDED, next[0].toHex())
        assertContentEquals(extended, phone.decrypt(next[1].copyOfRange(3, next[1].size)))
    }

    /** 解码侧：另一份实现生成的密文帧直接喂进来（同一把合成密钥），能正确解开并分派。 */
    @Test
    fun decodesCrossVectorFrames() {
        val (session, _) = encryptedSession()
        val device = session.feed(DmsdpChannel.CONTROL, hex(CrossVectors.TCP_DEVICE_101))
        val info = device.events().single() as DmsdpEvent.PeerDeviceInfo
        assertEquals(Synthetic.SELF_ID, info.deviceId)
        assertEquals(4L, info.deviceType)
        assertEquals(1, device.sends(DmsdpChannel.CONTROL).size)
        val service = session.feed(DmsdpChannel.CONTROL, hex(CrossVectors.TCP_DEVICE_102)).single() as DmsdpEvent.PeerServiceInfo
        assertEquals(8L, service.serviceType)
        assertEquals("display1", service.serviceId)
        assertEquals(17, (session.feed(DmsdpChannel.CONTROL, hex(CrossVectors.TCP_MANAGEMENT_9)).single() as DmsdpEvent.UnhandledDeviceData).type)
        val time = (session.feed(DmsdpChannel.CONTROL, hex(CrossVectors.TCP_TIME_200)).single() as DmsdpEvent.UnhandledControlMessage).message
        assertEquals(200, time.statusCode)
        assertEquals("007", time.header("CSeq"))
        assertTrue(session.feed(DmsdpChannel.CONTROL, hex(CrossVectors.TCP_KEEPALIVE_GET_2)).isEmpty(), "认作保活")
        assertEquals("GET_PARAMETER * DMSDP/1.0\r\nCSeq: 2\r\n\r\n", String(phone.openControlFrame(session.onTick(101_000).only<DmsdpAction.Send>().bytes)))

        val (udp, _) = encryptedSession(select = "UdpKA: 1\r\nUdpKAport: 52000\r\n")
        assertTrue(udp.onDatagram(hex(CrossVectors.UDP_UDP_LEGACY_1), 0).isEmpty())
        assertTrue((udp.onDatagram(hex(CrossVectors.UDP_EXTENDED_IV10), 0).single() as DmsdpEvent.KeepAlivePeriodChanged).extended)
        assertTrue(udp.onDatagram(hex(CrossVectors.UDP_UDP_EXTENDED), 0).isEmpty(), "已是扩展周期")
    }

    @Test
    fun optionsTextAndCryptoResponseAreExact() {
        val session = DmsdpSession(Synthetic.config(), Synthetic.KEY, SequenceRandom())
        val options = phone.openControlFrame(session.onConnected(DmsdpChannel.CONTROL, 0).only<DmsdpAction.Send>().bytes)
        assertEquals(
            "OPTIONS * DMSDP/1.0\r\nCryptoVer: 1\r\nCryptoAbility: 222\r\nCryptoAlg: aes128-ctr\r\nUdpKA: 1\r\n" +
                "KaRetry: 160\r\nLowDelay: 1\r\nCSeq: 1\r\n\r\n",
            String(options),
        )
        val response = session.feed(DmsdpChannel.CONTROL, phone.plainFrame(CRYPTO_SELECT.replace("CSeq: 1", "CSeq: 0042") + "\r\n"), 0)
        assertEquals(
            "DMSDP/1.0 200 OK\r\nCSeq: 0042\r\nCryptoVer: 1\r\nCryptoSwitch: 222\r\nCryptoAlg: aes128-ctr\r\nPlatform: 0\r\n\r\n",
            String(phone.openControlFrame(response.sends(DmsdpChannel.CONTROL).single())),
            "CSeq 原样回显",
        )

        val custom = DmsdpConfig(
            host = Synthetic.host(), deviceId = Synthetic.SELF_ID, bluetoothMac = "0a:1b:2c:3d:4e:5f",
            localIp = Synthetic.LOCAL_IP, phoneIp = Synthetic.PHONE_IP,
            advertiseUdpKeepAlive = false, keepAliveRetry = 30, platform = 1,
        )
        assertEquals("0A:1B:2C:3D:4E:5F", custom.bluetoothMac)
        val other = DmsdpSession(custom, Synthetic.KEY, SequenceRandom())
        val text = String(phone.openControlFrame(other.onConnected(DmsdpChannel.CONTROL, 0).only<DmsdpAction.Send>().bytes))
        assertTrue("UdpKA: 0\r\nKaRetry: 30\r\n" in text, text)
        val reply = other.feed(DmsdpChannel.CONTROL, phone.plainFrame(CRYPTO_SELECT + "\r\n"), 0)
        assertTrue("Platform: 1\r\n" in String(phone.openControlFrame(reply.sends(DmsdpChannel.CONTROL).single())))
    }

    @Test
    fun controlFramesSurviveSplitAndStickyDelivery() {
        val session = DmsdpSession(Synthetic.config(), Synthetic.KEY, SequenceRandom())
        session.onConnected(DmsdpChannel.CONTROL, 0)
        val select = phone.plainFrame(CRYPTO_SELECT + "\r\n")
        for (i in 0 until select.size - 1) {
            assertTrue(session.feed(DmsdpChannel.CONTROL, select, i, 1, 0).isEmpty(), "第 $i 字节还不够一帧")
        }
        // 最后一个字节与一个加密帧粘在一起：明文 200 先编码，再切换，后面的密文帧按加密处理。
        val time = phone.encryptedText("SET_PARAMETER * DMSDP/1.0\r\nCSeq: 2\r\nTimeServerPort: 1\r\nTimeUsHigh: 2\r\nTimeUsLow: 3\r\n\r\n")
        val out = session.feed(DmsdpChannel.CONTROL, byteArrayOf(select.last()) + time, 0)
        val sent = out.sends(DmsdpChannel.CONTROL)
        assertEquals(2, sent.size)
        assertEquals(0, sent[0][0].toInt(), "加密选择的 200 必须是明文")
        assertEquals(0xAB, sent[1][0].toInt() and 0xFF)
        assertEquals("DMSDP/1.0 200 OK\r\nCSeq: 2\r\n\r\n", String(phone.openControlFrame(sent[1])))
        assertIs<DmsdpEvent.EncryptionEnabled>(out[1])
        assertIs<DmsdpEvent.TimeSyncRequested>(out[3])
    }

    @Test
    fun encryptionStateIsEnforcedPerFrame() {
        fun plainSession() = DmsdpSession(Synthetic.config(), Synthetic.KEY, SequenceRandom())
            .also { it.onConnected(DmsdpChannel.CONTROL, 0) }

        val cases = listOf<Pair<String, (DmsdpSession) -> Unit>>(
            "加密前收到密文" to { it.feed(DmsdpChannel.CONTROL, phone.encryptedText("GET_PARAMETER * DMSDP/1.0\r\nCSeq: 1\r\n\r\n")) },
            "加密前收到设备消息" to { it.feed(DmsdpChannel.CONTROL, ControlFrames.encode(0, phone.record(3, -1, hex("e5")))) },
            "加密前的其他请求" to { it.feed(DmsdpChannel.CONTROL, phone.plainFrame("GET_PARAMETER * DMSDP/1.0\r\nCSeq: 1\r\n\r\n")) },
            "未知标志" to { it.feed(DmsdpChannel.CONTROL, hex("010003414243")) },
            "长度为 0" to { it.feed(DmsdpChannel.CONTROL, hex("000000")) },
            "缺空行" to { it.feed(DmsdpChannel.CONTROL, phone.plainFrame("SET_PARAMETER * DMSDP/1.0\r\nCSeq: 1\r\n")) },
            "头部没有冒号" to { it.feed(DmsdpChannel.CONTROL, phone.plainFrame("SET_PARAMETER * DMSDP/1.0\r\nCSeq 1\r\n\r\n")) },
            "头部非 ASCII" to { it.feed(DmsdpChannel.CONTROL, phone.plainFrame("SET_PARAMETER * DMSDP/1.0\r\nCSeq: １\r\n\r\n")) },
        )
        for ((name, action) in cases) {
            val session = plainSession()
            assertFailsWith<MalformedMessageException>(name) { action(session) }
            assertFailsWith<IllegalStateException>("$name 之后会话作废") { session.feed(DmsdpChannel.CONTROL, hex("00")) }
            assertNull(session.nextTickAtMillis)
            assertTrue(session.onTick(Long.MAX_VALUE).isEmpty())
        }

        val (encrypted, _) = encryptedSession()
        assertFailsWith<MalformedMessageException>("加密后又收到明文") {
            encrypted.feed(DmsdpChannel.CONTROL, phone.plainFrame("GET_PARAMETER * DMSDP/1.0\r\nCSeq: 1\r\n\r\n"))
        }
        val (short, _) = encryptedSession()
        assertFailsWith<MalformedMessageException>("密文不足一个 IV") {
            short.feed(DmsdpChannel.CONTROL, ControlFrames.encode(ControlFrames.FLAG_ENCRYPTED, ByteArray(15)))
        }
    }

    @Test
    fun cryptoSelectionIsValidatedBeforeAnswering() {
        val invalid = listOf(
            CRYPTO_SELECT.replace("CryptoSwitch: 222", "CryptoSwitch: 111") + "\r\n",
            CRYPTO_SELECT.replace("aes128-ctr", "aes256-gcm") + "\r\n",
            CRYPTO_SELECT.replace("CryptoVer: 1", "CryptoVer: 2") + "\r\n",
            CRYPTO_SELECT.replace("CSeq: 1", "CSeq: x") + "\r\n",
            // 回归 [P2-6]：回显的 CSeq 只允许 1–16 位 ASCII 数字。
            CRYPTO_SELECT.replace("CSeq: 1", "CSeq: " + "1".repeat(17)) + "\r\n",
            CRYPTO_SELECT + "CryptoAlg: aes128-ctr\r\n\r\n",
            CRYPTO_SELECT + "Content-Length: 1\r\n\r\n",
            CRYPTO_SELECT + "UdpKA: 2\r\n\r\n",
            CRYPTO_SELECT + "UdpKA: 1\r\n\r\n",
        ) + listOf("0", "65536", "-1", "+1", "1.0", "999999", "x", "").map { CRYPTO_SELECT + "UdpKA: 1\r\nUdpKAport: $it\r\n\r\n" }
        for (text in invalid) {
            val session = DmsdpSession(Synthetic.config(), Synthetic.KEY, SequenceRandom())
            session.onConnected(DmsdpChannel.CONTROL, 0)
            assertFailsWith<MalformedMessageException>(text) { session.feed(DmsdpChannel.CONTROL, phone.plainFrame(text)) }
            assertTrue(!session.isEncrypted)
        }
        // UdpKA 选 0 时即使给了端口也走 TCP；手机对 OPTIONS 的 200 不算选择。
        val session = DmsdpSession(Synthetic.config(), Synthetic.KEY, SequenceRandom())
        session.onConnected(DmsdpChannel.CONTROL, 0)
        val response = session.feed(DmsdpChannel.CONTROL, phone.plainFrame("DMSDP/1.0 200 OK\r\nCSeq: 1\r\n\r\n"))
        assertEquals(200, (response.single() as DmsdpEvent.UnhandledControlMessage).message.statusCode)
        assertTrue(!session.isEncrypted)
        val tcp = session.feed(DmsdpChannel.CONTROL, phone.plainFrame(CRYPTO_SELECT + "UdpKA: 0\r\nUdpKAport: 12345\r\n\r\n"))
        assertEquals(KeepAliveMode.TCP, (tcp.last() as DmsdpEvent.EncryptionEnabled).keepAliveMode)
        assertTrue(tcp.none { it is DmsdpAction.OpenKeepAliveSocket })

        // 16 位 CSeq 是边界合法值，应正常加密并原样回显；17 位在上面的 invalid 中已拒绝。
        val boundary = DmsdpSession(Synthetic.config(), Synthetic.KEY, SequenceRandom())
        boundary.onConnected(DmsdpChannel.CONTROL, 0)
        val cseq16 = "1234567890123456"
        val ok = boundary.feed(
            DmsdpChannel.CONTROL,
            phone.plainFrame(CRYPTO_SELECT.replace("CSeq: 1", "CSeq: $cseq16") + "\r\n"),
        )
        assertTrue(boundary.isEncrypted)
        assertTrue(String(phone.openControlFrame(assertIs<DmsdpAction.Send>(ok.first()).bytes)).contains("CSeq: $cseq16"))
    }

    @Test
    fun missingOrNullMetadataNeverBecomesLiteralNullAndCodecSupportParsesStrings() {
        val (session, _) = encryptedSession()
        val msg531 = """{"MessageData":{"Status":0,"Type":2,"Id":1020,"Title":null,"AppName":null,"MainText":null,"SubText":null,"OptText":null,"AppPackage":null,"Button1":null}}""".toByteArray()
        val ev531 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 531, msg531))
            .filterIsInstance<DmsdpEvent.MessageMetaDataReceived>().single()
        assertNull(ev531.title)
        assertNull(ev531.appName)
        assertNull(ev531.mainText)
        assertNull(ev531.subText)
        assertNull(ev531.optText)
        assertNull(ev531.appPackage)
        assertNull(ev531.button1)
        assertEquals(1020, ev531.id)

        val app533 = """{"status":1,"appType":null,"appName":null}""".toByteArray()
        val ev533 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 533, app533))
            .filterIsInstance<DmsdpEvent.ForegroundAppUpdated>().single()
        assertNull(ev533.appType)
        assertNull(ev533.appName)

        // 回归 [P1-8]：字符串形式的布尔值按大小写不敏感解析，显式 null 不能当成 false。
        val upper535 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 535, """{"isSupport":"TRUE"}""".toByteArray()))
            .only<DmsdpEvent.CodecAbilityReceived>()
        assertEquals(true, upper535.isSupport)
        val false535 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 535, """{"isSupport":"false"}""".toByteArray()))
            .only<DmsdpEvent.CodecAbilityReceived>()
        assertEquals(false, false535.isSupport)
        val null535 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 535, """{"isSupport":null}""".toByteArray()))
            .only<DmsdpEvent.CodecAbilityReceived>()
        assertNull(null535.isSupport)
    }

    /**
     * 加密后认不出的载荷（手机在声音数据连接连上前，经控制连接送来的声音）：跳过、不断开，
     * 前 3 个和之后每第 100 个交出事件；之后的文字消息照常处理。
     */
    /** 看着像文字、却拆不开的消息（头部行缺冒号）：跳过并交出事件，不断开，之后照常处理。 */
    @Test
    fun malformedTextIsSkippedNotFatal() {
        val (session, _) = encryptedSession()
        val bad = session.feed(DmsdpChannel.CONTROL, phone.encryptedText("SET_PARAMETER * DMSDP/1.0\r\nno colon here\r\n\r\n"))
        assertIs<DmsdpEvent.UnrecognizedControlPayload>(bad.events().single())
        val out = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedText("SET_PARAMETER * DMSDP/1.0\r\nCSeq: 7\r\nTimeServerPort: 0\r\nTimeUsHigh: 1\r\nTimeUsLow: 2\r\n\r\n"),
        )
        assertTrue(out.events().any { it is DmsdpEvent.TimeSyncRequested }, out.toString())
    }

    @Test
    fun unrecognizedBinaryPayloadIsSkippedNotFatal() {
        val (session, _) = encryptedSession()
        val binary = ByteArray(1400) { (it * 7 + 3).toByte() }
        val events = (1..101).flatMap { session.feed(DmsdpChannel.CONTROL, phone.encryptedFrame(binary)).events() }
        val skipped = events.map { it as DmsdpEvent.UnrecognizedControlPayload }
        assertEquals(listOf(1, 2, 3, 100), skipped.map { it.count })
        assertEquals(1400, skipped[0].size)
        assertContentEquals(binary.copyOf(DmsdpEvent.UnrecognizedControlPayload.HEAD_BYTES), skipped[0].head)
        // 碰巧带空行、但不以大写字母开头的二进制也跳过（新会话里是第 1 个，交出事件）。
        val (other, _) = encryptedSession()
        val crlf = byteArrayOf(0x01, 0x0D, 0x0A, 0x0D, 0x0A)
        assertIs<DmsdpEvent.UnrecognizedControlPayload>(other.feed(DmsdpChannel.CONTROL, phone.encryptedFrame(crlf)).events().single())
        val out = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedText("SET_PARAMETER * DMSDP/1.0\r\nCSeq: 7\r\nTimeServerPort: 0\r\nTimeUsHigh: 1\r\nTimeUsLow: 2\r\n\r\n"),
        )
        assertIs<DmsdpEvent.TimeSyncRequested>(out.events().single())
    }

    @Test
    fun timeSyncAnswersOnlyCSeqAndKeepsRawValues() {
        val (session, _) = encryptedSession()
        val out = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedText("SET_PARAMETER * DMSDP/1.0\r\nCSeq: 5\r\nTimeServerPort: 0\r\nTimeUsHigh: -1\r\nTimeUsLow: abc\r\n\r\n"),
        )
        assertEquals("DMSDP/1.0 200 OK\r\nCSeq: 5\r\n\r\n", String(phone.openControlFrame(out.sends(DmsdpChannel.CONTROL).single())))
        val event = out.events().single() as DmsdpEvent.TimeSyncRequested
        assertEquals(listOf("0", "-1", "abc"), listOf(event.timeServerPort, event.timeUsHigh, event.timeUsLow))

        // CSeq 无效的时间同步不应答，作为未处理消息交出。
        val bad = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedText("SET_PARAMETER * DMSDP/1.0\r\nTimeServerPort: 1\r\nTimeUsHigh: 2\r\nTimeUsLow: 3\r\n\r\n"),
        )
        assertIs<DmsdpEvent.UnhandledControlMessage>(bad.single())
    }

    /** 以后的数据会话请求（例如音频）：原样交出，头部顺序和正文都保留，不应答、不断开。 */
    @Test
    fun unknownEncryptedRequestsBecomeUnhandledEvents() {
        val (session, _) = encryptedSession()
        val body = "msdp_trigger_method: OPTIONS\r\n"
        val text = "SET_PARAMETER * DMSDP/1.0\r\nServiceID: speaker1\r\nDataSessionID: 7\r\nCSeq: 9\r\n" +
            "Simple: 1\r\nParaAudio: x\r\nContent-Length: ${body.length}\r\n\r\n$body"
        val message = (session.feed(DmsdpChannel.CONTROL, phone.encryptedText(text)).single() as DmsdpEvent.UnhandledControlMessage).message
        assertEquals("SET_PARAMETER", message.method)
        assertEquals(
            listOf("ServiceID", "DataSessionID", "CSeq", "Simple", "ParaAudio", "Content-Length"),
            message.headers.map { it.first },
        )
        assertEquals("9", message.header("cseq"))
        assertEquals(body, String(message.body))

        val response = session.feed(DmsdpChannel.CONTROL, phone.encryptedText("DMSDP/1.0 200 OK\r\nCSeq: 3\r\n\r\n")).single()
        assertEquals(200, (response as DmsdpEvent.UnhandledControlMessage).message.statusCode)
        assertTrue(session.isEncrypted)
    }

    @Test
    fun deviceRecordsAreDispatchedInOrder() {
        val (session, _) = encryptedSession()
        val payload = phone.record(3, 110, hex("58")) +
            phone.record(3, -1, hex("e900000002")) +
            phone.record(1, 17, "{\"cmdId\":\"9\"}".toByteArray()) +
            phone.record(5, -1, hex("e5") + Ea.encode(40078)) +
            phone.record(1, 546, "{}".toByteArray())
        val out = session.feed(DmsdpChannel.CONTROL, phone.encryptedFrame(payload))
        assertEquals(5, out.size)
        assertEquals(110, assertIs<DmsdpEvent.UnhandledDeviceData>(out[0]).type)
        assertEquals(2, assertIs<DmsdpEvent.DisconnectTypeNotified>(out[1]).disconnectType)
        assertEquals(17, assertIs<DmsdpEvent.UnhandledDeviceData>(out[2]).type)
        assertEquals(40078, assertIs<DmsdpEvent.DisplayPortAnnounced>(out[3]).port)
        assertEquals(546, assertIs<DmsdpEvent.UnhandledDeviceData>(out[4]).type)

        val truncated = phone.record(3, -1, hex("e900000002")).copyOf(12)
        assertFailsWith<MalformedMessageException> { session.feed(DmsdpChannel.CONTROL, phone.encryptedFrame(truncated)) }
    }

    @Test
    fun displayPortMustBeExact() {
        for ((data, port) in listOf("e581" to 1, "e5ff" to 127, "e50081" to 128, "e57f7f83" to 65535)) {
            val (session, _) = encryptedSession()
            val out = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(5, -1, hex(data)))
            assertEquals(port, (out.single() as DmsdpEvent.DisplayPortAnnounced).port)
        }
        for (bad in listOf("e5", "e580", "e5000084", "e58181", "e5000000")) {
            val (session, _) = encryptedSession()
            assertFailsWith<MalformedMessageException>(bad) {
                session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(5, -1, hex(bad)))
            }
        }
        val (session, _) = encryptedSession()
        val other = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(5, -1, hex("e681"))).single()
        assertEquals(102, (other as DmsdpEvent.UnsupportedDeviceCommand).command)
    }

    @Test
    fun sendDeviceDataRequiresEncryptionAndLimits() {
        val session = DmsdpSession(Synthetic.config(), Synthetic.KEY, SequenceRandom())
        assertFailsWith<IllegalStateException> { session.sendDeviceData(1, 546, "{}".toByteArray()) }
        val (encrypted, _) = encryptedSession()
        val frame = encrypted.sendDeviceData(1, 546, ByteArray(DeviceRecords.MAX_SEND_DATA)).only<DmsdpAction.Send>().bytes
        assertEquals(3 + 0xFFFF, frame.size)
        val record = DeviceRecords.parseAll(phone.openControlFrame(frame)).single()
        assertEquals(1L, record.module)
        assertEquals(546, record.type)
        assertFailsWith<IllegalArgumentException> { encrypted.sendDeviceData(1, 546, ByteArray(DeviceRecords.MAX_SEND_DATA + 1)) }
        assertFailsWith<IllegalArgumentException> { encrypted.sendDeviceData(1, 546, ByteArray(0)) }
        val negative = encrypted.sendDeviceData(0xFFFF_FFFFL, Int.MIN_VALUE, hex("01")).only<DmsdpAction.Send>().bytes
        assertEquals("24ffffffff800000000001", phone.openControlFrame(negative).copyOf(11).toHex())
    }

    @Test
    fun closingControlStopsKeepAliveAndRejectsPartialFrames() {
        val (session, _) = encryptedSession()
        session.feed(DmsdpChannel.CONTROL, phone.encryptedText("GET_PARAMETER * DMSDP/1.0\r\nCSeq: 1\r\n\r\n").copyOf(5))
        assertFailsWith<MalformedMessageException> { session.onClosed(DmsdpChannel.CONTROL, 0) }

        val (clean, _) = encryptedSession()
        assertTrue(clean.onClosed(DmsdpChannel.CONTROL, 0).isEmpty())
        assertNull(clean.nextTickAtMillis)
        assertTrue(clean.onTick(Long.MAX_VALUE).isEmpty())
        assertFailsWith<IllegalStateException> { clean.feed(DmsdpChannel.CONTROL, hex("00")) }

        val (closed, _) = encryptedSession()
        assertTrue(closed.close().isEmpty())
        assertTrue(closed.onTick(Long.MAX_VALUE).isEmpty())
        assertFailsWith<IllegalStateException> { closed.feed(DmsdpChannel.CONTROL, hex("00")) }
    }

    @Test
    fun messageParsingKeepsOrderAndRawValues() {
        val message = DmsdpMessage.parse("GET_PARAMETER rtsp://x DMSDP/1.0\r\nB:  2 \r\na: 1\r\nB: 3\r\n\r\nbody".toByteArray())
        assertEquals("GET_PARAMETER rtsp://x DMSDP/1.0", message.startLine)
        assertEquals(listOf("B" to "2", "a" to "1", "B" to "3"), message.headers)
        assertEquals("2", message.header("b"))
        assertTrue(message.hasDuplicateHeaders())
        assertEquals("body", String(message.body))
        assertTrue(!message.contentLengthMatches())
        assertNull(message.statusCode)
        assertEquals(
            "OPTIONS * DMSDP/1.0\r\nA: 1\r\n\r\nxy",
            String(DmsdpMessage.encode("OPTIONS * DMSDP/1.0", listOf("A" to "1"), "xy".toByteArray())),
        )
    }

    @Test
    fun sendVoiceWakeupEncodesHotWordRecord() {
        val plain = DmsdpSession(Synthetic.config(), Synthetic.KEY, SequenceRandom())
        assertTrue(plain.sendVoiceWakeup(true).isEmpty(), "未加密前不发语音唤醒指令")

        val (session, _) = encryptedSession()
        val startFrame = session.sendVoiceWakeup(true).only<DmsdpAction.Send>().bytes
        val startRecord = DeviceRecords.parseAll(phone.openControlFrame(startFrame)).single()
        assertEquals(1L, startRecord.module)
        assertEquals(DmsdpSession.TYPE_VOICE_HOT_WORD, startRecord.type)
        val startJson = String(startRecord.data, Charsets.UTF_8)
        assertTrue("\"wakeType\":\"buttonPress\"" in startJson, startJson)
        assertTrue("\"intent\":\"startVoiceRecognize\"" in startJson, startJson)

        val stopFrame = session.sendVoiceWakeup(false).only<DmsdpAction.Send>().bytes
        val stopRecord = DeviceRecords.parseAll(phone.openControlFrame(stopFrame)).single()
        assertEquals(1L, stopRecord.module)
        assertEquals(DmsdpSession.TYPE_VOICE_HOT_WORD, stopRecord.type)
        val stopJson = String(stopRecord.data, Charsets.UTF_8)
        assertTrue("\"intent\":\"stopVoiceRecognize\"" in stopJson, stopJson)
    }

    @Test
    fun mediaMetadataUsesType515MapsStatus3And6AndRepliesRespCode() {
        val (session, _) = encryptedSession()

        // 507 是低油/低电，不再解析为歌名，按官方清单归入暂缓处置
        val lowFuel = """{"lowFuel":true}""".toByteArray()
        val out507 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 507, lowFuel))
        assertEquals(507, out507.only<DmsdpEvent.ControlDataHandled>().type)
        assertTrue(out507.none { it is DmsdpEvent.MediaMetadataUpdated })

        // 515 官方格式：Status=3 播放，Status=6 缓冲（均视为播放中），Status=1 停止 / 2 暂停 / 0 无任务为非播放
        val cases = listOf(3 to true, 6 to true, 1 to false, 2 to false, 0 to false)
        for ((status, expectedPlaying) in cases) {
            val payload = """{"MediaData":{"Name":"晴天","Artist":"周杰伦","TotalTime":269,"ElapsedTime":12,"Status":$status}}""".toByteArray()
            val out = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 515, payload))
            val meta = out.filterIsInstance<DmsdpEvent.MediaMetadataUpdated>().single()
            assertEquals("晴天", meta.title)
            assertEquals("周杰伦", meta.artist)
            assertEquals(expectedPlaying, meta.playing, "Status=$status")
            val reply = DeviceRecords.parseAll(phone.openControlFrame(out.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
            assertEquals(1L, reply.module)
            assertEquals(515, reply.type)
            assertEquals("""{"MediaDataResp":{"RespCode":100000}}""", reply.data.decodeToString())
        }

        // 纯 ElapsedTime 进度包：仍回 RespCode=100000，但不发 MediaMetadataUpdated 避免 1s 刷仪表
        val tickPayload = """{"MediaData":{"ElapsedTime":45}}""".toByteArray()
        val tickOut = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 515, tickPayload))
        assertTrue(tickOut.none { it is DmsdpEvent.MediaMetadataUpdated })
        val tickReply = DeviceRecords.parseAll(phone.openControlFrame(tickOut.only<DmsdpAction.Send>().bytes)).single()
        assertEquals("""{"MediaDataResp":{"RespCode":100000}}""", tickReply.data.decodeToString())
    }

    @Test
    fun metaDataAbility514SendsOfficialRequestAndParsesResponse() {
        val plain = DmsdpSession(Synthetic.config(), Synthetic.KEY, SequenceRandom())
        assertTrue(plain.sendMetaDataAbilityRequest().isEmpty())

        val (session, _) = encryptedSession()
        val defaultFrame = session.sendMetaDataAbilityRequest().only<DmsdpAction.Send>().bytes
        val defaultRecord = DeviceRecords.parseAll(phone.openControlFrame(defaultFrame)).single()
        assertEquals(1L, defaultRecord.module)
        assertEquals(514, defaultRecord.type)
        assertEquals("""{"RequestAAData":1}""", defaultRecord.data.decodeToString())

        val reqFrame = session.sendMetaDataAbilityRequest(63).only<DmsdpAction.Send>().bytes
        val reqRecord = DeviceRecords.parseAll(phone.openControlFrame(reqFrame)).single()
        assertEquals(1L, reqRecord.module)
        assertEquals(514, reqRecord.type)
        assertEquals("""{"RequestAAData":63}""", reqRecord.data.decodeToString())

        val resp = """{"ResponseAAData":{"MEDIA":true,"CALL":false,"NAVIGATION":true,"IOT":false}}""".toByteArray()
        val ev = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 514, resp))
            .only<DmsdpEvent.MetaDataAbilityReceived>()
        assertEquals(mapOf("MEDIA" to true, "CALL" to false, "NAVIGATION" to true, "IOT" to false), ev.abilities)
    }

    @Test
    fun message531AndForegroundApp533ParseAndReplyRespCode100000() {
        val (session, _) = encryptedSession()

        val msg531 = """{"MessageData":{"Status":0,"Type":2,"Id":1020,"Title":"消息","MainText":"是否允许访问通话数据？"}}""".toByteArray()
        val out531 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 531, msg531))
        val ev531 = out531.filterIsInstance<DmsdpEvent.MessageMetaDataReceived>().single()
        assertEquals(2, ev531.msgType)
        assertEquals(0, ev531.status)
        assertEquals(1020, ev531.id)
        val reply531 = DeviceRecords.parseAll(phone.openControlFrame(out531.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals(531, reply531.type)
        assertEquals("""{"MessageDataResp":{"RespCode":100000,"Id":1020,"Type":2}}""", reply531.data.decodeToString())

        val app533 = """{"status":1,"appType":"video","appName":"tv.danmaku.bili"}""".toByteArray()
        val out533 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 533, app533))
        val ev533 = out533.filterIsInstance<DmsdpEvent.ForegroundAppUpdated>().single()
        assertEquals(1, ev533.status)
        assertEquals("video", ev533.appType)
        assertEquals("tv.danmaku.bili", ev533.appName)
        assertEquals("""{"RespCode":"100000"}""", ev533.replyPayload)
        val reply533 = DeviceRecords.parseAll(phone.openControlFrame(out533.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals(533, reply533.type)
        assertEquals("""{"RespCode":"100000"}""", reply533.data.decodeToString())

        // 533 畸形报文：按比亚迪 SDK response533(false) 回字符串 "-100000"
        val bad533 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 533, "not-json".toByteArray()))
        val evBad533 = bad533.filterIsInstance<DmsdpEvent.ForegroundAppUpdated>().single()
        assertEquals("""{"RespCode":"-100000"}""", evBad533.replyPayload)
        val replyBad533 = DeviceRecords.parseAll(phone.openControlFrame(bad533.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals("""{"RespCode":"-100000"}""", replyBad533.data.decodeToString())

        // 542 导航接力：解析 latitude/longitude/address 并按比亚迪原厂回字符串 errorCode="100000"
        val nav542 = """{"latitude":22.5431,"longitude":114.0579,"address":"市民中心|深圳市福田区福中三路"}""".toByteArray()
        val out542 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 542, nav542))
        val ev542 = out542.filterIsInstance<DmsdpEvent.NavRelayReceived>().single()
        assertEquals(22.5431, ev542.latitude)
        assertEquals(114.0579, ev542.longitude)
        assertEquals("市民中心|深圳市福田区福中三路", ev542.address)
        assertEquals("""{"errorCode":"100000"}""", ev542.replyPayload)
        val reply542 = DeviceRecords.parseAll(phone.openControlFrame(out542.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals(542, reply542.type)
        assertEquals("""{"errorCode":"100000"}""", reply542.data.decodeToString())

        // 545 重置 SDK 数据：单向通知无回包
        val out545 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 545, "{}".toByteArray()))
        val ev545 = out545.only<DmsdpEvent.ControlDataHandled>()
        assertEquals(545, ev545.type)
        assertEquals("RESET_SDK_DATA", ev545.name)
        assertTrue(out545.none { it is DmsdpAction.Send })
    }

    @Test
    fun userActiveDisconnect518RepliesAckAndEmitsCleanEvent() {
        val (session, _) = encryptedSession()
        val out = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 518, """{"isUserDisconnect":0}""".toByteArray()))
        val ev = out.filterIsInstance<DmsdpEvent.UserActiveDisconnect>().single()
        assertTrue("isUserDisconnect" in ev.rawPreview)
        val reply = DeviceRecords.parseAll(phone.openControlFrame(out.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals(518, reply.type)
        assertEquals("""{"isUserDisconnect":1}""", reply.data.decodeToString())
    }

    @Test
    fun codecAbility535GatesBlockingByIsSupport() {
        val (session, _) = encryptedSession()
        // 未收到 isSupport=true 之前禁止发 isBlocking
        assertTrue(session.sendCodecBlocking(true).isEmpty())
        val out = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 535, """{"isSupport":true}""".toByteArray()))
        val ev = out.only<DmsdpEvent.CodecAbilityReceived>()
        assertEquals(true, ev.isSupport)
        assertTrue(out.none { it is DmsdpAction.Send })
        val block = DeviceRecords.parseAll(phone.openControlFrame(session.sendCodecBlocking(true).only<DmsdpAction.Send>().bytes)).single()
        assertEquals(535, block.type)
        assertEquals("""{"isBlocking":true}""", block.data.decodeToString())
    }

    @Test
    fun voicePrompt519AndBidirectionalOfficialApisEncodeCorrectly() {
        val (session, _) = encryptedSession()

        // 519 查询：按规范回复不支持本地提示音 -1
        val out519 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 519, """{"isVoicePromptSupport":1}""".toByteArray()))
        assertEquals(519, out519.filterIsInstance<DmsdpEvent.ControlDataHandled>().single().type)
        val reply519 = DeviceRecords.parseAll(phone.openControlFrame(out519.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals(519, reply519.type)
        assertEquals("""{"isVoicePromptSupport":-1}""", reply519.data.decodeToString())

        // 503 导航策略与焦点
        val policy503 = DeviceRecords.parseAll(phone.openControlFrame(session.sendNavFocusPolicy(2).only<DmsdpAction.Send>().bytes)).single()
        assertEquals(503, policy503.type)
        assertEquals("""{"navFocusPolicy":2}""", policy503.data.decodeToString())
        val nav503 = DeviceRecords.parseAll(phone.openControlFrame(session.sendNavFocus("NATIVE").only<DmsdpAction.Send>().bytes)).single()
        assertEquals("""{"navFocus":"NATIVE"}""", nav503.data.decodeToString())

        // 504 车机通话可用态
        val call504 = DeviceRecords.parseAll(phone.openControlFrame(session.sendCallAvailable(true).only<DmsdpAction.Send>().bytes)).single()
        assertEquals(504, call504.type)
        assertEquals("""{"isCallAvailable":true}""", call504.data.decodeToString())

        // 502 原始 PNG 字节（要求合法 8 字节 PNG 魔数且不超过单帧上限）
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00)
        val icon502 = DeviceRecords.parseAll(phone.openControlFrame(session.sendBrandIconPng(png).only<DmsdpAction.Send>().bytes)).single()
        assertEquals(502, icon502.type)
        assertContentEquals(png, icon502.data)
        // 收到手机 {"brandIconData":"PNG"} 请求时发出 BrandIconRequested 事件
        val out502Req = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 502, """{"brandIconData":"PNG"}""".toByteArray()))
        val req502 = out502Req.filterIsInstance<DmsdpEvent.BrandIconRequested>().single()
        assertEquals("PNG", req502.format)
        assertFailsWith<IllegalArgumentException> { session.sendBrandIconPng("not-a-png".toByteArray()) }

        // 510 传感器数据（空字段不发送；有真实数据时按官方结构编码）
        assertTrue(session.sendSensorData(123456L).isEmpty())
        val sensor510 = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendSensorData(123456L, speedKmh = 60, illuminationLx = 10 to 500).only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals(510, sensor510.type)
        assertEquals(
            """{"service":"sensorData","subService":"transmission","command":1,"data":{"illumination":[10,500],"speed":60},"timestamp":123456}""",
            sensor510.data.decodeToString(),
        )
    }

    @Test
    fun remainingChecklistTypesReplyExplicitUnsupportedOrRedactedResp() {
        val (session, _) = encryptedSession()

        // 500 车控能力询问：明确回复各项 support=false
        val out500 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 500, """{"VehicleControlCapability":{}}""".toByteArray()))
        assertEquals(500, out500.filterIsInstance<DmsdpEvent.ControlDataHandled>().single().type)
        val reply500 = DeviceRecords.parseAll(phone.openControlFrame(out500.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals(500, reply500.type)
        val json500 = reply500.data.decodeToString()
        assertTrue("\"VehicleControlCapabilityResp\"" in json500)
        assertTrue("\"support\":\"true\"" !in json500)
        assertTrue("\"support\":\"false\"" in json500)

        // 516 通话元数据：源头脱敏，并回 CallDataResp 100000
        val out516 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 516, """{"CallData":{"ContactName":"张三","RemoteNumber":"13800138000"}}""".toByteArray()),
        )
        val ev516 = out516.filterIsInstance<DmsdpEvent.ControlDataHandled>().single()
        assertEquals("516 [已脱敏]", ev516.rawPreview)
        val reply516 = DeviceRecords.parseAll(phone.openControlFrame(out516.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals("""{"CallDataResp":{"RespCode":100000}}""", reply516.data.decodeToString())

        // 530 场景元数据：回 ScenceDataResp 100000 携带 Id/Type
        val out530 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 530, """{"ScenceData":{"Type":2,"Status":0,"Id":7867,"Title":"晴"}}""".toByteArray()),
        )
        assertEquals(530, out530.filterIsInstance<DmsdpEvent.ControlDataHandled>().single().type)
        val reply530 = DeviceRecords.parseAll(phone.openControlFrame(out530.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals("""{"ScenceDataResp":{"RespCode":100000,"Id":7867,"Type":2,"CardClick":false}}""", reply530.data.decodeToString())

        // 509 快捷键与 555 媒体控制发送/回包、556 播放状态注册/响应
        val req509 = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendShortcutKey("MEDIA").only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals(509, req509.type)
        assertEquals("""{"KEYCODE":"MEDIA"}""", req509.data.decodeToString())

        val req555 = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendMediaControl("playNext").only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals(555, req555.type)
        assertEquals("""{"command":"playNext","parameter":{}}""", req555.data.decodeToString())

        val req556 = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendMediaPlaybackStateQuery().only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals(556, req556.type)
        assertEquals("""{"MediaDataReq":{"action":"registerMediaControlCommandChange"}}""", req556.data.decodeToString())

        val out556 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(
                1,
                556,
                """{"validCommands":{"isCanPlayPrevious":true,"isCanPlayNext":true,"isCanPlay":true,"isCanLoopMode":false,"isCanFavor":true,"isCanSeek":false},"playbackState":{"loopMode":2,"isFavorite":true}}""".toByteArray(),
            ),
        )
        val ev556 = out556.only<DmsdpEvent.MediaPlaybackStateReceived>()
        assertEquals(true, ev556.isCanPlayNext)
        assertEquals(false, ev556.isCanLoopMode)
        assertEquals(2, ev556.loopMode)
        assertEquals(true, ev556.isFavorite)

        // 508 车服务发送接口与接收不伪造回包
        val req508 = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendServiceChannelDataToApp("ping").only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals(508, req508.type)
        assertEquals("""{"dataToApp":"ping"}""", req508.data.decodeToString())

        // 511 共享上网协商请求与手机取消确认
        val req511 = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendNetServiceRequest(enable = true).only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals(511, req511.type)
        assertEquals("""{"service":"net","subService":"internetShare","command":0,"data":{"enable":1}}""", req511.data.decodeToString())
        val stop511 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 511, """{"service":"net","subService":"internetShare","command":1,"data":{"enable":0}}""".toByteArray()),
        )
        val reply511 = DeviceRecords.parseAll(phone.openControlFrame(stop511.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals("""{"service":"net","subService":"internetShare","command":1,"errorCode":100000}""", reply511.data.decodeToString())

        // 521 息屏亮屏：能力查询回 isSupportAbility=-1，控制指令回 response=100004
        val q521 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 521, """{"queryScreenState":"state"}""".toByteArray()))
        val r521q = DeviceRecords.parseAll(phone.openControlFrame(q521.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals("""{"isSupportAbility":-1}""", r521q.data.decodeToString())
        val c521 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 521, """{"deviceScreenOper":2}""".toByteArray()))
        val r521c = DeviceRecords.parseAll(phone.openControlFrame(c521.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals("""{"response":100004}""", r521c.data.decodeToString())

        // 522 摄像头拍照：能力查询与拍照指令均按官方回 errorCode=100004
        val q522 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 522, """{"service":"photo","subService":"capability","command":0}""".toByteArray()))
        val r522q = DeviceRecords.parseAll(phone.openControlFrame(q522.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals("""{"service":"photo","subService":"capability","command":0,"errorCode":100004}""", r522q.data.decodeToString())

        // 523 默认原厂，不请求胶囊
        val q523 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 523, """{"service":"virtualModem","subService":"capability","command":0}""".toByteArray()))
        val r523q = DeviceRecords.parseAll(phone.openControlFrame(q523.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals(523, r523q.type)
        assertEquals(
            """{"service":"virtualModem","subService":"capability","command":1,"errorCode":100003,"data":{"showCallUI":0}}""",
            r523q.data.decodeToString(),
        )
        assertEquals(
            """{"service":"virtualModem","subService":"capability","command":1,"errorCode":100003,"data":{"showCallUI":0}}""",
            q523.filterIsInstance<DmsdpEvent.ControlDataHandled>().single().replyPayload,
        )

        // 561 queryRemaining：官方与比亚迪 SDK 均未查到定义，仅探针记录不编造回包
        val q561 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 561, """{"queryRemaining":{}}""".toByteArray()))
        val e561 = q561.only<DmsdpEvent.ControlDataHandled>()
        assertEquals(561, e561.type)
        assertEquals("QUERY_REMAINING_561", e561.name)
        assertEquals("""{"queryRemaining":{}}""", e561.rawPreview)
        assertEquals(null, e561.replyPayload)
        assertTrue(q561.none { it is DmsdpAction.Send }, "type=561 未查到定义不应编造回包")

        // 其余观测通知与明确不支持/暂缓类型：均显式分类且不伪造回复
        for (t in listOf(503, 508, 509, 510, 511, 517, 519, 521, 522, 523, 537, 555)) {
            val out = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, t, "{}".toByteArray()))
            assertEquals(t, out.only<DmsdpEvent.ControlDataHandled>().type)
            assertTrue(out.none { it is DmsdpAction.Send }, "type=$t 不应伪造响应")
        }
    }

    @Test
    fun modemWindowExcludesLateSetupAndNeverTraces516Contact() {
        val logs = mutableListOf<String>()
        val config = DmsdpConfig(
            host = Synthetic.host(), deviceId = Synthetic.SELF_ID, bluetoothMac = Synthetic.MAC,
            localIp = Synthetic.LOCAL_IP, phoneIp = Synthetic.PHONE_IP, traceHiCar = { logs.add(it) },
        )
        val (session, _) = encryptedSession(config = config)
        session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 516, """{"ContactName":"SyntheticCaller"}""".toByteArray()), 1000000)
        assertTrue(logs.none { "SyntheticCaller" in it })
        assertTrue(logs.any { "516 RX" in it })
        session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 504, """{"callState":2}""".toByteArray()), 1000100)
        fun setup(service: String, now: Long) {
            session.feed(DmsdpChannel.CONTROL, phone.encryptedText("SETUP * DMSDP/1.0\r\nServiceID: $service\r\n\r\n"), now)
        }
        setup("virmodemspeaker", 1003100)
        setup("virmodemmic", 1003101)
        session.onTick(1003102)
        assertTrue(logs.any { "virmodemspeaker=true virmodemmic=false" in it })
    }

    @Test
    fun virtualModem523ProbeModesAndUnpluggedRollback() {
        checkProbe(ModemProbe.SHOW_UI, true, """100003,"data":{"showCallUI":1}""")
        checkProbe(ModemProbe.VIRTUAL, true, "100000")
        checkProbe(ModemProbe.VIRTUAL, false, """100003,"data":{"showCallUI":0}""")
    }

    private fun checkProbe(mode: ModemProbe, plugged: Boolean, expected: String) {
        val config = DmsdpConfig(
            host = Synthetic.host(),
            deviceId = Synthetic.SELF_ID,
            bluetoothMac = Synthetic.MAC,
            localIp = Synthetic.LOCAL_IP,
            phoneIp = Synthetic.PHONE_IP,
            modemProbe = mode,
            isDataTypePlugged = { type -> plugged || type != DmsdpSession.TYPE_VIRTUAL_MODEM },
        )
        val (session, _) = encryptedSession(config = config)

        val out = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 523, """{"service":"virtualModem","subService":"capability","command":0}""".toByteArray()),
        )
        val reply = DeviceRecords.parseAll(phone.openControlFrame(out.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals(523, reply.type)
        assertEquals(
            """{"service":"virtualModem","subService":"capability","command":1,"errorCode":$expected}""",
            reply.data.decodeToString(),
        )
        assertEquals(
            """{"service":"virtualModem","subService":"capability","command":1,"errorCode":$expected}""",
            out.filterIsInstance<DmsdpEvent.ControlDataHandled>().single().replyPayload,
        )
    }

    @Test
    fun fusionDesktop528And529And532ProbeProtocol() {
        val plugged = mutableSetOf(528, 529, 532)
        val traces = mutableListOf<String>()
        val config = DmsdpConfig(
            host = Synthetic.host(),
            deviceId = Synthetic.SELF_ID,
            bluetoothMac = Synthetic.MAC,
            localIp = Synthetic.LOCAL_IP,
            phoneIp = Synthetic.PHONE_IP,
            traceHiCar = { traces += it },
            isDataTypePlugged = { it in plugged },
        )
        val (session, _) = encryptedSession(config = config)

        // 528 应用列表请求：二轮默认带 RequestCode=-57（无缓存），也支持指定 0 或 null，日志记录实际发送值不自行脱敏
        val req528 = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendAppsListRequest("00010001").only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals(528, req528.type)
        assertEquals("""{"RequestData":"all","RequestCaller":"00010001","RequestCode":-57}""", req528.data.decodeToString())
        assertTrue(traces.any { "type=528" in it && "00010001" in it && "-57" in it })

        val req528Cached = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendAppsListRequest("00010001", requestCode = 0).only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals("""{"RequestData":"all","RequestCaller":"00010001","RequestCode":0}""", req528Cached.data.decodeToString())

        // 528 回执：解析 ReceiptAction 并原样保留完整报文与字节，不臆测未公开字段，不伪造回复
        val raw528 = """{"ReceiptAction":"ok","UnknownAppsPayload":[{"pkg":"com.example.map","icon":"BASE64_SAMPLE"}]}"""
        val out528 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 528, raw528.toByteArray()))
        val ev528 = out528.only<DmsdpEvent.AppsListReceived>()
        assertEquals(raw528, ev528.rawPreview)
        assertEquals("ok", ev528.receiptAction)
        assertContentEquals(raw528.toByteArray(), ev528.data)
        assertTrue(out528.none { it is DmsdpAction.Send })

        // 529 应用启动请求：按规格发 RequestApp{Action:"start",AppPackage}
        val req529 = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendAppOperation("com.example.music").only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals(529, req529.type)
        assertEquals("""{"RequestApp":{"Action":"start","AppPackage":"com.example.music"}}""", req529.data.decodeToString())

        // 529 回包：解析 RespCode（100000 成功 / 100001・100002 失败），并保留原文
        val out529Ok = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 529, """{"RequestAppResp":{"RespCode":100000,"AppPackage":"com.example.music","Description":"success"}}""".toByteArray()),
        )
        val ev529Ok = out529Ok.only<DmsdpEvent.AppOperationResult>()
        assertEquals(100000, ev529Ok.respCode)
        assertEquals("com.example.music", ev529Ok.appPackage)
        assertEquals("success", ev529Ok.description)
        assertTrue(out529Ok.none { it is DmsdpAction.Send })

        val out529Fail = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 529, """{"RequestAppResp":{"RespCode":100002,"AppPackage":"com.missing.app"}}""".toByteArray()),
        )
        assertEquals(100002, out529Fail.only<DmsdpEvent.AppOperationResult>().respCode)

        // 532 双形态（ProjectAction 与 AuthorizedData，兼容嵌套与字符串化 JSON）：对照比亚迪原厂 SDK 不发 532 回包
        val out532Fg = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 532, """{"ProjectAction":{"Background":false,"RespCode":"100000"}}""".toByteArray()),
        )
        val ev532Fg = out532Fg.only<DmsdpEvent.ScreenCastBackgroundChanged>()
        assertEquals(false, ev532Fg.background)
        assertEquals("ProjectAction", ev532Fg.form)
        assertEquals("100000", ev532Fg.respCode)
        assertFalse(ev532Fg.stringified)
        assertTrue(out532Fg.none { it is DmsdpAction.Send })

        val out532BgStr = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 532, """{"ProjectAction":"{\"Background\":true,\"RespCode\":\"100000\"}"}""".toByteArray()),
        )
        val ev532BgStr = out532BgStr.only<DmsdpEvent.ScreenCastBackgroundChanged>()
        assertEquals(true, ev532BgStr.background)
        assertEquals("ProjectAction", ev532BgStr.form)
        assertTrue(ev532BgStr.stringified)
        assertTrue(out532BgStr.none { it is DmsdpAction.Send })

        // AuthorizedData 对照比亚迪 DesktopSdkManager.onAuthed：Authorized=true -> finishActivity(回融合页 background=true)，false -> toHiCarActivityAuth(拉投屏页 background=false)
        val out532AuthTrue = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 532, """{"AuthorizedData":"{\"Authorized\":true}"}""".toByteArray()),
        )
        val ev532AuthTrue = out532AuthTrue.only<DmsdpEvent.ScreenCastBackgroundChanged>()
        assertEquals(true, ev532AuthTrue.background)
        assertEquals(true, ev532AuthTrue.authorized)
        assertEquals("AuthorizedData", ev532AuthTrue.form)
        assertTrue(ev532AuthTrue.stringified)
        assertTrue(out532AuthTrue.none { it is DmsdpAction.Send })

        val out532AuthFalse = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 532, """{"AuthorizedData":{"Authorized":false}}""".toByteArray()),
        )
        val ev532AuthFalse = out532AuthFalse.only<DmsdpEvent.ScreenCastBackgroundChanged>()
        assertEquals(false, ev532AuthFalse.background)
        assertEquals(false, ev532AuthFalse.authorized)
        assertEquals("AuthorizedData", ev532AuthFalse.form)
        assertFalse(ev532AuthFalse.stringified)
        assertTrue(out532AuthFalse.none { it is DmsdpAction.Send })

        // 插头拔出阻断：528/529 不发，532 仍抛出事件供诊断记录且不回包
        plugged.clear()
        assertTrue(session.sendAppsListRequest("00010001").isEmpty())
        assertTrue(session.sendAppOperation("com.example.music").isEmpty())
        val out532Blocked = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 532, """{"ProjectAction":{"Background":true}}""".toByteArray()),
        )
        assertEquals(true, out532Blocked.only<DmsdpEvent.ScreenCastBackgroundChanged>().background)
        assertTrue(out532Blocked.none { it is DmsdpAction.Send })
    }

    @Test
    fun unpluggedDataTypesAreBlockedAtProtocolLayer() {
        val plugged = mutableSetOf(501, 506, 515, 519)
        val config = DmsdpConfig(
            host = Synthetic.host(),
            deviceId = Synthetic.SELF_ID,
            bluetoothMac = Synthetic.MAC,
            localIp = Synthetic.LOCAL_IP,
            phoneIp = Synthetic.PHONE_IP,
            isDataTypePlugged = { it in plugged },
        )
        val (session, _) = encryptedSession(config = config)
        assertEquals(1, session.sendDrivingMode(0).sends(DmsdpChannel.CONTROL).size)
        // 拔出 506 与 515、519：发送与自动回包均阻断
        plugged.remove(506)
        plugged.remove(515)
        plugged.remove(519)
        assertTrue(session.sendDrivingMode(0).isEmpty(), "506 拔出后不得发送")
        val out515 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 515, """{"MediaData":{"Name":"晴天","Status":3}}""".toByteArray()))
        assertTrue(out515.sends(DmsdpChannel.CONTROL).isEmpty(), "515 拔出后不得自动回 100000")
        assertTrue(out515.filterIsInstance<DmsdpEvent.MediaMetadataUpdated>().size == 1, "仍解析原始报文供 5 步面板展示")
        val out519 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 519, """{"isVoicePromptSupport":1}""".toByteArray()))
        assertTrue(out519.sends(DmsdpChannel.CONTROL).isEmpty(), "519 拔出后不得回复 -1")

        // 506 / 514 / 535 拔出后的优雅释放帧：仅允许发送 -1 / 0 / false，其他值一律拒绝
        val release506 = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendDrivingMode(-1, allowWhenUnplugged = true).only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals(506, release506.type)
        assertEquals("""{"drivingMode":-1}""", release506.data.decodeToString())
        assertFailsWith<IllegalArgumentException> { session.sendDrivingMode(0, allowWhenUnplugged = true) }

        val close514 = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendMetaDataAbilityRequest(abilityMask = 0, allowWhenUnplugged = true).only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals(514, close514.type)
        assertEquals("""{"RequestAAData":0}""", close514.data.decodeToString())
        assertFailsWith<IllegalArgumentException> { session.sendMetaDataAbilityRequest(abilityMask = 63, allowWhenUnplugged = true) }

        // 535 拔出期间收到 isSupport=true 仍缓存能力，重插即可发 isBlocking=true，拔出仅允许发 isBlocking=false 释放
        session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 535, """{"isSupport":true}""".toByteArray()))
        assertTrue(session.sendCodecBlocking(true).isEmpty(), "535 拔出时不得上报阻塞")
        plugged.add(535)
        assertEquals(1, session.sendCodecBlocking(true).sends(DmsdpChannel.CONTROL).size, "535 重插后应复用缓存的 isSupport=true")
        plugged.remove(535)
        val release535 = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendCodecBlocking(false, allowWhenUnplugged = true).only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals("""{"isBlocking":false}""", release535.data.decodeToString())
        assertFailsWith<IllegalArgumentException> { session.sendCodecBlocking(true, allowWhenUnplugged = true) }

        // 531 消息元数据响应回传 Id 与 Type
        plugged.add(531)
        val out531 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 531, """{"MessageData":{"Id":1020,"Type":2,"Status":0,"Title":"低电量"}}""".toByteArray()),
        )
        val reply531 = DeviceRecords.parseAll(phone.openControlFrame(out531.filterIsInstance<DmsdpAction.Send>().single().bytes)).single()
        assertEquals(531, reply531.type)
        assertEquals("""{"MessageDataResp":{"RespCode":100000,"Id":1020,"Type":2}}""", reply531.data.decodeToString())

        // 524-527 官方预留：插通时探针记录前200字节且不回编造ACK；拔出后只记一条已中断，后续彻底静默
        for (reservedType in 524..527) {
            plugged.add(reservedType)
            val probeOut = session.feed(
                DmsdpChannel.CONTROL,
                phone.encryptedRecord(1, reservedType, """{"probe":"hello_$reservedType"}""".toByteArray()),
            )
            val probeEv = probeOut.only<DmsdpEvent.ControlDataHandled>()
            assertEquals(reservedType, probeEv.type)
            assertTrue("hello_$reservedType" in probeEv.rawPreview)
            assertTrue(probeOut.none { it is DmsdpAction.Send }, "预留通道 $reservedType 不得回编造 ACK")

            plugged.remove(reservedType)
            val firstStop = session.feed(
                DmsdpChannel.CONTROL,
                phone.encryptedRecord(1, reservedType, """{"probe":"blocked_1"}""".toByteArray()),
            )
            assertEquals(1, firstStop.filterIsInstance<DmsdpEvent.ControlDataHandled>().size)
            assertTrue("已中断" in firstStop.only<DmsdpEvent.ControlDataHandled>().disposition)
            val secondStop = session.feed(
                DmsdpChannel.CONTROL,
                phone.encryptedRecord(1, reservedType, """{"probe":"blocked_2"}""".toByteArray()),
            )
            assertTrue(secondStop.isEmpty(), "拔出后第二条预留报文应彻底停止日志探针")
        }
    }

    @Test
    fun fusionMessage531WithButtonsDefersReplyForUserDialog() {
        val fusionConfig = DmsdpConfig(
            host = Synthetic.host(),
            deviceId = Synthetic.SELF_ID,
            bluetoothMac = Synthetic.MAC,
            localIp = Synthetic.LOCAL_IP,
            phoneIp = Synthetic.PHONE_IP,
            display = Synthetic.DISPLAY,
            fusionManagement = true,
        )
        val (session, _) = encryptedSession(config = fusionConfig)
        val confirm531 = """{"MessageData":{"Status":0,"Type":2,"Id":1025,"AppName":"HUAWEI HiCar","MainText":"是否允许访问手机数据？","Button1":"允许","Button2":"暂不"}}""".toByteArray()
        val out = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 531, confirm531))
        val ev = out.filterIsInstance<DmsdpEvent.MessageMetaDataReceived>().single()
        assertEquals(1025, ev.id)
        assertEquals("HUAWEI HiCar", ev.appName)
        assertEquals("允许", ev.button1)
        assertEquals("暂不", ev.button2)
        assertFalse(ev.autoReplied)
        assertTrue(out.filterIsInstance<DmsdpAction.Send>().isEmpty())
    }
}
