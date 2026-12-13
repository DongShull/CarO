package io.github.dongshull.caro.core.hisight

import io.github.dongshull.caro.core.common.MalformedMessageException
import io.github.dongshull.caro.core.hisight.control.Capabilities
import io.github.dongshull.caro.core.hisight.control.ControlFrameDecoder
import io.github.dongshull.caro.core.hisight.control.ControlFraming
import io.github.dongshull.caro.core.hisight.control.MediaSetup
import io.github.dongshull.caro.core.hisight.control.ParameterText
import io.github.dongshull.caro.core.hisight.control.RtspMessage
import io.github.dongshull.caro.core.hisight.control.RtspParser
import io.github.dongshull.caro.core.hisight.control.RtspTemplates
import io.github.dongshull.caro.core.hisight.control.parseTransport
import io.github.dongshull.caro.core.hisight.crypto.AesCtr
import io.github.dongshull.caro.core.hisight.input.UibcEncoder
import io.github.dongshull.caro.core.hisight.video.VideoDepacketizer
import java.security.SecureRandom
import java.util.TimeZone

/**
 * 一次 HiSight 投屏会话的纯协议逻辑：不持有连接、线程或定时器。调用方负责建连和收发，
 * 把收到的字节喂进来，并按返回的 [HiSightOutput] 依次执行。
 *
 * 流程（三条连接都由车机主动连到手机）：
 * 1. 设备会话层告知 HiSight 端口后，连上控制连接，调用 [start]，把返回的明文 ANNOUNCE 发出去。
 * 2. 控制连接上收到的字节交给 [feedControl]。手机的 ANNOUNCE 选定加密后，后续每帧都是 AES-CTR；
 *    OPTIONS、能力查询（GET_PARAMETER）、能力选择和 SETUP 触发（SET_PARAMETER）都在这里应答。
 * 3. SETUP 应答到达时返回 [HiSightOutput.StreamNegotiated] 和 [HiSightOutput.Connect]：连视频端口，
 *    手机给了回控端口的话也要连。各自连上后调用 [onVideoConnected]、[onRemoteControlConnected]，
 *    需要的连接都就绪后会话才发 PLAY。
 * 4. 视频连接收到的字节交给 [feedVideo]，每解出一帧就同步回调 [AccessUnitSink]。
 * 5. 触摸、按键用 [sendInput] 编码，返回的字节写到回控连接。
 * 6. 结束：本机主动结束调用 [shutdown]；手机要求结束、某条连接被关闭时，对应方法会返回收尾动作。
 *
 * 手机发来的数据不合法时抛 [MalformedMessageException]，会话进入失败状态，之后应调用 [shutdown]
 * 做收尾（会尽量发出 TEARDOWN）。同一次 [feedControl] 里、出错之前已经生成的应答不会丢，
 * 会排在 [shutdown] 返回列表的最前面，保证线上顺序与逐帧发送时一致。
 *
 * 线程：控制连接相关的方法（[start]、[feedControl]、各 `on…` 通知、[shutdown]）、视频方法
 * （[feedVideo]）、输入方法（[sendInput]、[releaseInputs]）可以分别在不同线程调用，内部各有锁；
 * 同一组方法要串行调用。结束时按控制 → 视频 → 输入的顺序取锁，等正在投递的视频帧返回。
 * 视频回调在 [feedVideo] 的线程上执行，回调里不要调用控制方法或阻塞等待其他会话方法。
 *
 * @param sessionKey 认证得到的 16 字节会话密钥，三条连接共用。
 * @param random IV 来源，每个加密单元取 16 字节。
 * @param videoSink 接收解密后的 H.264 访问单元，缓冲区复用规则见 [AccessUnit]。
 * @param timeZone 控制消息 Date 头使用的时区，默认系统时区。
 */
class HiSightReceiver(
    sessionKey: ByteArray,
    private val config: HiSightConfig,
    private val random: SecureRandom,
    videoSink: AccessUnitSink,
    private val timeZone: TimeZone = TimeZone.getDefault(),
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val key: ByteArray

    init {
        require(sessionKey.size == AesCtr.KEY_BYTES) { "sessionKey 必须是 16 字节" }
        key = sessionKey.copyOf()
    }

    // 控制连接（controlLock）
    private val controlLock = Any()
    private val controlCipher = AesCtr(key)
    private val decoder = ControlFrameDecoder()
    private val capabilities = Capabilities(config)
    private val pending = HashMap<Int, String>()
    /** 车机在投屏期间发出的可选/建议性请求（保活、关键帧恢复、纯码率提示）：对端返回非 200 或带正文时不判协议错误。 */
    private data class Advisory(val kind: String, val expiresAt: Long)

    private val advisoryPending = LinkedHashMap<Int, Advisory>()
    private var firstAdvisoryCseq: Int? = null
    private var lastBitrateHint: Int? = null
    private var lastTargetFormat: VideoFormatTarget? = null
    private var lastReduceResolution = false
    private var lastFpsHint: Int? = null
    private var lastBitrateHintAt = 0L
    private val carryOver = ArrayList<HiSightOutput>()
    private var started = false
    private var negotiationRevision = 0
    private var capabilitiesQueried = false

    /** 只随协商推进递增，保活与重复请求不刷新协商期限。 */
    val negotiationProgress: Int get() = synchronized(controlLock) { negotiationRevision }

    private var cryptoReady = false
    private var optionsReceived = false
    private var contentTypeNoted = false
    private var optionsSkipNoted = false
    private var lastCseq = 0
    private var setup: MediaSetup? = null
    private var videoConnected = false
    private var remoteConnected = false
    private var playRequested = false
    private var playAccepted = false
    private var controlEof = false
    private var failed = false

    @Volatile
    private var ended = false

    // 视频连接（videoLock）
    private val videoLock = Any()
    private val video = VideoDepacketizer(key) { unit ->
        if (!ended) videoSink.onAccessUnit(unit)
    }

    // 回控连接（inputLock；加锁顺序只能是 controlLock → inputLock）
    private val inputLock = Any()
    private var encoder: UibcEncoder? = null
    private var remoteOpen = false

    /** 控制连接已连上：返回首发的明文 ANNOUNCE。只能调用一次。 */
    fun start(): List<HiSightOutput> {
        synchronized(controlLock) {
            check(!started) { "start() 只能调用一次" }
            started = true
            if (ended) return emptyList()
            lastCseq = 1
            pending[1] = ANNOUNCE
            return listOf(sendControl(RtspTemplates.ANNOUNCE))
        }
    }

    /**
     * 控制连接收到的字节。[wallClockMillis] 是当前墙上时间（`System.currentTimeMillis()`），
     * 只用来生成 Date 头。会话结束或失败后再喂的数据会被忽略。
     */
    fun feedControl(data: ByteArray, offset: Int, length: Int, wallClockMillis: Long): List<HiSightOutput> {
        checkRange(data, offset, length)
        synchronized(controlLock) {
            check(started) { "先调用 start()" }
            if (ended || failed) return emptyList()
            val out = ArrayList<HiSightOutput>()
            try {
                decoder.append(data, offset, length)
                while (!ended) {
                    val payload = decoder.next() ?: break
                    val plain = if (cryptoReady) controlCipher.open(payload) else payload
                    val parsed = try {
                        RtspParser.parse(plain)
                    } catch (e: MalformedMessageException) {
                        if (absorbAdvisoryResponseParseError(plain, e, out)) continue
                        throw e
                    }
                    handle(parsed, out, wallClockMillis)
                }
            } catch (e: Exception) {
                failed = true
                carryOver.addAll(out)
                throw e
            }
            return out
        }
    }

    /** 控制连接被对端关闭。残留半帧时抛异常（之后调用 [shutdown]）；否则结束会话，不再发 TEARDOWN。 */
    fun onControlClosed(): List<HiSightOutput> {
        synchronized(controlLock) {
            if (ended) return emptyList()
            if (decoder.hasPartial && !failed) {
                failed = true
                throw MalformedMessageException("控制连接关闭时仍有未收完的帧")
            }
            controlEof = true
            val out = takeCarryOver()
            terminate(HiSightEndReason.CONTROL_CLOSED, out, sendTeardown = false, releaseInputs = true)
            return out
        }
    }

    /** 视频连接已连上。若回控连接不需要或也已就绪，返回 PLAY。 */
    fun onVideoConnected(): List<HiSightOutput> {
        synchronized(controlLock) {
            if (ended || failed) return emptyList()
            checkNotNull(setup) { "还没有收到 SETUP 应答" }
            check(!videoConnected) { "重复通知视频已连接" }
            videoConnected = true
            return maybePlay()
        }
    }

    /** 回控连接已连上。若视频连接也已就绪，返回 PLAY。 */
    fun onRemoteControlConnected(): List<HiSightOutput> {
        synchronized(controlLock) {
            if (ended || failed) return emptyList()
            val media = checkNotNull(setup) { "还没有收到 SETUP 应答" }
            check(media.remoteControlPort != NO_PORT) { "手机没有给回控端口" }
            check(!remoteConnected) { "重复通知回控已连接" }
            remoteConnected = true
            synchronized(inputLock) { remoteOpen = true }
            return maybePlay()
        }
    }

    /**
     * 视频连接收到的字节。解出的每一帧同步交给 [AccessUnitSink]。
     * 数据不合法（含丢包、重复、SSRC 变化）时抛 [MalformedMessageException]，视频流不可再用。
     */
    fun feedVideo(data: ByteArray, offset: Int, length: Int) {
        checkRange(data, offset, length)
        synchronized(videoLock) {
            if (ended) return
            video.feed(data, offset, length)
        }
    }

    /** 视频连接被对端关闭：检查没有残帧后正常结束会话（释放按下的输入、发 TEARDOWN）。 */
    fun onVideoClosed(): List<HiSightOutput> {
        synchronized(videoLock) {
            if (ended) return emptyList()
            video.finish()
        }
        synchronized(controlLock) {
            if (ended) return emptyList()
            val out = takeCarryOver()
            terminate(HiSightEndReason.VIDEO_CLOSED, out, sendTeardown = true, releaseInputs = true)
            return out
        }
    }

    /** 回控连接收到的字节。协议没有定义这个方向的数据，收到即抛异常。 */
    fun feedRemoteControl(data: ByteArray, offset: Int, length: Int) {
        checkRange(data, offset, length)
        if (length == 0 || ended) return
        throw MalformedMessageException("回控连接收到未定义的入站数据（$length 字节）")
    }

    /** 回控连接被关闭（对端关闭或本机发送失败）：结束会话并发 TEARDOWN。 */
    fun onRemoteControlClosed(): List<HiSightOutput> {
        synchronized(controlLock) {
            if (ended) return emptyList()
            synchronized(inputLock) {
                encoder?.clear()
                remoteOpen = false
            }
            val out = takeCarryOver()
            terminate(HiSightEndReason.REMOTE_CONTROL_CLOSED, out, sendTeardown = true, releaseInputs = false)
            return out
        }
    }

    /**
     * 编码一次输入，返回要写到回控连接的包。回控连接还没就绪或会话已结束时返回空列表（输入被丢弃）。
     * 事件不合法或未经本次协商时抛 [IllegalArgumentException]，动作顺序错误时抛 [IllegalStateException]，
     * 两者都不改变已按下的状态。返回的包必须按顺序发出；发送失败时调用 [onRemoteControlClosed]。
     */
    fun sendInput(input: HiSightInput): List<HiSightOutput> {
        synchronized(inputLock) {
            val enc = encoder
            if (enc == null || !remoteOpen || ended) return emptyList()
            return listOf(HiSightOutput.Send(HiSightChannel.REMOTE_CONTROL, enc.encode(input)))
        }
    }

    /** 抬起所有仍按下的触点和按键（例如窗口失焦）。正常结束时 [shutdown] 会自动做这一步。 */
    fun releaseInputs(): List<HiSightOutput> {
        synchronized(inputLock) {
            val enc = encoder
            if (enc == null || !remoteOpen || ended) return emptyList()
            return enc.release().map { HiSightOutput.Send(HiSightChannel.REMOTE_CONTROL, it) }
        }
    }

    /**
     * 投屏期间车机侧保活：发送 `OPTIONS * RTSP/1.0`（鸿蒙手机握手阶段已验证原生支持），
     * 仅在视频长时间静默时由会话编排按需调用。对端非 200 或非标准应答只记诊断日志，绝不断开会话。
     */
    fun keepAlive(wallClockMillis: Long): List<HiSightOutput> {
        synchronized(controlLock) {
            if (!isStreamingReadyLocked()) return emptyList()
            val out = ArrayList<HiSightOutput>(2)
            expireAdvisoryLocked(out)
            if (advisoryPending.values.any { it.kind == KEEP_ALIVE }) return out
            val cseq = nextCseq()
            recordAdvisoryLocked(cseq, KEEP_ALIVE)
            out += sendControl(RtspTemplates.options(cseq, date(wallClockMillis)))
            return out
        }
    }

    /**
     * 检测到视频长时间无输入（例如 AVM 全景拉高 SoC 负载导致断流）或解码器需要同步关键帧时，
     * 主动通过 HiSight 控制通道发送关键帧刷新与续流提示，**绝不暂停或断开投屏**。
     */
    fun requestRecovery(wallClockMillis: Long): List<HiSightOutput> {
        synchronized(controlLock) {
            if (!isStreamingReadyLocked()) return emptyList()
            val out = ArrayList<HiSightOutput>(3)
            expireAdvisoryLocked(out)
            val notes = out.size
            if (advisoryPending.values.none { it.kind == RECOVER_IDR }) {
                val idrCseq = nextCseq()
                recordAdvisoryLocked(idrCseq, RECOVER_IDR)
                out += sendControl(
                    RtspTemplates.setParameter(idrCseq, date(wallClockMillis), "his_idr_request: true\r\n"),
                )
            }
            if (advisoryPending.values.none { it.kind == RECOVER_PLAY }) {
                val playCseq = nextCseq()
                recordAdvisoryLocked(playCseq, RECOVER_PLAY)
                out += sendControl(RtspTemplates.play(playCseq))
            }
            if (out.size > notes) out += HiSightOutput.Note("投屏流输入中断或需同步关键帧，已发送 HiSight 恢复请求")
            return out
        }
    }

    /**
     * 运行期视频参数提示。
     * 通过 `SET_PARAMETER his_video_formats` 携带分辨率、目标帧率与新 `bitrate`（bit/s），
     * 属于建议性请求：即便手机不支持运行期调码率或返回非 200，也只记日志、不影响当前投屏。
     */
    fun requestBitrate(bitrateBps: Int, wallClockMillis: Long, fpsCap: Int? = null, reduceResolution: Boolean = false, targetFormat: VideoFormatTarget? = null): List<HiSightOutput> {
        require(bitrateBps > 0) { "bitrateBps 必须是正整数" }
        synchronized(controlLock) {
            if (!isStreamingReadyLocked()) return emptyList()
            val sel = setup?.selection ?: return emptyList()
            val previous = lastBitrateHint
            if (targetFormat == lastTargetFormat && fpsCap == lastFpsHint && reduceResolution == lastReduceResolution && previous != null && (bitrateBps == previous ||
                    (bitrateBps > previous && wallClockMillis - lastBitrateHintAt in 0 until BITRATE_HINT_COOLDOWN_MS))
            ) return emptyList()
            val items = ArrayList<String>(9)
            items += "codecs 1"
            val desiredFps = targetFormat?.fps ?: sel.fps
            val fps = minOf(desiredFps, fpsCap ?: desiredFps)
            items += "fps $fps"
            (targetFormat?.gop ?: config.gop)?.let { items += "gop ${maxOf(1, it * fps / desiredFps)}" }
            items += "bitrate $bitrateBps"
            val width = targetFormat?.width ?: sel.width
            val height = targetFormat?.height ?: sel.height
            val longSide = maxOf(width, height)
            val shortSide = minOf(width, height)
            val scale = if (reduceResolution) minOf(1.0, 1280.0 / longSide, 720.0 / shortSide) else 1.0
            items += "dpi ${maxOf(1, ((targetFormat?.dpi ?: config.dpi) * scale).toInt())}"
            items += "scr-w ${targetFormat?.width ?: config.screenWidth}"
            items += "scr-h ${targetFormat?.height ?: config.screenHeight}"
            items += "width ${if (scale == 1.0) width else maxOf(2, (width * scale).toInt() and -2)}"
            items += "height ${if (scale == 1.0) height else maxOf(2, (height * scale).toInt() and -2)}"
            val body = "his_video_formats: ${items.joinToString(";")}\r\n"
            val cseq = nextCseq()
            recordAdvisoryLocked(cseq, BITRATE_HINT)
            lastTargetFormat = targetFormat
            lastReduceResolution = reduceResolution
            lastFpsHint = fpsCap
            lastBitrateHint = bitrateBps
            lastBitrateHintAt = wallClockMillis
            return listOf(sendControl(RtspTemplates.setParameter(cseq, date(wallClockMillis), body)))
        }
    }

    /**
     * 本机结束会话：先补发出错前未交出的应答，再释放按下的输入，加密已协商且控制连接未断时发一次
     * TEARDOWN（不等手机确认），最后关闭全部连接。可重复调用，之后返回空列表。
     */
    fun shutdown(): List<HiSightOutput> {
        synchronized(controlLock) {
            val out = takeCarryOver()
            terminate(HiSightEndReason.LOCAL_SHUTDOWN, out, sendTeardown = true, releaseInputs = true)
            return out
        }
    }

    private fun handle(message: RtspMessage, out: MutableList<HiSightOutput>, wallClockMillis: Long) {
        if (message.isResponse) {
            handleResponse(message, out)
            return
        }
        when (RtspParser.requestMethod(message.firstLine)) {
            "ANNOUNCE" -> handleAnnounce(message, out, wallClockMillis)
            "OPTIONS" -> handleOptions(message, out, wallClockMillis)
            "GET_PARAMETER" -> handleGetParameter(message, out)
            "SET_PARAMETER" -> handleSetParameter(message, out, wallClockMillis)
            // PAUSE、手机直接发的 TEARDOWN 等请求不在已知的交互里，不猜应答。
            else -> throw MalformedMessageException("收到未实现的控制请求")
        }
    }

    private fun handleResponse(message: RtspMessage, out: MutableList<HiSightOutput>) {
        expireAdvisoryLocked(out)
        val advisory = advisoryPending.remove(message.cseq)?.kind
        if (advisory != null) {
            if (message.firstLine != "RTSP/1.0 200 OK") {
                out += HiSightOutput.Note("手机对车机主动请求 $advisory 返回 ${visible(message.firstLine)}，忽略并继续投屏")
            }
            return
        }
        if (isEvictedAdvisory(message.cseq)) {
            out += HiSightOutput.Note("手机迟回已淘汰的车机主动请求（CSeq=${message.cseq}），已忽略并继续投屏")
            return
        }
        if (message.firstLine != "RTSP/1.0 200 OK" || message.body.isNotEmpty()) {
            throw MalformedMessageException("手机应答不是空正文的 200")
        }
        when (pending.remove(message.cseq) ?: throw MalformedMessageException("手机应答的 CSeq 对不上待应答的请求")) {
            ANNOUNCE, OPTIONS -> negotiationRevision++
            SETUP -> handleSetupResponse(message, out)
            PLAY -> {
                playAccepted = true
                out += HiSightOutput.PlayAccepted
            }
        }
    }

    /**
     * 手机的 ANNOUNCE 选加密方式：正文里 `encrypt_description` 那一行，`encrypt_list` 里要有 aes128ctr，`version` 写了就得是 1；
     * 明文回 200 之后两个方向都切到 AES-CTR。
     *
     * 纯血鸿蒙发的正好一行：`encrypt_description: encrypt_list=aes128ctr;version=1` 加 CRLF。鸿蒙 4.x 的手机按「正好一行」
     * 的旧规则会被拒（2026-11 多份报告，原文没拿到），所以行数、换行符、结尾换行、多出来的字段和 `encrypt_list` 写成列表都放宽，
     * 不是标准格式时把正文交出来写日志（[HiSightOutput.Note]）；仍然拒绝时把正文带进报错（屏幕上的「协议错误」里能看到）。
     */
    private fun handleAnnounce(message: RtspMessage, out: MutableList<HiSightOutput>, wallClockMillis: Long) {
        if (cryptoReady) throw MalformedMessageException("ANNOUNCE 重复")
        if (message.body.any { it < 0 }) throw MalformedMessageException("加密选择正文含非 ASCII 字节（${message.body.size} 字节）")
        val text = String(message.body, Charsets.US_ASCII)
        val lines = text.split('\n').map { ParameterText.trimSpaceTab(it.removeSuffix("\r")) }.filter { it.isNotEmpty() }
        // 加密选择一般是正文里 `encrypt_description: …` 这一行；没有这一行时退到头部同名字段，再退到整段正文。
        val line = lines.firstOrNull { ParameterText.trimSpaceTab(it.substringBefore(':', "")).lowercase() == "encrypt_description" }
            ?.substringAfter(':')
            ?: message.header("encrypt_description")
            ?: lines.joinToString(";")
        val fields = LinkedHashMap<String, String>()
        for (item in line.split(';')) {
            val eq = item.indexOf('=')
            if (eq < 0) continue
            val name = ParameterText.trimSpaceTab(item.substring(0, eq)).lowercase()
            // 不用 putIfAbsent：低版本安卓没有。同名字段取第一个；值两端成对的引号去掉。
            if (name !in fields) fields[name] = unquote(ParameterText.trimSpaceTab(item.substring(eq + 1)))
        }
        val ciphers = fields["encrypt_list"].orEmpty().split(',', ' ').map { ParameterText.trimSpaceTab(it).lowercase() }
        if (AES128CTR !in ciphers) throw MalformedMessageException("加密选择里没有 aes128ctr：${visible(text)}")
        val version = fields["version"]
        // 加密版本决定密钥和计数器的用法，本端只实现了 1：别的版本放过去也解不开，直接报错。
        if (version != null && version != "1" && version != "1.0") {
            throw MalformedMessageException("只支持 version 1 的加密选择：${visible(text)}")
        }
        val standard = lines.size == 1 && text.endsWith("\r\n") && countCrlf(text) == 1 && message.isTextParameters &&
            fields.keys == setOf("encrypt_list", "version") && ciphers == listOf(AES128CTR) && version == "1"
        if (!standard) out += HiSightOutput.Note("手机的加密选择不是标准的一行格式，已按宽松规则接受：${visible(text)}")
        out += sendControl(RtspTemplates.ok(message.cseq, date(wallClockMillis)))
        cryptoReady = true
        negotiationRevision++
    }

    private fun handleOptions(message: RtspMessage, out: MutableList<HiSightOutput>, wallClockMillis: Long) {
        val date = date(wallClockMillis)
        if (!cryptoReady || message.body.isNotEmpty() || optionsReceived) {
            // 早于加密、带正文或重复的 OPTIONS 也照常回 200；本端的 OPTIONS 只发一次。
            out += HiSightOutput.Note("手机的 OPTIONS 早于加密协商、带正文或重复，照常回 200")
            out += sendControl(RtspTemplates.ok(message.cseq, date, withPublic = true))
            if (optionsReceived || !cryptoReady) return
        } else {
            out += sendControl(RtspTemplates.ok(message.cseq, date, withPublic = true))
        }
        val cseq = nextCseq()
        out += sendControl(RtspTemplates.options(cseq, date))
        pending[cseq] = OPTIONS
        optionsReceived = true
        negotiationRevision++
    }

    /** 能力查询；空正文的 GET 是手机的保活，同样回 200。 */
    private fun handleGetParameter(message: RtspMessage, out: MutableList<HiSightOutput>) {
        requireNegotiationReady(message, out)
        val body = capabilities.responseBody(message.body)
        if (message.body.isNotEmpty() && !capabilitiesQueried) {
            capabilitiesQueried = true
            negotiationRevision++
        }
        out += sendControl(RtspTemplates.getParameterOk(message.cseq, body))
    }

    /**
     * 手机的 SET_PARAMETER。触发命令：SETUP、TEARDOWN 照协议处理；投屏期间手机还会发 PAUSE、PLAY（暂停、恢复画面）和
     * SEND_EVENT_CHANGE（事件通知，带 `module_id`、`event`、`param`），以及别的命令：都回 200、写一条说明，不断开。
     * 不认识的参数名跳过并写进说明。投屏开始后再来的能力选择也回 200、写原文，不重新协商。
     */
    private fun handleSetParameter(message: RtspMessage, out: MutableList<HiSightOutput>, wallClockMillis: Long) {
        val unknown = ArrayList<String>(0)
        val fields = ParameterText.parameters(message.body, unknown)
        if (unknown.isNotEmpty()) out += HiSightOutput.Note("手机的设置消息里有不认识的参数，跳过：${visible(unknown.joinToString("；"))}")
        val trigger = fields[ParameterText.TRIGGER]
        if (trigger == "TEARDOWN") {
            if (!cryptoReady) throw MalformedMessageException("结束触发早于加密协商")
            if (!message.isTextParameters || fields.size != 1) {
                out += HiSightOutput.Note("手机的结束触发不是单独的 text/parameters 正文，照常结束")
            }
            out += sendControl(RtspTemplates.ok(message.cseq, date(wallClockMillis)))
            terminate(HiSightEndReason.PEER_TEARDOWN, out, sendTeardown = true, releaseInputs = true)
            return
        }
        requireNegotiationReady(message, out)
        if (trigger == null) {
            if (setup != null || SETUP in pending.values) {
                out += HiSightOutput.Note(
                    "投屏开始后手机又发来能力选择，不重新协商、照常回 200：${visible(String(message.body, Charsets.UTF_8), SELECTION_NOTE_MAX_CHARS)}",
                )
                out += sendControl(RtspTemplates.ok(message.cseq, date(wallClockMillis)))
                return
            }
            if (fields.isEmpty()) {
                out += HiSightOutput.Note("手机的设置消息里没有认得出的能力参数，照常回 200")
                out += sendControl(RtspTemplates.ok(message.cseq, date(wallClockMillis)))
                return
            }
            // 能力选择的原文写进诊断日志：各家手机选法不一样，出错时要靠它对症（只有能力描述，长串照样隐去）。
            out += HiSightOutput.Note("手机的能力选择：${visible(String(message.body, Charsets.UTF_8), SELECTION_NOTE_MAX_CHARS)}")
            if (capabilities.selection == null) negotiationRevision++
            for (note in capabilities.select(fields)) out += HiSightOutput.Note(note)
            out += sendControl(RtspTemplates.ok(message.cseq, date(wallClockMillis)))
            return
        }
        if (trigger != "SETUP") {
            val detail = if (unknown.isEmpty()) "" else "（${visible(unknown.joinToString("；"))}）"
            out += HiSightOutput.Note("手机发来触发命令 ${visible(trigger)}$detail，照常回 200，车机这边不处理")
            out += sendControl(RtspTemplates.ok(message.cseq, date(wallClockMillis)))
            return
        }
        if (setup != null || SETUP in pending.values) {
            out += HiSightOutput.Note("手机重复触发 SETUP，确认收到并沿用本次协商")
            out += sendControl(RtspTemplates.ok(message.cseq, date(wallClockMillis)))
            return
        }
        if (capabilities.selection == null) out += HiSightOutput.Note(capabilities.selectDeclared())
        out += sendControl(RtspTemplates.ok(message.cseq, date(wallClockMillis)))
        val cseq = nextCseq()
        out += sendControl(RtspTemplates.setup(cseq))
        pending[cseq] = SETUP
        negotiationRevision++
    }

    private fun handleSetupResponse(message: RtspMessage, out: MutableList<HiSightOutput>) {
        val ports = parseTransport(message.header("transport") ?: "")
        val setupNotes = ArrayList<String>(0)
        val media = capabilities.mediaSetup(ports.serverPort, ports.remoteControlPort, setupNotes)
        for (note in setupNotes) out += HiSightOutput.Note(note)
        setup = media
        if (media.inputEvents.isNotEmpty() || media.inputVendors.isNotEmpty()) {
            synchronized(inputLock) {
                encoder = UibcEncoder(
                    key, random, media.inputEvents.toSet(), media.inputVendors.toSet(), media.sourceDeviceType,
                )
            }
        }
        out += HiSightOutput.StreamNegotiated(
            width = media.selection.width,
            height = media.selection.height,
            fps = media.selection.fps,
            touchInput = media.inputEvents.containsAll(Capabilities.TOUCH_EVENTS),
            keyInput = media.inputEvents.containsAll(Capabilities.KEY_EVENTS),
            textInput = Capabilities.TEXT_VENDOR in media.inputVendors,
        )
        out += HiSightOutput.Connect(HiSightChannel.VIDEO, media.videoPort)
        if (media.remoteControlPort != NO_PORT) {
            out += HiSightOutput.Connect(HiSightChannel.REMOTE_CONTROL, media.remoteControlPort)
        }
    }

    private fun maybePlay(): List<HiSightOutput> {
        val media = setup ?: return emptyList()
        val remoteReady = media.remoteControlPort == NO_PORT || remoteConnected
        if (!videoConnected || !remoteReady || playRequested || controlEof) return emptyList()
        playRequested = true
        val cseq = nextCseq()
        pending[cseq] = PLAY
        return listOf(sendControl(RtspTemplates.play(cseq)))
    }

    private fun terminate(
        reason: HiSightEndReason,
        out: MutableList<HiSightOutput>,
        sendTeardown: Boolean,
        releaseInputs: Boolean,
    ) {
        if (ended) return
        ended = true
        synchronized(inputLock) {
            val enc = encoder
            if (enc != null && releaseInputs && remoteOpen) {
                for (packet in enc.release()) out += HiSightOutput.Send(HiSightChannel.REMOTE_CONTROL, packet)
            }
            enc?.clear()
            remoteOpen = false
        }
        if (sendTeardown && cryptoReady && !controlEof) {
            out += sendControl(RtspTemplates.teardown(nextCseq()))
        }
        out += HiSightOutput.CloseAll
        out += HiSightOutput.Ended(reason)
    }

    /**
     * 能力请求要在加密选择之后。OPTIONS 不强求：有的手机（2026-11 两份报告，鸿蒙 4.2 和 MagicOS）回完加密选择的 200 后
     * 不发 OPTIONS，直接发能力请求；照常应答，第一次遇到时记一条说明。之后再来的 OPTIONS 仍按正常流程回。
     */
    private fun requireNegotiationReady(message: RtspMessage, out: MutableList<HiSightOutput>) {
        if (!cryptoReady) throw MalformedMessageException("能力请求早于加密协商")
        if (!optionsReceived && !optionsSkipNoted) {
            optionsSkipNoted = true
            out += HiSightOutput.Note("手机没发 OPTIONS，加密选择之后直接发了 ${RtspParser.requestMethod(message.firstLine)}，照常应答")
        }
        if (message.body.isNotEmpty() && !message.isTextParameters && !contentTypeNoted) {
            contentTypeNoted = true
            out += HiSightOutput.Note("手机的能力消息正文类型不是 text/parameters，照常按参数读")
        }
    }

    private fun sendControl(text: String): HiSightOutput.Send {
        val plain = text.toByteArray(Charsets.US_ASCII)
        val payload = if (cryptoReady) controlCipher.seal(plain, random) else plain
        return HiSightOutput.Send(HiSightChannel.CONTROL, ControlFraming.encode(payload))
    }

    private fun takeCarryOver(): MutableList<HiSightOutput> {
        val out = ArrayList<HiSightOutput>(carryOver)
        carryOver.clear()
        return out
    }

    /**
     * 投屏已进入正常推流态且存在车机主动发出的建议型请求（保活、恢复、纯码率提示）时，
     * 某些鸿蒙版本会回带多余尾随 CRLF 或非空错误正文的 RTSP 应答（导致严格解析器报正文长度不符）。
     * 命中此类非标准应答时仅记录诊断并继续投屏，绝不因车机主动探测而误杀主会话。
     */
    private fun absorbAdvisoryResponseParseError(
        plain: ByteArray,
        error: MalformedMessageException,
        out: MutableList<HiSightOutput>,
    ): Boolean {
        if (!playAccepted || pending.isNotEmpty()) return false
        val text = String(plain, Charsets.ISO_8859_1)
        if (!text.startsWith("RTSP/1.0 ")) return false
        val cseq = extractLooseCseq(text)
        val kind = if (cseq != null) advisoryPending.remove(cseq)?.kind else null
        if (kind == null) {
            if (cseq == null && advisoryPending.isEmpty()) return false
            if (cseq != null && !isEvictedAdvisory(cseq)) return false
        }
        val label = kind ?: "车机主动请求"
        out += HiSightOutput.Note("手机对 $label 的 RTSP 应答格式非标准（${error.message}），已忽略并继续投屏")
        return true
    }

    private fun extractLooseCseq(text: String): Int? {
        for (rawLine in text.split('\n')) {
            val line = rawLine.removeSuffix("\r")
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            if (ParameterText.trimSpaceTab(line.substring(0, colon)).equals("cseq", ignoreCase = true)) {
                return ParameterText.trimSpaceTab(line.substring(colon + 1)).toIntOrNull()
            }
        }
        return null
    }

    private fun isStreamingReadyLocked(): Boolean =
        cryptoReady && playAccepted && !ended && !failed && !controlEof

    // 正在等待的正式协商响应仍按严格协议解析，过期或重复的建议响应可直接忽略。
    private fun isEvictedAdvisory(cseq: Int): Boolean =
        firstAdvisoryCseq?.let { cseq in it..lastCseq && cseq !in pending } == true

    private fun expireAdvisoryLocked(out: MutableList<HiSightOutput>) {
        val now = monotonicMillis()
        val waiting = advisoryPending.values.iterator()
        while (waiting.hasNext()) {
            val request = waiting.next()
            if (now >= request.expiresAt) {
                waiting.remove()
                out += HiSightOutput.Note("HiSight ${request.kind} 应答超时，下次触发时可重试")
            }
        }
    }

    private fun recordAdvisoryLocked(cseq: Int, kind: String) {
        if (firstAdvisoryCseq == null) firstAdvisoryCseq = cseq
        advisoryPending[cseq] = Advisory(kind, monotonicMillis() + ADVISORY_TIMEOUT_MS)
        while (advisoryPending.size > MAX_ADVISORY_PENDING) {
            val oldest = advisoryPending.entries.firstOrNull { it.value.kind == BITRATE_HINT }?.key
                ?: advisoryPending.keys.first()
            advisoryPending.remove(oldest)
        }
    }

    private fun nextCseq(): Int = ++lastCseq

    private fun date(wallClockMillis: Long) = RtspTemplates.date(wallClockMillis, timeZone)

    /** 写日志用：回车、换行写成可见的转义，过长截断（正文只是加密方式的说明，不含密钥）。 */
    /**
     * 消息原文的可读形式（进日志和报错说明）：换行写成 \r \n，太长截断；20 个以上连续字母数字的长串
     * （可能是密钥、随机数之类）只写长度。标准格式里只有算法名和版本号，没有长串。
     */
    private fun visible(text: String, max: Int = NOTE_MAX_CHARS): String {
        val shown = text.replace(LONG_TOKEN) { "<隐去 ${it.value.length} 字符>" }.replace("\r", "\\r").replace("\n", "\\n")
        return if (shown.length <= max) shown else shown.take(max) + "…（共 ${text.length} 字符）"
    }

    private fun unquote(value: String): String =
        if (value.length >= 2 && (value[0] == '"' || value[0] == '\'') && value.last() == value[0]) value.substring(1, value.length - 1) else value

    private fun countCrlf(text: String): Int {
        var count = 0
        var i = text.indexOf("\r\n")
        while (i >= 0) {
            count++
            i = text.indexOf("\r\n", i + 2)
        }
        return count
    }

    private fun checkRange(data: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) { "范围非法" }
    }

    private companion object {
        const val AES128CTR = "aes128ctr"
        const val NOTE_MAX_CHARS = 200

        /** 能力选择原文的说明最多这么多字符（手机的选择一般几百字节）。 */
        const val SELECTION_NOTE_MAX_CHARS = 1_200

        /** [visible] 里只写长度的长串。 */
        private val LONG_TOKEN = Regex("[0-9A-Za-z+/]{20,}")
        const val ANNOUNCE = "ANNOUNCE"
        const val OPTIONS = "OPTIONS"
        const val SETUP = "SETUP"
        const val PLAY = "PLAY"
        const val KEEP_ALIVE = "KEEP_ALIVE"
        const val RECOVER_IDR = "RECOVER_IDR"
        const val RECOVER_PLAY = "RECOVER_PLAY"
        const val BITRATE_HINT = "BITRATE_HINT"
        const val BITRATE_HINT_COOLDOWN_MS = 250L
        const val ADVISORY_TIMEOUT_MS = 3_000L
        const val MAX_ADVISORY_PENDING = 16
        const val NO_PORT = -1
    }
}
