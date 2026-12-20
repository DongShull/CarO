package io.github.dongshull.caro.core.hisight

import io.github.dongshull.caro.core.hisight.control.ControlFrameDecoder
import io.github.dongshull.caro.core.hisight.control.ControlFraming
import io.github.dongshull.caro.core.hisight.control.RtspParser
import io.github.dongshull.caro.core.hisight.crypto.AesCtr
import java.security.SecureRandom
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 融合档零帧停流重复 SETUP 触发 HiSight 重协商兜底单测（默认关，经典/镜像不受影响）。 */
class FusionSetupRenegotiationTest {
    private val key = ByteArray(16) { (0x40 + it).toByte() }

    private inner class Phone {
        val ctr = AesCtr(key)
        val random = SecureRandom()
        var encrypted = false

        fun frame(text: String): ByteArray {
            val plain = ascii(text)
            return ControlFraming.encode(if (encrypted) ctr.seal(plain, random) else plain)
        }

        fun request(method: String, cseq: Int, body: String) =
            frame("$method rtsp://example.invalid/s RTSP/1.0\r\nCSeq: $cseq\r\nContent-Type: text/parameters\r\nContent-Length: ${body.length}\r\n\r\n$body")

        fun read(outputs: List<HiSightOutput>): List<String> = outputs.filterIsInstance<HiSightOutput.Send>()
            .filter { it.channel == HiSightChannel.CONTROL }
            .map { send ->
                val decoder = ControlFrameDecoder()
                decoder.append(send.bytes, 0, send.bytes.size)
                val payload = decoder.next()!!
                val plain = if (encrypted) ctr.open(payload) else payload
                val parsed = RtspParser.parse(plain)
                parsed.firstLine + "#" + parsed.cseq
            }
    }

    private fun HiSightReceiver.feed(bytes: ByteArray) = feedControl(bytes, 0, bytes.size, 0L)

    private fun negotiateFirstPlay(receiver: HiSightReceiver, phone: Phone) {
        receiver.start()
        receiver.feed(
            phone.frame("RTSP/1.0 200 OK\r\nCSeq: 1\r\n\r\n") +
                phone.frame("ANNOUNCE * RTSP/1.0\r\nCSeq: 8\r\nContent-Type: text/parameters\r\nContent-Length: 55\r\n\r\nencrypt_description: encrypt_list=aes128ctr;version=1\r\n"),
        )
        phone.encrypted = true
        receiver.feed(phone.frame("OPTIONS * RTSP/1.0\r\nCSeq: 9\r\n\r\n"))
        receiver.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 2\r\n\r\n"))
        receiver.feed(phone.request("SET_PARAMETER", 11, "his_video_formats: codecs 1;width 640;height 480;fps 30\r\n"))
        receiver.feed(phone.request("SET_PARAMETER", 12, "his_trigger_method: SETUP\r\n"))
        receiver.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 3\r\nTransport: RTP/AVP/TCP;unicast;server_port=5000\r\n\r\n"))
        receiver.onVideoConnected()
        receiver.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 4\r\n\r\n"))
    }

    private fun oneVideoFrame(seq: Int, ts: Long, ssrcByte: Byte = 1): ByteArray {
        val es = ByteArray(64) { (it * 13 + 5).toByte() }
        es[0] = 0; es[1] = 0; es[2] = 0; es[3] = 1; es[4] = 5
        val iv = ByteArray(16) { (ts.toInt() + it).toByte() }
        val pes = byteArrayOf(0, 0, 1, 0xE0.toByte(), 0, 0, 0x84.toByte(), 0x80.toByte(), 5, 0x21, 0, 1, 0, 1) +
            AesCtr(key).seal(es, FixedRandom(listOf(iv)))
        val rtp = byteArrayOf(
            0x80.toByte(), (96 or 0x80).toByte(),
            (seq ushr 8).toByte(), seq.toByte(),
            (ts ushr 24).toByte(), (ts ushr 16).toByte(), (ts ushr 8).toByte(), ts.toByte(),
            ssrcByte, 2, 3, 4,
        ) + pes
        return byteArrayOf(
            (rtp.size ushr 24).toByte(), (rtp.size ushr 16).toByte(), (rtp.size ushr 8).toByte(), rtp.size.toByte(),
        ) + rtp
    }

    @Test
    fun disabledByDefaultNeverRenegotiatesOnRepeatedSetup() {
        val phone = Phone()
        val config = HiSightConfig(640, 480, 640, 480, 30, 160)
        assertFalse(config.allowZeroFrameSetupRenegotiation)
        val receiver = HiSightReceiver(key, config, SecureRandom(), AccessUnitSink { }, TimeZone.getTimeZone("UTC"))
        negotiateFirstPlay(receiver, phone)

        val out = receiver.feed(phone.request("SET_PARAMETER", 20, "his_trigger_method: SETUP\r\n"))
        assertFalse(out.any { it is HiSightOutput.ResetMedia })
        assertEquals(listOf("RTSP/1.0 200 OK#20"), phone.read(out))
    }

    @Test
    fun fusionZeroFrameRepeatedSetupResetsMediaAndNegotiatesNewPorts() {
        val phone = Phone()
        var delivered = 0
        val config = HiSightConfig(640, 480, 640, 480, 30, 160, allowZeroFrameSetupRenegotiation = true)
        val receiver = HiSightReceiver(key, config, SecureRandom(), AccessUnitSink { delivered++ }, TimeZone.getTimeZone("UTC"))
        negotiateFirstPlay(receiver, phone)

        // 零帧下收到手机重复 SETUP：先 ResetMedia，再回 200 OK + 新 SETUP(#5)
        val out = receiver.feed(phone.request("SET_PARAMETER", 20, "his_trigger_method: SETUP\r\n"))
        assertTrue(out.any { it is HiSightOutput.ResetMedia }, "零帧兜底应发出 ResetMedia")
        assertEquals(listOf("RTSP/1.0 200 OK#20", "SETUP * RTSP/1.0#5"), phone.read(out))

        // 手机回新 SETUP 200 OK（换了新视频端口 6000）
        val newSetup = receiver.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 5\r\nTransport: RTP/AVP/TCP;unicast;server_port=6000\r\n\r\n"))
        val connects = newSetup.filterIsInstance<HiSightOutput.Connect>()
        assertEquals(1, connects.size)
        assertEquals(6000, connects.single().port)

        // 新视频端口连上后发新 PLAY(#6) 并可按新 SSRC 正常解帧
        assertEquals(listOf("PLAY * RTSP/1.0#6"), phone.read(receiver.onVideoConnected()))
        val played = receiver.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 6\r\n\r\n"))
        assertEquals(listOf<HiSightOutput>(HiSightOutput.PlayAccepted), played)

        val packet = oneVideoFrame(seq = 10, ts = 3000, ssrcByte = 9)
        receiver.feedVideo(packet, 0, packet.size)
        assertEquals(1, delivered)
    }

    @Test
    fun fusionActiveVideoBlocksRenegotiationUntilStalled() {
        val phone = Phone()
        var now = 1_000L
        var delivered = 0
        val config = HiSightConfig(640, 480, 640, 480, 30, 160, allowZeroFrameSetupRenegotiation = true)
        val receiver = HiSightReceiver(
            key,
            config,
            SecureRandom(),
            AccessUnitSink { delivered++ },
            TimeZone.getTimeZone("UTC"),
            clockMillis = { now },
        )
        negotiateFirstPlay(receiver, phone)

        val packet = oneVideoFrame(seq = 1, ts = 3000, ssrcByte = 1)
        receiver.feedVideo(packet, 0, packet.size)
        assertEquals(1, delivered)

        // 刚收过帧（1s 内）：重复 SETUP 不应重置正在正常播放的通道
        now = 2_000L
        val whileActive = receiver.feed(phone.request("SET_PARAMETER", 20, "his_trigger_method: SETUP\r\n"))
        assertFalse(whileActive.any { it is HiSightOutput.ResetMedia })
        assertEquals(listOf("RTSP/1.0 200 OK#20"), phone.read(whileActive))

        // 停流 >= 5s 后：允许重协商，且旧 SSRC 不会污染新 VideoDepacketizer
        now = 7_000L
        val whileStalled = receiver.feed(phone.request("SET_PARAMETER", 21, "his_trigger_method: SETUP\r\n"))
        assertTrue(whileStalled.any { it is HiSightOutput.ResetMedia })
        assertEquals(listOf("RTSP/1.0 200 OK#21", "SETUP * RTSP/1.0#5"), phone.read(whileStalled))

        receiver.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 5\r\nTransport: RTP/AVP/TCP;unicast;server_port=6002\r\n\r\n"))
        receiver.onVideoConnected()
        receiver.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 6\r\n\r\n"))
        val newSsrcPacket = oneVideoFrame(seq = 50, ts = 9000, ssrcByte = 7)
        receiver.feedVideo(newSsrcPacket, 0, newSsrcPacket.size)
        assertEquals(2, delivered)
    }

    @Test
    fun staleInFlightPlayResponseAfterResetIsSafelyAbsorbed() {
        val phone = Phone()
        val config = HiSightConfig(640, 480, 640, 480, 30, 160, allowZeroFrameSetupRenegotiation = true)
        val receiver = HiSightReceiver(key, config, SecureRandom(), AccessUnitSink { }, TimeZone.getTimeZone("UTC"))
        receiver.start()
        receiver.feed(
            phone.frame("RTSP/1.0 200 OK\r\nCSeq: 1\r\n\r\n") +
                phone.frame("ANNOUNCE * RTSP/1.0\r\nCSeq: 8\r\nContent-Type: text/parameters\r\nContent-Length: 55\r\n\r\nencrypt_description: encrypt_list=aes128ctr;version=1\r\n"),
        )
        phone.encrypted = true
        receiver.feed(phone.frame("OPTIONS * RTSP/1.0\r\nCSeq: 9\r\n\r\n"))
        receiver.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 2\r\n\r\n"))
        receiver.feed(phone.request("SET_PARAMETER", 11, "his_video_formats: codecs 1;width 640;height 480;fps 30\r\n"))
        receiver.feed(phone.request("SET_PARAMETER", 12, "his_trigger_method: SETUP\r\n"))
        receiver.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 3\r\nTransport: RTP/AVP/TCP;unicast;server_port=5000\r\n\r\n"))
        // 发出 PLAY#4，但手机尚未回 200 OK，就发来重复 SETUP
        assertEquals(listOf("PLAY * RTSP/1.0#4"), phone.read(receiver.onVideoConnected()))

        val resetOut = receiver.feed(phone.request("SET_PARAMETER", 20, "his_trigger_method: SETUP\r\n"))
        assertTrue(resetOut.any { it is HiSightOutput.ResetMedia })
        assertEquals(listOf("RTSP/1.0 200 OK#20", "SETUP * RTSP/1.0#5"), phone.read(resetOut))

        // 旧 PLAY#4 的迟到 200 OK 不应抛异常，也不应误发 PlayAccepted
        val latePlayOk = receiver.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 4\r\n\r\n"))
        assertTrue(latePlayOk.isEmpty())
    }
}
