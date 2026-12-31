package org.caro.receiver.core.dmsdp

import org.caro.receiver.core.common.MalformedMessageException
import org.caro.receiver.core.common.codec.JsonCodec
import org.caro.receiver.core.dmsdp.audio.AudioPacket
import org.caro.receiver.core.dmsdp.audio.AudioStreamListener
import org.caro.receiver.core.dmsdp.audio.CarAudioFocus
import org.caro.receiver.core.dmsdp.audio.MicStreamListener
import org.caro.receiver.core.dmsdp.audio.PhoneAudioFocus
import org.caro.receiver.core.dmsdp.audio.PhoneStateMessages
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.security.SecureRandom

/**
 * DMSDP 设备会话：认证之后、投屏之前的那一层。一个对象对应一次手机连接。
 *
 * 本类不碰 socket、线程和定时器：收到的字节用 [feed] / [onDatagram] 喂进来，要发的字节和需要调用方
 * 做的事以 [DmsdpAction] 返回，协议事件以 [DmsdpEvent] 返回，二者按产生顺序混排在同一个列表里。
 * 时间一律由参数 `nowMillis`（单调时钟毫秒）给出。不是线程安全的，所有调用要在同一个线程里串行。
 *
 * 一次有线连接的顺序：
 * 1. 手机连上业务 20 的 TCP（端口由 nearby 层的资源应答给出），字节喂给 [DmsdpChannel.SESSION]。
 *    收到首轮协商后输出 [DmsdpAction.OpenControlListener]：调用方开监听，再调 [controlListenerReady]，
 *    得到要写回业务 20 连接的应答。
 * 2. 手机连上控制监听：调 [onConnected]（[DmsdpChannel.CONTROL]），输出明文 OPTIONS。
 * 3. 手机明文选择加密：本类先明文回 200，再切到 AES-128-CTR，并按手机选择启动 TCP 或 UDP 保活
 *    （UDP 时输出 [DmsdpAction.OpenKeepAliveSocket]）。
 * 4. 之后的时间同步、设备信息、服务请求、HiSight 端口等都在加密的控制连接上，见 [DmsdpEvent]。
 * 5. 定时调用 [onTick]，最晚在 [nextTickAtMillis] 时调用。
 * 6. 开了文件分享时，手机经管理消息给出两个端口，本类输出 [DmsdpAction.Connect]，由调用方去连；
 *    文件请求、内容和结束都以事件交出，用户的决定经 [acceptFileOffer] 等方法传回。
 * 7. 声明了扬声器时，手机触发音频数据会话：本类先回 200，再输出 [DmsdpAction.OpenAudioListeners]；调用方开好
 *    数据端口后调 [audioListenersReady]，本类发 SETUP。手机连上来的音频连接按 [DmsdpChannel.AUDIO] 喂进来，
 *    拆出的音频（带路号和该放的通道）和状态经 [audioListener] 交出（流程见 [SpeakerSession]）。手机的音频焦点消息
 *    （设备消息 module 4）也从这里交出；车机这边的焦点变化用 [sendAudioFocus] 告诉手机。
 *    音频连接的数据不对只出诊断，不让会话作废。
 * 8. 声明了麦克风时，手机要录音就触发麦克风数据会话：本类回 200、发能力协商；手机发 SETUP 后输出
 *    [DmsdpAction.OpenMicListener]，调用方开好监听后调 [micListenerReady]，本类回 200；手机连上
 *    [DmsdpChannel.MIC] 后经 [micListener] 通知开始，采到的声音用 [sendMicAudio] 送（流程见 [MicSession]）。
 *
 * 出错规则：业务 20 或控制连接的数据格式不对时抛 [MalformedMessageException]，之后这个对象作废，
 * 再喂数据会抛 [IllegalStateException]；格式正确但本层没实现的消息只出事件，不应答、不中断会话。
 *
 * @param sessionKey 认证层给的 16 字节会话密钥，直接作为 AES-128 密钥。
 * @param random 生成每帧 IV；测试里可传返回固定序列的实现。
 * @param audioListener 音频数据会话的出口（在调用本类方法的线程上同步回调）；没声明扬声器时用不到。
 * @param micListener 麦克风数据会话的状态出口（同样同步回调）；没声明麦克风时用不到。
 */
class DmsdpSession(
    private val config: DmsdpConfig,
    sessionKey: ByteArray,
    private val random: SecureRandom,
    private val audioListener: AudioStreamListener = AudioStreamListener.NONE,
    micListener: MicStreamListener = MicStreamListener.NONE,
) {
    private val cipher = AesCtr(sessionKey)

    // 扬声器的 2102 要看连上的是哪台手机，所以在回服务声明时才问扬声器（它在下面才建，用到时早已建好）。
    private val devices = DeviceMessageHandler(config) { speaker?.declaredProfile() ?: "" }
    private val mirror = config.mirror?.let {
        MirrorSession(it) { type, data, out -> sendRecord(MODULE_MANAGEMENT, type, data, out, silentTrace = true) }
    }

    fun sendMirror(command: MirrorCommand): List<DmsdpOutput> {
        val target = mirror ?: return emptyList()
        if (failed || closed || !isEncrypted || !config.isDataTypePlugged(MirrorSession.WINDOW)) return emptyList()
        val out = Outputs()
        target.command(command, out)
        return out.list
    }

    private val files = config.fileShare?.let { IncomingFileTransfer(config, it) }
    private val fusionManagement = if (config.fusionManagement) FusionManagementChannel(config) else null
    private val speaker = config.speaker?.let {
        val counted = object : AudioStreamListener by audioListener {
            override fun onAudioPacket(packet: AudioPacket) {
                if (callStart != null) downPackets++
                audioListener.onAudioPacket(packet)
            }
        }
        SpeakerSession(it, cipher, counted, ::sendSpeakerText) { nextCSeq++ }
    }
    private val mic = config.mic?.let {
        MicSession(it, cipher, random, micListener, ::sendSpeakerText, { nextCSeq++ }, ::phoneClockUs)
    }

    /** 最近一次时间同步请求里手机的单调时钟（微秒）和收到它的本机时间；麦克风时间戳用。 */
    private var phoneTimeUs: Long? = null
    private var phoneTimeAtMillis = 0L

    /** 最近一次调用带来的时间：收尾（[close] 不带时间）时给 PCM 判定用。 */
    private var lastNowMillis = 0L

    private val sessionDecoder = SessionFrameDecoder()
    private var controlPort = 0
    private var pendingNegotiations = 0
    private var listenerRequested = false

    private val controlDecoder = ControlFrameDecoder()

    /** 加密控制连接上认不出、跳过了的载荷个数（见 [DmsdpEvent.UnrecognizedControlPayload]）。 */
    private var unrecognizedPayloads = 0
    private var controlState = ControlState.NOT_CONNECTED
    private var nextCSeq = 1
    private var tcpKeepAlive: TcpKeepAlive? = null
    private var udpKeepAlive: UdpKeepAlive? = null

    private var failed = false
    private var closed = false

    private enum class ControlState { NOT_CONNECTED, PLAINTEXT, ENCRYPTED, CLOSED }

    /** 控制连接是否已切到加密。 */
    val isEncrypted: Boolean get() = controlState == ControlState.ENCRYPTED

    /** 手机是否经 535(CODEC_ABILITY) 宣告支持动态调帧（仅 true 时允许上报 isBlocking）。 */
    private var codecAbilitySupported = false

    /** 最近一次 515 音频元数据的 (Name, Artist, Status)，用于仅 ElapsedTime 变化时静默。 */
    private var lastMedia515Key: Triple<String?, String?, Int?>? = null

    /** 524-527 官方预留项在拔出后是否已记过唯一一条「已中断」日志（重插后再拔出可重新记一次）。 */
    private val reservedProbeInterruptedLogged = HashSet<Int>()

    // 只观察手机实际请求的服务，不把普通 speaker1/mic1 当成虚拟 Modem。
    private var downPackets = 0L
    private var upPackets = 0L
    private var callStart: Long? = null
    private var windowEnd: Long? = null
    private val setupSeen = mutableSetOf<String>()

    private fun finishWindow(now: Long) {
        if (windowEnd == null) return
        config.traceHiCar("523 504+${now - (callStart ?: now)}ms SETUP≤3s " +
            "常规音频 down=$downPackets up=$upPackets " +
            "virmodemspeaker=${"virmodemspeaker" in setupSeen} virmodemmic=${"virmodemmic" in setupSeen}")
        windowEnd = null
    }

    private fun observeCall(data: ByteArray, now: Long) {
        val state = PhoneStateMessages.parse(504, data) ?: return
        config.traceHiCar("523 504 state=$state t=${now}ms")
        if (state == 0) {
            finishWindow(now)
            if (callStart != null) config.traceHiCar("523 挂断 常规音频 down=$downPackets up=$upPackets")
            callStart = null
        } else if (callStart == null) {
            downPackets = 0
            upPackets = 0
            callStart = now
            windowEnd = now + 3000
            setupSeen.clear()
        }
    }

    /** 下一次希望被 [onTick] 调用的时间；null 表示目前没有定时任务。 */
    val nextTickAtMillis: Long?
        get() {
            if (failed || closed) return null
            val keepAlive = if (controlState == ControlState.ENCRYPTED) {
                tcpKeepAlive?.nextAtMillis ?: udpKeepAlive?.nextAtMillis
            } else {
                null
            }
            val fileDeadline = files?.nextDeadlineMillis
            windowEnd?.let { return minOf(it, keepAlive ?: it, fileDeadline ?: it) }
            return when {
                keepAlive == null -> fileDeadline
                fileDeadline == null -> keepAlive
                else -> minOf(keepAlive, fileDeadline)
            }
        }

    /** 喂入 [channel] 上收到的一段字节（半包、粘包都可以）。 */
    fun feed(channel: DmsdpChannel, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<DmsdpOutput> {
        checkRange(data, offset, length)
        checkUsable()
        lastNowMillis = nowMillis
        val out = Outputs()
        when (channel) {
            DmsdpChannel.SESSION -> fatalOnError { feedSession(data, offset, length, out) }
            DmsdpChannel.CONTROL -> {
                check(controlState == ControlState.PLAINTEXT || controlState == ControlState.ENCRYPTED) {
                    "控制连接不在可收数据的状态: $controlState"
                }
                fatalOnError { feedControl(data, offset, length, nowMillis, out) }
            }
            DmsdpChannel.FILE_CONTROL, DmsdpChannel.FILE_DATA ->
                requireFiles().feed(channel, data, offset, length, nowMillis, out)
            DmsdpChannel.AUDIO -> audioQuietly(out) { speaker?.feed(data, offset, length, out) }
            DmsdpChannel.MIC -> audioQuietly(out) { mic?.feed(length, out) }
        }
        return out.list
    }

    fun feed(channel: DmsdpChannel, data: ByteArray, nowMillis: Long): List<DmsdpOutput> =
        feed(channel, data, 0, data.size, nowMillis)

    /** 控制监听已就绪：返回对首轮协商的应答（写到业务 20 连接）。之后重复的协商用同一端口自动应答。 */
    fun controlListenerReady(port: Int): List<DmsdpOutput> {
        require(port in 1..0xFFFF) { "端口超出范围: $port" }
        checkUsable()
        check(controlPort == 0 || controlPort == port) { "控制监听端口不能更换" }
        controlPort = port
        val out = Outputs()
        repeat(pendingNegotiations) { out.send(DmsdpChannel.SESSION, SessionFrames.negotiationReply(port)) }
        pendingNegotiations = 0
        return out.list
    }

    /** [channel] 的连接已建立。控制连接建立后返回明文 OPTIONS。 */
    fun onConnected(channel: DmsdpChannel, nowMillis: Long): List<DmsdpOutput> {
        checkUsable()
        lastNowMillis = nowMillis
        val out = Outputs()
        when (channel) {
            DmsdpChannel.SESSION -> Unit
            DmsdpChannel.CONTROL -> {
                check(controlState == ControlState.NOT_CONNECTED) { "控制连接只能建立一次" }
                controlState = ControlState.PLAINTEXT
                sendRequest(OPTIONS, optionsHeaders(), out)
            }
            DmsdpChannel.FILE_CONTROL, DmsdpChannel.FILE_DATA -> requireFiles().onConnected(channel, out)
            DmsdpChannel.AUDIO -> audioQuietly(out) { speaker?.onConnected(nowMillis, out) }
            DmsdpChannel.MIC -> audioQuietly(out) { mic?.onConnected(nowMillis, out) }
        }
        return out.list
    }

    /**
     * [channel] 的连接已被对端关闭（EOF）或出错断开（也包括 [DmsdpAction.Connect] 没连上）。
     * 业务 20 或控制连接留下半帧时抛 [MalformedMessageException]；控制连接关闭后不再产生保活。
     * 文件连接断开只影响文件分享，见 [DmsdpEvent.FileShareFailed]。
     */
    fun onClosed(channel: DmsdpChannel, nowMillis: Long): List<DmsdpOutput> {
        if (failed || closed) return emptyList()
        lastNowMillis = nowMillis
        val out = Outputs()
        when (channel) {
            DmsdpChannel.SESSION -> fatalOnError {
                if (sessionDecoder.hasPartial) throw MalformedMessageException("业务 20 连接关闭时留下不完整的帧")
            }
            DmsdpChannel.CONTROL -> {
                val partial = controlDecoder.hasPartial
                controlState = ControlState.CLOSED
                tcpKeepAlive = null
                udpKeepAlive = null
                if (partial) fatalOnError { throw MalformedMessageException("控制连接关闭时留下不完整的帧") }
            }
            DmsdpChannel.FILE_CONTROL, DmsdpChannel.FILE_DATA -> files?.onClosed(channel, out)
            DmsdpChannel.AUDIO -> audioQuietly(out) { speaker?.onClosed(out) }
            DmsdpChannel.MIC -> audioQuietly(out) { mic?.onClosed(out) }
        }
        return out.list
    }

    /**
     * UDP 保活 socket 收到一个数据报。格式不对抛 [MalformedMessageException]（不计存活），
     * 但会话对象不作废，要不要断开由调用方决定。
     */
    fun onDatagram(data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<DmsdpOutput> {
        checkRange(data, offset, length)
        checkUsable()
        val keepAlive = udpKeepAlive ?: return emptyList()
        val plain = UdpKeepAlive.open(cipher, data, offset, length)
        val out = Outputs()
        if (keepAlive.onPeerKeepAlive(plain)) out.event(DmsdpEvent.KeepAlivePeriodChanged(keepAlive.extended))
        return out.list
    }

    fun onDatagram(data: ByteArray, nowMillis: Long): List<DmsdpOutput> = onDatagram(data, 0, data.size, nowMillis)

    /** 推进定时任务（保活、文件分享的本机时限）。可以早调、晚调；晚了也只执行一轮，不追补。 */
    fun onTick(nowMillis: Long): List<DmsdpOutput> {
        if (failed || closed) return emptyList()
        lastNowMillis = nowMillis
        val out = Outputs()
        windowEnd?.let { if (nowMillis >= it) finishWindow(nowMillis) }
        files?.tick(nowMillis, out)
        if (controlState != ControlState.ENCRYPTED) return out.list
        tcpKeepAlive?.let { keepAlive ->
            when (keepAlive.tick(nowMillis)) {
                KeepAliveTick.SEND -> sendRequest(GET_PARAMETER, emptyList(), out)
                KeepAliveTick.TIMEOUT -> out.event(DmsdpEvent.KeepAliveTimeout(KeepAliveMode.TCP))
                KeepAliveTick.NONE -> Unit
            }
        }
        udpKeepAlive?.let { keepAlive ->
            when (keepAlive.tick(nowMillis)) {
                KeepAliveTick.SEND -> repeat(2) {
                    out.add(DmsdpAction.SendDatagram(UdpKeepAlive.seal(cipher, random, keepAlive.payload())))
                }
                KeepAliveTick.TIMEOUT -> out.event(DmsdpEvent.KeepAliveTimeout(KeepAliveMode.UDP))
                KeepAliveTick.NONE -> Unit
            }
        }
        return out.list
    }

    /**
     * [DmsdpAction.OpenAudioListeners] 要的数据端口开好了（[port]）。返回要发给手机的 SETUP。
     * 数据会话已经结束时返回关闭音频资源的动作。
     */
    fun audioListenersReady(port: Int, nowMillis: Long): List<DmsdpOutput> {
        require(port in 1..0xFFFF) { "端口超出范围: $port" }
        checkUsable()
        lastNowMillis = nowMillis
        val out = Outputs()
        audioQuietly(out) { speaker?.listenersReady(port, nowMillis, out) }
        return out.list
    }

    /** 音频端口开不了：不发 SETUP，结束这次数据会话（手机等不到 SETUP 会自己拆掉再来）。 */
    fun audioListenersFailed(reason: String): List<DmsdpOutput> {
        checkUsable()
        val out = Outputs()
        audioQuietly(out) { speaker?.listenersFailed(reason, out) }
        return out.list
    }

    /** [DmsdpAction.OpenMicListener] 要的监听开好了：回手机 SETUP 的 200（数据端口 [port]）。 */
    fun micListenerReady(port: Int): List<DmsdpOutput> {
        require(port in 1..0xFFFF) { "端口超出范围: $port" }
        checkUsable()
        val out = Outputs()
        audioQuietly(out) { mic?.listenerReady(port, out) }
        return out.list
    }

    /** 麦克风监听开不了：不回 SETUP，结束这次麦克风会话。 */
    fun micListenerFailed(reason: String): List<DmsdpOutput> {
        checkUsable()
        val out = Outputs()
        audioQuietly(out) { mic?.listenerFailed(reason, out) }
        return out.list
    }

    /**
     * 送一块车机麦克风的声音（格式按手机这次要的：PCM 是 16 位小端交错样本，AAC 是一个带 ADTS 头的帧），
     * 返回要写到 [DmsdpChannel.MIC] 的帧。麦克风连接还没建立、会话已结束或作废时返回空列表（不抛异常）。
     */
    fun sendMicAudio(data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<DmsdpOutput> {
        checkRange(data, offset, length)
        if (failed || closed) return emptyList()
        val out = Outputs()
        audioQuietly(out) { mic?.sendAudio(data, offset, length, out) }
        if (callStart != null) upPackets += out.list.count { it is DmsdpAction.Send && it.channel == DmsdpChannel.MIC }
        return out.list
    }

    /**
     * 在加密的控制连接上发一条设备消息（`$` 记录）：例如回复 [DmsdpEvent.UnhandledDeviceData] 里的消息。
     * [data] 不含 11 字节记录头，长度 1～65508。
     */
    fun sendDeviceData(module: Long, type: Int, data: ByteArray): List<DmsdpOutput> {
        checkUsable()
        check(controlState == ControlState.ENCRYPTED) { "控制连接还没有加密，不能发设备消息" }
        val out = Outputs()
        sendRecord(module, type, data, out)
        return out.list
    }

    /**
     * 把车机这边的音频焦点变化告诉手机：设备消息 module 4，type 是 [CarAudioFocus.type]，数据是本机设备 ID（UTF-8）。
     * 没声明扬声器、控制连接不在加密状态、会话已经结束时什么都不发（返回空列表），不抛异常。
     */
    fun sendAudioFocus(change: CarAudioFocus): List<DmsdpOutput> {
        val target = speaker
        if (failed || closed || target == null || controlState != ControlState.ENCRYPTED) return emptyList()
        val out = Outputs()
        sendRecord(PhoneAudioFocus.MODULE_AUDIO, change.type, config.deviceId.toByteArray(Charsets.UTF_8), out)
        audioQuietly(out) { target.onCarFocusSent(change, out) }
        return out.list
    }

    /**
     * 向 HiCar 手机推送车机昼夜模式（控制通道 module 1，type 501，`{"dayNightMode":"day"|"night"}`）。
     * 控制连接尚未加密或会话已结束时返回空列表，不抛异常。
     */
    fun sendDayNightMode(night: Boolean): List<DmsdpOutput> {
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val mode = if (night) "night" else "day"
        val payload = """{"dayNightMode":"$mode"}""".toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_DAY_NIGHT_MODE, payload, out)
        return out.list
    }

    /**
     * 向 HiCar 手机发送 514 元数据能力请求（控制通道 module 1，type 514，`{"RequestAAData":<bitmask>}`，不带 RequestCaller，与比亚迪原厂抓包一致）。
     * 荣耀/华为手机侧位定义：Bit1(1)=MEDIA, Bit2(2)=CALL, Bit3(4)=NAVIGATION, Bit4(8)=CALENDAR, Bit5(16)=WEATHER, Bit6(32)=INTELLIGENT, Bit7(64)=IOT；
     * 默认 1（仅媒体原厂），可选 63（全请），0 表示关闭全部元数据请求。
     * [allowWhenUnplugged] 仅允许在 [abilityMask] == 0 时生效，用于 514 熔断拔出前通知手机停止推送。
     */
    fun sendMetaDataAbilityRequest(
        abilityMask: Int = META_ABILITY_DEFAULT_MASK,
        allowWhenUnplugged: Boolean = false,
    ): List<DmsdpOutput> {
        require(abilityMask >= 0) { "RequestAAData 掩码不能为负: $abilityMask" }
        if (allowWhenUnplugged) require(abilityMask == 0) { "514 拔出放行仅允许发送 RequestAAData=0" }
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val payload = """{"RequestAAData":$abilityMask}""".toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_META_DATA_ABILITY, payload, out, allowWhenUnplugged = allowWhenUnplugged)
        return out.list
    }

    /**
     * 向 HiCar 手机发送 528 融合桌面应用列表请求（控制通道 module 1，type 528）。
     * 二轮 SDK 查证：真正上线的 528 携带 `RequestCode`（无缓存 `-57` / 有缓存 `0`），
     * 载荷为 `{"RequestData":"all","RequestCaller":"<modelId>","RequestCode":-57}`；
     * `requestCode == null` 保留给兼容/对照测试（不写 RequestCode）。
     * 控制连接尚未加密或会话已结束时返回空列表，不抛异常；528 插头拔出时由 [sendRecord] 阻断。
     */
    fun sendAppsListRequest(
        requestCaller: String,
        requestData: String = APPS_LIST_REQUEST_ALL,
        requestCode: Int? = APPS_LIST_REQUEST_CODE_NO_CACHE,
    ): List<DmsdpOutput> {
        require(requestCaller.isNotBlank()) { "RequestCaller 不能为空" }
        require(requestData.isNotBlank()) { "RequestData 不能为空" }
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val json = if (requestCode != null) {
            """{"RequestData":${JsonPrimitive(requestData)},"RequestCaller":${JsonPrimitive(requestCaller)},"RequestCode":$requestCode}"""
        } else {
            """{"RequestData":${JsonPrimitive(requestData)},"RequestCaller":${JsonPrimitive(requestCaller)}}"""
        }
        val payload = json.toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_APPS_LIST, payload, out)
        return out.list
    }

    /**
     * 向 HiCar 手机发送 529 融合桌面应用操作指令（控制通道 module 1，type 529，
     * 启动报文：`{"RequestApp":{"Action":"start","AppPackage":"<包名>"}}`）。
     * 一期先仅提供发送函数不接 UI；控制连接尚未加密或会话已结束时返回空列表，529 插头拔出时由 [sendRecord] 阻断。
     */
    fun sendAppOperation(
        appPackage: String,
        action: String = APP_OP_ACTION_START,
    ): List<DmsdpOutput> {
        require(appPackage.isNotBlank()) { "AppPackage 不能为空" }
        require(action.isNotBlank()) { "Action 不能为空" }
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val payload = """{"RequestApp":{"Action":${JsonPrimitive(action)},"AppPackage":${JsonPrimitive(appPackage)}}}"""
            .toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_APPS_OP, payload, out)
        return out.list
    }

    /**
     * 向 HiCar 手机上报车机行驶状态（控制通道 module 1，type 506，`{"drivingMode":-1|0|1}`）：
     * -1 = 不支持，0 = 行车，1 = 停车（P 档）。
     * [allowWhenUnplugged] 仅允许在 [drivingMode] == -1 时生效，用于 506 行车中途拔出时先发 -1 解除限制。
     */
    fun sendDrivingMode(drivingMode: Int, allowWhenUnplugged: Boolean = false): List<DmsdpOutput> {
        require(drivingMode in -1..1) { "drivingMode 必须为 -1/0/1: $drivingMode" }
        if (allowWhenUnplugged) require(drivingMode == -1) { "506 拔出放行仅允许发送 drivingMode=-1" }
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val payload = """{"drivingMode":$drivingMode}""".toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_DRIVING_MODE, payload, out, allowWhenUnplugged = allowWhenUnplugged)
        return out.list
    }

    /**
     * 502 BRAND_ICON_DATA：回复车机品牌图标原始 PNG 二进制字节流（非 JSON、非 Base64）。
     * 协议层硬校验：须含 8 字节 PNG 魔数（`89 50 4E 47 0D 0A 1A 0A`）且单帧体积 ≤ 65,508 B（[DeviceRecords.MAX_SEND_DATA]）。
     * 上层实车安全规格：1:1 方形 8-bit 索引色 PNG、体积 ≤ 1,380 B（含 30 B 加密帧头 ≤ 1,410 B < 1,460 B 单 TCP MSS，避免触发手机端控制帧超限）。
     */
    fun sendBrandIconPng(pngBytes: ByteArray): List<DmsdpOutput> {
        require(pngBytes.isNotEmpty()) { "品牌图标 PNG 不能为空" }
        require(pngBytes.size <= DeviceRecords.MAX_SEND_DATA) {
            "品牌图标 PNG 超出单帧上限(${DeviceRecords.MAX_SEND_DATA}B): ${pngBytes.size}B"
        }
        require(hasPngSignature(pngBytes)) { "品牌图标必须为合法 PNG 字节流（缺少 8 字节 PNG 魔数）" }
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_BRAND_ICON_DATA, pngBytes, out)
        return out.list
    }

    /** 503 NAV_FOCUS：连接后协商导航互斥策略（1=与投屏+手机导航均互斥，2=仅与投屏导航互斥允许手机导航共存）。 */
    fun sendNavFocusPolicy(policy: Int = 2): List<DmsdpOutput> {
        require(policy == 1 || policy == 2) { "navFocusPolicy 必须为 1 或 2: $policy" }
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val payload = """{"navFocusPolicy":$policy}""".toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_NAV_FOCUS, payload, out)
        return out.list
    }

    /** 503 NAV_FOCUS：车机侧通知导航焦点状态（NATIVE / NATIVE_STOP / HICAR / HICAR_STOP）。 */
    fun sendNavFocus(navFocus: String): List<DmsdpOutput> {
        require(navFocus in VALID_NAV_FOCUS_VALUES) { "非法 navFocus: $navFocus" }
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val payload = """{"navFocus":"$navFocus"}""".toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_NAV_FOCUS, payload, out)
        return out.list
    }

    /** 504 CALL_STATE_FOCUS：车机→手机告知当前是否可承接通话。 */
    fun sendCallAvailable(available: Boolean): List<DmsdpOutput> {
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val payload = """{"isCallAvailable":$available}""".toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, PhoneStateMessages.TYPE_CALL_STATE, payload, out)
        return out.list
    }

    /**
     * 508 SERVICE_CHANNEL：车服务通道上报权限信息（车→手）。
     * 来源：docs/huawei-hicar/02-types-2-509.md（vehicle-service-access-0000001199330039）及华为开发者文档《车服务通道》。
     */
    fun sendServiceChannelInfo(
        permission: String,
        carBrand: String,
        carModel: String,
        version: String,
    ): List<DmsdpOutput> {
        require(permission.isNotBlank()) { "serviceInfo.permission 不能为空" }
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val payload = (
            """{"serviceInfo":{"permission":${JsonPrimitive(permission)},""" +
                """"carBrand":${JsonPrimitive(carBrand)},""" +
                """"carModel":${JsonPrimitive(carModel)},""" +
                """"version":${JsonPrimitive(version)}}}"""
            ).toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_SERVICE_CHANNEL, payload, out)
        return out.list
    }

    /** 508 SERVICE_CHANNEL：车机向手机侧车服务应用发送自定义字符串数据（`{"dataToApp":"..."}`）。 */
    fun sendServiceChannelDataToApp(dataToApp: String): List<DmsdpOutput> {
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val payload = """{"dataToApp":${JsonPrimitive(dataToApp)}}""".toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_SERVICE_CHANNEL, payload, out)
        return out.list
    }

    /**
     * 508 SERVICE_CHANNEL：回复手机侧车服务自定义通道请求（`responseService`）。
     * 来源：华为开发者文档《车服务通道》（已核实 result="accept" 示例结构）。
     */
    fun sendServiceChannelResponse(
        sessionId: String,
        result: String,
        responseInfo: String = "",
        channelInfo: String = "",
    ): List<DmsdpOutput> {
        require(sessionId.isNotBlank()) { "sessionId 不能为空" }
        require(result.isNotBlank()) { "result 不能为空" }
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val payload = (
            """{"responseService":{"responseInfo":${JsonPrimitive(responseInfo)},""" +
                """"channelInfo":${JsonPrimitive(channelInfo)},""" +
                """"result":${JsonPrimitive(result)},""" +
                """"sessionId":${JsonPrimitive(sessionId)}}}"""
            ).toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_SERVICE_CHANNEL, payload, out)
        return out.list
    }

    /**
     * 511 NET_SERVICE：车机向手机发起或停止共享上网协商（控制通道 module 1，type 511）。
     * 来源：华为开发者联盟《HUAWEI HiCar SDK API 参考 - 共享上网》（DATA_TYPE_NET_SERVICE=511）。
     * 载荷：`{"service":"net","subService":"internetShare","command":0,"data":{"enable":1|0}}`。
     * 注意：CarO 仅走协议协商与日志观测，严禁改动车机系统路由或热点配置。
     * [allowWhenUnplugged] 仅允许在 [enable] == false 时生效，用于拔出时通知手机停止共享上网。
     */
    fun sendNetServiceRequest(enable: Boolean, allowWhenUnplugged: Boolean = false): List<DmsdpOutput> {
        if (allowWhenUnplugged) require(!enable) { "511 拔出放行仅允许发送 enable=0" }
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val enableInt = if (enable) 1 else 0
        val payload = """{"service":"net","subService":"internetShare","command":0,"data":{"enable":$enableInt}}"""
            .toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_NET_SERVICE, payload, out, allowWhenUnplugged = allowWhenUnplugged)
        return out.list
    }

    /**
     * 509 KEYCODE：向 HiCar 手机发送物理快捷键指令（控制通道 module 1，type 509，`{"KEYCODE":"NAVIGATION"|"TEL"|"MEDIA"|"BACK"}`）。
     * 来源：docs/huawei-hicar/02-types-2-509.md（华为官方文档 physical-shortcut-key-0000001153290432）。
     * 仅在 509 插头连通时由 [sendRecord] 放行，与现有 HiSight UIBC 按键通道并行，不替代 UIBC。
     */
    fun sendShortcutKey(keyCode: String, allowWhenUnplugged: Boolean = false): List<DmsdpOutput> {
        require(keyCode in VALID_SHORTCUT_KEYCODES) { "非法 509 快捷键: $keyCode" }
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val payload = """{"KEYCODE":"$keyCode"}""".toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_KEYCODE, payload, out, allowWhenUnplugged = allowWhenUnplugged)
        return out.list
    }

    /**
     * 555 MEDIA_CONTROL：向 HiCar 手机发送媒体控制指令（控制通道 module 1，type 555，HarmonyOS 4.0+ / HiCar 14.2.0.380+）。
     * 来源：华为开发者联盟《HUAWEI HiCar SDK API 参考 - 媒体控制指令》（DATA_TYPE_MEDIA_CONTROL=555）。
     * command 枚举：play / pause / playNext / playPrevious / setLoopMode / seekTo / toggleFavorite；
     * seekTo 支持 parameter.mediaSeekToPosition(ms) 或 parameter.progressPercentage(0.0..100.0)。
     */
    fun sendMediaControl(
        command: String,
        seekPositionMs: Long? = null,
        progressPercentage: Double? = null,
    ): List<DmsdpOutput> {
        require(command in VALID_MEDIA_CONTROL_COMMANDS) { "非法 555 媒体控制命令: $command" }
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val paramJson = when {
            command == "seekTo" && seekPositionMs != null -> """{"mediaSeekToPosition":$seekPositionMs}"""
            command == "seekTo" && progressPercentage != null -> """{"progressPercentage":$progressPercentage}"""
            else -> "{}"
        }
        val payload = """{"command":"$command","parameter":$paramJson}""".toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_MEDIA_CONTROL, payload, out)
        return out.list
    }

    /**
     * 556 MEDIA_PLAYBACK_STATE：向 HiCar 手机注册/查询或取消监听媒体播放状态及支持的播控指令（控制通道 module 1，type 556）。
     * 来源：华为开发者联盟《HUAWEI HiCar SDK API 参考 - 获取媒体播放状态及支持的播控指令》（DATA_TYPE_MEDIA_PLAYBACK_STATE=556）。
     * 载荷：`{"MediaDataReq":{"action":"registerMediaControlCommandChange"|"unregisterMediaControlCommandChange"}}`。
     * [allowWhenUnplugged] 仅允许用于拔出时发送 unregisterMediaControlCommandChange。
     */
    fun sendMediaPlaybackStateQuery(
        action: String = MEDIA_PLAYBACK_STATE_ACTION_REGISTER,
        allowWhenUnplugged: Boolean = false,
    ): List<DmsdpOutput> {
        require(action == MEDIA_PLAYBACK_STATE_ACTION_REGISTER || action == MEDIA_PLAYBACK_STATE_ACTION_UNREGISTER) {
            "非法 556 动作: $action"
        }
        if (allowWhenUnplugged) {
            require(action == MEDIA_PLAYBACK_STATE_ACTION_UNREGISTER) {
                "556 拔出放行仅允许发送 $MEDIA_PLAYBACK_STATE_ACTION_UNREGISTER"
            }
        }
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val payload = """{"MediaDataReq":{"action":"$action"}}""".toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(
            PhoneStateMessages.MODULE_CONTROL,
            TYPE_MEDIA_PLAYBACK_STATE,
            payload,
            out,
            allowWhenUnplugged = allowWhenUnplugged,
        )
        return out.list
    }

    /**
     * 510 SENSOR_DATA：按华为官方契约上报车机真实传感器数据（command=1）。
     * 仅填入车机真实可读字段，严禁编造假数据；全部字段为空时返回空列表。
     */
    fun sendSensorData(
        timestampMs: Long,
        speedKmh: Int? = null,
        illuminationLx: Pair<Int, Int>? = null,
        acc: Triple<Double, Double, Double>? = null,
        gry: Triple<Double, Double, Double>? = null,
    ): List<DmsdpOutput> {
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val fields = ArrayList<String>(4)
        illuminationLx?.let { (inside, outside) -> fields += """"illumination":[$inside,$outside]""" }
        speedKmh?.let { fields += """"speed":$it""" }
        acc?.let { (x, y, z) -> fields += """"acc":[$x,$y,$z]""" }
        gry?.let { (x, y, z) -> fields += """"gry":[$x,$y,$z]""" }
        if (fields.isEmpty()) return emptyList()
        val payload = (
            """{"service":"sensorData","subService":"transmission","command":1,""" +
                """"data":{${fields.joinToString(",")}},"timestamp":$timestampMs}"""
            ).toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_SENSOR_DATA, payload, out)
        return out.list
    }

    /**
     * 535 CODEC_ABILITY：仅在插头连通且手机已声明 isSupport=true 后，上报车机视频解码阻塞状态请求动态调帧。
     * [allowWhenUnplugged] 仅允许在 [blocking] == false 时生效，用于 535 拔出前解除已上报的降帧阻塞态。
     */
    fun sendCodecBlocking(blocking: Boolean, allowWhenUnplugged: Boolean = false): List<DmsdpOutput> {
        if (allowWhenUnplugged) require(!blocking) { "535 拔出放行仅允许发送 isBlocking=false" }
        if (failed || closed || controlState != ControlState.ENCRYPTED || !codecAbilitySupported) {
            return emptyList()
        }
        if (!allowWhenUnplugged && !config.isDataTypePlugged(TYPE_CODEC_ABILITY)) {
            return emptyList()
        }
        val payload = """{"isBlocking":$blocking}""".toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_CODEC_ABILITY, payload, out, allowWhenUnplugged = allowWhenUnplugged)
        return out.list
    }

    /**
     * 向 HiCar 手机发送专用语音唤醒指令（DMSDP 控制通道 module 1 / type 2 `DATA_TYPE_HOT_WORD`，
     * 物理按键触发 `wakeType=buttonPress`、`intent=startVoiceRecognize|stopVoiceRecognize`）。
     * 鸿蒙手机端不响应通用 UIBC 231 按键包，须走本专用控制指令唤醒小艺；未加密或会话已结束时返回空列表。
     */
    fun sendVoiceWakeup(start: Boolean = true): List<DmsdpOutput> {
        if (failed || closed || controlState != ControlState.ENCRYPTED) return emptyList()
        val intent = if (start) "startVoiceRecognize" else "stopVoiceRecognize"
        val payload = (
            """{"frontEndInfo":{"wakeType":"buttonPress","intent":"$intent",""" +
                """"car":{"micNumber":1,"speakerNumber":2},""" +
                """"centralControl":{"vendorName":"CarO","version":"1.0.0"},""" +
                """"voice":{"vendorName":"CarO","version":"1.0.0","infoToVendorCloud":"HicarManager"}}}"""
            ).toByteArray(Charsets.UTF_8)
        val out = Outputs()
        sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_VOICE_HOT_WORD, payload, out)
        return out.list
    }

    // ---------------- 文件分享（需要配置 [DmsdpConfig.fileShare]）----------------

    /** 接受 [DmsdpEvent.FileOffered]：回手机 102，之后文件内容以事件交出。过期或已处理的请求忽略。 */
    fun acceptFileOffer(offerId: Long, nowMillis: Long): List<DmsdpOutput> = fileAction { requireFiles().accept(offerId, nowMillis, it) }

    /** 拒绝文件请求：回 104；[insufficientSpace] 为 true 时回 103（空间不足）。 */
    fun rejectFileOffer(offerId: Long, insufficientSpace: Boolean = false): List<DmsdpOutput> =
        fileAction { requireFiles().reject(offerId, insufficientSpace, it) }

    /** 取消文件请求：还没接受时回 104，接收中回 108。已收到的部分由调用方丢弃。 */
    fun cancelFileOffer(offerId: Long): List<DmsdpOutput> = fileAction { requireFiles().cancel(offerId, it) }

    /** [DmsdpEvent.FileOfferReceived] 之后、文件都保存好了再调用：回手机 111，并关闭文件数据连接。 */
    fun confirmFileOfferSaved(offerId: Long): List<DmsdpOutput> = fileAction { requireFiles().confirmSaved(offerId, it) }

    /** 结束会话：有进行中的文件请求就尽量通知手机取消；之后不再产生输出。连接由调用方关闭。 */
    fun close(): List<DmsdpOutput> {
        if (closed) return emptyList()
        val out = Outputs()
        if (!failed) files?.close(out)
        speaker?.let { audio -> audioQuietly(out) { audio.close(lastNowMillis, out) } }
        mic?.let { m -> audioQuietly(out) { m.close(out) } }
        closed = true
        tcpKeepAlive = null
        udpKeepAlive = null
        return out.list
    }

    // ---------------- 业务 20 ----------------

    private fun feedSession(data: ByteArray, offset: Int, length: Int, out: Outputs) {
        sessionDecoder.append(data, offset, length)
        while (true) {
            val frame = sessionDecoder.next() ?: return
            val payload = frame.payload
            if (frame.module != SessionFrames.MODULE_SESSION || payload.size != SessionFrames.NEGOTIATION_BYTES ||
                payload[0].toInt() != 0
            ) {
                throw MalformedMessageException("业务 20 首轮协商与已知格式不符（module=${frame.module}，${payload.size} 字节）")
            }
            if (controlPort != 0) {
                out.send(DmsdpChannel.SESSION, SessionFrames.negotiationReply(controlPort))
            } else {
                pendingNegotiations++
                if (!listenerRequested) {
                    listenerRequested = true
                    out.add(DmsdpAction.OpenControlListener)
                }
            }
        }
    }

    // ---------------- 控制连接 ----------------

    private fun feedControl(data: ByteArray, offset: Int, length: Int, nowMillis: Long, out: Outputs) {
        controlDecoder.append(data, offset, length)
        while (true) {
            // 加密状态可能在同一批数据的两帧之间切换，所以逐帧判断。
            val frame = controlDecoder.next() ?: return
            if (controlState == ControlState.ENCRYPTED) {
                if (!frame.encrypted) throw MalformedMessageException("加密之后又收到明文控制帧")
                onEncryptedPayload(cipher.open(frame.payload), nowMillis, out)
            } else {
                if (frame.encrypted) throw MalformedMessageException("加密协商完成前收到密文控制帧")
                onPlainPayload(frame.payload, nowMillis, out)
            }
        }
    }

    private fun onPlainPayload(payload: ByteArray, nowMillis: Long, out: Outputs) {
        if (DeviceRecords.isRecord(payload)) throw MalformedMessageException("加密协商完成前收到设备消息")
        val message = DmsdpMessage.parse(payload)
        when {
            // 手机对 OPTIONS 的应答不代表已选择加密，继续等它的选择请求。
            message.isResponse -> out.event(DmsdpEvent.UnhandledControlMessage(message))
            message.method == SET_PARAMETER -> onCryptoSelection(message, nowMillis, out)
            else -> throw MalformedMessageException("加密协商完成前收到不支持的明文请求")
        }
    }

    /**
     * 手机的加密选择：`CryptoVer: 1`、`CryptoSwitch: 222`、`CryptoAlg: aes128-ctr`，可带
     * `UdpKA`（0/1，缺省按 0）与 `UdpKAport`。先**明文**回 200，再启用加密；提前加密手机切换不过来。
     */
    private fun onCryptoSelection(message: DmsdpMessage, nowMillis: Long, out: Outputs) {
        if (message.hasDuplicateHeaders()) throw MalformedMessageException("加密选择请求有重名头部")
        if (!message.contentLengthMatches()) throw MalformedMessageException("加密选择请求的 Content-Length 与正文不符")
        if (message.header("CryptoVer") != CRYPTO_VERSION || message.header("CryptoSwitch") != CRYPTO_ABILITY ||
            message.header("CryptoAlg") != CRYPTO_ALG
        ) {
            throw MalformedMessageException("手机选择了不支持的加密方式")
        }
        val cseq = message.header(CSEQ)
        if (cseq == null || cseq.length !in 1..16 || !isAsciiDecimal(cseq)) throw MalformedMessageException("加密选择请求缺少有效 CSeq")
        val mode = when (message.header("UdpKA")) {
            null, "0" -> KeepAliveMode.TCP
            "1" -> KeepAliveMode.UDP
            else -> throw MalformedMessageException("手机选择了不支持的保活方式")
        }
        val udpPort = if (mode == KeepAliveMode.UDP) {
            parsePort(message.header("UdpKAport")) ?: throw MalformedMessageException("手机选择 UDP 保活但没给有效端口")
        } else {
            0
        }
        val response = DmsdpMessage.encode(
            STATUS_OK,
            listOf(
                CSEQ to cseq,
                "CryptoVer" to CRYPTO_VERSION,
                "CryptoSwitch" to CRYPTO_ABILITY,
                "CryptoAlg" to CRYPTO_ALG,
                "Platform" to config.platform.toString(),
            ),
        )
        out.send(DmsdpChannel.CONTROL, ControlFrames.encode(ControlFrames.FLAG_PLAIN, response))
        controlState = ControlState.ENCRYPTED
        if (mode == KeepAliveMode.UDP) {
            udpKeepAlive = UdpKeepAlive(nowMillis, config.keepAliveRetry)
            out.add(DmsdpAction.OpenKeepAliveSocket(udpPort))
        } else {
            tcpKeepAlive = TcpKeepAlive(nowMillis)
        }
        out.event(DmsdpEvent.EncryptionEnabled(mode))
    }

    private fun onEncryptedPayload(payload: ByteArray, nowMillis: Long, out: Outputs) {
        if (DeviceRecords.isRecord(payload)) {
            for (record in DeviceRecords.parseAll(payload)) onDeviceRecord(record, nowMillis, out)
            return
        }
        if (!DmsdpMessage.looksLikeText(payload)) {
            // 手机的声音数据连接没连上时（鸿蒙 3.0 / 4.x 一直连不上），经控制连接送声音：交给扬声器拼组播放。
            if (speaker?.onControlAudio(payload, nowMillis, out) == true) return
            // 其他认不出的：跳过，不断开。
            unrecognizedPayloads++
            if (unrecognizedPayloads <= UNRECOGNIZED_REPORTED || unrecognizedPayloads % UNRECOGNIZED_REPORT_EVERY == 0) {
                val head = payload.copyOf(minOf(payload.size, DmsdpEvent.UnrecognizedControlPayload.HEAD_BYTES))
                out.event(DmsdpEvent.UnrecognizedControlPayload(unrecognizedPayloads, payload.size, head))
            }
            return
        }
        val message = try {
            DmsdpMessage.parse(payload)
        } catch (e: MalformedMessageException) {
            // 看着像文字、却拆不开（头部行缺冒号、含非 ASCII 等）：跳过并记下开头，不断开连接。
            unrecognizedPayloads++
            if (unrecognizedPayloads <= UNRECOGNIZED_REPORTED || unrecognizedPayloads % UNRECOGNIZED_REPORT_EVERY == 0) {
                val head = payload.copyOf(minOf(payload.size, DmsdpEvent.UnrecognizedControlPayload.HEAD_BYTES))
                out.event(DmsdpEvent.UnrecognizedControlPayload(unrecognizedPayloads, payload.size, head))
            }
            return
        }
        val service = message.header("ServiceID")?.lowercase()?.trimEnd { it.isDigit() }
        if (service == "virmodemspeaker" || service == "virmodemmic") {
            val elapsed = callStart?.let { nowMillis - it }
            if (message.method == "SETUP" && elapsed != null && elapsed in 0L..3000L) setupSeen.add(service)
            config.traceHiCar("523 RX $service ${message.method?.takeIf { it in setOf("SETUP", "SET_PARAMETER", "OPTIONS", "TEARDOWN") } ?: "other"} t=${nowMillis}ms 504DeltaMs=$elapsed")
        }
        when {
            isKeepAliveRequest(message) -> tcpKeepAlive?.onPeerRequest()
            isTimeSyncRequest(message) -> {
                rememberPhoneTime(message, nowMillis)
                sendText(DmsdpMessage.encode(STATUS_OK, listOf(CSEQ to message.header(CSEQ)!!)), out)
                out.event(
                    DmsdpEvent.TimeSyncRequested(
                        message.header(TIME_SERVER_PORT)!!,
                        message.header(TIME_US_HIGH)!!,
                        message.header(TIME_US_LOW)!!,
                    ),
                )
            }
            speaker != null && speaker.accepts(message) -> audioQuietly(out) { speaker.onMessage(message, nowMillis, out) }
            mic != null && mic.accepts(message) -> audioQuietly(out) { mic.onMessage(message, nowMillis, out) }
            else -> out.event(DmsdpEvent.UnhandledControlMessage(message))
        }
    }

    /**
     * 时间同步请求里的 `TimeUsHigh`、`TimeUsLow` 是手机单调时钟微秒数的高、低 32 位（低位按有符号整数写）。
     * 记下来估计手机时钟（忽略单程传输时间），麦克风的 RTP 时间戳尽量落在手机的时钟上。
     */
    private fun rememberPhoneTime(message: DmsdpMessage, nowMillis: Long) {
        val high = message.header(TIME_US_HIGH)?.toLongOrNull() ?: return
        val low = message.header(TIME_US_LOW)?.toLongOrNull() ?: return
        if (high !in 0..0x7FFF_FFFFL || low !in Int.MIN_VALUE.toLong()..0xFFFF_FFFFL) return
        phoneTimeUs = (high shl 32) or (low and 0xFFFF_FFFFL)
        phoneTimeAtMillis = nowMillis
    }

    private fun phoneClockUs(nowMillis: Long): Long? = phoneTimeUs?.let { it + (nowMillis - phoneTimeAtMillis) * 1000 }

    /** 手机的保活：首行正好是 `GET_PARAMETER * DMSDP/1.0`、CSeq 为正整数、没有正文。只更新存活，不回 200。 */
    private fun isKeepAliveRequest(message: DmsdpMessage): Boolean {
        if (message.startLine != "$GET_PARAMETER * ${DmsdpMessage.VERSION}") return false
        val cseq = message.header(CSEQ) ?: return false
        return cseq.length in 1..16 && isAsciiDecimal(cseq) && cseq.any { it != '0' } && message.bodySize == 0 &&
            message.contentLengthMatches() && !message.hasDuplicateHeaders()
    }

    /** 时间同步：`SET_PARAMETER`，带 TimeServerPort、TimeUsHigh、TimeUsLow 三个头。回只含 CSeq 的 200。 */
    private fun isTimeSyncRequest(message: DmsdpMessage): Boolean {
        if (message.method != SET_PARAMETER) return false
        if (message.header(TIME_SERVER_PORT) == null || message.header(TIME_US_HIGH) == null ||
            message.header(TIME_US_LOW) == null
        ) {
            return false
        }
        val cseq = message.header(CSEQ) ?: return false
        return cseq.length in 1..16 && isAsciiDecimal(cseq) && message.contentLengthMatches() && !message.hasDuplicateHeaders()
    }

    private fun onDeviceRecord(record: DeviceRecord, nowMillis: Long, out: Outputs) {
        if (mirror != null && record.module == MODULE_MANAGEMENT && record.type == MirrorSession.WINDOW) {
            mirror.receive(record.data, out)
            return
        }
        if (record.module == PhoneStateMessages.MODULE_CONTROL &&
            record.type != MirrorSession.WINDOW &&
            record.type != TYPE_CALL_META_DATA &&
            record.type != TYPE_MEDIA_METADATA &&
            record.type !in RESERVED_UNSPECIFIED_TYPES
        ) {
            config.traceHiCar("RX module=1 type=${record.type} bytes=${record.data.size} payload=${record.data.decodeToString()}")
        }
        val deviceData = record.type == DeviceMessageHandler.TYPE_DEVICE_DATA
        when {
            deviceData && record.module == DeviceMessageHandler.MODULE_DEVICE -> devices.handle(
                record.data,
                reply = { sendRecord(DeviceMessageHandler.MODULE_DEVICE, DeviceMessageHandler.TYPE_DEVICE_DATA, it, out) },
                emit = { event ->
                    // 扬声器要按手机定声明（PCM 还是 AAC），所以先记下是哪台手机；正常在服务请求 104 之前到。
                    if (event is DmsdpEvent.PeerDeviceInfo) {
                        val name = (event.device["deviceName"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        speaker?.onPeerDevice(event.deviceId, name, config.phoneVersion)
                    }
                    out.event(event)
                },
            )
            deviceData && record.module == DeviceMessageHandler.MODULE_DISPLAY -> {
                val port = DeviceMessageHandler.parseDisplayPort(record.data)
                if (port != null) {
                    out.event(DmsdpEvent.DisplayPortAnnounced(port))
                } else {
                    val command = Ea.decodeComplete(record.data, 0, "显示命令")
                    out.event(
                        DmsdpEvent.UnsupportedDeviceCommand(
                            record.module,
                            command.value,
                            record.data.copyOfRange(command.next, record.data.size),
                        ),
                    )
                }
            }
            // 通话 / 语音助手状态（504/505）：正常走 module 1，module 4 上同样的 type 也认；与扬声器开关解耦，蓝牙直连车机出声时也照常派发。
            PhoneStateMessages.accepts(record.module, record.type) ->
                audioQuietly(out) {
                    if (record.type == 504) observeCall(record.data, nowMillis)
                    if (speaker != null) {
                        speaker.onPhoneState(record.module, record.type, record.data, out)
                    } else {
                        emitPhoneStateDirect(record.module, record.type, record.data)
                    }
                }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_BRAND_ICON_DATA -> {
                val raw = sanitizePreview(record.data)
                val format = parseBrandIconRequestFormat(record.data)
                out.event(DmsdpEvent.BrandIconRequested(format, raw))
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_META_DATA_ABILITY -> {
                if (config.isDataTypePlugged(TYPE_META_DATA_ABILITY)) {
                    out.event(parseMetaDataAbility(record.data))
                } else {
                    val raw = record.data.decodeToString()
                    config.traceHiCar("514 RX(插头断开) bytes=${record.data.size} payload=$raw")
                    out.event(DmsdpEvent.MetaDataAbilityReceived(emptyMap(), raw))
                }
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_USER_ACTIVE_DISCONNECT -> {
                if (config.isDataTypePlugged(TYPE_USER_ACTIVE_DISCONNECT)) {
                    sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_USER_ACTIVE_DISCONNECT, USER_ACTIVE_DISCONNECT_RESP, out)
                }
                out.event(
                    DmsdpEvent.UserActiveDisconnect(
                        String(record.data, Charsets.UTF_8).replace(Regex("""[\r\n\t]+"""), " ").take(200),
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_VOICE_PROMPT -> {
                val preview = sanitizePreview(record.data)
                val isQuery = isVoicePromptSupportQuery(record.data)
                if (isQuery && config.isDataTypePlugged(TYPE_VOICE_PROMPT)) {
                    sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_VOICE_PROMPT, VOICE_PROMPT_UNSUPPORTED_RESP, out)
                    out.event(
                        DmsdpEvent.ControlDataHandled(
                            TYPE_VOICE_PROMPT,
                            "VOICE_PROMPT",
                            "已回复本地提示音不支持(-1)，由手机音频通道播报",
                            preview,
                            VOICE_PROMPT_UNSUPPORTED_RESP.decodeToString(),
                        ),
                    )
                } else if (isQuery) {
                    out.event(
                        DmsdpEvent.ControlDataHandled(
                            TYPE_VOICE_PROMPT,
                            "VOICE_PROMPT",
                            "插头已拔出(阻断回复-1)",
                            preview,
                        ),
                    )
                } else {
                    out.event(DmsdpEvent.ControlDataHandled(TYPE_VOICE_PROMPT, "VOICE_PROMPT", "已接收语音提示音通知", preview))
                }
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_SENSOR_DATA -> {
                val preview = sanitizePreview(record.data)
                out.event(
                    DmsdpEvent.ControlDataHandled(
                        TYPE_SENSOR_DATA,
                        "SENSOR_DATA",
                        "收到传感器请求，车机未提供车速/光照/IMU接口，暂不上报",
                        preview,
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_APPS_LIST -> {
                out.event(parseAppsListMessage(record.data))
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_APPS_OP -> {
                out.event(parseAppOperationResult(record.data))
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_SCREEN_CAST_AUTHORIZED -> {
                val event = parseScreenCastBackground(record.data)
                // 对照比亚迪 PhoneCar-SongPlus SDK（HiCarService$HiCarListener.onDataReceive 0x003b-0x003f 与
                // HicarDesktopSdk$1.onDataReceive 0x00d7-0x0144，全量 5 个 dex 与 lib/*.so 中 ProjectActionResp=0 次）：
                // 原厂收到 532 仅解析并回调 onAuthed(flag)，不向手机发送 532 回包。
                config.traceHiCar(
                    "532 RX form=${event.form ?: "unknown"} stringified=${event.stringified} " +
                        "background=${event.background} authorized=${event.authorized} respCode=${event.respCode ?: "-"} " +
                        "payload=${event.rawPreview} -> 按原厂SDK不回532应答",
                )
                out.event(event)
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_MESSAGE_META_DATA -> {
                val parsed = parseMessageMetaData(record.data)
                val plugged = config.isDataTypePlugged(TYPE_MESSAGE_META_DATA)
                val needsFusionConfirm = config.fusionManagement &&
                    parsed.msgType == 2 &&
                    parsed.status != 1 &&
                    (parsed.button1 != null || parsed.button2 != null || parsed.button3 != null)
                val autoReplied = plugged && !needsFusionConfirm
                if (autoReplied) {
                    val reply = buildMessageDataResp(parsed.id, parsed.msgType)
                    sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_MESSAGE_META_DATA, reply, out)
                }
                out.event(
                    DmsdpEvent.MessageMetaDataReceived(
                        msgType = parsed.msgType,
                        status = parsed.status,
                        id = parsed.id,
                        title = parsed.title,
                        rawPreview = parsed.rawPreview,
                        appName = parsed.appName,
                        mainText = parsed.mainText,
                        subText = parsed.subText,
                        optText = parsed.optText,
                        appPackage = parsed.appPackage,
                        button1 = parsed.button1,
                        button2 = parsed.button2,
                        button3 = parsed.button3,
                        autoReplied = autoReplied,
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_FOREGROUND_APP -> {
                val parsed = parseForegroundApp(record.data)
                val plugged = config.isDataTypePlugged(TYPE_FOREGROUND_APP)
                // 对照比亚迪 PhoneCar-SongPlus SDK HiCarService.response533(boolean)：
                // RespCode 必须为字符串 "100000"（成功）或 "-100000"（失败），非整数。
                val valid = parsed.status != null || parsed.appType != null || parsed.appName != null
                val replyBytes = if (plugged) {
                    if (valid) FOREGROUND_APP_RESP_OK else FOREGROUND_APP_RESP_FAIL
                } else null
                if (replyBytes != null) {
                    sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_FOREGROUND_APP, replyBytes, out)
                }
                val replyText = replyBytes?.decodeToString()
                config.traceHiCar(
                    "533 RX payload=${parsed.rawPreview} -> status=${parsed.status} appType=${parsed.appType} appName=${parsed.appName} " +
                        "-> TX=${replyText ?: "BLOCKED(插头断开)"}",
                )
                out.event(
                    DmsdpEvent.ForegroundAppUpdated(
                        status = parsed.status,
                        appType = parsed.appType,
                        appName = parsed.appName,
                        rawPreview = parsed.rawPreview,
                        replyPayload = replyText,
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_NAV_RELAY_542 -> {
                val parsed = parseNavRelay542(record.data)
                val plugged = config.isDataTypePlugged(TYPE_NAV_RELAY_542)
                // 对照比亚迪 PhoneCar-SongPlus SDK HiCarService.responseMapHandoff (0x1699e0)：
                // 回复 module=1 type=542 {"errorCode":"100000"}（字符串 "100000"）。
                val replyBytes = if (plugged) NAV_RELAY_RESP_OK else null
                if (replyBytes != null) {
                    sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_NAV_RELAY_542, replyBytes, out)
                }
                val replyText = replyBytes?.decodeToString()
                config.traceHiCar(
                    "542 RX payload=${parsed.rawPreview} -> address=${parsed.address ?: "-"} lat=${parsed.latitude} lng=${parsed.longitude} " +
                        "-> TX=${replyText ?: "BLOCKED(插头断开)"}",
                )
                out.event(
                    DmsdpEvent.NavRelayReceived(
                        address = parsed.address,
                        latitude = parsed.latitude,
                        longitude = parsed.longitude,
                        rawPreview = parsed.rawPreview,
                        replyPayload = replyText,
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_RESET_SDK_DATA_545 -> {
                val plugged = config.isDataTypePlugged(TYPE_RESET_SDK_DATA_545)
                val rawFull = record.data.decodeToString()
                // 对照华为 SDK DmsdpAdapter.dataReceive (0x47ec96-0x47ecd0)：545 触发 handleResetSdkData()，无回包。
                val disposition = if (plugged) {
                    "收到545重置SDK数据，通知清理528列表与图标缓存并刷新（原厂无回包）"
                } else {
                    "插头已拔出(阻断545缓存清理)"
                }
                config.traceHiCar("545 RX payload=$rawFull -> $disposition")
                out.event(
                    DmsdpEvent.ControlDataHandled(
                        TYPE_RESET_SDK_DATA_545,
                        "RESET_SDK_DATA",
                        disposition,
                        rawFull,
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_CODEC_ABILITY -> {
                val event = parseCodecAbility(record.data)
                // 缓存手机宣告的动态调帧能力，重插 535 时可立即生效；实际发送仍受 isDataTypePlugged(535) 门控。
                if (event.isSupport != null) {
                    codecAbilitySupported = event.isSupport
                }
                out.event(event)
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_VEHICLE_CONTROL -> {
                val plugged = config.isDataTypePlugged(TYPE_VEHICLE_CONTROL)
                val request = try {
                    JsonCodec.parseObject(record.data.decodeToString(), "500车控")
                } catch (_: MalformedMessageException) { null }
                val response = when {
                    !plugged || request == null -> null
                    "VehicleControl" in request -> """{"VehicleControlResp":{"respCode":"fail"}}""".encodeToByteArray()
                    "VehicleControlCapability" in request -> VEHICLE_CONTROL_UNSUPPORTED_RESP
                    else -> null
                }
                if (response != null) sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_VEHICLE_CONTROL, response, out)
                out.event(
                    DmsdpEvent.ControlDataHandled(
                        TYPE_VEHICLE_CONTROL,
                        "VEHICLE_CONTROL",
                        if (response != null) "已回复不支持车控" else "已拔出或请求无法识别，未回复",
                        sanitizePreview(record.data),
                        response?.decodeToString(),
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_CALL_META_DATA -> {
                config.traceHiCar("516 RX t=${nowMillis}ms [已脱敏]")
                val plugged = config.isDataTypePlugged(TYPE_CALL_META_DATA)
                if (plugged) sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_CALL_META_DATA, CALL_DATA_RESP_OK, out)
                out.event(
                    DmsdpEvent.ControlDataHandled(
                        TYPE_CALL_META_DATA,
                        "CALL_META_DATA",
                        if (plugged) "已收并回100000" else "插头已拔出(阻断回复100000)",
                        "516 [已脱敏]",
                        if (plugged) CALL_DATA_RESP_OK.decodeToString() else null,
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_SCENE_META_DATA -> {
                val plugged = config.isDataTypePlugged(TYPE_SCENE_META_DATA)
                val reply = buildSceneDataResp(record.data)
                if (plugged) sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_SCENE_META_DATA, reply, out)
                out.event(
                    DmsdpEvent.ControlDataHandled(
                        TYPE_SCENE_META_DATA,
                        "SCENE_META_DATA",
                        if (plugged) "已收并回100000" else "插头已拔出(阻断回复100000)",
                        sanitizePreview(record.data),
                        if (plugged) reply.decodeToString() else null,
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_SERVICE_CHANNEL -> {
                val plugged = config.isDataTypePlugged(TYPE_SERVICE_CHANNEL)
                val preview = sanitizePreview(record.data)
                val parsed = describeServiceChannel508(record.data)
                val disposition = if (plugged) {
                    "已记录508报文($parsed)，缺车企后台鉴权且官方未明示拒绝码，不伪造回包"
                } else {
                    "插头已拔出(阻断508处理，$parsed)"
                }
                out.event(DmsdpEvent.ControlDataHandled(TYPE_SERVICE_CHANNEL, "SERVICE_CHANNEL", disposition, preview))
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_NET_SERVICE -> {
                val plugged = config.isDataTypePlugged(TYPE_NET_SERVICE)
                val preview = sanitizePreview(record.data)
                val parsed = parseNetService511(record.data)
                val reply = if (plugged && parsed.command == 1) NET_SERVICE_STOP_ACK_OK else null
                if (reply != null) {
                    sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_NET_SERVICE, reply, out)
                }
                val disposition = when {
                    !plugged -> "插头已拔出(阻断511协商，${parsed.summary})"
                    reply != null -> "收到手机停止共享上网(${parsed.summary})，已回errorCode=100000（未改车机路由/热点）"
                    else -> "收到511协商回包(${parsed.summary}，不改车机路由/热点配置)"
                }
                out.event(
                    DmsdpEvent.ControlDataHandled(
                        TYPE_NET_SERVICE,
                        "NET_SERVICE",
                        disposition,
                        preview,
                        reply?.decodeToString(),
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_OPERATE_SCREEN -> {
                val plugged = config.isDataTypePlugged(TYPE_OPERATE_SCREEN)
                val preview = sanitizePreview(record.data)
                val request = try {
                    JsonCodec.parseObject(record.data.decodeToString(), "521息屏亮屏")
                } catch (_: MalformedMessageException) { null }
                val hasQuery = request != null && "queryScreenState" in request
                val oper = (request?.get("deviceScreenOper") as? JsonPrimitive)?.intOrNull
                val response = when {
                    !plugged -> null
                    hasQuery -> OPERATE_SCREEN_UNSUPPORTED_RESP
                    oper != null -> OPERATE_SCREEN_FAIL_RESP
                    else -> null
                }
                if (response != null) {
                    sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_OPERATE_SCREEN, response, out)
                }
                val disposition = when {
                    !plugged -> "插头已拔出(阻断521回复)"
                    hasQuery -> "收到521能力查询，车机无系统电源息屏权限，已按官方回 isSupportAbility=-1"
                    oper != null -> "收到521屏幕控制指令(deviceScreenOper=$oper)，无系统电源权限，已回 response=100004"
                    else -> "收到521未知结构报文，未编造回复"
                }
                out.event(
                    DmsdpEvent.ControlDataHandled(
                        TYPE_OPERATE_SCREEN,
                        "OPERATE_SCREEN",
                        disposition,
                        preview,
                        response?.decodeToString(),
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_TAKE_PICTURE -> {
                val plugged = config.isDataTypePlugged(TYPE_TAKE_PICTURE)
                val preview = sanitizePreview(record.data)
                val request = try {
                    JsonCodec.parseObject(record.data.decodeToString(), "522摄像头拍照")
                } catch (_: MalformedMessageException) { null }
                val cmd = (request?.get("command") as? JsonPrimitive)?.intOrNull
                val cameraPos = ((request?.get("data") as? JsonObject)?.get("camera") as? JsonObject)
                    ?.get("position")?.let { (it as? JsonPrimitive)?.intOrNull }
                val response = when {
                    !plugged -> null
                    cmd == 0 -> TAKE_PICTURE_CAPABILITY_UNSUPPORTED_RESP
                    cmd == 1 -> TAKE_PICTURE_CMD_UNSUPPORTED_RESP
                    else -> null
                }
                if (response != null) {
                    sendRecord(PhoneStateMessages.MODULE_CONTROL, TYPE_TAKE_PICTURE, response, out)
                }
                val disposition = when {
                    !plugged -> "插头已拔出(阻断522回复)"
                    cmd == 0 -> "收到522拍照能力查询，全景摄像头功能已按用户要求移除，已回 errorCode=100004"
                    cmd == 1 -> "收到522拍照指令(position=${cameraPos ?: "-"})，摄像头功能已移除，已回 errorCode=100004"
                    else -> "收到522未知结构报文，未编造回复"
                }
                out.event(
                    DmsdpEvent.ControlDataHandled(
                        TYPE_TAKE_PICTURE,
                        "TAKE_PICTURE",
                        disposition,
                        preview,
                        response?.decodeToString(),
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_VIRTUAL_MODEM -> {
                val plugged = config.isDataTypePlugged(TYPE_VIRTUAL_MODEM)
                val rawFull = record.data.decodeToString()
                val request = try {
                    JsonCodec.parseObject(rawFull, "523虚拟调制解调器")
                } catch (_: MalformedMessageException) { null }
                val service = (request?.get("service") as? JsonPrimitive)?.contentOrNull
                val subService = (request?.get("subService") as? JsonPrimitive)?.contentOrNull
                val isCapability = service == "virtualModem" && subService == "capability"
                val response = when {
                    !isCapability -> null
                    !plugged -> VIRTUAL_MODEM_STOCK_RESP
                    config.modemProbe == ModemProbe.VIRTUAL -> VIRTUAL_MODEM_SUPPORTED_RESP
                    config.modemProbe == ModemProbe.SHOW_UI -> VIRTUAL_MODEM_FALLBACK_BT_SHOW_UI_RESP
                    else -> VIRTUAL_MODEM_STOCK_RESP
                }
                if (response != null) {
                    sendRecord(
                        PhoneStateMessages.MODULE_CONTROL,
                        TYPE_VIRTUAL_MODEM,
                        response,
                        out,
                        allowWhenUnplugged = !plugged,
                    )
                }
                val responseText = response?.decodeToString()
                val disposition = when {
                    !isCapability -> "收到523非capability报文，未编造回复"
                    !plugged -> "523 拔出，回退原厂"
                    else -> "523 ${config.modemProbe.label}"
                }
                config.traceHiCar("523 RX t=${nowMillis}ms payload=$rawFull -> TX payload=${responseText ?: "无"} ($disposition)")
                out.event(
                    DmsdpEvent.ControlDataHandled(
                        TYPE_VIRTUAL_MODEM,
                        "VIRTUAL_MODEM",
                        disposition,
                        rawFull,
                        responseText,
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_KEYCODE -> {
                out.event(
                    DmsdpEvent.ControlDataHandled(
                        TYPE_KEYCODE,
                        "KEYCODE",
                        "收到手机509回包",
                        sanitizePreview(record.data),
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_MEDIA_CONTROL -> {
                out.event(
                    DmsdpEvent.ControlDataHandled(
                        TYPE_MEDIA_CONTROL,
                        "MEDIA_CONTROL",
                        "收到手机555回包",
                        sanitizePreview(record.data),
                    ),
                )
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_MEDIA_PLAYBACK_STATE -> {
                out.event(parseMediaPlaybackState(record.data))
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type in RESERVED_UNSPECIFIED_TYPES -> {
                if (config.isDataTypePlugged(record.type)) {
                    reservedProbeInterruptedLogged.remove(record.type)
                    val head200 = previewFirst200Bytes(record.data)
                    config.traceHiCar(
                        "RX 预留探针 module=${record.module} type=${record.type} len=${record.data.size} head200=$head200",
                    )
                    out.event(
                        DmsdpEvent.ControlDataHandled(
                            record.type,
                            "RESERVED_${record.type}",
                            "华为官方预留、无定义（仅探针记录，不回编造ACK，len=${record.data.size}B）",
                            head200,
                        ),
                    )
                } else if (reservedProbeInterruptedLogged.add(record.type)) {
                    config.traceHiCar(
                        "RX 预留探针已中断 module=${record.module} type=${record.type}（插头已拔出，停止日志探针）",
                    )
                    out.event(
                        DmsdpEvent.ControlDataHandled(
                            record.type,
                            "RESERVED_${record.type}",
                            "已中断（插头已拔出，停止日志探针）",
                            "",
                        ),
                    )
                }
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type == TYPE_QUERY_REMAINING_561 -> {
                if (config.isDataTypePlugged(TYPE_QUERY_REMAINING_561)) {
                    reservedProbeInterruptedLogged.remove(TYPE_QUERY_REMAINING_561)
                    val rawFull = record.data.decodeToString()
                    val keys = try {
                        JsonCodec.parseObject(rawFull, "561探针").keys.joinToString(",")
                    } catch (_: MalformedMessageException) {
                        "non-json"
                    }
                    config.traceHiCar(
                        "561 RX 探针 module=${record.module} type=561 len=${record.data.size} keys=[$keys] payload=$rawFull -> 官方未公开定义/SDK未查到，仅探针记录不编造回包",
                    )
                    out.event(
                        DmsdpEvent.ControlDataHandled(
                            TYPE_QUERY_REMAINING_561,
                            "QUERY_REMAINING_561",
                            "官方未公开定义/SDK未查到，仅探针记录不编造回包(len=${record.data.size}B,keys=$keys)",
                            rawFull,
                        ),
                    )
                } else if (reservedProbeInterruptedLogged.add(TYPE_QUERY_REMAINING_561)) {
                    config.traceHiCar(
                        "561 RX 探针已中断 module=${record.module} type=561（插头已拔出，停止日志探针）",
                    )
                    out.event(
                        DmsdpEvent.ControlDataHandled(
                            TYPE_QUERY_REMAINING_561,
                            "QUERY_REMAINING_561",
                            "已中断（插头已拔出，停止日志探针）",
                            "",
                        ),
                    )
                }
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type in OBSERVED_NOTIFY_TYPES -> {
                val label = OBSERVED_NOTIFY_TYPES.getValue(record.type)
                out.event(DmsdpEvent.ControlDataHandled(record.type, label, "已接收通知", record.data.decodeToString()))
            }
            record.module == PhoneStateMessages.MODULE_CONTROL && record.type in UNSUPPORTED_OR_DEFERRED_TYPES -> {
                val (label, note) = UNSUPPORTED_OR_DEFERRED_TYPES.getValue(record.type)
                out.event(DmsdpEvent.ControlDataHandled(record.type, label, note, sanitizePreview(record.data)))
            }
            (record.module == PhoneStateMessages.MODULE_CONTROL || record.module == PhoneAudioFocus.MODULE_AUDIO) &&
                record.type == TYPE_MEDIA_METADATA -> {
                val parsed = parseMediaMetadata(record.data)
                if (parsed != null) {
                    if (!parsed.silentElapsedOnly) {
                        config.traceHiCar("RX module=${record.module} type=${record.type} bytes=${record.data.size} payload=${record.data.decodeToString()}")
                    }
                    if (config.isDataTypePlugged(TYPE_MEDIA_METADATA)) {
                        sendRecord(
                            PhoneStateMessages.MODULE_CONTROL,
                            TYPE_MEDIA_METADATA,
                            MEDIA_DATA_RESP_OK,
                            out,
                            silentTrace = parsed.silentElapsedOnly,
                        )
                    }
                    parsed.event?.let { out.event(it) }
                } else {
                    config.traceHiCar("RX module=${record.module} type=${record.type} bytes=${record.data.size} payload=${record.data.decodeToString()}")
                    out.event(DmsdpEvent.UnhandledDeviceData(record.module, record.type, record.data))
                }
            }
            speaker != null && record.module == PhoneAudioFocus.MODULE_AUDIO ->
                audioQuietly(out) { speaker.onFocusRecord(record.type, record.data, nowMillis, out) }
            record.module == MODULE_MANAGEMENT && record.type == TYPE_MANAGEMENT && fusionManagement != null -> {
                fusionManagement.onManagement(
                    record.data,
                    sendManagement = { sendRecord(MODULE_MANAGEMENT, TYPE_MANAGEMENT, it, out) },
                    out = out,
                )
            }
            record.module == MODULE_MANAGEMENT && record.type == TYPE_MANAGEMENT && files != null -> {
                val handled = files.onManagement(
                    record.data,
                    sendManagement = { sendRecord(MODULE_MANAGEMENT, TYPE_MANAGEMENT, it, out) },
                    out = out,
                )
                if (!handled) out.event(DmsdpEvent.UnhandledDeviceData(record.module, record.type, record.data))
            }
            else -> out.event(DmsdpEvent.UnhandledDeviceData(record.module, record.type, record.data))
        }
    }

    // ---------------- 发送 ----------------

    private fun optionsHeaders(): List<Pair<String, String>> = listOf(
        "CryptoVer" to CRYPTO_VERSION,
        "CryptoAbility" to CRYPTO_ABILITY,
        "CryptoAlg" to CRYPTO_ALG,
        "UdpKA" to if (config.advertiseUdpKeepAlive) "1" else "0",
        "KaRetry" to config.keepAliveRetry.toString(),
        "LowDelay" to "1",
    )

    /** 本机发起的请求共用一个 CSeq 计数器：OPTIONS 是 1，之后的保活 GET 从 2 起。CSeq 放在最后一个头部。 */
    private fun sendRequest(method: String, headers: List<Pair<String, String>>, out: Outputs) {
        val text = DmsdpMessage.encode("$method * ${DmsdpMessage.VERSION}", headers + (CSEQ to nextCSeq.toString()))
        sendText(text, out)
        nextCSeq++
    }

    private fun sendText(text: ByteArray, out: Outputs) {
        val frame = if (controlState == ControlState.ENCRYPTED) {
            sealControlFrame(text)
        } else {
            ControlFrames.encode(ControlFrames.FLAG_PLAIN, text)
        }
        out.send(DmsdpChannel.CONTROL, frame)
    }

    /** 扬声器的消息只在加密的控制连接上发；控制连接已经不在加密状态（例如被手机关了）时丢掉。 */
    private fun sendSpeakerText(text: ByteArray, out: Outputs) {
        if (controlState == ControlState.ENCRYPTED) sendText(text, out)
    }

    private fun sendRecord(
        module: Long,
        type: Int,
        data: ByteArray,
        out: Outputs,
        allowWhenUnplugged: Boolean = false,
        silentTrace: Boolean = false,
    ) {
        if (module == PhoneStateMessages.MODULE_CONTROL && !allowWhenUnplugged && !config.isDataTypePlugged(type)) {
            config.traceHiCar("BLOCKED module=1 type=$type bytes=${data.size}")
            return
        }
        val record = DeviceRecords.encode(module, type, data)
        out.send(DmsdpChannel.CONTROL, sealControlFrame(record))
        if (module == PhoneStateMessages.MODULE_CONTROL && !silentTrace) {
            val payload = when (type) {
                TYPE_BRAND_ICON_DATA -> "PNG"
                else -> data.decodeToString()
            }
            val tag = if (allowWhenUnplugged) "TX(拔出释放)" else "TX"
            config.traceHiCar("$tag module=1 type=$type bytes=${data.size} payload=$payload")
        }
    }

    private fun parseBrandIconRequestFormat(data: ByteArray): String? {
        return try {
            val root = JsonCodec.parseObject(String(data, Charsets.UTF_8), "502品牌图标请求")
            (root["brandIconData"] as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content
        } catch (_: MalformedMessageException) {
            null
        }
    }

    private fun parseMetaDataAbility(data: ByteArray): DmsdpEvent.MetaDataAbilityReceived {
        val raw = data.decodeToString()
        config.traceHiCar("514 RX payload=$raw")
        val abilities = try {
            val root = JsonCodec.parseObject(String(data, Charsets.UTF_8), "514元数据能力")
            val nested = (root["ResponseAAData"] as? JsonObject) ?: (root["responseAAData"] as? JsonObject) ?: root
            buildMap {
                for ((k, v) in nested) {
                    val b = (v as? JsonPrimitive)?.booleanOrNull ?: continue
                    put(k, b)
                }
            }
        } catch (_: MalformedMessageException) {
            emptyMap()
        }
        return DmsdpEvent.MetaDataAbilityReceived(abilities, raw)
    }

    private fun parseAppsListMessage(data: ByteArray): DmsdpEvent.AppsListReceived {
        val raw = sanitizePreview(data)
        val receiptAction = try {
            val root = JsonCodec.parseObject(data.decodeToString(), "528列表消息")
            when (val field = root["ReceiptAction"]) {
                null -> null
                is JsonPrimitive -> field.content
                else -> field.toString()
            }
        } catch (_: MalformedMessageException) {
            null
        }
        return DmsdpEvent.AppsListReceived(data.copyOf(), raw, receiptAction)
    }

    private fun parseAppOperationResult(data: ByteArray): DmsdpEvent.AppOperationResult {
        val raw = sanitizePreview(data)
        return try {
            val root = JsonCodec.parseObject(String(data, Charsets.UTF_8), "529融合应用操作回包")
            val nested = (root["RequestAppResp"] as? JsonObject)
                ?: (root["requestAppResp"] as? JsonObject)
                ?: (root["ResponseApp"] as? JsonObject)
                ?: root
            val respCode = (nested["RespCode"] as? JsonPrimitive)?.intOrNull
                ?: (nested["respCode"] as? JsonPrimitive)?.intOrNull
                ?: (root["RespCode"] as? JsonPrimitive)?.intOrNull
                ?: (root["respCode"] as? JsonPrimitive)?.intOrNull
            val appPackage = ((nested["AppPackage"] as? JsonPrimitive) ?: (nested["appPackage"] as? JsonPrimitive))
                ?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val description = ((nested["Description"] as? JsonPrimitive) ?: (nested["description"] as? JsonPrimitive))
                ?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            DmsdpEvent.AppOperationResult(respCode, appPackage, description, raw)
        } catch (_: MalformedMessageException) {
            DmsdpEvent.AppOperationResult(null, null, null, raw)
        }
    }

    /**
     * 解析 532 双形态（对照比亚迪 PhoneCar-SongPlus SDK `HicarDesktopSdk$1.onDataReceive` 0x00d7-0x0144 与
     * `DesktopSdkManager.onAuthed(boolean)` 0x1658e4-0x165936）：
     * 1) `AuthorizedData`（嵌套对象或字符串化 JSON）：
     *    - `Authorized == true` -> `onAuthed(true)` -> `finishActivity()`（已授权/回融合页，即 `background = true`）
     *    - `Authorized == false` -> `onAuthed(false)` -> `toHiCarActivityAuth()`（未授权/拉投屏页，即 `background = false`）
     * 2) `ProjectAction`（嵌套对象或字符串化 JSON，含 `Background` 与可选 `RespCode`）：
     *    - `Background == true` -> `onAuthed(true)` -> `finishActivity()`（切后台回融合页，`background = true`）
     *    - `Background == false` -> `onAuthed(false)` -> `toHiCarActivityAuth()`（拉前台投屏页，`background = false`）
     */
    private fun parseScreenCastBackground(data: ByteArray): DmsdpEvent.ScreenCastBackgroundChanged {
        val raw = sanitizePreview(data)
        return try {
            val root = JsonCodec.parseObject(String(data, Charsets.UTF_8), "532融合前后台切换")
            val authorizedEntry = extractJsonObjectField(root, "AuthorizedData", "authorizedData")
            if (authorizedEntry != null) {
                val (authObj, stringified) = authorizedEntry
                val authorized = parseLooseBoolean(authObj["Authorized"] ?: authObj["authorized"])
                return DmsdpEvent.ScreenCastBackgroundChanged(
                    background = authorized,
                    rawPreview = raw,
                    form = "AuthorizedData",
                    authorized = authorized,
                    stringified = stringified,
                )
            }
            val actionEntry = extractJsonObjectField(root, "ProjectAction", "projectAction")
            if (actionEntry != null) {
                val (actObj, stringified) = actionEntry
                val background = parseLooseBoolean(actObj["Background"] ?: actObj["background"])
                val respCode = ((actObj["RespCode"] ?: actObj["respCode"] ?: root["RespCode"] ?: root["respCode"]) as? JsonPrimitive)
                    ?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                return DmsdpEvent.ScreenCastBackgroundChanged(
                    background = background,
                    rawPreview = raw,
                    form = "ProjectAction",
                    respCode = respCode,
                    stringified = stringified,
                )
            }
            val flatAuthorized = parseLooseBoolean(root["Authorized"] ?: root["authorized"])
            val flatBackground = parseLooseBoolean(root["Background"] ?: root["background"])
            val respCode = ((root["RespCode"] ?: root["respCode"]) as? JsonPrimitive)
                ?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            when {
                flatAuthorized != null -> DmsdpEvent.ScreenCastBackgroundChanged(
                    background = flatAuthorized,
                    rawPreview = raw,
                    form = "AuthorizedData",
                    authorized = flatAuthorized,
                )
                flatBackground != null -> DmsdpEvent.ScreenCastBackgroundChanged(
                    background = flatBackground,
                    rawPreview = raw,
                    form = "ProjectAction",
                    respCode = respCode,
                )
                else -> DmsdpEvent.ScreenCastBackgroundChanged(null, raw, respCode = respCode)
            }
        } catch (_: MalformedMessageException) {
            DmsdpEvent.ScreenCastBackgroundChanged(null, raw)
        }
    }

    /** 兼容嵌套 JsonObject 与字符串化 JSON（对应 fastjson `JSONObject.parseObject(root.getString(key))`）。 */
    private fun extractJsonObjectField(root: JsonObject, vararg keys: String): Pair<JsonObject, Boolean>? {
        for (key in keys) {
            val elem = root[key] ?: continue
            when (elem) {
                is JsonObject -> return elem to false
                is JsonPrimitive -> {
                    if (!elem.isString) continue
                    val inner = elem.content.trim()
                    if (!inner.startsWith("{")) continue
                    val parsed = try {
                        JsonCodec.parseObject(inner, "532内嵌JSON")
                    } catch (_: MalformedMessageException) {
                        null
                    }
                    if (parsed != null) return parsed to true
                }
                else -> continue
            }
        }
        return null
    }

    private fun parseLooseBoolean(elem: JsonElement?): Boolean? {
        val prim = elem as? JsonPrimitive ?: return null
        prim.booleanOrNull?.let { return it }
        if (prim.isString) {
            return when (prim.content.trim().lowercase()) {
                "true" -> true
                "false" -> false
                else -> null
            }
        }
        return null
    }

    private fun parseMessageMetaData(data: ByteArray): DmsdpEvent.MessageMetaDataReceived {
        val raw = sanitizePreview(data)
        return try {
            val root = JsonCodec.parseObject(String(data, Charsets.UTF_8), "531消息元数据")
            val nested = (root["MessageData"] as? JsonObject) ?: (root["messageData"] as? JsonObject) ?: root
            val msgType = (nested["Type"] as? JsonPrimitive)?.intOrNull ?: (nested["type"] as? JsonPrimitive)?.intOrNull
            val status = (nested["Status"] as? JsonPrimitive)?.intOrNull ?: (nested["status"] as? JsonPrimitive)?.intOrNull
            val id = (nested["Id"] as? JsonPrimitive)?.intOrNull ?: (nested["id"] as? JsonPrimitive)?.intOrNull
            val title = optStringField(nested, "Title", "title")
            val appName = optStringField(nested, "AppName", "appName")
            val mainText = optStringField(nested, "MainText", "mainText")
            val subText = optStringField(nested, "SubText", "subText")
            val optText = optStringField(nested, "OptText", "optText")
            val appPackage = optStringField(nested, "AppPackage", "appPackage", "AppPackageName")
            val button1 = optButtonField(nested, "Button1", "button1")
            val button2 = optButtonField(nested, "Button2", "button2")
            val button3 = optButtonField(nested, "Button3", "button3")
            DmsdpEvent.MessageMetaDataReceived(
                msgType = msgType,
                status = status,
                id = id,
                title = title,
                rawPreview = raw,
                appName = appName,
                mainText = mainText,
                subText = subText,
                optText = optText,
                appPackage = appPackage,
                button1 = button1,
                button2 = button2,
                button3 = button3,
            )
        } catch (_: MalformedMessageException) {
            DmsdpEvent.MessageMetaDataReceived(null, null, null, null, raw)
        }
    }

    private fun optStringField(obj: JsonObject, vararg keys: String): String? {
        for (key in keys) {
            val prim = obj[key] as? JsonPrimitive ?: continue
            if (!prim.isString) continue
            val value = prim.contentOrNull?.trim()
            if (!value.isNullOrEmpty() && value != "null") return value
        }
        return null
    }

    private fun optButtonField(obj: JsonObject, vararg keys: String): String? {
        for (key in keys) {
            val elem = obj[key] ?: continue
            when (elem) {
                is JsonPrimitive -> {
                    if (!elem.isString) continue
                    val value = elem.contentOrNull?.trim()
                    if (!value.isNullOrEmpty() && value != "null") return value
                }
                is JsonObject -> {
                    val nested = optStringField(elem, "BtnText", "btnText", "Text", "text", "Title", "title", "Name", "name")
                    if (nested != null) return nested
                }
                else -> continue
            }
        }
        return null
    }

    private fun parseNavRelay542(data: ByteArray): DmsdpEvent.NavRelayReceived {
        val raw = data.decodeToString()
        return try {
            val root = JsonCodec.parseObject(raw, "542导航接力")
            val address = ((root["address"] as? JsonPrimitive) ?: (root["Address"] as? JsonPrimitive))
                ?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val latitude = parseLooseDouble(root["latitude"] ?: root["Latitude"])
            val longitude = parseLooseDouble(root["longitude"] ?: root["Longitude"])
            DmsdpEvent.NavRelayReceived(address, latitude, longitude, raw)
        } catch (_: MalformedMessageException) {
            DmsdpEvent.NavRelayReceived(null, null, null, raw)
        }
    }

    private fun parseLooseDouble(elem: JsonElement?): Double? {
        val prim = elem as? JsonPrimitive ?: return null
        prim.doubleOrNull?.let { return it }
        if (prim.isString) return prim.content.trim().toDoubleOrNull()
        return null
    }

    private fun parseForegroundApp(data: ByteArray): DmsdpEvent.ForegroundAppUpdated {
        val raw = sanitizePreview(data)
        return try {
            val root = JsonCodec.parseObject(String(data, Charsets.UTF_8), "533前台娱乐应用")
            val status = (root["status"] as? JsonPrimitive)?.intOrNull ?: (root["Status"] as? JsonPrimitive)?.intOrNull
            val appType = ((root["appType"] as? JsonPrimitive) ?: (root["AppType"] as? JsonPrimitive))?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val appName = ((root["appName"] as? JsonPrimitive) ?: (root["AppName"] as? JsonPrimitive))?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            DmsdpEvent.ForegroundAppUpdated(status, appType, appName, raw)
        } catch (_: MalformedMessageException) {
            DmsdpEvent.ForegroundAppUpdated(null, null, null, raw)
        }
    }

    /** 取载荷前 200 字节用于 524–527 预留探针日志（文本规范化为单行，二进制输出十六进制）。 */
    private fun previewFirst200Bytes(data: ByteArray): String {
        if (data.isEmpty()) return "<空>"
        val head = if (data.size <= 200) data else data.copyOf(200)
        val text = head.decodeToString()
        val nonPrintable = text.count { (it.code < 0x20 && it != '\r' && it != '\n' && it != '\t') || it == '\uFFFD' }
        if (nonPrintable * 5 > text.length) {
            val hex = buildString(head.size * 2) {
                for (b in head) {
                    val v = b.toInt() and 0xFF
                    append(HEX_CHARS[v ushr 4])
                    append(HEX_CHARS[v and 0x0F])
                }
            }
            return "<hex:${head.size}/${data.size}B $hex>"
        }
        val clean = text.replace(Regex("""[\r\n\t]+"""), " ").replace(Regex("""[\u0000-\u001F\u007F]"""), "?")
        return if (data.size > 200) "$clean…" else clean
    }

    /**
     * 生成单行完整原始报文（不截断关键字段，供眼睛展开查看全文）；
     * 超过 500 字符时附带字符数、字节数与 SHA-256 前 8 位便于核对完整性。
     */
    private fun sanitizePreview(data: ByteArray): String {
        val clean = String(data, Charsets.UTF_8).replace(Regex("""[\r\n\t]+"""), " ")
        if (clean.length <= 500) return clean
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(data)
        val sha8 = buildString(8) {
            for (i in 0 until 4) {
                val v = digest[i].toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
        return "$clean [len=${clean.length}chars/${data.size}B sha256=$sha8]"
    }

    private fun buildMessageDataResp(id: Int?, msgType: Int?): ByteArray {
        val fields = ArrayList<String>(3)
        fields += """"RespCode":100000"""
        if (id != null) fields += """"Id":$id"""
        if (msgType != null) fields += """"Type":$msgType"""
        return """{"MessageDataResp":{${fields.joinToString(",")}}}""".toByteArray(Charsets.UTF_8)
    }

    private fun buildSceneDataResp(data: ByteArray): ByteArray {
        return try {
            val root = JsonCodec.parseObject(String(data, Charsets.UTF_8), "530场景元数据")
            val nested = (root["ScenceData"] as? JsonObject) ?: (root["SceneData"] as? JsonObject) ?: root
            val id = (nested["Id"] as? JsonPrimitive)?.intOrNull ?: (nested["id"] as? JsonPrimitive)?.intOrNull
            val type = (nested["Type"] as? JsonPrimitive)?.intOrNull ?: (nested["type"] as? JsonPrimitive)?.intOrNull
            val json = if (id != null && type != null) {
                """{"ScenceDataResp":{"RespCode":100000,"Id":$id,"Type":$type,"CardClick":false}}"""
            } else {
                """{"ScenceDataResp":{"RespCode":100000}}"""
            }
            json.toByteArray(Charsets.UTF_8)
        } catch (_: MalformedMessageException) {
            """{"ScenceDataResp":{"RespCode":100000}}""".toByteArray(Charsets.UTF_8)
        }
    }

    private fun isVoicePromptSupportQuery(data: ByteArray): Boolean {
        return try {
            val root = JsonCodec.parseObject(String(data, Charsets.UTF_8), "519语音提示音")
            val prim = (root["isVoicePromptSupport"] as? JsonPrimitive) ?: (root["IsVoicePromptSupport"] as? JsonPrimitive)
            prim?.intOrNull == 1
        } catch (_: MalformedMessageException) {
            false
        }
    }

    private fun describeServiceChannel508(data: ByteArray): String {
        return try {
            val root = JsonCodec.parseObject(String(data, Charsets.UTF_8), "508车服务")
            val reqSvc = root["requestService"] as? JsonObject
            val dataToCar = (root["dataToCar"] as? JsonPrimitive)?.contentOrNull
            when {
                reqSvc != null -> {
                    val sid = (reqSvc["sessionId"] as? JsonPrimitive)?.contentOrNull ?: "-"
                    val info = (reqSvc["requestInfo"] as? JsonPrimitive)?.contentOrNull ?: "-"
                    val svcIp = (reqSvc["serviceIp"] as? JsonPrimitive)?.contentOrNull ?: "-"
                    val cliIp = (reqSvc["clientIp"] as? JsonPrimitive)?.contentOrNull ?: "-"
                    "requestService(sessionId=$sid,requestInfo=$info,serviceIp=$svcIp,clientIp=$cliIp)"
                }
                dataToCar != null -> "dataToCar=$dataToCar"
                else -> "keys=${root.keys}"
            }
        } catch (_: MalformedMessageException) {
            "非JSON(${data.size}B)"
        }
    }

    private data class ParsedNetService511(
        val command: Int?,
        val errorCode: Int?,
        val enable: Int?,
        val gateway: String?,
        val dns: String?,
        val summary: String,
    )

    private fun parseNetService511(data: ByteArray): ParsedNetService511 {
        return try {
            val root = JsonCodec.parseObject(String(data, Charsets.UTF_8), "511共享上网")
            val command = (root["command"] as? JsonPrimitive)?.intOrNull
            val errorCode = (root["errorCode"] as? JsonPrimitive)?.intOrNull
            val inner = root["data"] as? JsonObject
            val enable = (inner?.get("enable") as? JsonPrimitive)?.intOrNull
            val gateway = (inner?.get("gateway") as? JsonPrimitive)?.contentOrNull
            val dns = (inner?.get("dns") as? JsonPrimitive)?.contentOrNull
            val summary = "command=${command ?: "-"} errorCode=${errorCode ?: "-"} enable=${enable ?: "-"} gateway=${gateway ?: "-"} dns=${dns ?: "-"}"
            ParsedNetService511(command, errorCode, enable, gateway, dns, summary)
        } catch (_: MalformedMessageException) {
            ParsedNetService511(null, null, null, null, null, "非JSON(${data.size}B)")
        }
    }

    private fun parseMediaPlaybackState(data: ByteArray): DmsdpEvent.MediaPlaybackStateReceived {
        val raw = sanitizePreview(data)
        return try {
            val root = JsonCodec.parseObject(String(data, Charsets.UTF_8), "556媒体播放状态")
            val valid = (root["validCommands"] as? JsonObject) ?: (root["ValidCommands"] as? JsonObject)
            val state = (root["playbackState"] as? JsonObject) ?: (root["PlaybackState"] as? JsonObject)
            fun boolField(obj: JsonObject?, key: String): Boolean? =
                (obj?.get(key) as? JsonPrimitive)?.booleanOrNull
            DmsdpEvent.MediaPlaybackStateReceived(
                isCanPlayPrevious = boolField(valid, "isCanPlayPrevious"),
                isCanPlayNext = boolField(valid, "isCanPlayNext"),
                isCanPlay = boolField(valid, "isCanPlay"),
                isCanLoopMode = boolField(valid, "isCanLoopMode"),
                isCanFavor = boolField(valid, "isCanFavor"),
                isCanSeek = boolField(valid, "isCanSeek"),
                loopMode = (state?.get("loopMode") as? JsonPrimitive)?.intOrNull,
                isFavorite = boolField(state, "isFavorite"),
                rawPreview = raw,
            )
        } catch (_: MalformedMessageException) {
            DmsdpEvent.MediaPlaybackStateReceived(
                isCanPlayPrevious = null,
                isCanPlayNext = null,
                isCanPlay = null,
                isCanLoopMode = null,
                isCanFavor = null,
                isCanSeek = null,
                loopMode = null,
                isFavorite = null,
                rawPreview = raw,
            )
        }
    }

    private fun parseCodecAbility(data: ByteArray): DmsdpEvent.CodecAbilityReceived {
        val raw = sanitizePreview(data)
        val isSupport = try {
            val root = JsonCodec.parseObject(String(data, Charsets.UTF_8), "535解码能力")
            val prim = (root["isSupport"] as? JsonPrimitive) ?: (root["IsSupport"] as? JsonPrimitive)
            prim?.booleanOrNull ?: prim?.contentOrNull?.lowercase()?.toBooleanStrictOrNull()
        } catch (_: MalformedMessageException) {
            null
        }
        return DmsdpEvent.CodecAbilityReceived(isSupport, raw)
    }

    private class ParsedMediaMetadata(
        val event: DmsdpEvent.MediaMetadataUpdated?,
        val silentElapsedOnly: Boolean = false,
    )

    private fun parseMediaMetadata(data: ByteArray): ParsedMediaMetadata? {
        val root = try {
            JsonCodec.parseObject(String(data, Charsets.UTF_8), "媒体元数据")
        } catch (_: MalformedMessageException) {
            return null
        }
        val nested = (root["MediaData"] as? JsonObject) ?: (root["mediaData"] as? JsonObject) ?: root
        fun str(vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
            (nested[k] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }
        val title = str("Name", "name", "Title", "title", "songName", "mediaTitle")
        val artist = str("Artist", "artist", "Singer", "singer", "Author", "author")
        val statusPrim = listOf("Status", "status", "PlayState", "playState", "isPlaying")
            .firstNotNullOfOrNull { nested[it] as? JsonPrimitive }
        val hasElapsedTime = "ElapsedTime" in nested || "elapsedTime" in nested
        // 纯进度更新报文（仅含 ElapsedTime，不含 Name/Artist/Status）：回 RespCode=100000，静默不刷日志与仪表。
        if (title == null && artist == null && statusPrim == null) {
            val hasMediaField = listOf("ElapsedTime", "elapsedTime", "TotalTime", "totalTime", "AlbumName", "Lyric")
                .any { it in nested }
            return if (hasMediaField || "MediaData" in root || "mediaData" in root) {
                ParsedMediaMetadata(event = null, silentElapsedOnly = hasElapsedTime)
            } else {
                null
            }
        }
        // 官方 515 Status：0 无任务 / 1 停止 / 2 暂停 / 3 播放 / 6 缓冲（按播放中保活不闪断）。
        val playing = when {
            statusPrim == null -> !title.isNullOrEmpty()
            statusPrim.booleanOrNull != null -> statusPrim.booleanOrNull == true
            statusPrim.intOrNull != null -> statusPrim.intOrNull == 3 || statusPrim.intOrNull == 6
            else -> statusPrim.content.equals("playing", ignoreCase = true) ||
                statusPrim.content.equals("buffering", ignoreCase = true) ||
                statusPrim.content == "3" || statusPrim.content == "6"
        }
        val statusKey = statusPrim?.intOrNull ?: if (playing) 3 else 0
        val currentKey = Triple(title, artist, statusKey)
        // Name/Artist/Status 全部未变且含 ElapsedTime 时，视为仅进度变化，可静默（仍回 100000）；
        // 只要 Name、Artist、Status 任一变化，必须放行事件并记完整日志。
        if (hasElapsedTime && currentKey == lastMedia515Key) {
            return ParsedMediaMetadata(event = null, silentElapsedOnly = true)
        }
        lastMedia515Key = currentKey
        return ParsedMediaMetadata(
            event = DmsdpEvent.MediaMetadataUpdated(
                title = title,
                artist = artist,
                playing = playing,
                rawStatus = statusPrim?.intOrNull,
                rawPreview = sanitizePreview(data),
            ),
            silentElapsedOnly = false,
        )
    }

    private fun sealControlFrame(plain: ByteArray): ByteArray {
        val payloadLen = AesCtr.IV_BYTES + plain.size
        require(payloadLen <= ControlFrames.MAX_PAYLOAD) { "控制帧载荷超长: $payloadLen" }
        val frame = ByteArray(ControlFrames.HEADER_BYTES + payloadLen)
        frame[0] = ControlFrames.FLAG_ENCRYPTED.toByte()
        frame[1] = (payloadLen ushr 8).toByte()
        frame[2] = payloadLen.toByte()
        cipher.sealInto(random, plain, 0, plain.size, frame, ControlFrames.HEADER_BYTES)
        return frame
    }

    // ---------------- 工具 ----------------

    private fun requireFiles(): IncomingFileTransfer = files ?: throw IllegalStateException("没有启用文件分享")

    /** 音频部分出了意外（程序缺陷）只记一笔：声音的问题不能让设备会话作废。 */
    private fun emitPhoneStateDirect(module: Long, type: Int, data: ByteArray) {
        val value = PhoneStateMessages.parse(type, data)
        if (value == null) {
            audioListener.onAudioEvent(
                org.caro.receiver.core.dmsdp.audio.AudioEvent.Note(
                    null,
                    "手机的${if (type == PhoneStateMessages.TYPE_CALL_STATE) "通话" else "语音助手"}状态消息（module $module / type $type，${data.size} 字节）格式不对，忽略",
                ),
            )
            return
        }
        audioListener.onAudioEvent(
            if (type == PhoneStateMessages.TYPE_CALL_STATE) {
                org.caro.receiver.core.dmsdp.audio.AudioEvent.PhoneCallState(value, module)
            } else {
                org.caro.receiver.core.dmsdp.audio.AudioEvent.PhoneVoiceState(value, module)
            },
        )
    }

    private inline fun audioQuietly(out: Outputs, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            out.event(DmsdpEvent.AudioNote("音频处理出错（${e.javaClass.simpleName}：${e.message}），已忽略"))
        }
    }

    private inline fun fileAction(block: (Outputs) -> Unit): List<DmsdpOutput> {
        checkUsable()
        val out = Outputs()
        block(out)
        return out.list
    }

    private fun checkUsable() {
        check(!failed) { "会话已因协议错误作废" }
        check(!closed) { "会话已关闭" }
    }

    private inline fun fatalOnError(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            failed = true
            tcpKeepAlive = null
            udpKeepAlive = null
            throw e
        }
    }

    internal class Outputs {
        private var items: ArrayList<DmsdpOutput>? = null
        val list: List<DmsdpOutput> get() = items ?: emptyList()

        fun add(output: DmsdpOutput) {
            val target = items ?: ArrayList<DmsdpOutput>(4).also { items = it }
            target += output
        }

        fun send(channel: DmsdpChannel, bytes: ByteArray) = add(DmsdpAction.Send(channel, bytes))
        fun event(event: DmsdpEvent) = add(event)
    }

    companion object {
        /** 车机语音唤醒热词/按键指令：设备记录 module 1 / type 2（DATA_TYPE_HOT_WORD）。 */
        const val TYPE_VOICE_HOT_WORD = 2

        /** 认不出的载荷：前几个都交出事件，之后每第这么多个交一次，免得刷屏。 */
        private const val UNRECOGNIZED_REPORTED = 3
        private const val UNRECOGNIZED_REPORT_EVERY = 100
        private const val OPTIONS = "OPTIONS"
        private const val SET_PARAMETER = "SET_PARAMETER"
        private const val GET_PARAMETER = "GET_PARAMETER"
        private const val STATUS_OK = "DMSDP/1.0 200 OK"
        private const val CSEQ = "CSeq"
        private const val CRYPTO_VERSION = "1"
        private const val CRYPTO_ABILITY = "222"
        private const val CRYPTO_ALG = "aes128-ctr"
        private const val TIME_SERVER_PORT = "TimeServerPort"
        private const val TIME_US_HIGH = "TimeUsHigh"
        private const val TIME_US_LOW = "TimeUsLow"

        /** 文件分享与融合管理消息：设备记录 module 1 / type 17。 */
        const val MODULE_MANAGEMENT = 1L
        const val TYPE_MANAGEMENT = 17
        const val TYPE_VEHICLE_CONTROL = 500
        private const val TYPE_DAY_NIGHT_MODE = 501
        const val TYPE_BRAND_ICON_DATA = 502
        const val TYPE_NAV_FOCUS = 503
        private const val TYPE_DRIVING_MODE = 506
        const val TYPE_SERVICE_CHANNEL = 508
        const val TYPE_KEYCODE = 509
        const val TYPE_SENSOR_DATA = 510
        const val TYPE_NET_SERVICE = 511
        const val TYPE_META_DATA_ABILITY = 514
        const val META_ABILITY_MEDIA_ONLY_MASK = 1
        const val META_ABILITY_ALL_MASK = 63
        const val META_ABILITY_DEFAULT_MASK = META_ABILITY_MEDIA_ONLY_MASK
        const val TYPE_MEDIA_METADATA = 515
        const val TYPE_CALL_META_DATA = 516
        const val TYPE_USER_ACTIVE_DISCONNECT = 518
        const val TYPE_VOICE_PROMPT = 519
        const val TYPE_OPERATE_SCREEN = 521
        const val TYPE_TAKE_PICTURE = 522
        const val TYPE_VIRTUAL_MODEM = 523
        const val TYPE_APPS_LIST = 528
        const val APPS_LIST_REQUEST_ALL = "all"
        const val APPS_LIST_REQUEST_CODE_NO_CACHE = -57
        const val APPS_LIST_REQUEST_CODE_CACHED = 0
        const val TYPE_APPS_OP = 529
        const val APP_OP_ACTION_START = "start"
        const val TYPE_SCENE_META_DATA = 530
        const val TYPE_MESSAGE_META_DATA = 531
        const val TYPE_SCREEN_CAST_AUTHORIZED = 532
        const val TYPE_FOREGROUND_APP = 533
        const val TYPE_CODEC_ABILITY = 535
        const val TYPE_NAV_RELAY_542 = 542
        const val TYPE_RESET_SDK_DATA_545 = 545
        const val TYPE_MEDIA_CONTROL = 555
        const val TYPE_MEDIA_PLAYBACK_STATE = 556
        const val TYPE_QUERY_REMAINING_561 = 561
        const val MEDIA_PLAYBACK_STATE_ACTION_REGISTER = "registerMediaControlCommandChange"
        const val MEDIA_PLAYBACK_STATE_ACTION_UNREGISTER = "unregisterMediaControlCommandChange"
        val VALID_SHORTCUT_KEYCODES = setOf("NAVIGATION", "TEL", "MEDIA", "BACK")
        val VALID_MEDIA_CONTROL_COMMANDS = setOf(
            "play", "pause", "playNext", "playPrevious", "setLoopMode", "seekTo", "toggleFavorite",
        )
        private const val HEX_CHARS = "0123456789abcdef"
        private val PNG_SIGNATURE = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        )

        fun hasPngSignature(bytes: ByteArray): Boolean {
            if (bytes.size < PNG_SIGNATURE.size) return false
            for (i in PNG_SIGNATURE.indices) {
                if (bytes[i] != PNG_SIGNATURE[i]) return false
            }
            return true
        }

        private val VALID_NAV_FOCUS_VALUES = setOf("HICAR", "HICAR_STOP", "NATIVE", "NATIVE_STOP")
        private val USER_ACTIVE_DISCONNECT_RESP = """{"isUserDisconnect":1}""".toByteArray(Charsets.UTF_8)
        private val VOICE_PROMPT_UNSUPPORTED_RESP = """{"isVoicePromptSupport":-1}""".toByteArray(Charsets.UTF_8)
        private val MEDIA_DATA_RESP_OK = """{"MediaDataResp":{"RespCode":100000}}""".toByteArray(Charsets.UTF_8)
        private val CALL_DATA_RESP_OK = """{"CallDataResp":{"RespCode":100000}}""".toByteArray(Charsets.UTF_8)
        private val MESSAGE_DATA_RESP_OK = """{"MessageDataResp":{"RespCode":100000}}""".toByteArray(Charsets.UTF_8)
        // 对照比亚迪 PhoneCar-SongPlus SDK HiCarService.response533(boolean) 0x169970：RespCode 为字符串 "100000"/"-100000"
        private val FOREGROUND_APP_RESP_OK = """{"RespCode":"100000"}""".toByteArray(Charsets.UTF_8)
        private val FOREGROUND_APP_RESP_FAIL = """{"RespCode":"-100000"}""".toByteArray(Charsets.UTF_8)
        // 对照比亚迪 PhoneCar-SongPlus SDK HiCarService.responseMapHandoff 0x1699e0：errorCode 为字符串 "100000"
        private val NAV_RELAY_RESP_OK = """{"errorCode":"100000"}""".toByteArray(Charsets.UTF_8)
        private val NET_SERVICE_STOP_ACK_OK =
            """{"service":"net","subService":"internetShare","command":1,"errorCode":100000}""".toByteArray(Charsets.UTF_8)
        private val OPERATE_SCREEN_UNSUPPORTED_RESP = """{"isSupportAbility":-1}""".toByteArray(Charsets.UTF_8)
        private val OPERATE_SCREEN_FAIL_RESP = """{"response":100004}""".toByteArray(Charsets.UTF_8)
        private val TAKE_PICTURE_CAPABILITY_UNSUPPORTED_RESP =
            """{"service":"photo","subService":"capability","command":0,"errorCode":100004}""".toByteArray(Charsets.UTF_8)
        private val TAKE_PICTURE_CMD_UNSUPPORTED_RESP =
            """{"service":"photo","subService":"capability","command":1,"errorCode":100004}""".toByteArray(Charsets.UTF_8)
        private val VIRTUAL_MODEM_STOCK_RESP =
            """{"service":"virtualModem","subService":"capability","command":1,"errorCode":100003,"data":{"showCallUI":0}}"""
                .toByteArray(Charsets.UTF_8)
        private val VIRTUAL_MODEM_SUPPORTED_RESP =
            """{"service":"virtualModem","subService":"capability","command":1,"errorCode":100000}"""
                .toByteArray(Charsets.UTF_8)
        private val VIRTUAL_MODEM_FALLBACK_BT_SHOW_UI_RESP =
            """{"service":"virtualModem","subService":"capability","command":1,"errorCode":100003,"data":{"showCallUI":1}}"""
                .toByteArray(Charsets.UTF_8)
        private val VEHICLE_CONTROL_UNSUPPORTED_RESP = (
            """{"VehicleControlCapabilityResp":{""" +
                """"volume":{"support":"false"},""" +
                """"airConditioner":{"support":"false"},""" +
                """"skyLight":{"support":"false"},""" +
                """"vehicleWindow":{"leftFrontSupport":"false","rightFrontSupport":"false","leftBackSupport":"false","rightBackSupport":"false","isPercentSupport":"false"}""" +
                """}}"""
            ).toByteArray(Charsets.UTF_8)
        val RESERVED_UNSPECIFIED_TYPES: Set<Int> = setOf(524, 525, 526, 527)
        private val OBSERVED_NOTIFY_TYPES: Map<Int, String> = mapOf(
            503 to "NAV_FOCUS",
            517 to "NAV_META_DATA",
            537 to "FOREGROUND_APP_CHANGE_DATA",
        )
        private val UNSUPPORTED_OR_DEFERRED_TYPES: Map<Int, Pair<String, String>> = mapOf(
            507 to ("CAR_STATE" to "低油低电，车机未提供数据"),
        )

        /** 1～5 位 ASCII 数字、值在 1～65535 之间的端口。 */
        private fun parsePort(text: String?): Int? {
            if (text == null || text.length !in 1..5 || !isAsciiDecimal(text)) return null
            return text.toInt().takeIf { it in 1..0xFFFF }
        }
    }
}
