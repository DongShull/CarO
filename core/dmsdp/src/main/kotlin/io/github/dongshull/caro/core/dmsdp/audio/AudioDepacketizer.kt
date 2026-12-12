package io.github.dongshull.caro.core.dmsdp.audio

import io.github.dongshull.caro.core.common.codec.ReceiveBuffer
import io.github.dongshull.caro.core.common.toHex
import io.github.dongshull.caro.core.dmsdp.AesCtr

/**
 * 音频数据连接的拆包：TCP 字节流 → 帧 → RTP → 载荷。
 *
 * 这条连接上的分帧还没有确定的说法，所以先**识别**：按 [FrameKind] 里的几种帧头、每种再分「帧内直接是 RTP」
 * 和「帧内是 `IV16 ‖ AES-128-CTR 密文`、解开才是 RTP」，逐个试。RTP 版本位只有 2 位，随机数据一帧命中的概率是
 * 四分之一，所以要**同一路（同一个 SSRC）连续 [LOCK_PACKETS] 个 RTP 包**都满足：帧长首尾相接、版本是 2、
 * 载荷类型不变、序号逐个加一，才算认出来。第一个 RTP 包之前允许有至多 [MAX_LEADING] 个帧头合法但内容不是 RTP 的帧，
 * 中间夹着的 RTCP 包不打断判断。
 *
 * **一条连接上可能有几路**：手机分流时音乐和导航是两个 SSRC（路号见 [AudioBus]），包交错着到。所以识别和之后的
 * 序号检查都按 SSRC 分开记：识别期间最多容许 [MAX_LANES] 路，再多就当这种分帧不对；认出来之后新出现的路记一条诊断、
 * 照常交出，各路各算各的序号跳变。
 *
 * 认出来之后，用这几包的载荷再定：手机**实际**发的是什么编码（以 ADTS 头开头就是 AAC，否则当 PCM，
 * 不看车机要的是什么）、载荷本身是不是又一层 `IV16 ‖ 密文`，以及 PCM 载荷像不像声音（见 [PcmProbe]）；
 * 之后按这个结论逐包拆、逐包交出。载荷前面带 12 字节头（见 [PayloadHeader]；PCM 常带，有的手机 AAC 也带）的包，
 * 去掉头再交出。
 *
 * **这里有意不按「格式不对就抛异常」处理**：声音是附带的功能，它的数据对不上不能连累投屏。
 * 识别不出来（候选全部对不上、识别窗口超过 [DETECT_LIMIT]、连接结束时还没认出来）或认出来之后又失步，
 * 都转成原始模式：出一条诊断，之后只靠上层的原始字节回调交出数据，不再拆包。单个坏帧只计数、跳过。
 *
 * 不是线程安全的；只在协议线程上用。
 */
internal class AudioDepacketizer(
    private val cipher: AesCtr,
    private var stream: AudioStreamInfo,
    private val out: Output,
) {
    interface Output {
        fun onFraming(framing: AudioFraming)
        fun onUnknown(reason: String, head: ByteArray)
        fun onPacket(packet: AudioPacket)
        fun onNote(message: String)
    }

    private enum class Mode { DETECTING, STREAMING, RAW }

    private val buffer = ReceiveBuffer(INITIAL_BUFFER)
    private var mode = Mode.DETECTING
    private val trials = ArrayList<Trial>()
    private var plan: Trial? = null
    private var defaultDecision = PayloadDecision(stream.codec, payloadEncrypted = false, playable = true)
    private var lockingLaneId: Long? = null
    private val preDecidedLanes = HashMap<Long, PayloadDecision>()
    private var leadingSkipped = 0

    /** 去掉过 12 字节头的 PCM 包数、带不上头（原样交出）的 PCM 包数。 */
    var pcmHeadersStripped = 0L
        private set
    var pcmWithoutHeader = 0L
        private set
    private var pcmTrailerNoted = false

    /** 去掉过 12 字节头的 AAC 包数。 */
    var aacHeadersStripped = 0L
        private set

    /** 带包尾路号（见 [PayloadHeader.trailerBus]）、去掉过头和包尾的包数（AAC、PCM 都算，不计入上面两项）。 */
    var trailerBusPackets = 0L
        private set
    private var trailerLengthNoted = false

    private val head = ByteArray(HEAD_BYTES)
    private var headLength = 0
    private val rtp = RtpView()
    private val iv = ByteArray(AesCtr.IV_BYTES)
    private var frameScratch = ByteArray(INITIAL_SCRATCH)
    private var payloadScratch = ByteArray(INITIAL_SCRATCH)
    private val packet = AudioPacket(stream)

    /** 认出来之后各路的运行状态（序号、编码、可播、PCM 字节序，按 [AudioBus.lane]，最多记 [MAX_TRACKED_LANES] 路）。 */
    private val lanes = LinkedHashMap<Long, LaneStats>()
    private var untrackedPackets = 0L
    private var notes = 0

    /** 收到的字节数（含识别失败后原样交出的）。 */
    var bytes = 0L
        private set
    var packets = 0L
        private set
    var rtcpPackets = 0L
        private set
    var sequenceGaps = 0L
        private set
    var badFrames = 0L
        private set

    /** 分帧结论，一句话（给汇总用）。 */
    var conclusion: String = "没有收到数据"
        private set

    /** 各路收到的包数，一句话（给汇总用），例如「第 8 路 1200 包、第 0 路 56 包」。 */
    val streams: String
        get() = buildString {
            for ((lane, stats) in lanes) {
                if (isNotEmpty()) append("、")
                append(AudioBus.laneLabel(lane)).append(' ').append(stats.packets).append(" 包")
            }
            if (untrackedPackets > 0) append("、其余 $untrackedPackets 包没分路记")
        }

    /** 汇总展示用的 PCM 字节序：优先取锁帧那一路的结论，否则取首个已判定的 PCM 路。 */
    val pcmByteOrder: PcmByteOrder
        get() = lockingLaneId?.let { lanes[it]?.byteOrder?.order }
            ?.takeIf { it != PcmByteOrder.UNDECIDED }
            ?: lanes.values.firstOrNull { it.byteOrder.order != PcmByteOrder.UNDECIDED }?.byteOrder?.order
            ?: PcmByteOrder.UNDECIDED

    init {
        // 「每帧尝试解密」排在前面；同一种帧头下两种解释不会同时连续命中。
        for (frame in FrameKind.entries) {
            trials += Trial(frame, sealed = true)
            trials += Trial(frame, sealed = false)
        }
    }

    fun feed(data: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= data.size - length) { "范围非法" }
        if (length == 0) return
        bytes += length
        keepHead(data, offset, length)
        when (mode) {
            Mode.RAW -> Unit
            Mode.DETECTING -> {
                buffer.append(data, offset, length)
                conclusion = "还没识别出分帧"
                detect(final = false)
            }
            Mode.STREAMING -> {
                if (buffer.size == 0) {
                    drainDirect(data, offset, offset + length)
                } else {
                    buffer.append(data, offset, length)
                    drain()
                }
            }
        }
    }

    /** 数据会话中途变更采样参数时同步更新，后续音频包及各路声道/整帧判断立即按新参数生效。 */
    fun updateStream(updated: AudioStreamInfo) {
        val layoutChanged = updated.channels != stream.channels || updated.bitsPerSample != stream.bitsPerSample
        stream = updated
        packet.stream = updated
        if (layoutChanged) {
            for (stats in lanes.values) {
                stats.byteOrder = ByteOrderDetector(updated.channels)
                stats.oddPcmNoted = false
                stats.pcmTailLength = 0
            }
        }
    }

    /** 连接结束（被关或出错）：还在识别就按已有数据下结论，残留的半帧只记一笔。 */
    fun finish() {
        if (mode == Mode.DETECTING && bytes > 0) detect(final = true)
        if (mode == Mode.STREAMING && buffer.size > 0) note("连接结束时留下 ${buffer.size} 字节不完整的帧")
        buffer.clear()
        frameScratch = ByteArray(0)
        payloadScratch = ByteArray(0)
    }

    // ---------------- 识别 ----------------

    private fun detect(final: Boolean) {
        val overLimit = buffer.size >= DETECT_LIMIT
        // 连续几包都对得上已经是很强的证据：哪个候选先认出来就用哪个，不等排在前面、还卡在某个大长度上的候选。
        for (trial in trials) {
            trial.advance()
            if (trial.locked) {
                lock(trial)
                return
            }
        }
        if (final) {
            // 连接已经结束：同一路连续两包对得上也接受。
            trials.firstOrNull { it.rejection == null && it.lockingLane().frames.size >= 2 }?.let {
                lock(it)
                return
            }
        }
        when {
            trials.all { it.rejection != null } ->
                giveUp("每种分帧都对不上（" + trials.joinToString("；") { "${it.label}：${it.rejection}" } + "）")
            overLimit -> giveUp("前 ${buffer.size} 字节里没能识别出分帧")
            final -> giveUp("连接结束时还没识别出分帧（共 ${buffer.size} 字节）")
        }
    }

    private fun giveUp(reason: String) {
        mode = Mode.RAW
        conclusion = "分帧识别不出来"
        buffer.clear()
        out.onUnknown(reason, head.copyOf(headLength))
    }

    private fun lock(trial: Trial) {
        plan = trial
        mode = Mode.STREAMING
        var header = ""
        val lane = trial.lockingLane()
        val payloads = lane.frames.mapNotNull { (bodyAt, bodyLength) ->
            if (parseFrame(buffer.array, buffer.start + bodyAt, bodyLength, trial.sealed)) {
                if (header.isEmpty()) header = rtp.describeHeader()
                rtp.data.copyOfRange(rtp.payloadStart, rtp.payloadEnd)
            } else {
                null
            }
        }
        val lockDecision = decidePayload(payloads, emitNotes = true)
        defaultDecision = lockDecision
        val shown = payloads.map { if (lockDecision.payloadEncrypted) decryptPayloadCopy(it) ?: it else it }
        preDecidedLanes.clear()
        val grouped = LinkedHashMap<Long, MutableList<ByteArray>>()
        for (i in payloads.indices) {
            val inspected = shown[i]
            val tb = PayloadHeader.trailerBus(inspected, 0, inspected.size)
            val laneId = AudioBus.lane(lane.ssrc, tb)
            grouped.getOrPut(laneId) { ArrayList() } += payloads[i]
        }
        if (grouped.size == 1) {
            val onlyId = grouped.keys.first()
            lockingLaneId = onlyId
            preDecidedLanes[onlyId] = lockDecision
        } else {
            lockingLaneId = grouped.maxByOrNull { it.value.size }?.key
            for ((id, list) in grouped) {
                if (list.size >= 2) preDecidedLanes[id] = decidePayload(list, emitNotes = false)
            }
        }
        val framing = AudioFraming(
            frame = trial.frame.label,
            frameEncrypted = trial.sealed,
            payloadEncrypted = lockDecision.payloadEncrypted,
            payloadCodec = lockDecision.codec,
            leadingFrames = trial.leading,
            payloadType = lane.payloadType,
            ssrc = lane.ssrc,
            rtpHeader = header,
            payloadLengths = shown.map { it.size },
            playable = lockDecision.playable,
            head = head.copyOf(headLength),
            payloadHead = shown.firstOrNull()?.let { it.copyOf(minOf(it.size, HEAD_BYTES)) } ?: ByteArray(0),
        )
        conclusion = "分帧=${trial.label}，载荷 ${lockDecision.codec.label}" +
            (if (lockDecision.payloadEncrypted) "，载荷再解一层" else "") +
            (if (lockDecision.playable) "" else "，载荷像噪声（静音）")
        out.onFraming(framing)
        note("手机实际发的是 ${lockDecision.codec.label}（按载荷判断；车机要的是 ${stream.codec.label}）")
        drain()
    }

    /**
     * 定载荷这一层（按识别用的几包多数决定，个别包例外不影响），依次看：原样是 ADTS → 去掉前 16 字节当 IV 解开后
     * 是 ADTS（都算 AAC；ADTS 帧前带 12 字节头或包尾路号的也算）→ 原样像 PCM → 解开后像 PCM（都算 PCM）。
     * 像不像 PCM 至少要有一包够长才判断。都不中时按车机要的编码走：载荷都太短、判断不了就照常放；判断过、两头都
     * 不像时，要的是 AAC 就原样送解码器，要的是 PCM 就判为不能放（多半还有一层没解开的封装，免得放出噪声）。
     */
    private fun decidePayload(payloads: List<ByteArray>, emitNotes: Boolean): PayloadDecision {
        if (payloads.isEmpty()) return PayloadDecision(stream.codec, payloadEncrypted = false, playable = true)
        var adtsPlain = 0
        var adtsEnc = 0
        var pcmPlain = 0
        var pcmEnc = 0
        var judgeablePlain = false
        var judgeableEnc = false
        var allEncryptedEligible = true
        for (p in payloads) {
            if (looksLikeAdtsPayload(p, 0, p.size)) adtsPlain++
            if (canJudgePcmPayload(p, 0, p.size)) {
                judgeablePlain = true
                if (looksLikePcmPayload(p, 0, p.size)) pcmPlain++
            }
            val dec = decryptPayloadCopy(p)
            if (dec == null) {
                allEncryptedEligible = false
            } else {
                if (looksLikeAdtsPayload(dec, 0, dec.size)) adtsEnc++
                if (canJudgePcmPayload(dec, 0, dec.size)) {
                    judgeableEnc = true
                    if (looksLikePcmPayload(dec, 0, dec.size)) pcmEnc++
                }
            }
        }
        return resolveDecision(
            count = payloads.size,
            adtsPlain = adtsPlain,
            adtsEnc = adtsEnc,
            pcmPlain = pcmPlain,
            pcmEnc = pcmEnc,
            judgeablePlain = judgeablePlain,
            judgeableEnc = judgeableEnc,
            allEncryptedEligible = allEncryptedEligible,
            emitNotes = emitNotes,
        )
    }

    private fun resolveDecision(
        count: Int,
        adtsPlain: Int,
        adtsEnc: Int,
        pcmPlain: Int,
        pcmEnc: Int,
        judgeablePlain: Boolean,
        judgeableEnc: Boolean,
        allEncryptedEligible: Boolean,
        emitNotes: Boolean,
    ): PayloadDecision = when {
        adtsPlain * 2 > count -> PayloadDecision(AudioCodec.AAC, payloadEncrypted = false, playable = true)
        allEncryptedEligible && adtsEnc * 2 > count -> PayloadDecision(AudioCodec.AAC, payloadEncrypted = true, playable = true)
        stream.bitsPerSample != PCM_BITS && stream.codec == AudioCodec.PCM -> {
            if (emitNotes) note("PCM 位深为 ${stream.bitsPerSample} 位，只支持 $PCM_BITS 位，静音不放")
            PayloadDecision(AudioCodec.PCM, payloadEncrypted = false, playable = false)
        }
        judgeablePlain && pcmPlain * 2 > count -> PayloadDecision(AudioCodec.PCM, payloadEncrypted = false, playable = true)
        allEncryptedEligible && judgeableEnc && pcmEnc * 2 > count ->
            PayloadDecision(AudioCodec.PCM, payloadEncrypted = true, playable = true)
        !judgeablePlain -> {
            if (emitNotes) note("载荷太短、判断不了是不是 PCM，按车机要的 ${stream.codec.label} 处理")
            PayloadDecision(stream.codec, payloadEncrypted = false, playable = true)
        }
        else -> {
            if (emitNotes) note("载荷既不像 ADTS 也不像 PCM，按车机要的 ${stream.codec.label} 处理")
            PayloadDecision(stream.codec, payloadEncrypted = false, playable = stream.codec != AudioCodec.PCM)
        }
    }

    private fun looksLikeAdtsPayload(data: ByteArray, offset: Int, length: Int): Boolean {
        if (Adts.looksLike(data, offset, length) || PayloadHeader.adtsLength(data, offset, length) >= 0) return true
        if (PayloadHeader.trailerBus(data, offset, length) >= 0) {
            val bodyLength = length - PayloadHeader.SIZE - PayloadHeader.TRAILER_BUS_BYTES
            return Adts.looksLike(data, offset + PayloadHeader.SIZE, bodyLength)
        }
        return false
    }

    private fun canJudgePcmPayload(data: ByteArray, offset: Int, length: Int): Boolean {
        if (stream.bitsPerSample != PCM_BITS) return false
        val bodyLength = pcmProbeLength(data, offset, length)
        return PcmProbe.canJudge(bodyLength, stream.channels)
    }

    private fun looksLikePcmPayload(data: ByteArray, offset: Int, length: Int): Boolean {
        if (stream.bitsPerSample != PCM_BITS) return false
        val (bodyOffset, bodyLength) = pcmProbeSlice(data, offset, length)
        return PcmProbe.looksLikePcm(data, bodyOffset, bodyLength, stream.channels)
    }

    private fun pcmProbeLength(data: ByteArray, offset: Int, length: Int): Int {
        if (PayloadHeader.trailerBus(data, offset, length) >= 0) {
            return length - PayloadHeader.SIZE - PayloadHeader.TRAILER_BUS_BYTES
        }
        val declared = PayloadHeader.pcmLength(data, offset, length)
        return if (declared >= 0) declared else length
    }

    private fun pcmProbeSlice(data: ByteArray, offset: Int, length: Int): Pair<Int, Int> {
        if (PayloadHeader.trailerBus(data, offset, length) >= 0) {
            return (offset + PayloadHeader.SIZE) to (length - PayloadHeader.SIZE - PayloadHeader.TRAILER_BUS_BYTES)
        }
        val declared = PayloadHeader.pcmLength(data, offset, length)
        return if (declared >= 0) (offset + PayloadHeader.SIZE) to declared else offset to length
    }

    private fun decryptPayloadCopy(payload: ByteArray): ByteArray? {
        if (payload.size <= AesCtr.IV_BYTES) return null
        val plain = ByteArray(payload.size - AesCtr.IV_BYTES)
        cipher.transformWithIvAt(payload, 0, payload, AesCtr.IV_BYTES, plain.size, plain, 0)
        return plain
    }

    // ---------------- 认出来之后逐帧拆 ----------------

    private fun drainDirect(data: ByteArray, from: Int, to: Int) {
        val trial = plan ?: return
        var pos = from
        while (mode == Mode.STREAMING && pos < to) {
            val body = trial.frame.bodyLength(data, pos, to)
            if (body == NEED_MORE) {
                buffer.append(data, pos, to - pos)
                return
            }
            if (body == INVALID) {
                mode = Mode.RAW
                conclusion += "，之后失步"
                note("帧头对不上了（失步），这条连接之后不再拆包，只交原始字节")
                return
            }
            val total = trial.frame.headerBytes + body
            if (to - pos < total) {
                buffer.append(data, pos, to - pos)
                return
            }
            onFrame(trial, data, pos + trial.frame.headerBytes, body)
            pos += total
        }
    }

    private fun drain() {
        val trial = plan ?: return
        while (mode == Mode.STREAMING) {
            val body = trial.frame.bodyLength(buffer.array, buffer.start, buffer.end)
            if (body == NEED_MORE) return
            if (body == INVALID) {
                mode = Mode.RAW
                conclusion += "，之后失步"
                buffer.clear()
                note("帧头对不上了（失步），这条连接之后不再拆包，只交原始字节")
                return
            }
            val total = trial.frame.headerBytes + body
            if (buffer.size < total) return
            onFrame(trial, buffer.array, buffer.start + trial.frame.headerBytes, body)
            buffer.consume(total)
        }
    }

    private fun onFrame(trial: Trial, data: ByteArray, bodyAt: Int, bodyLength: Int) {
        if (!parseFrame(data, bodyAt, bodyLength, trial.sealed)) {
            if (packets == 0L && rtcpPackets == 0L && leadingSkipped < trial.leading) {
                leadingSkipped++
            } else {
                badFrames++
                noteLimited("一帧解不出 RTP，跳过（帧体 $bodyLength 字节）")
            }
            return
        }
        if (rtp.isRtcp) {
            rtcpPackets++
            return
        }

        val rawPayload = rtp.data
        val rawFrom = rtp.payloadStart
        val rawLength = rtp.payloadEnd - rtp.payloadStart
        var decryptedReady = false
        var decryptedLength = 0

        fun ensureDecrypted(): Boolean {
            if (decryptedReady) return true
            if (rawLength <= AesCtr.IV_BYTES) return false
            val decLen = rawLength - AesCtr.IV_BYTES
            if (payloadScratch.size < decLen) payloadScratch = ByteArray(grow(decLen))
            cipher.transformWithIvAt(rawPayload, rawFrom, rawPayload, rawFrom + AesCtr.IV_BYTES, decLen, payloadScratch, 0)
            decryptedLength = decLen
            decryptedReady = true
            return true
        }

        val rawTrailerBus = PayloadHeader.trailerBus(rawPayload, rawFrom, rawLength)
        var lane = AudioBus.lane(rtp.ssrc, rawTrailerBus)
        var trailerBus = rawTrailerBus
        var payload = rawPayload
        var from = rawFrom
        var length = rawLength
        var stats = lookupLane(lane)

        if (stats != null && stats.decided) {
            if (stats.payloadEncrypted) {
                if (!ensureDecrypted()) {
                    badFrames++
                    noteLimited("载荷只有 $rawLength 字节，装不下 IV，跳过")
                    return
                }
                payload = payloadScratch
                from = 0
                length = decryptedLength
                trailerBus = PayloadHeader.trailerBus(payload, from, length)
                val decLane = AudioBus.lane(rtp.ssrc, trailerBus)
                if (decLane != lane) {
                    lane = decLane
                    stats = lookupLane(lane)
                }
            }
            if (stats != null) {
                advanceLane(lane, stats, rtp.ssrc, rtp.sequence)
            } else {
                // 解密后才露出包尾路号的新路：按解密后载荷归类并注册。
                val preDecided = preDecidedLanes.remove(lane)
                if (preDecided != null) {
                    stats = registerNewLane(lane, rtp.ssrc, rtp.sequence, trailerBus, preDecided, decided = true)
                } else {
                    val isAdtsEnc = looksLikeAdtsPayload(payload, from, length)
                    val canJudgeEnc = canJudgePcmPayload(payload, from, length)
                    val isPcmEnc = canJudgeEnc && looksLikePcmPayload(payload, from, length)
                    val initial = resolveDecision(
                        count = 1,
                        adtsPlain = 0,
                        adtsEnc = if (isAdtsEnc) 1 else 0,
                        pcmPlain = 0,
                        pcmEnc = if (isPcmEnc) 1 else 0,
                        judgeablePlain = false,
                        judgeableEnc = canJudgeEnc,
                        allEncryptedEligible = true,
                        emitNotes = false,
                    )
                    stats = registerNewLane(lane, rtp.ssrc, rtp.sequence, trailerBus, initial, decided = false)
                    stats?.recordInitialVotes(
                        isAdtsPlain = false,
                        canJudgePlain = false,
                        isPcmPlain = false,
                        canDecrypt = true,
                        isAdtsEnc = isAdtsEnc,
                        canJudgeEnc = canJudgeEnc,
                        isPcmEnc = isPcmEnc,
                    )
                }
            }
        } else {
            // 新出现或尚未定型的路：如明文未见包尾路号但解密后可见包尾路号（二层加密 + 包尾路号），先按解密后路号归类。
            if (stats == null && rawTrailerBus < 0 && ensureDecrypted()) {
                val decTrailerBus = PayloadHeader.trailerBus(payloadScratch, 0, decryptedLength)
                if (decTrailerBus >= 0) {
                    val decLane = AudioBus.lane(rtp.ssrc, decTrailerBus)
                    val plainLooksValid = looksLikeAdtsPayload(rawPayload, rawFrom, rawLength) ||
                        (canJudgePcmPayload(rawPayload, rawFrom, rawLength) && looksLikePcmPayload(rawPayload, rawFrom, rawLength))
                    if (!plainLooksValid || decLane in preDecidedLanes || lookupLane(decLane) != null) {
                        lane = decLane
                        stats = lookupLane(lane)
                    }
                }
            }
            if (stats == null) {
                val preDecided = preDecidedLanes.remove(lane)
                if (preDecided != null) {
                    if (preDecided.payloadEncrypted) {
                        if (!ensureDecrypted()) {
                            badFrames++
                            noteLimited("载荷只有 $rawLength 字节，装不下 IV，跳过")
                            return
                        }
                        payload = payloadScratch
                        from = 0
                        length = decryptedLength
                        trailerBus = PayloadHeader.trailerBus(payload, from, length)
                    }
                    stats = registerNewLane(lane, rtp.ssrc, rtp.sequence, trailerBus, preDecided, decided = true)
                } else {
                    val isAdtsPlain = looksLikeAdtsPayload(rawPayload, rawFrom, rawLength)
                    val canJudgePlain = canJudgePcmPayload(rawPayload, rawFrom, rawLength)
                    val isPcmPlain = canJudgePlain && looksLikePcmPayload(rawPayload, rawFrom, rawLength)
                    val canDecrypt = ensureDecrypted()
                    val isAdtsEnc = canDecrypt && looksLikeAdtsPayload(payloadScratch, 0, decryptedLength)
                    val canJudgeEnc = canDecrypt && canJudgePcmPayload(payloadScratch, 0, decryptedLength)
                    val isPcmEnc = canJudgeEnc && looksLikePcmPayload(payloadScratch, 0, decryptedLength)
                    val initial = resolveDecision(
                        count = 1,
                        adtsPlain = if (isAdtsPlain) 1 else 0,
                        adtsEnc = if (isAdtsEnc) 1 else 0,
                        pcmPlain = if (isPcmPlain) 1 else 0,
                        pcmEnc = if (isPcmEnc) 1 else 0,
                        judgeablePlain = canJudgePlain,
                        judgeableEnc = canJudgeEnc,
                        allEncryptedEligible = canDecrypt,
                        emitNotes = false,
                    )
                    if (initial.payloadEncrypted) {
                        payload = payloadScratch
                        from = 0
                        length = decryptedLength
                        trailerBus = PayloadHeader.trailerBus(payload, from, length)
                        lane = AudioBus.lane(rtp.ssrc, trailerBus)
                    }
                    val existingAfterDecrypt = lookupLane(lane)
                    if (existingAfterDecrypt != null) {
                        stats = existingAfterDecrypt
                        advanceLane(lane, stats, rtp.ssrc, rtp.sequence)
                        if (!stats.decided) {
                            sampleLane(lane, stats, isAdtsPlain, canJudgePlain, isPcmPlain, canDecrypt, isAdtsEnc, canJudgeEnc, isPcmEnc)
                        }
                    } else {
                        stats = registerNewLane(lane, rtp.ssrc, rtp.sequence, trailerBus, initial, decided = false)
                        if (stats != null) {
                            stats.recordInitialVotes(
                                isAdtsPlain, canJudgePlain, isPcmPlain, canDecrypt, isAdtsEnc, canJudgeEnc, isPcmEnc,
                            )
                            if (initial != defaultDecision) {
                                note(
                                    "${AudioBus.laneLabel(lane)} 实际载荷为 ${initial.codec.label}" +
                                        (if (initial.payloadEncrypted) "（载荷再解一层）" else "") +
                                        (if (initial.playable) "" else "（像噪声，静音）"),
                                )
                            }
                        }
                    }
                }
            } else {
                advanceLane(lane, stats, rtp.ssrc, rtp.sequence)
                if (!stats.decided) {
                    val isAdtsPlain = looksLikeAdtsPayload(rawPayload, rawFrom, rawLength)
                    val canJudgePlain = canJudgePcmPayload(rawPayload, rawFrom, rawLength)
                    val isPcmPlain = canJudgePlain && looksLikePcmPayload(rawPayload, rawFrom, rawLength)
                    val canDecrypt = ensureDecrypted()
                    val isAdtsEnc = canDecrypt && looksLikeAdtsPayload(payloadScratch, 0, decryptedLength)
                    val canJudgeEnc = canDecrypt && canJudgePcmPayload(payloadScratch, 0, decryptedLength)
                    val isPcmEnc = canJudgeEnc && looksLikePcmPayload(payloadScratch, 0, decryptedLength)
                    sampleLane(lane, stats, isAdtsPlain, canJudgePlain, isPcmPlain, canDecrypt, isAdtsEnc, canJudgeEnc, isPcmEnc)
                }
                if (stats.payloadEncrypted) {
                    if (!ensureDecrypted()) {
                        badFrames++
                        noteLimited("载荷只有 $rawLength 字节，装不下 IV，跳过")
                        return
                    }
                    payload = payloadScratch
                    from = 0
                    length = decryptedLength
                    trailerBus = PayloadHeader.trailerBus(payload, from, length)
                }
            }
        }

        val laneCodec = stats?.codec ?: defaultDecision.codec
        val lanePlayable = stats?.playable ?: defaultDecision.playable

        // 带包尾路号的包（AAC、PCM 一样）：去掉头和包尾，中间全是数据。
        if (trailerBus >= 0) {
            onTrailerBus(payload, from, length, laneCodec)
            from += PayloadHeader.SIZE
            length -= PayloadHeader.SIZE + PayloadHeader.TRAILER_BUS_BYTES
        } else if (laneCodec == AudioCodec.AAC) {
            // 带头的只交出声明范围内的 ADTS 数据；不带头的原样交出。
            val declared = PayloadHeader.adtsLength(payload, from, length)
            if (declared >= 0) {
                onAacHeader()
                from += PayloadHeader.SIZE
                length = declared
            }
        } else if (laneCodec == AudioCodec.PCM) {
            val declared = PayloadHeader.pcmLength(payload, from, length)
            if (declared >= 0) {
                onPcmHeader(payload, from)
                val trailer = length - PayloadHeader.SIZE - declared
                if (trailer > 0 && !pcmTrailerNoted) {
                    pcmTrailerNoted = true
                    note("PCM 包尾比头里声明的多 $trailer 字节（序号 ${rtp.sequence}，载荷 $length 字节），只放声明的 $declared 字节")
                }
                from += PayloadHeader.SIZE
                length = declared
            } else {
                pcmWithoutHeader++
                if (pcmHeadersStripped > 0 && pcmWithoutHeader == 1L) {
                    note("有 PCM 包对不上 12 字节头的规则，这样的包原样放（序号 ${rtp.sequence}，$length 字节）")
                }
            }
        }
        if (laneCodec == AudioCodec.AAC && stats != null && !stats.adtsRateMismatchNoted) {
            val coreRate = Adts.sampleRate(payload, from, length)
            if (coreRate > 0 && coreRate != stream.sampleRate) {
                stats.adtsRateMismatchNoted = true
                note("${AudioBus.laneLabel(lane)} ADTS 核心率 ${coreRate}Hz 与 ParaAudio ${stream.sampleRate}Hz 不同，以解码器输出格式播放")
            }
        }
        if (stats != null && laneCodec == AudioCodec.PCM && stream.bitsPerSample == PCM_BITS) {
            val frameBytes = stream.frameBytes
            val prefix = if (stats.pcmPayloadType == rtp.payloadType &&
                isNextSequence(stats.pcmSequence, rtp.sequence)
            ) stats.pcmTailLength else 0
            stats.pcmPayloadType = rtp.payloadType
            stats.pcmSequence = rtp.sequence
            val remainder = (prefix + length) % frameBytes
            if (prefix > 0) {
                val total = prefix + length
                if (stats.pcmJoined.size < total) stats.pcmJoined = ByteArray(total)
                stats.pcmTail.copyInto(stats.pcmJoined, endIndex = prefix)
                payload.copyInto(stats.pcmJoined, prefix, from, from + length)
                payload = stats.pcmJoined
                from = 0
                length = total
            }
            if (remainder > 0) {
                if (stats.pcmTail.size < frameBytes - 1) stats.pcmTail = ByteArray(frameBytes - 1)
                payload.copyInto(stats.pcmTail, startIndex = from + length - remainder, endIndex = from + length)
                if (!stats.oddPcmNoted) {
                    stats.oddPcmNoted = true
                    note("${AudioBus.laneLabel(lane)} PCM 载荷不是整帧（${frameBytes} 字节）的倍数，保留 ${remainder} 字节等下一连续包")
                }
            }
            stats.pcmTailLength = remainder
            length -= remainder
            if (length == 0) return
        } else if (stats != null) {
            stats.pcmTailLength = 0
            if (laneCodec == AudioCodec.PCM && length % stream.frameBytes != 0 && !stats.oddPcmNoted) {
                stats.oddPcmNoted = true
                note("${AudioBus.laneLabel(lane)} PCM 载荷不是整帧（${stream.frameBytes} 字节）的倍数")
            }
        }
        val laneOrder = if (laneCodec == AudioCodec.PCM) {
            if (stats != null) {
                if (stream.bitsPerSample == PCM_BITS && stats.byteOrder.offer(payload, from, length)) {
                    note("${AudioBus.laneLabel(lane)} PCM 字节序判断为${stats.byteOrder.order.label}")
                }
                stats.byteOrder.order
            } else {
                PcmByteOrder.UNDECIDED
            }
        } else {
            PcmByteOrder.UNDECIDED
        }
        packet.sequence = rtp.sequence
        packet.timestamp = rtp.timestamp
        packet.ssrc = rtp.ssrc
        packet.lane = lane
        packet.payloadType = rtp.payloadType
        packet.bus = AudioBus.ofLane(lane)
        packet.usage = AudioBus.usageOf(rtp.ssrc)
        packet.marker = rtp.marker
        packet.data = payload
        packet.offset = from
        packet.length = length
        packet.byteOrder = laneOrder
        packet.playable = lanePlayable
        packet.codec = laneCodec
        packets++
        out.onPacket(packet)
    }

    private fun sampleLane(
        lane: Long,
        stats: LaneStats,
        isAdtsPlain: Boolean,
        canJudgePlain: Boolean,
        isPcmPlain: Boolean,
        canDecrypt: Boolean,
        isAdtsEnc: Boolean,
        canJudgeEnc: Boolean,
        isPcmEnc: Boolean,
    ) {
        stats.sampleCount++
        if (isAdtsPlain) stats.adtsPlainVotes++
        if (isAdtsEnc) stats.adtsEncryptedVotes++
        if (isPcmPlain) stats.pcmPlainVotes++
        if (isPcmEnc) stats.pcmEncryptedVotes++
        if (canJudgePlain) stats.judgeablePlain = true
        if (canJudgeEnc) stats.judgeableEncrypted = true
        if (!canDecrypt) stats.allEncryptedEligible = false
        val previous = PayloadDecision(stats.codec, stats.payloadEncrypted, stats.playable)
        val updated = resolveDecision(
            count = stats.sampleCount,
            adtsPlain = stats.adtsPlainVotes,
            adtsEnc = stats.adtsEncryptedVotes,
            pcmPlain = stats.pcmPlainVotes,
            pcmEnc = stats.pcmEncryptedVotes,
            judgeablePlain = stats.judgeablePlain,
            judgeableEnc = stats.judgeableEncrypted,
            allEncryptedEligible = stats.allEncryptedEligible,
            emitNotes = false,
        )
        if (updated != previous) {
            if (updated.codec != previous.codec) {
                stats.byteOrder = ByteOrderDetector(stream.channels)
                stats.oddPcmNoted = false
                stats.pcmTailLength = 0
            }
            stats.codec = updated.codec
            stats.payloadEncrypted = updated.payloadEncrypted
            stats.playable = updated.playable
            note(
                "${AudioBus.laneLabel(lane)} 载荷判定更新为 ${updated.codec.label}" +
                    (if (updated.payloadEncrypted) "（载荷再解一层）" else "") +
                    (if (updated.playable) "" else "（像噪声，静音）"),
            )
        }
        val enoughEvidence = stats.judgeablePlain || stats.adtsPlainVotes > 0 || stats.adtsEncryptedVotes > 0 || stats.judgeableEncrypted
        if ((stats.sampleCount >= LOCK_PACKETS && enoughEvidence) || stats.sampleCount >= MAX_LANE_DECIDE_PACKETS) {
            stats.decided = true
        }
    }

    /**
     * 按一路声音（[AudioBus.lane]）记序号：每一路各自判断跳变。新出现的一路记一条诊断（不受诊断条数上限的限制，路数本身
     * 有上限）：带包尾路号的每一路都记，写明 SSRC 和它的路号；同一路里 SSRC 的路号变了也记一次。
     */
    private var cachedLane0 = Long.MIN_VALUE
    private var cachedStats0: LaneStats? = null
    private var cachedLane1 = Long.MIN_VALUE
    private var cachedStats1: LaneStats? = null

    private fun lookupLane(lane: Long): LaneStats? = when {
        lane == cachedLane0 && cachedStats0 != null -> cachedStats0
        lane == cachedLane1 && cachedStats1 != null -> cachedStats1
        else -> lanes[lane]
    }

    private fun registerNewLane(
        lane: Long,
        ssrc: Long,
        sequence: Int,
        trailerBus: Long,
        decision: PayloadDecision,
        decided: Boolean,
    ): LaneStats? {
        if (lanes.size >= MAX_TRACKED_LANES) {
            untrackedPackets++
            return null
        }
        val created = LaneStats(
            lastSequence = sequence,
            key = AudioBus.keyOf(ssrc),
            codec = decision.codec,
            payloadEncrypted = decision.payloadEncrypted,
            playable = decision.playable,
            decided = decided,
            channels = stream.channels,
        )
        lanes[lane] = created
        cachedLane1 = cachedLane0
        cachedStats1 = cachedStats0
        cachedLane0 = lane
        cachedStats0 = created
        if (trailerBus >= 0) {
            note(
                "出现一路：${AudioBus.laneLabel(lane)}（包尾路号 $trailerBus；SSRC $ssrc，SSRC 里是" +
                    "${AudioBus.label(AudioBus.of(ssrc))}），按包尾分路",
            )
        } else if (lanes.size > 1) {
            note("这条连接上出现了新的一路：${AudioBus.laneLabel(lane)}（SSRC $ssrc），各路分开计序号")
        }
        return created
    }

    private fun advanceLane(lane: Long, stats: LaneStats, ssrc: Long, sequence: Int) {
        if (lane != cachedLane0) {
            cachedLane1 = cachedLane0
            cachedStats1 = cachedStats0
            cachedLane0 = lane
            cachedStats0 = stats
        }
        if (!stats.keyChangeNoted && AudioBus.keyOf(ssrc) != stats.key) {
            stats.keyChangeNoted = true
            note(
                "${AudioBus.laneLabel(lane)}里 SSRC 的路号变了：${AudioBus.label(AudioBus.ofLane(stats.key))} → " +
                    "${AudioBus.label(AudioBus.of(ssrc))}（SSRC $ssrc），包尾路号没变，还算同一路",
            )
        }
        if (!isNextSequence(stats.lastSequence, sequence)) {
            sequenceGaps++
            noteLimited("${AudioBus.laneLabel(lane)} RTP 序号跳变：${stats.lastSequence} → $sequence")
        }
        stats.lastSequence = sequence
        stats.packets++
    }

    /** 带包尾路号的包：规则只记一次；头里声明的长度和实际数据长度对不上时也记一次（按实际长度放）。 */
    private fun onTrailerBus(payload: ByteArray, from: Int, length: Int, laneCodec: AudioCodec) {
        trailerBusPackets++
        val data = length - PayloadHeader.SIZE - PayloadHeader.TRAILER_BUS_BYTES
        if (trailerBusPackets == 1L) {
            conclusion += "，载荷去掉 12 字节头和 4 字节包尾路号"
            note(
                "载荷前有 12 字节头（第 2 字节为 1、第 3 字节不为 0）、末尾 4 字节是这一路的路号（小端）：去掉头和包尾再放，" +
                    "按包尾路号分路，SSRC 里的路号不算（序号 ${rtp.sequence}，载荷 $length 字节）",
            )
        }
        if (laneCodec == AudioCodec.PCM && trailerBusPackets <= HEADER_SAMPLES) {
            note("PCM 头（第 ${packets + 1} 包，序号 ${rtp.sequence}）：${payload.copyOfRange(from, from + PayloadHeader.SIZE).toHex()}")
        }
        val declared = PayloadHeader.declaredField(payload, from)
        if (declared != data && !trailerLengthNoted) {
            trailerLengthNoted = true
            note("带包尾路号的包，头里声明 $declared 字节、实际数据 $data 字节，按实际的放（序号 ${rtp.sequence}）")
        }
    }

    /** 去头之前：规则只记一次；头部原样记下前几包和之后每 [HEADER_SAMPLE_EVERY] 包抽一包，用来核对各字段怎么变。 */
    private fun onPcmHeader(payload: ByteArray, from: Int) {
        pcmHeadersStripped++
        if (pcmHeadersStripped == 1L) {
            conclusion += "，PCM 载荷去掉 12 字节头"
            note("PCM 载荷前有 12 字节头（第 10～11 字节按大端是其后的数据长度，包尾可能多几个字节），去掉头再放、只放声明的长度；对不上的包原样放")
        }
        val index = packets + 1
        if (pcmHeadersStripped <= HEADER_SAMPLES || index % HEADER_SAMPLE_EVERY == 0L) {
            note("PCM 头（第 $index 包，序号 ${rtp.sequence}）：${payload.copyOfRange(from, from + PayloadHeader.SIZE).toHex()}")
        }
    }

    private fun onAacHeader() {
        aacHeadersStripped++
        if (aacHeadersStripped == 1L) {
            conclusion += "，AAC 载荷去掉 12 字节头"
            note("AAC 载荷前有 12 字节头（第 10～11 字节按大端是其后 ADTS 帧的长度，包尾可能多几个字节），只把头后的 ADTS 帧送解码器；对不上的包原样送")
        }
    }

    /**
     * 解释一帧的帧体：明文时直接按 RTP 解析；整帧加密时先把 `IV16` 之后的部分解到 [frameScratch] 再解析。
     * 结果在 [rtp] 里（[RtpView.data] 指向原数组或 [frameScratch]）。
     */
    private fun parseFrame(data: ByteArray, bodyAt: Int, bodyLength: Int, sealed: Boolean): Boolean {
        if (!sealed) return rtp.parse(data, bodyAt, bodyAt + bodyLength)
        if (bodyLength < AesCtr.IV_BYTES + RtpView.MIN_RTCP) return false
        val plainLength = bodyLength - AesCtr.IV_BYTES
        if (frameScratch.size < plainLength) frameScratch = ByteArray(grow(plainLength))
        cipher.transformWithIvAt(data, bodyAt, data, bodyAt + AesCtr.IV_BYTES, plainLength, frameScratch, 0)
        return rtp.parse(frameScratch, 0, plainLength)
    }

    // ---------------- 工具 ----------------

    private fun keepHead(data: ByteArray, offset: Int, length: Int) {
        if (headLength == HEAD_BYTES) return
        val n = minOf(HEAD_BYTES - headLength, length)
        System.arraycopy(data, offset, head, headLength, n)
        headLength += n
    }

    private fun note(message: String) = out.onNote(message)

    /** 同类信息太多时只记前面一些，免得刷屏。 */
    private fun noteLimited(message: String) {
        notes++
        when {
            notes <= MAX_NOTES -> note(message)
            notes == MAX_NOTES + 1 -> note("拆包的诊断信息太多，后面的不再逐条记录（见结束时的汇总）")
        }
    }

    private fun grow(needed: Int): Int {
        var size = INITIAL_SCRATCH
        while (size < needed) size *= 2
        return size
    }

    private data class PayloadDecision(
        val codec: AudioCodec,
        val payloadEncrypted: Boolean,
        val playable: Boolean,
    ) {
        // API 23 兼容：Boolean.hashCode(boolean) 是 API 24 才有的，手写值与原生成结果一致。
        override fun hashCode(): Int {
            var result = codec.hashCode()
            result = 31 * result + if (payloadEncrypted) 1231 else 1237
            result = 31 * result + if (playable) 1231 else 1237
            return result
        }
    }

    /** 认出来之后一路的状态：序号、载荷编码/加密/可播结论以及独立的 PCM 字节序检测器。 */
    private class LaneStats(
        var lastSequence: Int,
        val key: Long,
        var codec: AudioCodec,
        var payloadEncrypted: Boolean,
        var playable: Boolean,
        var decided: Boolean,
        channels: Int,
    ) {
        var packets = 1L
        var keyChangeNoted = false
        var oddPcmNoted = false
        var pcmTailLength = 0
        var pcmSequence = -1
        var pcmPayloadType = -1
        var pcmTail = ByteArray(0)
        var pcmJoined = ByteArray(0)
        var byteOrder = ByteOrderDetector(channels)
        var sampleCount = 0
        var adtsRateMismatchNoted = false
        var adtsPlainVotes = 0
        var adtsEncryptedVotes = 0
        var pcmPlainVotes = 0
        var pcmEncryptedVotes = 0
        var judgeablePlain = false
        var judgeableEncrypted = false
        var allEncryptedEligible = true

        fun recordInitialVotes(
            isAdtsPlain: Boolean,
            canJudgePlain: Boolean,
            isPcmPlain: Boolean,
            canDecrypt: Boolean,
            isAdtsEnc: Boolean,
            canJudgeEnc: Boolean,
            isPcmEnc: Boolean,
        ) {
            sampleCount = 1
            if (isAdtsPlain) adtsPlainVotes = 1
            if (isAdtsEnc) adtsEncryptedVotes = 1
            if (isPcmPlain) pcmPlainVotes = 1
            if (isPcmEnc) pcmEncryptedVotes = 1
            judgeablePlain = canJudgePlain
            judgeableEncrypted = canJudgeEnc
            allEncryptedEligible = canDecrypt
        }
    }

    /** 识别期间一路（一个 SSRC）的进度。 */
    private class Lane(val ssrc: Long, val payloadType: Int, var lastSequence: Int) {
        /** 这一路已认出的 RTP 帧：帧体相对缓冲起点的位置和长度。 */
        val frames = ArrayList<Pair<Int, Int>>(LOCK_PACKETS)
    }

    /** 一种候选分帧的识别进度。增量推进：每次只看新到的完整帧，不从头重算。 */
    private inner class Trial(val frame: FrameKind, val sealed: Boolean) {
        /** 下一帧帧头相对缓冲起点的位置（识别期间缓冲不取走数据）。 */
        var position = 0
        var leading = 0
        var rtcp = 0

        /** 已认出的 RTP 帧（各路合在一起，按到达顺序）：帧体相对缓冲起点的位置和长度。 */
        val rtpFrames = ArrayList<Pair<Int, Int>>(LOCK_PACKETS)
        private val lanes = ArrayList<Lane>(2)
        var rejection: String? = null

        val locked: Boolean get() = lanes.any { it.frames.size >= LOCK_PACKETS }
        val label: String get() = frame.label + if (sealed) "，整帧解密" else "，帧内明文"

        /** 包数最多的那一路（认出来时就是凑够 [LOCK_PACKETS] 包的那一路）。 */
        fun lockingLane(): Lane = lanes.maxByOrNull { it.frames.size } ?: Lane(-1, -1, -1)

        fun advance() {
            while (rejection == null && !locked) {
                val at = buffer.start + position
                val frameNumber = leading + rtcp + rtpFrames.size + 1
                val body = frame.bodyLength(buffer.array, at, buffer.end)
                if (body == NEED_MORE) return
                if (body == INVALID) {
                    rejection = "第 $frameNumber 帧的帧头不对"
                    return
                }
                val total = frame.headerBytes + body
                if (buffer.end - at < total) return
                val bodyAt = position + frame.headerBytes
                if (!parseFrame(buffer.array, buffer.start + bodyAt, body, sealed)) {
                    if (rtpFrames.isEmpty() && leading < MAX_LEADING) {
                        leading++
                        position += total
                        continue
                    }
                    rejection = "第 $frameNumber 帧不是 RTP"
                    return
                }
                if (rtp.isRtcp) {
                    rtcp++
                    position += total
                    continue
                }
                val lane = lanes.firstOrNull { it.ssrc == rtp.ssrc }
                when {
                    lane == null && lanes.size >= MAX_LANES -> {
                        rejection = "第 $frameNumber 帧又是新的一路（超过 $MAX_LANES 路）"
                        return
                    }
                    lane == null -> lanes += Lane(rtp.ssrc, rtp.payloadType, rtp.sequence).also { it.frames += bodyAt to body }
                    rtp.payloadType != lane.payloadType || !isNextSequence(lane.lastSequence, rtp.sequence) -> {
                        rejection = "第 $frameNumber 帧的 RTP 头和同一路的前一包对不上"
                        return
                    }
                    else -> {
                        lane.lastSequence = rtp.sequence
                        lane.frames += bodyAt to body
                    }
                }
                rtpFrames += bodyAt to body
                position += total
            }
        }
    }

    companion object {
        /** 连续这么多个 RTP 包对得上才算认出分帧。 */
        const val LOCK_PACKETS = 3

        /** 第一个 RTP 包之前最多跳过几个内容不是 RTP 的帧。 */
        const val MAX_LEADING = 2

        /** 识别期间最多容许几路（几个 SSRC）交错：手机分流时是两路，留点余量；随机数据每帧都像新的一路，很快超限。 */
        const val MAX_LANES = 4

        /** 认出来之后最多分开记几路的序号（本机限制）。 */
        const val MAX_TRACKED_LANES = 16

        /** 识别窗口（本机限制）：攒到这么多字节还认不出就放弃。 */
        const val DETECT_LIMIT = 256 * 1024

        private const val PCM_BITS = 16
        private const val MAX_LANE_DECIDE_PACKETS = 8

        const val HEAD_BYTES = 32
        private const val MAX_NOTES = 20

        /** 头部原样记前几包，之后每这么多包抽一包。 */
        private const val HEADER_SAMPLES = 3
        private const val HEADER_SAMPLE_EVERY = 500L
        private const val INITIAL_BUFFER = 16 * 1024
        private const val INITIAL_SCRATCH = 8 * 1024

        /** 序号逐个加一；65535 之后回到 0，也接受 64999 之后回到 0（投屏视频流就是这样回绕的）。 */
        fun isNextSequence(previous: Int, next: Int): Boolean =
            next == ((previous + 1) and 0xFFFF) || (next == 0 && previous >= 64_999)
    }
}

internal const val NEED_MORE = -1
internal const val INVALID = -2

/** 候选的帧头格式。帧体长度都不含帧头本身。 */
internal enum class FrameKind(val label: String, val headerBytes: Int) {
    /** `BE32 长度 ‖ 帧体`（投屏视频连接就是这样）。 */
    LENGTH32("4 字节大端长度", 4) {
        override fun bodyLength(data: ByteArray, at: Int, end: Int): Int {
            if (end - at < headerBytes) return NEED_MORE
            val length = be32(data, at)
            return if (length < MIN_BODY || length > MAX_BODY) INVALID else length.toInt()
        }
    },

    /** `BE16 长度 ‖ 帧体`（RFC 4571 的做法）。 */
    LENGTH16("2 字节大端长度", 2) {
        override fun bodyLength(data: ByteArray, at: Int, end: Int): Int {
            if (end - at < headerBytes) return NEED_MORE
            val length = be16(data, at)
            return if (length < MIN_BODY) INVALID else length
        }
    },

    /** 与设备控制连接相同的外层：`标志(00 明文 / AB 加密) ‖ BE16 长度 ‖ 帧体`。 */
    CONTROL("标志 00/AB + 2 字节大端长度", 3) {
        override fun bodyLength(data: ByteArray, at: Int, end: Int): Int {
            if (end - at < headerBytes) return NEED_MORE
            val flag = data[at].toInt() and 0xFF
            if (flag != 0x00 && flag != 0xAB) return INVALID
            val length = be16(data, at + 1)
            return if (length < MIN_BODY) INVALID else length
        }
    },

    /** RTSP 的交织格式：`'$' ‖ 通道号 ‖ BE16 长度 ‖ 帧体`。 */
    INTERLEAVED("'$' + 通道号 + 2 字节大端长度", 4) {
        override fun bodyLength(data: ByteArray, at: Int, end: Int): Int {
            if (end - at < 1) return NEED_MORE
            if (data[at].toInt() != '$'.code) return INVALID
            if (end - at < headerBytes) return NEED_MORE
            val length = be16(data, at + 2)
            return if (length < MIN_BODY) INVALID else length
        }
    },
    ;

    /** 从 `data[at]` 起的帧头算帧体长度：帧头还不全返回 [NEED_MORE]，帧头不合法返回 [INVALID]。 */
    abstract fun bodyLength(data: ByteArray, at: Int, end: Int): Int

    companion object {
        /** 帧体至少能放下最短的 RTCP 包。 */
        const val MIN_BODY = RtpView.MIN_RTCP

        /** 本机限制：一帧音频最多 64KiB（48kHz 双声道 16 位 PCM 也有 340ms）。 */
        const val MAX_BODY = 64L * 1024
    }
}

/**
 * 载荷前面的 12 字节头：形如 `00 0N ‖ 8 字节 ‖ BE16 长度`（N 为 1～3），最后两个字节按大端是其后数据的字节数。
 * PCM 载荷常带；有的手机在 AAC 的 ADTS 帧前也带同样的头。手机分流（多音频总线）时包尾还会多出几个字节，
 * 所以只交出头里声明的那段，头和尾都不要。其余字段的含义没有确认，不解释。
 */
internal object PayloadHeader {
    const val SIZE = 12

    /** 头后实际字节数比声明多出的上限：多出更多就不当成带头的包。 */
    const val MAX_TRAILER = 16

    /** 带头的 PCM：返回头里声明的 PCM 字节数（正的偶数），不带头返回 -1。 */
    fun pcmLength(data: ByteArray, offset: Int, length: Int): Int {
        val declared = declaredLength(data, offset, length)
        return if (declared > 0 && declared % 2 == 0) declared else -1
    }

    /**
     * 带头的 AAC：声明范围须恰好容纳一个或多个完整的 ADTS 帧。
     * 逐帧校验，避免把头后偶然出现同步字的 PCM 当成 AAC。
     */
    fun adtsLength(data: ByteArray, offset: Int, length: Int): Int {
        val declared = declaredLength(data, offset, length)
        if (declared <= 0) return -1
        val body = offset + SIZE
        var parsed = 0
        while (parsed < declared) {
            val frame = Adts.frameLength(data, body + parsed, declared - parsed)
            if (frame < 0) return -1
            parsed += frame
        }
        return declared
    }

    /** 包尾路号占的字节数。 */
    const val TRAILER_BUS_BYTES = 4

    /**
     * 包尾路号：头的第 0 字节为 0、第 1 字节为 1～3（和不带包尾的头同一套），第 2 字节为 1、第 3 字节不为 0 时，载荷最后
     * 4 字节是这一路的路号（小端 32 位）。这样的包去掉 12 字节头和这 4 字节，中间全是数据，头里第 10～11 字节声明的长度
     * 不作数。不是这样的包返回 -1。
     */
    fun trailerBus(data: ByteArray, offset: Int, length: Int): Long {
        if (length < SIZE + TRAILER_BUS_BYTES) return -1
        if (data[offset].toInt() != 0 || (data[offset + 1].toInt() and 0xFF) !in 1..3) return -1
        if (data[offset + 2].toInt() != 1 || data[offset + 3].toInt() == 0) return -1
        val at = offset + length - TRAILER_BUS_BYTES
        var value = 0L
        for (i in TRAILER_BUS_BYTES - 1 downTo 0) value = (value shl 8) or (data[at + i].toLong() and 0xFF)
        return value
    }

    /** 头里第 10～11 字节（大端）声明的数据长度，不做任何核对。 */
    fun declaredField(data: ByteArray, offset: Int): Int = be16(data, offset + SIZE - 2)

    /**
     * 第 1 字节为 0、第 2 字节为 1～3，第 10～11 字节（大端）不超过头后剩下的长度，且剩下的比它多出不到
     * [MAX_TRAILER] 字节时，返回这个声明的长度；否则返回 -1。
     */
    private fun declaredLength(data: ByteArray, offset: Int, length: Int): Int {
        if (length <= SIZE) return -1
        if (data[offset].toInt() != 0 || (data[offset + 1].toInt() and 0xFF) !in 1..3) return -1
        val declared = be16(data, offset + SIZE - 2)
        val rest = length - SIZE
        return if (declared <= rest && rest - declared <= MAX_TRAILER) declared else -1
    }
}

/**
 * ADTS 头的粗判（ISO/IEC 13818-7）：同步字 0xFFF、layer 00、采样率索引在标准表里（0～12）、
 * 头长（7 或带 CRC 的 9）≤ 帧长 ≤ 数据长度。帧长不要求正好等于数据长度：尾部多几个字节也算。
 */
internal object Adts {
    fun looksLike(data: ByteArray, offset: Int, length: Int): Boolean = frameLength(data, offset, length) >= 0

    /** 像 ADTS 头时返回头里的帧长，否则返回 -1。 */
    fun frameLength(data: ByteArray, offset: Int, length: Int): Int {
        if (length < HEADER) return -1
        fun u8(i: Int) = data[offset + i].toInt() and 0xFF
        if (u8(0) != 0xFF || u8(1) and 0xF6 != 0xF0) return -1
        val header = if (u8(1) and 0x01 != 0) HEADER else HEADER_WITH_CRC
        if ((u8(2) ushr 2) and 0x0F > MAX_SAMPLE_RATE_INDEX) return -1
        val frameLength = ((u8(3) and 0x03) shl 11) or (u8(4) shl 3) or (u8(5) ushr 5)
        return if (frameLength in header..length) frameLength else -1
    }

    private const val HEADER = 7
    private const val HEADER_WITH_CRC = 9
    private val SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
    private val MAX_SAMPLE_RATE_INDEX = SAMPLE_RATES.lastIndex

    fun sampleRate(data: ByteArray, offset: Int, length: Int): Int =
        if (frameLength(data, offset, length) < 0) -1 else SAMPLE_RATES[(data[offset + 2].toInt() ushr 2) and 0x0F]
}

/** 按 RFC 3550 解析的 RTP 头；也认 RTCP（第二字节 200～204）。 */
internal class RtpView {
    /** 解析时用的数组，[payloadStart]、[payloadEnd] 是它里面的下标。 */
    var data: ByteArray = ByteArray(0)
        private set
    var isRtcp = false
        private set
    var payloadType = 0
        private set
    var marker = false
        private set
    var sequence = 0
        private set
    var timestamp = 0L
        private set
    var ssrc = 0L
        private set
    var payloadStart = 0
        private set
    var payloadEnd = 0
        private set

    // 头部各标志位的原值，只用于诊断。
    private var csrcCount = 0
    private var extension = false
    private var extensionLength = 0
    private var padding = false

    /** 头部标志的原值（CSRC 数、扩展头和它的长度字段、填充），给识别结论用。 */
    fun describeHeader(): String = "CC=$csrcCount，X=${if (extension) 1 else 0}" +
        (if (extension) "（扩展长度字段=$extensionLength，按 32 位字计）" else "") + "，P=${if (padding) 1 else 0}"

    /** 解析 `data[start, end)`。版本不是 2、各段长度装不下、或媒体包没有载荷时返回 false。 */
    fun parse(data: ByteArray, start: Int, end: Int): Boolean {
        val n = end - start
        if (n < MIN_RTCP) return false
        val b0 = data[start].toInt() and 0xFF
        if (b0 ushr 6 != 2) return false
        val b1 = data[start + 1].toInt() and 0xFF
        this.data = data
        if (b1 in RTCP_FIRST..RTCP_LAST) {
            // RTCP 的长度字段是「32 位字数减一」。
            if ((be16(data, start + 2) + 1) * 4 > n) return false
            isRtcp = true
            payloadType = b1
            return true
        }
        if (n < FIXED_HEADER) return false
        isRtcp = false
        marker = b1 and 0x80 != 0
        payloadType = b1 and 0x7F
        sequence = be16(data, start + 2)
        timestamp = be32(data, start + 4)
        ssrc = be32(data, start + 8)
        csrcCount = b0 and 0x0F
        extension = b0 and 0x10 != 0
        padding = b0 and 0x20 != 0
        extensionLength = 0
        var header = FIXED_HEADER + 4 * csrcCount
        if (header > n) return false
        if (extension) {
            if (header + 4 > n) return false
            extensionLength = be16(data, start + header + 2)
            header += 4 + 4 * extensionLength
            if (header > n) return false
        }
        var payloadLength = n - header
        if (padding) {
            val padding = data[end - 1].toInt() and 0xFF
            if (padding == 0 || padding > payloadLength) return false
            payloadLength -= padding
        }
        if (payloadLength <= 0) return false
        payloadStart = start + header
        payloadEnd = payloadStart + payloadLength
        return true
    }

    companion object {
        const val FIXED_HEADER = 12

        /** 最短的 RTCP 包（不带报告块的 RR）。 */
        const val MIN_RTCP = 8
        private const val RTCP_FIRST = 200
        private const val RTCP_LAST = 204
    }
}

/**
 * 16 位 PCM 的粗判断。依据：同一声道相邻采样的差，真实声音（包括很响的音乐）远小于随机数据；
 * 均匀随机的 16 位数据，差的平均绝对值约为值域的三分之一（21845）。按错了字节序时，低字节跑到高位，差也会大很多。
 */
internal object PcmProbe {
    /** 差值太少不判断。 */
    const val MIN_DELTAS = 64

    /** 平均绝对差高于它就当噪声：取随机数据的六成左右，两边都留了余量。 */
    const val NOISE_LEVEL = 13_000.0

    /** 同一声道相邻采样差的平均绝对值；样本太少返回 NaN。 */
    fun meanAbsDelta(data: ByteArray, offset: Int, length: Int, channels: Int, bigEndian: Boolean): Double {
        val stride = channels.coerceIn(1, 8)
        val samples = length / 2
        if (samples - stride < MIN_DELTAS) return Double.NaN
        var sum = 0L
        for (i in stride until samples) {
            sum += kotlin.math.abs(sample(data, offset, i, bigEndian) - sample(data, offset, i - stride, bigEndian))
        }
        return sum.toDouble() / (samples - stride)
    }

    /** [length] 字节的 16 位 PCM 够不够做判断。 */
    fun canJudge(length: Int, channels: Int): Boolean = length / 2 - channels.coerceIn(1, 8) >= MIN_DELTAS

    /** 两种字节序里有一种像声音就算像；数据太短时不判断，当作像。单遍扫描同时累计小端和大端差值。 */
    fun looksLikePcm(data: ByteArray, offset: Int, length: Int, channels: Int): Boolean {
        val stride = channels.coerceIn(1, 8)
        val samples = length / 2
        val count = samples - stride
        if (count < MIN_DELTAS) return true
        var sumLe = 0L
        var sumBe = 0L
        for (i in stride until samples) {
            val prevLe = sample(data, offset, i - stride, bigEndian = false)
            val currLe = sample(data, offset, i, bigEndian = false)
            sumLe += kotlin.math.abs(currLe - prevLe)
            val prevBe = sample(data, offset, i - stride, bigEndian = true)
            val currBe = sample(data, offset, i, bigEndian = true)
            sumBe += kotlin.math.abs(currBe - prevBe)
        }
        return minOf(sumLe, sumBe).toDouble() / count < NOISE_LEVEL
    }

    fun sample(data: ByteArray, offset: Int, index: Int, bigEndian: Boolean): Int {
        val a = data[offset + 2 * index].toInt()
        val b = data[offset + 2 * index + 1].toInt()
        return if (bigEndian) (a shl 8) or (b and 0xFF) else (b shl 8) or (a and 0xFF)
    }
}

/** 逐包累计两种字节序下的平均绝对差，攒够了、差距明显时下结论；全是静音时一直不下结论（按小端放）。 */
internal class ByteOrderDetector(private val channels: Int) {
    var order = PcmByteOrder.UNDECIDED
        private set
    private var little = 0.0
    private var big = 0.0
    private var deltas = 0L

    /** 返回 true 表示这一次刚下结论。 */
    fun offer(data: ByteArray, offset: Int, length: Int): Boolean {
        if (order != PcmByteOrder.UNDECIDED) return false
        val stride = channels.coerceIn(1, 8)
        val samples = length / 2
        val count = samples - stride
        if (count < PcmProbe.MIN_DELTAS) return false
        var sumLe = 0L
        var sumBe = 0L
        for (i in stride until samples) {
            sumLe += kotlin.math.abs(PcmProbe.sample(data, offset, i, false) - PcmProbe.sample(data, offset, i - stride, false))
            sumBe += kotlin.math.abs(PcmProbe.sample(data, offset, i, true) - PcmProbe.sample(data, offset, i - stride, true))
        }
        little += sumLe.toDouble()
        big += sumBe.toDouble()
        deltas += count
        if (deltas < MIN_DELTAS_TO_DECIDE || maxOf(little, big) == 0.0) return false
        order = when {
            little < big * RATIO -> PcmByteOrder.LITTLE_ENDIAN
            big < little * RATIO -> PcmByteOrder.BIG_ENDIAN
            else -> return false
        }
        return true
    }

    private companion object {
        const val MIN_DELTAS_TO_DECIDE = 4096L

        /** 小的一边不到大的一半才下结论。 */
        const val RATIO = 0.5
    }
}

internal fun be16(data: ByteArray, at: Int): Int = ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)

internal fun be32(data: ByteArray, at: Int): Long =
    ((data[at].toLong() and 0xFF) shl 24) or ((data[at + 1].toLong() and 0xFF) shl 16) or
        ((data[at + 2].toLong() and 0xFF) shl 8) or (data[at + 3].toLong() and 0xFF)
