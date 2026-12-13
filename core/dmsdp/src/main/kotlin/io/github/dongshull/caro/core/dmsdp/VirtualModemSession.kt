package io.github.dongshull.caro.core.dmsdp

import io.github.dongshull.caro.core.common.MalformedMessageException
import io.github.dongshull.caro.core.dmsdp.audio.AudioCodec
import io.github.dongshull.caro.core.dmsdp.audio.AudioDepacketizer
import io.github.dongshull.caro.core.dmsdp.audio.AudioEvent
import io.github.dongshull.caro.core.dmsdp.audio.AudioFraming
import io.github.dongshull.caro.core.dmsdp.audio.AudioPacket
import io.github.dongshull.caro.core.dmsdp.audio.AudioRoute
import io.github.dongshull.caro.core.dmsdp.audio.AudioStreamInfo
import io.github.dongshull.caro.core.dmsdp.audio.AudioStreamListener
import io.github.dongshull.caro.core.dmsdp.audio.AudioTransport
import io.github.dongshull.caro.core.dmsdp.audio.MicCodec
import io.github.dongshull.caro.core.dmsdp.audio.MicEndReason
import io.github.dongshull.caro.core.dmsdp.audio.MicEvent
import io.github.dongshull.caro.core.dmsdp.audio.MicSummary
import io.github.dongshull.caro.core.dmsdp.audio.MicPacketizer
import io.github.dongshull.caro.core.dmsdp.audio.MicParameters
import java.security.SecureRandom
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal enum class ModemDirection(val serviceId: String, val sessionType: String, val channel: Int) {
    MIC(DmsdpConfig.MODEM_MIC_ID, "9", DmsdpConfig.MODEM_MIC_TYPE),
    SPEAKER(DmsdpConfig.MODEM_SPEAKER_ID, "10", DmsdpConfig.MODEM_SPEAKER_TYPE),
}

/** 通话的上下行各有一个 UDP 端口，经 DMSDP 加密控制连接协商。 */
internal class VirtualModemSession(
    private val cipher: AesCtr,
    private val random: SecureRandom,
    private val listener: AudioStreamListener,
    private val onMicEvent: (MicEvent) -> Unit,
    private val sendText: (ByteArray, DmsdpSession.Outputs) -> Unit,
    private val nextCSeq: () -> Int,
    private val phoneClockUs: (Long) -> Long?,
) {
    private class Stream(
        val direction: ModemDirection,
        val id: String,
        var parameters: MicParameters,
        var deadline: Long?,
    ) {
        var port = 0
        var peerPort = 0
        var requestCSeq: String? = null
        var responseReceived = false
        var downlink: Downlink? = null
        var packetizer: MicPacketizer? = null
        var timestamp = 0L
        var samples = 0L
        var audioMillis = 0L
        var packets = 0L
        var bytes = 0L
    }

    private inner class Downlink(val info: AudioStreamInfo) : AudioDepacketizer.Output {
        val decoder = AudioDepacketizer(cipher, info, this)
        var bytes = 0L
        private var receivedAudio = false

        override fun onPacket(packet: AudioPacket) {
            packet.route = AudioRoute.CALL
            listener.onAudioPacket(packet)
            if (!receivedAudio) {
                receivedAudio = true
                listener.onAudioEvent(AudioEvent.Note(info, "虚拟 Modem channel=512 stage=first_audio"))
            }
            if (!callAudioReady && micActive) {
                callAudioReady = true
                listener.onAudioEvent(AudioEvent.Note(info, "虚拟 Modem channel=256/512 stage=ready"))
                listener.onAudioEvent(AudioEvent.ModemCallAudioReady)
            }
        }

        override fun onFraming(framing: AudioFraming) = listener.onAudioEvent(AudioEvent.FramingDetected(info, framing))
        override fun onUnknown(reason: String, head: ByteArray) =
            listener.onAudioEvent(AudioEvent.FramingUnknown(info, reason, head))

        override fun onNote(message: String) = listener.onAudioEvent(AudioEvent.Note(info, message))
    }

    private val streams = mutableMapOf<ModemDirection, Stream>()
    private var playbackId = 0L
    private var callAudioReady = false

    @Volatile
    private var portMismatchLogged = false

    val micActive: Boolean get() = streams[ModemDirection.MIC]?.packetizer != null
    val nextDeadline: Long? get() = streams.values.mapNotNull { it.deadline }.minOrNull()

    fun accepts(message: DmsdpMessage): Boolean =
        if (message.isResponse) responseStream(message) != null else direction(message) != null

    fun handle(message: DmsdpMessage, nowMillis: Long, out: DmsdpSession.Outputs) {
        if (message.hasDuplicateHeaders() || !message.contentLengthMatches()) return
        if (message.isResponse) {
            val stream = responseStream(message) ?: return
            stream.requestCSeq = null
            stream.responseReceived = true
            if (message.statusCode != 200) {
                stage(stream.direction, "failed", "reason=peer_rejected status=${message.statusCode}", out)
                stop(stream.direction, out)
            } else if (stream.direction == ModemDirection.SPEAKER) {
                // 从 200 OK 的 Transport 里记住手机下行源端口；之后 feed 只接受这个端口。
                MicSession.clientPorts(message.header("Transport"))?.first?.let { stream.peerPort = it }
                stream.deadline = null
            }
            if (message.statusCode == 200) stage(stream.direction, "response", "status=200", out)
            return
        }
        val direction = direction(message) ?: return
        val cseq = message.header("CSeq")?.takeIf { CSEQ.matches(it) } ?: return
        val current = streams[direction]
        val id = message.header("DataSessionID")?.takeIf { SESSION_ID.matches(it) } ?: return
        val trigger = MicSession.triggerMethod(message)?.uppercase()
        when {
            message.method == "SET_PARAMETER" && trigger == "OPTIONS" && message.header("Simple") == "1" -> {
                val raw = message.header("ParaAudio") ?: message.header("AudioParameter")
                val parameters = parameters(id, raw, current?.takeIf { it.id == id }?.parameters)
                if (parameters == null) {
                    stage(direction, "failed", "reason=invalid_audio_parameters", out)
                    return
                }
                stage(direction, "request", "method=OPTIONS cseq=$cseq", out)
                reply(direction, id, cseq, out)
                if (current?.id == id) {
                    update(current, parameters)
                    return
                }
                stop(direction, out, MicEndReason.REPLACED)
                streams[direction] = Stream(direction, id, parameters, nowMillis + SETUP_TIMEOUT_MS)
                out.add(DmsdpAction.BindModemAudio(direction == ModemDirection.MIC))
            }
            message.method == "SETUP" && direction == ModemDirection.MIC && current?.id == id -> {
                val port = MicSession.clientPorts(message.header("Transport"))?.first
                if (port == null || current.port == 0) {
                    stage(direction, "failed", "reason=invalid_setup_transport", out)
                    return
                }
                stage(direction, "request", "method=SETUP cseq=$cseq", out)
                reply(direction, id, cseq, out, listOf("Transport" to "RTP/AVP/UDP;unicast;server_port=${current.port}--1"))
                current.peerPort = port
                current.deadline = null
                stage(direction, "transport_ready", "status=200", out)
                if (current.packetizer == null) {
                    current.packetizer = MicPacketizer(cipher, random)
                    current.timestamp = (phoneClockUs(nowMillis) ?: nowMillis * 1_000) * 90 / 1_000
                    onMicEvent(MicEvent.Started(current.parameters))
                }
            }
            message.method in TEARDOWN || (message.method == "SET_PARAMETER" && trigger != null && trigger in TEARDOWN) -> {
                reply(direction, id, cseq, out)
                if (current?.id == id) stop(direction, out, MicEndReason.PEER_TEARDOWN)
            }
            message.method == "SET_PARAMETER" && trigger == null -> {
                val raw = message.header("AudioParameter") ?: return
                reply(direction, id, cseq, out)
                if (current?.id == id) parameters(id, raw, current.parameters)?.let { update(current, it) }
            }
        }
    }

    fun portReady(direction: ModemDirection, port: Int, out: DmsdpSession.Outputs) {
        val stream = streams[direction] ?: return
        if (port !in 1..0xFFFF) {
            // 本地 UDP 端口还没绑好时不发 OPTIONS/SETUP，避免手机按无效端口建流后等超时。
            stage(direction, "failed", "reason=udp_bind_failed", out)
            stop(direction, out)
            return
        }
        stream.port = port
        val cseq = nextCSeq().toString()
        stream.requestCSeq = cseq
        val speaker = direction == ModemDirection.SPEAKER
        val codec = if (speaker) MicCodec.AAC else stream.parameters.codec
        val headers = listOf(
            "Simple" to "1",
            "CryptoVer" to "1",
            "CryptoAbility" to "222",
            "CryptoAlg" to "aes128-ctr",
            "Fillp" to "0",
            "Codec" to codec.compressedFlag.toString(),
        )
        val transport = if (speaker) listOf("Transport" to "RTP/AVP/UDP;unicast;client_port=$port--1") else emptyList()
        val method = if (speaker) "SETUP" else "OPTIONS"
        stage(direction, "request_sent", "method=$method cseq=$cseq", out)
        sendText(DmsdpMessage.encode("$method * ${DmsdpMessage.VERSION}", common(direction, stream.id, cseq) + headers + transport), out)
    }

    fun feed(data: ByteArray, offset: Int, length: Int, sourcePort: Int = -1) {
        val stream = streams[ModemDirection.SPEAKER]?.takeIf { it.port != 0 } ?: return
        if (length == 0) return
        if (sourcePort > 0 && stream.peerPort > 0 && sourcePort != stream.peerPort) {
            if (!portMismatchLogged) {
                portMismatchLogged = true
                listener.onAudioEvent(AudioEvent.Note(null, "丢弃非协商端口的 Modem 下行（只记录一次）"))
            }
            return
        }
        stream.deadline = null
        val downlink = stream.downlink ?: openDownlink(stream.parameters).also { stream.downlink = it }
        downlink.bytes += length
        listener.onAudioRawData(downlink.info, data, offset, length)
        downlink.decoder.feed(data, offset, length)
    }

    fun sendMic(data: ByteArray, offset: Int, length: Int, out: DmsdpSession.Outputs) {
        val stream = streams[ModemDirection.MIC] ?: return
        val packetizer = stream.packetizer ?: return
        val p = stream.parameters
        if (p.codec == MicCodec.AAC) {
            if (length !in 1..MicPacketizer.MAX_AAC_FRAME) return
            sendPacket(stream, packetizer.aac(data, offset, length, timestamp(stream)), out)
            stream.samples += 1024
        } else {
            val usable = length - length % p.frameBytes
            val maxChunk = MicPacketizer.MAX_PCM_BUFFER - MicPacketizer.MAX_PCM_BUFFER % p.frameBytes
            var sent = 0
            while (sent < usable) {
                val chunk = minOf(maxChunk, usable - sent)
                for (packet in packetizer.pcm(data, offset + sent, chunk, timestamp(stream))) {
                    sendPacket(stream, packet, out)
                }
                stream.samples += chunk / p.frameBytes
                sent += chunk
            }
        }
    }

    private fun sendPacket(stream: Stream, packet: ByteArray, out: DmsdpSession.Outputs) {
        out.add(DmsdpAction.SendModemMic(stream.peerPort, packet))
        if (stream.packets == 0L) stage(stream.direction, "first_audio", "", out)
        stream.packets++
        stream.bytes += packet.size
    }

    fun tick(nowMillis: Long, out: DmsdpSession.Outputs) {
        for (direction in ModemDirection.entries) {
            val deadline = streams[direction]?.deadline ?: continue
            if (nowMillis >= deadline) {
                val stream = streams.getValue(direction)
                val reason = when {
                    stream.port == 0 -> "udp_bind_timeout"
                    stream.responseReceived -> "peer_setup_timeout"
                    else -> "control_response_timeout"
                }
                stage(direction, "failed", "reason=$reason next=peer_options", out)
                stop(direction, out)
            }
        }
    }

    fun stop(direction: ModemDirection, out: DmsdpSession.Outputs, reason: MicEndReason = MicEndReason.PEER_CLOSED) {
        val stream = streams.remove(direction) ?: return
        out.add(DmsdpAction.CloseModemAudio(direction == ModemDirection.MIC))
        if (stream.packetizer != null) {
            val p = stream.parameters
            val summary = MicSummary(
                p.dataSessionId, stream.port, true, stream.packets, stream.bytes,
                stream.audioMillis + stream.samples * 1_000 / p.sampleRate, 0,
            )
            onMicEvent(MicEvent.Stopped(p, reason, summary))
        }
        stream.downlink?.let(::closeDownlink)
        // 下行流结束即“双向通话就绪”失效，第二通 Modem 没建起来时 HFP 门控不能继续当成已就绪。
        callAudioReady = false
    }

    fun close(out: DmsdpSession.Outputs) {
        stop(ModemDirection.MIC, out, MicEndReason.SESSION_CLOSED)
        stop(ModemDirection.SPEAKER, out)
    }

    private fun stage(direction: ModemDirection, stage: String, detail: String, out: DmsdpSession.Outputs) {
        val mic = if (micActive) "ready" else if (ModemDirection.MIC in streams) "pending" else "idle"
        val speaker = streams[ModemDirection.SPEAKER]
        val down = when {
            speaker == null -> "idle"
            speaker.downlink != null -> "receiving"
            speaker.responseReceived -> "transport_ready"
            else -> "pending"
        }
        val result = if (stage == "failed") " 失败" else ""
        out.event(DmsdpEvent.AudioNote(
            "虚拟 Modem channel=${direction.channel} stage=$stage uplink=$mic downlink=$down$result $detail".trimEnd(),
        ))
    }

    private fun update(stream: Stream, parameters: MicParameters) {
        if (stream.parameters.sameFormat(parameters)) return
        stream.timestamp = timestamp(stream)
        stream.audioMillis += stream.samples * 1_000 / stream.parameters.sampleRate
        stream.samples = 0
        stream.parameters = parameters
        if (stream.packetizer != null) onMicEvent(MicEvent.ParametersChanged(parameters))
        val old = stream.downlink ?: return
        stream.downlink = null
        closeDownlink(old)
    }

    private fun timestamp(stream: Stream): Long = stream.timestamp + stream.samples * 90_000 / stream.parameters.sampleRate

    private fun closeDownlink(downlink: Downlink) {
        listener.onAudioEvent(AudioEvent.PeerClosed(downlink.info, downlink.bytes))
    }

    private fun openDownlink(p: MicParameters): Downlink = Downlink(
        AudioStreamInfo(
            // speaker 方向 SETUP 始终宣告 AAC（compressedFlag=1），解码器必须同样按 AAC 建，
            // 不能跟随手机参数里的 codec 声明，否则宣告与解码不一致会出现整通下行噪声/无声。
            "modem-${++playbackId}", p.sampleRate, p.channels, p.bitsPerSample, MicCodec.AAC.paraValue,
            AudioCodec.AAC, AudioTransport.UDP, p.parameters,
        ),
    )

    private fun parameters(id: String, raw: String?, base: MicParameters?): MicParameters? {
        if (raw.isNullOrBlank() && base != null) return base
        if ((raw?.length ?: 0) > 200) return null
        val fields = parseAudioParameterFields(raw.orEmpty()) { return null }
        // 参数里的 Codec 是 paraValue，OPTIONS / SETUP 头用 compressedFlag。
        val text = "SampleRate=${fields["samplerate"] ?: base?.sampleRate ?: 48_000};" +
            "Format=${fields["format"] ?: base?.bitsPerSample ?: 16};" +
            "ChannelNum=${fields["channelnum"] ?: base?.channels ?: 2};" +
            "Codec=${fields["codec"] ?: base?.codec?.paraValue ?: MicCodec.AAC.paraValue}"
        val p = MicSession.parseParameters(id, text) ?: return null
        return MicParameters(id, p.sampleRate, p.channels, p.bitsPerSample, p.codec, p.parameters, callAudio = true)
    }

    private fun direction(message: DmsdpMessage): ModemDirection? =
        ModemDirection.entries.firstOrNull { message.header("ServiceID") == it.serviceId }

    private fun responseStream(message: DmsdpMessage): Stream? {
        val cseq = message.header("CSeq") ?: return null
        return streams.values.firstOrNull { it.requestCSeq == cseq }
    }

    private fun common(direction: ModemDirection, id: String, cseq: String) = listOf(
        "ServiceID" to direction.serviceId, "ServiceType" to direction.sessionType, "DataSessionID" to id, "CSeq" to cseq,
    )

    private fun reply(
        direction: ModemDirection, id: String, cseq: String, out: DmsdpSession.Outputs,
        headers: List<Pair<String, String>> = emptyList(),
    ) = sendText(DmsdpMessage.encode("DMSDP/1.0 200 OK", common(direction, id, cseq) + headers), out)

    companion object {
        const val CAPABILITY_MODULE = 1L
        const val CAPABILITY_TYPE = 523
        private const val SETUP_TIMEOUT_MS = 10_000L
        private val CSEQ = Regex("[0-9]{1,9}")
        private val SESSION_ID = Regex("-?[0-9]{1,19}")
        private val TEARDOWN = setOf("TEARDOWN", "CLOSE")

        fun capabilityReply(body: ByteArray, model: String): ByteArray? {
            val query = try {
                DeviceMessageHandler.parseObject(body, "虚拟 Modem 能力询问")
            } catch (_: MalformedMessageException) {
                return null
            }
            if (query["service"] != JsonPrimitive("virtualModem") || query["subService"] != JsonPrimitive("capability")) return null
            return buildJsonObject {
                put("service", "virtualModem")
                put("subService", "capability")
                put("command", (query["command"] as? JsonPrimitive)?.intOrNull ?: 0)
                put("errorCode", 100000)
                put("modelId", model)
            }.toString().toByteArray(Charsets.UTF_8)
        }
    }
}
