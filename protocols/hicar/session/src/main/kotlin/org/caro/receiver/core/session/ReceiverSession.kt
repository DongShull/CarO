package org.caro.receiver.core.session

import org.caro.receiver.core.dmsdp.MirrorCommand

import org.caro.receiver.core.auth.AuthFailure
import org.caro.receiver.core.auth.HiCarAuthAction
import org.caro.receiver.core.common.MalformedMessageException
import org.caro.receiver.core.dmsdp.DmsdpAction
import org.caro.receiver.core.dmsdp.DmsdpChannel
import org.caro.receiver.core.dmsdp.DmsdpEvent
import org.caro.receiver.core.dmsdp.DmsdpOutput
import org.caro.receiver.core.dmsdp.DmsdpSession
import org.caro.receiver.core.dmsdp.FusionAppSocketProbe
import org.caro.receiver.core.dmsdp.audio.AudioStreamListener
import org.caro.receiver.core.dmsdp.audio.AudioTransport
import org.caro.receiver.core.dmsdp.audio.CarAudioFocus
import org.caro.receiver.core.dmsdp.audio.MicStreamListener
import org.caro.receiver.core.hisight.AccessUnitSink
import org.caro.receiver.core.hisight.VideoGap
import org.caro.receiver.core.hisight.HiSightChannel
import org.caro.receiver.core.hisight.HiSightInput
import org.caro.receiver.core.hisight.HiSightOutput
import org.caro.receiver.core.nearby.NearbySession

/**
 * 一次有线投屏连接的会话编排：持有 nearby、auth、dmsdp、hisight 四层的会话对象，负责层与层之间的交接。
 * 本身不做 I/O，用法见 [SessionLogic]；[SocketRunner] 是配套的阻塞 I/O 执行器。
 *
 * 交接顺序（谁连谁、什么时候开监听、什么时候回端口）见 docs/ARCHITECTURE.md「会话编排」，概括：
 * 1. 在控制端口开监听 → [SessionEvent.ControlListening]（之后才能发 carInfo）。
 * 2. 手机连上控制通道 → nearby 发 connectId、握手。
 * 3. 手机请求业务 19 → 在本机地址开认证监听，开好后把端口回给手机；手机连上后交给 auth。
 * 4. 手机请求业务 20：认证握手之前拒绝；认证进行中先留着；认证成功后开监听、回端口。
 * 5. 手机连上业务 20 → 用会话密钥建 dmsdp；首轮协商要求另开控制监听，开好后把端口回到业务 20 连接上。
 * 6. 手机连上控制监听 → 明文 OPTIONS → 手机选加密和保活（UDP 时车机去连手机给的端口）。
 * 7. 手机通告投屏端口 → 用同一个会话密钥建 hisight，车机去连；RTSP 协商到 SETUP 后
 *    先连视频、连上后再连回控，两条都连上才发 PLAY。
 * 8. 视频帧经 [videoSink] 同步交出（缓冲区复用规则见 [org.caro.receiver.core.hisight.AccessUnit]），不另外复制。
 * 9. 声明了扬声器（[ReceiverConfig.audio]）时，手机触发音频数据会话：dmsdp 要求开端口，这里在车机 IP 上开数据端口
 *    （偶数 P）的 TCP 监听，开好后交回 dmsdp 发 SETUP；手机连上来的音频连接的字节交给 dmsdp 拆包，
 *    音频帧和状态经构造时给的音频出口交出。音频的监听、连接出错或被关只影响声音，会话继续。
 *    车机这边的音频焦点变化用 [sendAudioFocus] 告诉手机。
 * 10. 声明了麦克风（[ReceiverConfig.mic]）时，手机发麦克风 SETUP：dmsdp 要求开端口，这里在车机 IP 上开一个
 *    TCP 监听（端口由系统分配），开好交回 dmsdp 回 200；手机连上后，采到的声音经 [sendMicAudio] 写到这条连接上。
 *    麦克风的监听、连接出错或被关同样只影响麦克风。
 *
 * 结束时（任何原因）：先让投屏层收尾（释放按下的输入、发 TEARDOWN），再结束设备会话，然后由上到下关闭全部资源：
 * 投屏控制、视频、回控 → UDP 保活、设备控制连接与监听、业务 20 连接与监听 → 认证连接与监听 → 控制通道与监听，
 * 最后输出 [SessionEvent.Ended]。
 *
 * 不是线程安全的：所有方法在同一个线程上串行调用。视频回调也在这个线程上（[onData] 里）同步执行。
 *
 * 无线连接的 WiFi 阶段也用本类：[WirelessReceiverSession] 在车机 WiFi 地址上建一个内嵌实例，控制通道是通道 3、
 * 认证已在蓝牙上做完（见 [ControlLink.wifi]），之后的设备会话和投屏与有线完全相同。
 */
class ReceiverSession internal constructor(
    private val config: ReceiverConfig,
    private val videoSink: AccessUnitSink,
    private val layers: Layers,
    private val link: ControlLink = ControlLink.wired(config),
    private val ids: IdSource = IdSource(),
) : SessionLogic {

    /**
     * @param audio 音频数据会话的出口（[ReceiverConfig.audio] 打开时才用得到），在协议线程上同步回调，
     *   缓冲区复用规则见 [org.caro.receiver.core.dmsdp.audio.AudioPacket]。
     * @param mic 麦克风数据会话的状态出口（[ReceiverConfig.mic] 打开时才用得到），在协议线程上同步回调：
     *   收到开始就开采集，采到的声音经 [sendMicAudio] 送回来。
     */
    constructor(
        config: ReceiverConfig,
        videoSink: AccessUnitSink,
        audio: AudioStreamListener = AudioStreamListener.NONE,
        mic: MicStreamListener = MicStreamListener.NONE,
    ) : this(config, videoSink, ProductionLayers(config, audio, mic))

    private enum class Kind { LISTENER, TCP, UDP }

    private enum class State { OPENING, OPEN, CLOSED }

    private class Endpoint(val id: Int, val channel: SessionChannel, val kind: Kind) {
        var state = State.OPENING
        var port = 0
        var remoteHost: String? = null

        /** 监听接受的那条连接。 */
        var accept: Endpoint? = null
    }

    private class Out {
        private var items: ArrayList<SessionOutput>? = null
        val list: List<SessionOutput> get() = items ?: emptyList()

        fun add(output: SessionOutput) {
            val target = items ?: ArrayList<SessionOutput>(4).also { items = it }
            target += output
        }
    }

    /** 视频回调抛出的异常，与各层的协议错误区分开。 */
    private class SinkFailure(message: String) : RuntimeException(message)

    private val endpoints = HashMap<Int, Endpoint>()

    private var controlListener: Endpoint? = null
    private var control: Endpoint? = null
    private var authListener: Endpoint? = null
    private var authConn: Endpoint? = null
    private var dmsdpListener: Endpoint? = null
    private var dmsdpConn: Endpoint? = null
    private var dmsdpControlListener: Endpoint? = null
    private var dmsdpControl: Endpoint? = null
    private var keepAlive: Endpoint? = null
    private var hisightControl: Endpoint? = null
    private var video: Endpoint? = null
    private var remote: Endpoint? = null

    /** 音频数据会话的监听（数据端口 P）；它接受的连接是 [Endpoint.accept]。 */
    private var audioListener: Endpoint? = null
    private var audioPort = 0
    private var audioAttempts = 0

    /** 这次音频数据会话走 UDP（数据端口收数据报，不 accept）；收到过第一个数据报。 */
    private var audioUdp = false
    private var audioUdpHeard = false

    /** 麦克风数据会话的监听；它接受的连接（手机连进来）是 [Endpoint.accept]。 */
    private var micListener: Endpoint? = null

    /** 融合应用列表加密 TCP socket（cmdId=5：独立于投屏主流程，异常只记日志不终止会话）。 */
    private var fusionSocket: Endpoint? = null
    private var fusionSocketCmdId: String = ""
    private var fusionSocketPort: Int = 0
    private var fusionSocketLocalPort: Int = 0
    private var fusionSessionKey: ByteArray? = null
    private var fusionProbe: FusionAppSocketProbe? = null

    private var nearby: NearbyLayer? = null
    private var auth: AuthLayer? = null
    private var dmsdp: DmsdpLayer? = null
    private var hisight: HiSightLayer? = null

    private var started = false
    private var ended = false
    private var activeLayer = SessionLayer.SESSION

    private var authAnswered = false
    private var authSucceeded = false

    /** 认证给的 16 字节会话密钥：交给 dmsdp 和 hisight（它们各自复制）后清零。 */
    private var sessionKey: ByteArray? = null

    /** 手机报的 HiCar 版本：有线来自自己的认证，无线来自蓝牙上的认证（[ControlLink.phoneVersion]）。 */
    private var phoneVersion: String? = link.phoneVersion

    /** 等认证监听开好的业务 19 请求。 */
    private val pendingAuthRequests = ArrayList<NearbyOutput.SocketRequest>()

    /** 等认证成功、或等业务 20 监听开好的业务 20 请求。 */
    private val pendingDmsdpRequests = ArrayList<NearbyOutput.SocketRequest>()

    private var hisightHost = ""
    private var hisightPort = 0
    private var hisightEnded = false
    private var playAccepted = false
    private var lastVideoFrameAtMillis = 0L
    private var repeatedSetups = 0
    private var projectionVisible = true
    private var lastHiSightRecoveryAtMillis = 0L
    private var consecutiveRecoveryCount = 0

    /** SETUP 给出的回控端口，等视频连上后再连；0 表示没有待连的。 */
    private var pendingRemotePort = 0
    private var videoParameters: VideoParameters? = null
    private var framesDelivered = 0L

    /** 这一轮喂视频时交出的帧带的断档情况，喂完各写一条诊断。 */
    private val videoGaps = ArrayList<VideoGap>()

    private var mirrorSecure = false
    private var videoSuppressed = false
    private var suppressPartialFrame = false

    private val sinkAdapter = AccessUnitSink { unit ->
        framesDelivered++
        unit.gapBefore?.let { videoGaps += it }
        try {
            // 在协议线程上截断受保护画面，不让它进入解码器和重放缓存，也不依赖主线程遮罩的时序。
            if (mirrorSecure || suppressPartialFrame) {
                suppressPartialFrame = false
                if (!videoSuppressed) videoSink.onVideoSuppressed()
                videoSuppressed = true
            } else {
                videoSuppressed = false
                videoSink.onAccessUnit(unit)
            }
        } catch (e: Exception) {
            throw SinkFailure(describe(e))
        }
    }

    init {
        // 无线的 WiFi 阶段：认证已经在蓝牙上做完，会话密钥直接交进来，业务 20 的请求一到就可以回。
        link.takeSessionKey()?.let {
            sessionKey = it
            authAnswered = true
            authSucceeded = true
        }
    }

    override val isEnded: Boolean get() = ended

    override val nextTickAtMillis: Long?
        get() {
            if (ended) return null
            var due = nearby?.takeIf { control?.state == State.OPEN }?.nextTickAtMillis
            due = minDeadline(due, dmsdp?.nextTickAtMillis)
            if (watchVideo()) {
                val timeout = lastVideoFrameAtMillis + VIDEO_TIMEOUT_MS
                val recovery = maxOf(lastVideoFrameAtMillis + VIDEO_STALL_THRESHOLD_MS, lastHiSightRecoveryAtMillis + VIDEO_RECOVERY_COOLDOWN_MS)
                due = minDeadline(due, if (hisightControl?.state == State.OPEN && consecutiveRecoveryCount < MAX_SILENT_RECOVERIES) minOf(timeout, recovery) else timeout)
            }
            return due
        }

    private fun minDeadline(a: Long?, b: Long?): Long? = when {
        a == null -> b
        b == null -> a
        else -> minOf(a, b)
    }

    /** 已经交给视频回调的帧数。 */
    val videoFrames: Long get() = framesDelivered

    override fun start(nowMillis: Long): List<SessionOutput> {
        check(!started) { "start 只能调用一次" }
        started = true
        return session { out ->
            val listener = listen(SessionChannel.CONTROL, link.bindHost, link.port, link.requireLocalHost, out)
            controlListener = listener
            control = listener.accept
        }
    }

    override fun onListening(id: Int, port: Int, nowMillis: Long): List<SessionOutput> = session { out ->
        val ep = endpoints[id] ?: return@session
        val bound = ep.kind == Kind.LISTENER || (ep.kind == Kind.UDP && ep === audioListener)
        if (!bound || ep.state != State.OPENING) return@session
        ep.state = State.OPEN
        ep.port = port
        when (ep) {
            controlListener -> out.add(SessionEvent.ControlListening(port))
            authListener -> answerAll(pendingAuthRequests, port, out)
            dmsdpListener -> answerAll(pendingDmsdpRequests, port, out)
            dmsdpControlListener -> {
                val layer = dmsdp ?: return@session
                handleDmsdp(call(SessionLayer.DMSDP) { layer.controlListenerReady(port) }, out)
            }
            audioListener -> onAudioListening(nowMillis, out)
            micListener -> {
                val layer = dmsdp ?: return@session
                handleDmsdp(call(SessionLayer.DMSDP) { layer.micListenerReady(port) }, out)
            }
        }
    }

    override fun onAccepted(id: Int, remoteHost: String, nowMillis: Long): List<SessionOutput> = session { out ->
        val ep = endpoints[id] ?: return@session
        if (ep.kind != Kind.TCP || ep.state != State.OPENING) return@session
        ep.state = State.OPEN
        ep.remoteHost = remoteHost
        when (ep) {
            control -> {
                out.add(SessionEvent.PhoneConnected(remoteHost))
                val layer = layers.nearby()
                nearby = layer
                handleNearby(call(SessionLayer.NEARBY) { layer.start(nowMillis) }, out)
            }
            authConn -> auth = layers.auth()
            dmsdpConn -> {
                val key = checkNotNull(sessionKey) { "认证成功之前不该开业务 20 监听" }
                if (config.desktop?.mode == DesktopMode.FUSION && key.size >= FusionAppSocketProbe.KEY_BYTES) {
                    fusionSessionKey?.fill(0)
                    fusionSessionKey = key.copyOf(FusionAppSocketProbe.KEY_BYTES)
                }
                val layer = layers.dmsdp(key, remoteHost, phoneVersion)
                dmsdp = layer
                handleDmsdp(call(SessionLayer.DMSDP) { layer.onConnected(DmsdpChannel.SESSION, nowMillis) }, out)
            }
            dmsdpControl -> {
                val layer = checkNotNull(dmsdp)
                handleDmsdp(call(SessionLayer.DMSDP) { layer.onConnected(DmsdpChannel.CONTROL, nowMillis) }, out)
            }
            audioListener?.accept -> {
                val layer = checkNotNull(dmsdp)
                handleDmsdp(call(SessionLayer.DMSDP) { layer.onConnected(DmsdpChannel.AUDIO, nowMillis) }, out)
            }
            micListener?.accept -> {
                val layer = checkNotNull(dmsdp)
                handleDmsdp(call(SessionLayer.DMSDP) { layer.onConnected(DmsdpChannel.MIC, nowMillis) }, out)
            }
        }
    }

    override fun onLocalPortBound(id: Int, localPort: Int, nowMillis: Long): List<SessionOutput> = session { out ->
        val ep = endpoints[id] ?: return@session
        if (ep !== fusionSocket || ep.state != State.OPENING) return@session
        fusionSocketLocalPort = localPort
        val layer = dmsdp
        val plugged = config.isDataTypePlugged(DmsdpSession.TYPE_APPS_LIST) &&
            config.isDataTypePlugged(DmsdpSession.TYPE_MANAGEMENT)
        if (layer == null || !plugged) {
            out.add(
                SessionEvent.FusionSocketDiagnostic(
                    "融合列表 socket 已绑车机源端口 $localPort，但 DMSDP 未就绪或 528/17 插头拔出，未发送 cmdId=5 源端口回包",
                ),
            )
            return@session
        }
        val reply = """{"cmdId":"5","port":$localPort}"""
        config.traceHiCar("融合 type=17 TX cmdId=5 车机源端口=$localPort payload=$reply")
        handleDmsdp(
            call(SessionLayer.DMSDP) {
                layer.sendDeviceData(DmsdpSession.MODULE_MANAGEMENT, DmsdpSession.TYPE_MANAGEMENT, reply.encodeToByteArray())
            },
            out,
        )
        out.add(
            SessionEvent.FusionSocketDiagnostic(
                "融合列表 socket 已绑车机源端口 $localPort 并回发 $reply，即将连手机端口 $fusionSocketPort",
            ),
        )
    }

    override fun onConnected(id: Int, nowMillis: Long): List<SessionOutput> = session { out ->
        val ep = endpoints[id] ?: return@session
        if (ep.kind != Kind.TCP || ep.state != State.OPENING) return@session
        ep.state = State.OPEN
        if (ep === fusionSocket) {
            out.add(
                SessionEvent.FusionSocketDiagnostic(
                    "融合列表加密 socket 已连上 (cmdId=$fusionSocketCmdId, carPort=$fusionSocketLocalPort -> phonePort=$fusionSocketPort)",
                ),
            )
            return@session
        }
        val hs = hisight ?: return@session
        when (ep) {
            hisightControl -> handleHiSight(call(SessionLayer.HISIGHT) { hs.start() }, out)
            video -> {
                handleHiSight(call(SessionLayer.HISIGHT) { hs.onVideoConnected() }, out)
                // 视频连上之后才去连回控，两条都连上后投屏层才发 PLAY。
                if (!ended && pendingRemotePort != 0) {
                    val port = pendingRemotePort
                    pendingRemotePort = 0
                    remote = connect(SessionChannel.REMOTE_CONTROL, hisightHost, port, out)
                }
            }
            remote -> handleHiSight(call(SessionLayer.HISIGHT) { hs.onRemoteControlConnected() }, out)
        }
    }

    override fun onData(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> =
        session { out ->
            val ep = endpoints[id] ?: return@session
            if (ep.kind != Kind.TCP || ep.state != State.OPEN) return@session
            when (ep) {
                control -> {
                    val layer = checkNotNull(nearby)
                    handleNearby(call(SessionLayer.NEARBY) { layer.feed(data, offset, length) }, out)
                }
                authConn -> {
                    val layer = checkNotNull(auth)
                    handleAuth(call(SessionLayer.AUTH) { layer.feed(data, offset, length) }, out)
                }
                dmsdpConn -> feedDmsdp(DmsdpChannel.SESSION, data, offset, length, nowMillis, out)
                dmsdpControl -> feedDmsdp(DmsdpChannel.CONTROL, data, offset, length, nowMillis, out)
                audioListener?.accept -> feedDmsdp(DmsdpChannel.AUDIO, data, offset, length, nowMillis, out)
                micListener?.accept -> feedDmsdp(DmsdpChannel.MIC, data, offset, length, nowMillis, out)
                hisightControl -> {
                    val hs = checkNotNull(hisight)
                    val wallClock = config.wallClock()
                    handleHiSight(call(SessionLayer.HISIGHT) { hs.feedControl(data, offset, length, wallClock) }, out, nowMillis)
                }
                video -> feedVideo(data, offset, length, nowMillis, out)
                remote -> {
                    // 协议没有定义回控连接上手机发来的数据，投屏层收到即判为协议错误。
                    val hs = checkNotNull(hisight)
                    call(SessionLayer.HISIGHT) { hs.feedRemoteControl(data, offset, length) }
                }
                fusionSocket -> onFusionSocketData(data, offset, length, out)
            }
        }

    /**
     * UDP 保活数据报。格式不对时直接结束会话：保活 socket 已 connect 到手机，只会收到手机的包，格式不对说明两端对不上。
     */
    override fun onDatagram(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> =
        session { out ->
            val ep = endpoints[id] ?: return@session
            if (ep.state != State.OPEN) return@session
            val layer = checkNotNull(dmsdp)
            when {
                ep === keepAlive -> handleDmsdp(call(SessionLayer.DMSDP) { layer.onDatagram(data, offset, length, nowMillis) }, out)
                ep === audioListener && ep.kind == Kind.UDP -> {
                    // UDP 没有「连上」：第一个数据报到达就当手机开始发了，之后每个数据报是完整的一帧，按到达顺序喂。
                    if (!audioUdpHeard) {
                        audioUdpHeard = true
                        handleDmsdp(call(SessionLayer.DMSDP) { layer.onConnected(DmsdpChannel.AUDIO, nowMillis) }, out)
                    }
                    handleDmsdp(call(SessionLayer.DMSDP) { layer.feed(DmsdpChannel.AUDIO, data, offset, length, nowMillis) }, out)
                }
            }
        }

    override fun onClosed(id: Int, nowMillis: Long): List<SessionOutput> = session { out ->
        val ep = endpoints[id] ?: return@session
        if (ep.kind != Kind.TCP || ep.state != State.OPEN) return@session
        close(ep, out)
        when (ep) {
            control -> onControlClosed(out)
            authConn -> {
                // 认证成功之后手机关掉认证连接是正常的；之前关掉就是认证失败。
                if (!authSucceeded) handleAuth(call(SessionLayer.AUTH) { checkNotNull(auth).onConnectionClosed() }, out)
            }
            dmsdpConn -> {
                handleDmsdp(call(SessionLayer.DMSDP) { checkNotNull(dmsdp).onClosed(DmsdpChannel.SESSION, nowMillis) }, out)
                if (!ended && dmsdpControlListener == null) {
                    finish(EndReason.PeerClosed(SessionChannel.DMSDP_SESSION, "还没协商出设备控制端口"), out)
                }
            }
            dmsdpControl -> {
                handleDmsdp(call(SessionLayer.DMSDP) { checkNotNull(dmsdp).onClosed(DmsdpChannel.CONTROL, nowMillis) }, out)
                if (!ended) {
                    if (config.mirror != null && hisightActive()) {
                        finish(EndReason.PeerClosed(SessionChannel.DMSDP_CONTROL, "手机镜像无法继续接收隐私状态"), out)
                    } else if (hisightActive()) {
                        diag(SessionLayer.SESSION, "设备控制连接被手机关闭，投屏继续", out)
                    } else {
                        finish(EndReason.PeerClosed(SessionChannel.DMSDP_CONTROL, "投屏还没开始"), out)
                    }
                }
            }
            hisightControl -> onHiSightControlClosed(out)
            video -> handleHiSight(call(SessionLayer.HISIGHT) { checkNotNull(hisight).onVideoClosed() }, out)
            remote -> handleHiSight(call(SessionLayer.HISIGHT) { checkNotNull(hisight).onRemoteControlClosed() }, out)
            // 音频连接被手机关掉只影响声音。
            audioListener?.accept ->
                handleDmsdp(call(SessionLayer.DMSDP) { checkNotNull(dmsdp).onClosed(DmsdpChannel.AUDIO, nowMillis) }, out)
            // 麦克风连接被手机关掉同样只影响麦克风。
            micListener?.accept ->
                handleDmsdp(call(SessionLayer.DMSDP) { checkNotNull(dmsdp).onClosed(DmsdpChannel.MIC, nowMillis) }, out)
            // 融合应用列表探针 socket 关闭绝不影响投屏主流程。
            fusionSocket -> onFusionSocketClosed(out)
        }
    }

    override fun onIoError(id: Int, message: String, nowMillis: Long): List<SessionOutput> = session { out ->
        val ep = endpoints[id] ?: return@session
        if (ep.state == State.CLOSED) return@session
        if (isAudio(ep)) {
            onAudioIoError(ep, message, nowMillis, out)
            return@session
        }
        if (isMic(ep)) {
            onMicIoError(ep, message, nowMillis, out)
            return@session
        }
        if (ep === fusionSocket) {
            closeFusionSocket(out, "融合列表加密 socket I/O 异常(不影响投屏主流程, cmdId=$fusionSocketCmdId, port=$fusionSocketPort): $message")
            return@session
        }
        // 除音频、麦克风以外，任何一条还在用的连接、监听或 UDP 出错都结束整个会话。
        finish(EndReason.NetworkError(ep.channel, message), out)
    }

    override fun onTick(nowMillis: Long): List<SessionOutput> = session { out ->
        val n = nearby
        if (n != null && control?.state == State.OPEN) {
            handleNearby(call(SessionLayer.NEARBY) { n.onTick(nowMillis) }, out)
        }
        val d = dmsdp
        if (!ended && d != null) handleDmsdp(call(SessionLayer.DMSDP) { d.onTick(nowMillis) }, out)
        if (!ended && watchVideo()) {
            val silence = nowMillis - lastVideoFrameAtMillis
            if (silence >= VIDEO_TIMEOUT_MS) {
                finish(EndReason.NetworkError(SessionChannel.VIDEO, "投屏画面连续 15 秒未收到视频，请重新连接"), out)
            } else if (silence >= VIDEO_STALL_THRESHOLD_MS) {
                recoverVideo(nowMillis, out)
            }
        }
    }

    private fun watchVideo() = projectionVisible && !mirrorSecure && playAccepted && hisightActive()

    /** 界面切换由协议线程串行处理，隐藏的时间不计入断流。 */
    fun setProjectionVisible(visible: Boolean, nowMillis: Long): List<SessionOutput> {
        if (ended || projectionVisible == visible) return emptyList()
        projectionVisible = visible
        repeatedSetups = 0
        if (!watchVideo()) return emptyList()
        lastVideoFrameAtMillis = nowMillis
        consecutiveRecoveryCount = 0
        lastHiSightRecoveryAtMillis = nowMillis - VIDEO_RECOVERY_COOLDOWN_MS
        return requestVideoRecovery(nowMillis)
    }

    override fun stop(nowMillis: Long): List<SessionOutput> = session { out -> finish(EndReason.LocalStop, out) }

    /**
     * 发一次触摸或按键（需要 [ReceiverConfig.touchInput] / [ReceiverConfig.keyInput] / [ReceiverConfig.mediaKeyInput]，
     * 且手机在协商里选回了）。
     * 回控连接还没就绪或会话已结束时返回空列表。输入不合法时抛 [IllegalArgumentException]、
     * 动作顺序不对时抛 [IllegalStateException]，会话不受影响。与其他方法一样要在协议线程上调用。
     */
    fun sendInput(input: HiSightInput): List<SessionOutput> {
        if (ended || hisightEnded || mirrorSecure) return emptyList()
        val hs = hisight ?: return emptyList()
        val outputs = hs.sendInput(input)
        if (outputs.isEmpty()) return emptyList()
        if (outputs.size == 1) {
            val single = outputs[0]
            if (single is HiSightOutput.Send) {
                val ep = hisightEndpoint(single.channel)
                return if (ep != null && ep.state == State.OPEN) listOf(SessionAction.Write(ep.id, single.bytes)) else emptyList()
            }
        }
        val out = Out()
        for (o in outputs) if (o is HiSightOutput.Send) write(hisightEndpoint(o.channel), o.bytes, out)
        return out.list
    }

    /**
     * 送一块车机麦克风的声音（格式按手机这次要的，见 [org.caro.receiver.core.dmsdp.audio.MicParameters]）。
     * 麦克风连接还没建立或会话已结束时返回空列表。与其他方法一样要在协议线程上调用；麦克风的问题不结束会话。
     */
    fun sendMicAudio(data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        val conn = micListener?.accept ?: return emptyList()
        if (conn.state != State.OPEN) return emptyList()
        val out = Out()
        try {
            handleDmsdp(layer.sendMicAudio(data, offset, length, nowMillis), out)
        } catch (e: Exception) {
            diag(SessionLayer.DMSDP, "麦克风送声音出错（${describe(e)}），已忽略", out)
        }
        return out.list
    }

    /**
     * 把车机这边的音频焦点变化告诉手机（例如车机别的应用拿走了焦点，让手机暂停）。设备会话还没加密、
     * 没声明扬声器或会话已结束时返回空列表。与其他方法一样要在协议线程上调用。
     */
    fun sendAudioFocus(change: CarAudioFocus): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out -> handleDmsdp(call(SessionLayer.DMSDP) { layer.sendAudioFocus(change) }, out) }
    }

    /** 把车机昼夜模式同步给 HiCar 手机（module 1 / type 501）；未加密或会话已结束时返回空列表。 */
    fun sendDayNightMode(night: Boolean): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out -> handleDmsdp(call(SessionLayer.DMSDP) { layer.sendDayNightMode(night) }, out) }
    }

    fun sendDrivingMode(drivingMode: Int, allowWhenUnplugged: Boolean = false): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out -> handleDmsdp(call(SessionLayer.DMSDP) { layer.sendDrivingMode(drivingMode, allowWhenUnplugged) }, out) }
    }

    fun sendBrandIconPng(pngBytes: ByteArray): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out -> handleDmsdp(call(SessionLayer.DMSDP) { layer.sendBrandIconPng(pngBytes) }, out) }
    }

    fun sendNavFocusPolicy(policy: Int = 2): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out -> handleDmsdp(call(SessionLayer.DMSDP) { layer.sendNavFocusPolicy(policy) }, out) }
    }

    fun sendNavFocus(navFocus: String): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out -> handleDmsdp(call(SessionLayer.DMSDP) { layer.sendNavFocus(navFocus) }, out) }
    }

    fun sendCallAvailable(available: Boolean): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out -> handleDmsdp(call(SessionLayer.DMSDP) { layer.sendCallAvailable(available) }, out) }
    }

    fun sendServiceChannelInfo(
        permission: String,
        carBrand: String,
        carModel: String,
        version: String,
    ): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out ->
            handleDmsdp(call(SessionLayer.DMSDP) { layer.sendServiceChannelInfo(permission, carBrand, carModel, version) }, out)
        }
    }

    fun sendServiceChannelDataToApp(dataToApp: String): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out -> handleDmsdp(call(SessionLayer.DMSDP) { layer.sendServiceChannelDataToApp(dataToApp) }, out) }
    }

    fun sendServiceChannelResponse(
        sessionId: String,
        result: String,
        responseInfo: String = "",
        channelInfo: String = "",
    ): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out ->
            handleDmsdp(call(SessionLayer.DMSDP) { layer.sendServiceChannelResponse(sessionId, result, responseInfo, channelInfo) }, out)
        }
    }

    fun sendNetServiceRequest(enable: Boolean, allowWhenUnplugged: Boolean = false): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out -> handleDmsdp(call(SessionLayer.DMSDP) { layer.sendNetServiceRequest(enable, allowWhenUnplugged) }, out) }
    }

    fun sendShortcutKey(keyCode: String, allowWhenUnplugged: Boolean = false): List<SessionOutput> {
        if (ended || mirrorSecure) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out -> handleDmsdp(call(SessionLayer.DMSDP) { layer.sendShortcutKey(keyCode, allowWhenUnplugged) }, out) }
    }

    // HwDMSDPDevice.controller.a consumes Binder type 10 locally and dispatches a HiSight event.
    fun sendVirtualKeyEvent(actionCode: Int, onWritten: (() -> Unit)? = null): List<SessionOutput> {
        fun blocked(reason: String): List<SessionOutput> {
            config.traceHiCar("BLOCKED 550 HiSight action=$actionCode reason=$reason")
            return emptyList()
        }
        if (ended || hisightEnded || mirrorSecure) return blocked("投屏已结束或处于隐私遮挡")
        if (!config.isDataTypePlugged(550)) return blocked("开关关闭")
        val ep = remote?.takeIf { it.state == State.OPEN } ?: return blocked("回控连接未打开")
        val frame = hisight?.sendVirtualKeyEvent(actionCode) ?: return blocked("未协商对应虚拟键或编码器未就绪")
        config.traceHiCar("TX 550 HiSight REMOTE_CONTROL id=${ep.id} category=3 action=$actionCode bytes=${frame.bytes.size}")
        return listOf(SessionAction.Write(ep.id, frame.bytes, onWritten))
    }

    fun sendMediaControl(
        command: String,
        seekPositionMs: Long? = null,
        progressPercentage: Double? = null,
    ): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out ->
            handleDmsdp(call(SessionLayer.DMSDP) { layer.sendMediaControl(command, seekPositionMs, progressPercentage) }, out)
        }
    }

    fun sendMediaPlaybackStateQuery(
        action: String = org.caro.receiver.core.dmsdp.DmsdpSession.MEDIA_PLAYBACK_STATE_ACTION_REGISTER,
        allowWhenUnplugged: Boolean = false,
    ): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out ->
            handleDmsdp(call(SessionLayer.DMSDP) { layer.sendMediaPlaybackStateQuery(action, allowWhenUnplugged) }, out)
        }
    }

    fun sendSensorData(
        timestampMs: Long,
        speedKmh: Int? = null,
        illuminationLx: Pair<Int, Int>? = null,
        acc: Triple<Double, Double, Double>? = null,
        gry: Triple<Double, Double, Double>? = null,
    ): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out ->
            handleDmsdp(call(SessionLayer.DMSDP) { layer.sendSensorData(timestampMs, speedKmh, illuminationLx, acc, gry) }, out)
        }
    }

    fun sendCodecBlocking(blocking: Boolean, allowWhenUnplugged: Boolean = false): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out -> handleDmsdp(call(SessionLayer.DMSDP) { layer.sendCodecBlocking(blocking, allowWhenUnplugged) }, out) }
    }

    fun sendMetaDataAbilityRequest(
        abilityMask: Int = org.caro.receiver.core.dmsdp.DmsdpSession.META_ABILITY_DEFAULT_MASK,
        allowWhenUnplugged: Boolean = false,
    ): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out ->
            handleDmsdp(call(SessionLayer.DMSDP) { layer.sendMetaDataAbilityRequest(abilityMask, allowWhenUnplugged) }, out)
        }
    }

    /** 向 HiCar 手机发送 528 融合桌面应用列表请求（默认带 RequestCode=-57）；未加密或会话已结束时返回空列表。 */
    fun sendAppsListRequest(
        requestCaller: String,
        requestData: String = org.caro.receiver.core.dmsdp.DmsdpSession.APPS_LIST_REQUEST_ALL,
        requestCode: Int? = org.caro.receiver.core.dmsdp.DmsdpSession.APPS_LIST_REQUEST_CODE_NO_CACHE,
    ): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out ->
            handleDmsdp(call(SessionLayer.DMSDP) { layer.sendAppsListRequest(requestCaller, requestData, requestCode) }, out)
        }
    }

    /** 向 HiCar 手机发送 529 融合桌面应用操作指令（一期仅提供发送函数不接 UI）；未加密或会话已结束时返回空列表。 */
    fun sendAppOperation(
        appPackage: String,
        action: String = org.caro.receiver.core.dmsdp.DmsdpSession.APP_OP_ACTION_START,
    ): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out ->
            handleDmsdp(call(SessionLayer.DMSDP) { layer.sendAppOperation(appPackage, action) }, out)
        }
    }

    /** 向 HiCar 手机发送专用语音唤醒指令（module 1 / type 2 DATA_TYPE_HOT_WORD）；未加密或会话已结束时返回空列表。 */
    fun sendVoiceWakeup(start: Boolean = true): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out -> handleDmsdp(call(SessionLayer.DMSDP) { layer.sendVoiceWakeup(start) }, out) }
    }

    /** 窗口只能请求模式切换，首帧由视频通道确认。 */
    fun sendMirror(command: MirrorCommand): List<SessionOutput> {
        if (ended || hisightEnded || mirrorSecure || config.mirror == null || command == MirrorCommand.FIRST_FRAME) return emptyList()
        return session { out -> mirrorCommand(command, out) }
    }

    private fun mirrorCommand(command: MirrorCommand, out: Out) {
        val layer = dmsdp ?: return
        handleDmsdp(call(SessionLayer.DMSDP) { layer.sendMirror(command) }, out)
    }

    /** 发送通用设备控制数据（如 HiCar 融合桌面通道）。 */
    fun sendDeviceData(module: Long, type: Int, data: ByteArray): List<SessionOutput> {
        if (ended) return emptyList()
        val layer = dmsdp ?: return emptyList()
        return session { out -> handleDmsdp(call(SessionLayer.DMSDP) { layer.sendDeviceData(module, type, data) }, out) }
    }

    /** 请求 HiSight 投屏通道发送关键帧刷新与续流提示（防断流 / 解码器丢帧后自恢复，带冷却节流）。 */
    fun requestVideoRecovery(nowMillis: Long): List<SessionOutput> {
        if (ended || !projectionVisible || mirrorSecure || hisightEnded || !playAccepted) return emptyList()
        return session { out -> recoverVideo(nowMillis, out) }
    }

    private fun recoverVideo(nowMillis: Long, out: Out) {
        val hs = hisight ?: return
        if (hisightControl?.state != State.OPEN || consecutiveRecoveryCount >= MAX_SILENT_RECOVERIES) return
        if (nowMillis - lastHiSightRecoveryAtMillis < VIDEO_RECOVERY_COOLDOWN_MS) return
        consecutiveRecoveryCount++
        lastHiSightRecoveryAtMillis = nowMillis
        handleHiSight(call(SessionLayer.HISIGHT) { hs.requestRecovery(config.wallClock()) }, out, nowMillis)
    }

    /** 拥塞/全景共存时的纯码率提示（bit/s，绝不改变分辨率与帧率）；未进入投屏或控制通道不可用时返回空列表。 */
    fun requestVideoBitrate(bitrateBps: Int): List<SessionOutput> {
        if (ended || hisightEnded || !playAccepted || bitrateBps <= 0) return emptyList()
        val hs = hisight ?: return emptyList()
        if (hisightControl?.state != State.OPEN) return emptyList()
        return session { out ->
            val wallClock = config.wallClock()
            handleHiSight(call(SessionLayer.HISIGHT) { hs.requestBitrate(bitrateBps, wallClock) }, out)
        }
    }

    // ---------------- nearby ----------------

    private fun handleNearby(outputs: List<NearbyOutput>, out: Out) {
        for (o in outputs) {
            if (ended) return
            when (o) {
                is NearbyOutput.Send -> write(control, o.bytes, out)
                is NearbyOutput.HandshakeCompleted -> out.add(SessionEvent.ControlHandshakeCompleted(o.encrypted))
                NearbyOutput.HandshakeTimedOut -> finish(EndReason.ControlHandshakeTimeout, out)
                is NearbyOutput.SocketRequest -> onSocketRequest(o, out)
                is NearbyOutput.Note -> diag(SessionLayer.NEARBY, o.text, out)
            }
        }
    }

    /**
     * 建 socket 请求的处理规则：
     * - 业务 19：第一次请求时在本机地址开认证监听，开好后回端口；之后的重复请求回同一个端口。
     * - 业务 20（控制通道的通道号、标签 DMSDP）：认证握手之前拒绝；握手之后、认证成功之前先留着；
     *   认证成功后开监听、回端口，重复请求回同一个端口。
     * - 其他业务一律拒绝。
     */
    private fun onSocketRequest(request: NearbyOutput.SocketRequest, out: Out) {
        when {
            request.businessId == NearbySession.BUSINESS_AUTH && link.preAuthenticated ->
                reject(request, "认证已在蓝牙上做完", out)
            request.businessId == NearbySession.BUSINESS_AUTH -> {
                val listener = authListener
                when {
                    listener == null -> {
                        pendingAuthRequests += request
                        val opened = listen(SessionChannel.AUTH, config.localIp, 0, null, out)
                        authListener = opened
                        authConn = opened.accept
                    }
                    listener.state == State.OPEN -> answer(request, listener.port, out)
                    else -> pendingAuthRequests += request
                }
            }
            isDmsdpRequest(request) -> when {
                authSucceeded -> acceptDmsdp(request, out)
                authAnswered -> {
                    pendingDmsdpRequests += request
                    diag(SessionLayer.SESSION, "设备会话请求先于认证完成到达，认证成功后再回端口", out)
                }
                else -> reject(request, "认证还没开始", out)
            }
            else -> reject(request, "不支持的业务", out)
        }
    }

    private fun isDmsdpRequest(request: NearbyOutput.SocketRequest) =
        request.businessId == NearbySession.BUSINESS_DMSDP && request.channel == link.channel &&
            request.tag == NearbySession.TAG_DMSDP

    private fun acceptDmsdp(request: NearbyOutput.SocketRequest, out: Out) {
        val listener = dmsdpListener
        when {
            listener == null -> {
                pendingDmsdpRequests += request
                val opened = listen(SessionChannel.DMSDP_SESSION, config.localIp, 0, null, out)
                dmsdpListener = opened
                dmsdpConn = opened.accept
            }
            listener.state == State.OPEN -> answer(request, listener.port, out)
            else -> pendingDmsdpRequests += request
        }
    }

    private fun answerAll(requests: MutableList<NearbyOutput.SocketRequest>, port: Int, out: Out) {
        val waiting = ArrayList(requests)
        requests.clear()
        for (request in waiting) {
            if (ended) return
            answer(request, port, out)
        }
    }

    private fun answer(request: NearbyOutput.SocketRequest, port: Int, out: Out) {
        val layer = checkNotNull(nearby)
        handleNearby(call(SessionLayer.NEARBY) { layer.accept(request, port) }, out)
    }

    private fun reject(request: NearbyOutput.SocketRequest, why: String, out: Out) {
        diag(SessionLayer.SESSION, "拒绝建 socket 请求（$request）：$why", out)
        val layer = checkNotNull(nearby)
        handleNearby(call(SessionLayer.NEARBY) { layer.reject(request) }, out)
    }

    /** 控制通道被手机关闭：设备会话的监听已经建立并回过端口才继续，否则结束。 */
    private fun onControlClosed(out: Out) {
        val listener = dmsdpListener
        when {
            !authSucceeded -> finish(EndReason.PeerClosed(SessionChannel.CONTROL, "认证完成前"), out)
            listener == null -> finish(EndReason.PeerClosed(SessionChannel.CONTROL, "设备会话还没开始"), out)
            listener.state != State.OPEN || pendingDmsdpRequests.isNotEmpty() ->
                finish(EndReason.PeerClosed(SessionChannel.CONTROL, "设备会话请求还没应答"), out)
            else -> diag(SessionLayer.SESSION, "控制通道被手机关闭，设备会话继续", out)
        }
    }

    // ---------------- auth ----------------

    private fun handleAuth(actions: List<HiCarAuthAction>, out: Out) {
        for (a in actions) {
            if (ended) return
            when (a) {
                is HiCarAuthAction.Send -> write(authConn, a.bytes, out)
                is HiCarAuthAction.HandshakeAnswered -> {
                    authAnswered = true
                    out.add(SessionEvent.AuthStarted(a.mode))
                    a.pinCode?.let { out.add(SessionEvent.ShowPinCode(it)) }
                }
                is HiCarAuthAction.Succeeded -> {
                    sessionKey = a.sessionKey.copyOf()
                    a.sessionKey.fill(0)
                    authSucceeded = true
                    phoneVersion = a.phoneVersion
                    out.add(SessionEvent.Authenticated(a.mode))
                    if (config.desktop?.mode == DesktopMode.MIRROR) {
                        out.add(SessionEvent.MirrorChanged(config.mirror?.initialState))
                    }
                    if (pendingDmsdpRequests.isNotEmpty()) {
                        val waiting = ArrayList(pendingDmsdpRequests)
                        pendingDmsdpRequests.clear()
                        for (request in waiting) acceptDmsdp(request, out)
                    }
                }
                HiCarAuthAction.PairingRequired -> finish(EndReason.AuthFailed(AuthFailure.NotTrusted), out)
                is HiCarAuthAction.Failed -> finish(EndReason.AuthFailed(a.failure), out)
                is HiCarAuthAction.Note -> diag(SessionLayer.AUTH, a.text, out)
            }
        }
    }

    // ---------------- dmsdp ----------------

    private fun feedDmsdp(channel: DmsdpChannel, data: ByteArray, offset: Int, length: Int, now: Long, out: Out) {
        val layer = checkNotNull(dmsdp)
        val wasSecure = mirrorSecure
        handleDmsdp(call(SessionLayer.DMSDP) { layer.feed(channel, data, offset, length, now) }, out)
        if (wasSecure && !mirrorSecure && !ended && watchVideo()) {
            lastVideoFrameAtMillis = now
            repeatedSetups = 0
            consecutiveRecoveryCount = 0
        }
    }

    private fun handleDmsdp(outputs: List<DmsdpOutput>, out: Out) {
        for (o in outputs) {
            if (ended) return
            when (o) {
                is DmsdpAction.Send -> write(dmsdpEndpoint(o.channel), o.bytes, out)
                is DmsdpAction.SendDatagram -> {
                    val udp = keepAlive
                    if (udp != null && udp.state == State.OPEN) out.add(SessionAction.SendDatagram(udp.id, o.bytes))
                }
                DmsdpAction.OpenControlListener -> if (dmsdpControlListener == null) {
                    val opened = listen(SessionChannel.DMSDP_CONTROL, config.localIp, 0, null, out)
                    dmsdpControlListener = opened
                    dmsdpControl = opened.accept
                }
                is DmsdpAction.OpenKeepAliveSocket -> openKeepAlive(o.remotePort, out)
                is DmsdpAction.Connect -> diag(SessionLayer.DMSDP, "文件分享没有启用，忽略连接请求（${o.channel}）", out)
                is DmsdpAction.Close -> close(dmsdpEndpoint(o.channel), out)
                is DmsdpAction.OpenAudioListeners -> openAudioListeners(o.transport == AudioTransport.UDP, out)
                DmsdpAction.CloseAudioTransport -> closeAudio(out)
                DmsdpAction.OpenMicListener -> openMicListener(out)
                DmsdpAction.CloseMicTransport -> closeMic(out)
                is DmsdpEvent.EncryptionEnabled -> out.add(SessionEvent.DeviceSessionReady(o.keepAliveMode))
                is DmsdpEvent.KeepAliveTimeout -> finish(EndReason.KeepAliveTimeout(o.mode), out)
                is DmsdpEvent.DisplayPortAnnounced -> beginHiSight(o.port, out)
                is DmsdpEvent.ServiceStatusChanged -> {
                    diag(SessionLayer.DMSDP, o.toString(), out)
                    if (o.action == SERVICE_ACTION_PAUSE && o.serviceType == SERVICE_TYPE_DISPLAY) {
                        out.add(SessionEvent.ProjectionPaused)
                    }
                }
                is DmsdpEvent.BrandIconRequested ->
                    out.add(SessionEvent.BrandIconRequested(o.format, o.rawPreview))
                is DmsdpEvent.MetaDataAbilityReceived ->
                    out.add(SessionEvent.MetaDataAbilityReceived(o.abilities, o.rawPreview))
                is DmsdpEvent.UserActiveDisconnect ->
                    out.add(SessionEvent.UserActiveDisconnect(o.rawPreview))
                is DmsdpEvent.AppsListReceived ->
                    out.add(SessionEvent.AppsListReceived(o.data, o.rawPreview, o.receiptAction))
                is DmsdpEvent.AppOperationResult ->
                    out.add(SessionEvent.AppOperationResult(o.respCode, o.appPackage, o.description, o.rawPreview))
                is DmsdpEvent.ScreenCastBackgroundChanged ->
                    out.add(
                        SessionEvent.ScreenCastBackgroundChanged(
                            background = o.background,
                            rawPreview = o.rawPreview,
                            form = o.form,
                            respCode = o.respCode,
                            authorized = o.authorized,
                            stringified = o.stringified,
                        ),
                    )
                is DmsdpEvent.FusionManagementMessage ->
                    out.add(SessionEvent.FusionManagementMessage(o.cmdId, o.rawPayload, o.rawBase64, o.replyQueued))
                is DmsdpEvent.FusionSocketPortAnnounced -> {
                    out.add(SessionEvent.FusionSocketPortAnnounced(o.cmdId, o.port, o.rawPayload, o.rawBase64))
                    onFusionSocketPort(o.cmdId, o.port, out)
                }
                is DmsdpEvent.MessageMetaDataReceived ->
                    out.add(
                        SessionEvent.MessageMetaDataReceived(
                            msgType = o.msgType,
                            status = o.status,
                            id = o.id,
                            title = o.title,
                            rawPreview = o.rawPreview,
                            appName = o.appName,
                            mainText = o.mainText,
                            subText = o.subText,
                            optText = o.optText,
                            appPackage = o.appPackage,
                            button1 = o.button1,
                            button2 = o.button2,
                            button3 = o.button3,
                            autoReplied = o.autoReplied,
                        ),
                    )
                is DmsdpEvent.ForegroundAppUpdated ->
                    out.add(SessionEvent.ForegroundAppUpdated(o.status, o.appType, o.appName, o.rawPreview, o.replyPayload))
                is DmsdpEvent.NavRelayReceived ->
                    out.add(SessionEvent.NavRelayReceived(o.address, o.latitude, o.longitude, o.rawPreview, o.replyPayload))
                is DmsdpEvent.CodecAbilityReceived ->
                    out.add(SessionEvent.CodecAbilityReceived(o.isSupport, o.rawPreview))
                is DmsdpEvent.ControlDataHandled ->
                    out.add(SessionEvent.ControlDataHandled(o.type, o.name, o.disposition, o.rawPreview, o.replyPayload))
                is DmsdpEvent.MediaMetadataUpdated ->
                    out.add(SessionEvent.MediaMetadataUpdated(o.title, o.artist, o.playing, o.rawStatus, o.rawPreview))
                is DmsdpEvent.MediaPlaybackStateReceived ->
                    out.add(
                        SessionEvent.MediaPlaybackStateReceived(
                            o.isCanPlayPrevious,
                            o.isCanPlayNext,
                            o.isCanPlay,
                            o.isCanLoopMode,
                            o.isCanFavor,
                            o.isCanSeek,
                            o.loopMode,
                            o.isFavorite,
                            o.rawPreview,
                        ),
                    )
                is DmsdpEvent.PeerDeviceInfo -> {
                    config.desktop?.inspectDevice(o.device, config.traceHiCar)
                    diag(SessionLayer.DMSDP, o.toString(), out)
                    out.add(SessionEvent.PeerDeviceInfoExchanged)
                }
                is DmsdpEvent.MirrorChanged -> {
                    val enteringSecure = o.state.secure && !mirrorSecure
                    mirrorSecure = o.state.secure
                    out.add(SessionEvent.MirrorChanged(o.state, windowUpdate = true))
                    // 不能只在界面吞掉后续输入，否则遮挡前按下的触点或按键会一直留在手机和回控编码器里。
                    val hs = hisight
                    if (enteringSecure && hs != null && !hisightEnded) {
                        handleHiSight(call(SessionLayer.HISIGHT) { hs.releaseInputs() }, out)
                    }
                }
                is DmsdpEvent.UnhandledDeviceData ->
                    out.add(SessionEvent.DeviceData(o.module, o.type, o.data))
                is DmsdpEvent -> diag(SessionLayer.DMSDP, o.toString(), out)
            }
        }
    }

    /** UDP 保活：绑本机地址的临时端口，connect 到设备控制连接的对端（手机）和它给的端口。只开一次。 */
    private fun openKeepAlive(remotePort: Int, out: Out) {
        if (keepAlive != null) return
        val phone = dmsdpControl?.remoteHost ?: return
        val udp = newEndpoint(SessionChannel.KEEPALIVE, Kind.UDP)
        udp.state = State.OPEN
        udp.remoteHost = phone
        keepAlive = udp
        out.add(SessionAction.OpenUdp(udp.id, SessionChannel.KEEPALIVE, config.localIp, phone, remotePort))
    }

    private fun dmsdpEndpoint(channel: DmsdpChannel): Endpoint? = when (channel) {
        DmsdpChannel.SESSION -> dmsdpConn
        DmsdpChannel.CONTROL -> dmsdpControl
        // 文件分享没有启用，不会有这两条连接。
        DmsdpChannel.FILE_CONTROL, DmsdpChannel.FILE_DATA -> null
        DmsdpChannel.AUDIO -> audioListener?.accept
        DmsdpChannel.MIC -> micListener?.accept
    }

    // ---------------- 音频数据会话 ----------------

    /**
     * dmsdp 要为音频数据会话开端口：先关掉上一次的，再在车机 IP 上开数据端口（偶数 P）。
     * SETUP 里写 `client_port=P--1`（第二个是 RTCP 口，写 -1 表示不建），手机先回 200 再连 P。
     */
    private fun openAudioListeners(udp: Boolean, out: Out) {
        closeAudio(out)
        audioAttempts = 0
        audioUdp = udp
        tryAudioPorts(out)
    }

    /** TCP 时开监听；UDP 时绑 UDP 端口收数据报（手机不连，直接往这里发）。 */
    private fun tryAudioPorts(out: Out) {
        audioAttempts++
        val port = AUDIO_PORT_MIN + 2 * config.random.nextInt((AUDIO_PORT_MAX - AUDIO_PORT_MIN) / 2 + 1)
        audioPort = port
        audioUdpHeard = false
        audioListener = if (audioUdp) bindUdp(SessionChannel.AUDIO, config.localIp, port, out) else listen(SessionChannel.AUDIO, config.localIp, port, null, out)
    }

    /** 监听开好了才交回 dmsdp 发 SETUP（先监听、后通告）。 */
    private fun onAudioListening(nowMillis: Long, out: Out) {
        val data = audioListener ?: return
        if (data.state != State.OPEN) return
        val layer = dmsdp ?: return
        handleDmsdp(call(SessionLayer.DMSDP) { layer.audioListenersReady(audioPort, nowMillis) }, out)
    }

    /**
     * 音频的监听或连接出错：端口被占（监听还没开好就失败）换一对端口重试；别的情况只关这一条。
     * 声音的问题都不结束会话。
     */
    private fun onAudioIoError(ep: Endpoint, message: String, nowMillis: Long, out: Out) {
        val layer = dmsdp ?: return
        val listenerFailed = ep === audioListener && ep.state == State.OPENING
        if (listenerFailed) {
            closeAudio(out)
            if (audioAttempts < AUDIO_PORT_ATTEMPTS) {
                diag(SessionLayer.SESSION, "音频端口开不了（$message），换一个端口再试", out)
                tryAudioPorts(out)
            } else {
                handleDmsdp(call(SessionLayer.DMSDP) { layer.audioListenersFailed(message) }, out)
            }
            return
        }
        // UDP 时数据端口本身就是「连接」：收到过数据报之后出错，按数据连接断开处理。
        val connection = ep === audioListener?.accept || (ep === audioListener && ep.kind == Kind.UDP && audioUdpHeard)
        val wasOpen = ep.state == State.OPEN
        close(ep, out)
        diag(SessionLayer.SESSION, "${ep.channel.label}出错（$message），只影响声音", out)
        if (connection && wasOpen) handleDmsdp(call(SessionLayer.DMSDP) { layer.onClosed(DmsdpChannel.AUDIO, nowMillis) }, out)
    }

    private fun closeAudio(out: Out) {
        for (ep in listOf(audioListener?.accept, audioListener)) close(ep, out)
        audioListener = null
        audioPort = 0
    }

    private fun isAudio(ep: Endpoint): Boolean = ep === audioListener || ep === audioListener?.accept

    // ---------------- 麦克风数据会话 ----------------

    /** 手机发来麦克风 SETUP：先关掉上一次的，再在车机 IP 上开一个监听（端口由系统分配），开好才回 200。 */
    private fun openMicListener(out: Out) {
        closeMic(out)
        micListener = listen(SessionChannel.MIC, config.localIp, 0, null, out)
    }

    /** 麦克风的监听或连接出错：只关这一条、告诉 dmsdp，不结束会话。 */
    private fun onMicIoError(ep: Endpoint, message: String, nowMillis: Long, out: Out) {
        val layer = dmsdp ?: return
        val listener = micListener
        if (ep === listener && ep.state == State.OPENING) {
            closeMic(out)
            handleDmsdp(call(SessionLayer.DMSDP) { layer.micListenerFailed(message) }, out)
            return
        }
        val wasOpenConnection = ep === listener?.accept && ep.state == State.OPEN
        close(ep, out)
        diag(SessionLayer.SESSION, "${ep.channel.label}出错（$message），只影响麦克风", out)
        if (wasOpenConnection) handleDmsdp(call(SessionLayer.DMSDP) { layer.onClosed(DmsdpChannel.MIC, nowMillis) }, out)
    }

    private fun closeMic(out: Out) {
        close(micListener?.accept, out)
        close(micListener, out)
        micListener = null
    }

    private fun isMic(ep: Endpoint): Boolean = ep === micListener || ep === micListener?.accept

    // ---------------- hisight ----------------

    /**
     * 手机通告投屏端口：去连业务 20 连接的对端（手机）的这个端口。同一端口重复通告忽略，
     * 换了端口按协议错误结束。
     */
    private fun beginHiSight(port: Int, out: Out) {
        if (hisight != null) {
            if (port == hisightPort) {
                diag(SessionLayer.SESSION, "手机重复通告同一个投屏端口，忽略", out)
            } else {
                finish(EndReason.ProtocolError(SessionLayer.DMSDP, "手机重复通告了不同的投屏端口"), out)
            }
            return
        }
        val key = checkNotNull(sessionKey) { "没有会话密钥" }
        val host = checkNotNull(dmsdpConn?.remoteHost) { "没有业务 20 连接" }
        hisightHost = host
        hisightPort = port
        hisight = layers.hisight(key, sinkAdapter)
        // dmsdp 与 hisight 都已拿到自己的副本，这里不再需要。
        wipeKey()
        out.add(SessionEvent.ProjectionRequested(port))
        hisightControl = connect(SessionChannel.HISIGHT_CONTROL, host, port, out)
    }

    private fun handleHiSight(outputs: List<HiSightOutput>, out: Out, nowMillis: Long = 0L) {
        for (o in outputs) {
            if (ended) return
            when (o) {
                is HiSightOutput.Send -> write(hisightEndpoint(o.channel), o.bytes, out)
                is HiSightOutput.Connect -> when (o.channel) {
                    HiSightChannel.VIDEO -> if (video == null) video = connect(SessionChannel.VIDEO, hisightHost, o.port, out)
                    HiSightChannel.REMOTE_CONTROL -> if (remote == null) {
                        if (video?.state == State.OPEN) {
                            remote = connect(SessionChannel.REMOTE_CONTROL, hisightHost, o.port, out)
                        } else {
                            pendingRemotePort = o.port
                        }
                    }
                    HiSightChannel.CONTROL -> diag(SessionLayer.HISIGHT, "忽略投屏层对控制连接的连接请求", out)
                }
                is HiSightOutput.StreamNegotiated -> {
                    val params = VideoParameters(o.width, o.height, o.fps, o.touchInput, o.keyInput, o.textInput)
                    videoParameters = params
                    out.add(SessionEvent.VideoNegotiated(params))
                }
                HiSightOutput.PlayAccepted -> {
                    if (playAccepted) continue
                    playAccepted = true
                    lastVideoFrameAtMillis = nowMillis
                    lastHiSightRecoveryAtMillis = nowMillis
                    consecutiveRecoveryCount = 0
                    out.add(SessionEvent.PlayAccepted)
                }
                HiSightOutput.ResetMedia -> {
                    close(video, out)
                    close(remote, out)
                    video = null
                    remote = null
                    pendingRemotePort = 0
                    playAccepted = false
                }
                HiSightOutput.CloseAll -> {
                    close(hisightControl, out)
                    close(video, out)
                    close(remote, out)
                }
                is HiSightOutput.Note -> {
                    diag(SessionLayer.HISIGHT, o.text, out)
                    if (o.repeatedSetup && watchVideo() && ++repeatedSetups >= 3 &&
                        nowMillis - lastVideoFrameAtMillis >= 10_000L
                    ) {
                        finish(EndReason.NetworkError(SessionChannel.VIDEO, "重复协商后仍未收到画面，请重新连接"), out)
                        return
                    }
                }
                is HiSightOutput.Ended -> {
                    hisightEnded = true
                    finish(EndReason.ProjectionEnded(o.reason), out)
                }
            }
        }
    }

    private fun feedVideo(data: ByteArray, offset: Int, length: Int, nowMillis: Long, out: Out) {
        val hs = checkNotNull(hisight)
        val before = framesDelivered
        call(SessionLayer.HISIGHT) { hs.feedVideo(data, offset, length) }
        if (framesDelivered > before) {
            lastVideoFrameAtMillis = nowMillis
            consecutiveRecoveryCount = 0
            repeatedSetups = 0
        }
        if (mirrorSecure && length > 0) suppressPartialFrame = hs.hasPartialVideoFrame
        for (gap in videoGaps) {
            diag(SessionLayer.HISIGHT, "视频断档：$gap（手机发送端拥塞时会整批丢掉普通帧），从下一帧接上，解码等关键帧", out)
        }
        videoGaps.clear()
        if (before == 0L && framesDelivered > 0L) {
            out.add(SessionEvent.VideoStarted(videoParameters))
            if (config.mirror != null) mirrorCommand(MirrorCommand.FIRST_FRAME, out)
        }
    }

    /**
     * 投屏控制连接被手机关闭：PLAY 已被接受、视频还在推流时继续收视频，
     * 等视频连接结束再收尾；否则投屏随之结束。
     */
    private fun onHiSightControlClosed(out: Out) {
        if (playAccepted && video?.state == State.OPEN) {
            diag(SessionLayer.SESSION, "投屏控制连接被手机关闭，视频还在推流，继续接收到视频连接结束", out)
            return
        }
        handleHiSight(call(SessionLayer.HISIGHT) { checkNotNull(hisight).onControlClosed() }, out)
    }

    private fun hisightActive() = hisight != null && !hisightEnded

    private fun hisightEndpoint(channel: HiSightChannel): Endpoint? = when (channel) {
        HiSightChannel.CONTROL -> hisightControl
        HiSightChannel.VIDEO -> video
        HiSightChannel.REMOTE_CONTROL -> remote
    }

    // ---------------- 结束 ----------------

    private fun finish(reason: EndReason, out: Out) {
        if (ended) return
        ended = true
        val hs = hisight
        if (hs != null && !hisightEnded) {
            hisightEnded = true
            // 投屏层自己判断还能不能发 TEARDOWN（加密已协商、控制连接还在）；发不出去的写会被丢掉。
            // 出错前已经产生的说明（例如手机的能力选择原文）也在这里交出来，照样写进诊断日志。
            for (o in quietly { hs.shutdown() }) {
                when (o) {
                    is HiSightOutput.Send -> write(hisightEndpoint(o.channel), o.bytes, out)
                    is HiSightOutput.Note -> diag(SessionLayer.HISIGHT, o.text, out)
                    else -> Unit
                }
            }
        }
        val d = dmsdp
        if (d != null) {
            for (o in quietly { d.close() }) {
                if (o is DmsdpAction.Send) write(dmsdpEndpoint(o.channel), o.bytes, out)
            }
        }
        for (ep in listOf(
            hisightControl, video, remote,
            fusionSocket,
            audioListener?.accept, audioListener,
            micListener?.accept, micListener,
            keepAlive, dmsdpControl, dmsdpControlListener, dmsdpConn, dmsdpListener,
            authConn, authListener,
            control, controlListener,
        )) {
            close(ep, out)
        }
        fusionSocket = null
        fusionProbe?.clear()
        fusionProbe = null
        fusionSessionKey?.fill(0)
        fusionSessionKey = null
        wipeKey()
        pendingAuthRequests.clear()
        pendingDmsdpRequests.clear()
        out.add(SessionEvent.Ended(reason))
    }

    /** 收尾时调用各层：已经在结束了，再出错也只能忽略。 */
    private inline fun <T> quietly(block: () -> List<T>): List<T> = try {
        block()
    } catch (e: Exception) {
        emptyList()
    }

    // ---------------- 工具 ----------------

    /**
     * 每个入口的统一外壳：会话已结束时什么都不做；某一层抛协议错误（或编排器自己的缺陷）时按顺序收尾，
     * 不把异常抛给调用方。
     */
    private inline fun session(block: (Out) -> Unit): List<SessionOutput> {
        if (ended) return emptyList()
        val out = Out()
        try {
            block(out)
        } catch (e: MalformedMessageException) {
            finish(EndReason.ProtocolError(activeLayer, e.message ?: "数据格式不对"), out)
        } catch (e: SinkFailure) {
            finish(EndReason.VideoSinkFailed(e.message ?: ""), out)
        } catch (e: Exception) {
            finish(EndReason.InternalError("$activeLayer：${describe(e)}"), out)
        }
        return out.list
    }

    /** 调某一层：记下当前层，出错时用来标明是哪一层。 */
    private inline fun <T> call(layer: SessionLayer, block: () -> T): T {
        activeLayer = layer
        return block()
    }

    private fun newEndpoint(channel: SessionChannel, kind: Kind): Endpoint {
        val ep = Endpoint(ids.next(), channel, kind)
        endpoints[ep.id] = ep
        return ep
    }

    private fun listen(channel: SessionChannel, host: String, port: Int, requireLocal: String?, out: Out): Endpoint {
        val listener = newEndpoint(channel, Kind.LISTENER)
        val accepted = newEndpoint(channel, Kind.TCP)
        listener.accept = accepted
        out.add(SessionAction.Listen(listener.id, channel, host, port, accepted.id, requireLocal,
            if (channel == SessionChannel.CONTROL) null else checkNotNull(control?.remoteHost)))
        return listener
    }

    private fun bindUdp(channel: SessionChannel, host: String, port: Int, out: Out): Endpoint {
        val ep = newEndpoint(channel, Kind.UDP)
        out.add(SessionAction.BindUdp(ep.id, channel, host, port, checkNotNull(control?.remoteHost)))
        return ep
    }

    private fun connect(
        channel: SessionChannel,
        host: String,
        port: Int,
        out: Out,
        localHost: String? = null,
        localPortMin: Int = 0,
        localPortMax: Int = 0,
    ): Endpoint {
        val ep = newEndpoint(channel, Kind.TCP)
        ep.remoteHost = host
        out.add(SessionAction.Connect(ep.id, channel, host, port, localHost, localPortMin, localPortMax))
        return ep
    }

    /** 只往已建立、没关闭的连接写；连接已经没了的写直接丢掉（例如对端先关了连接之后的 TEARDOWN）。 */
    private fun write(ep: Endpoint?, bytes: ByteArray, out: Out) {
        if (ep != null && ep.state == State.OPEN) out.add(SessionAction.Write(ep.id, bytes))
    }

    private fun close(ep: Endpoint?, out: Out) {
        if (ep == null || ep.state == State.CLOSED) return
        ep.state = State.CLOSED
        endpoints.remove(ep.id)
        out.add(SessionAction.Close(ep.id))
    }

    private fun diag(layer: SessionLayer, message: String, out: Out) {
        out.add(SessionEvent.Diagnostic(layer, message))
    }

    private fun wipeKey() {
        sessionKey?.fill(0)
        sessionKey = null
    }

    // ---------------- 融合应用列表加密 TCP socket（二轮探针，严格隔离主流程）----------------

    private fun onFusionSocketPort(cmdId: String, port: Int?, out: Out) {
        if (config.desktop?.mode != DesktopMode.FUSION) return
        if (cmdId != "5") {
            out.add(SessionEvent.FusionSocketDiagnostic("忽略非 cmdId=5 端口通告 (cmdId=$cmdId, port=$port)"))
            return
        }
        if (port == null) {
            out.add(SessionEvent.FusionSocketDiagnostic("type=17 cmdId=5 未解析到顶层有效端口，跳过建连"))
            return
        }
        val plugged = config.isDataTypePlugged(DmsdpSession.TYPE_APPS_LIST) &&
            config.isDataTypePlugged(DmsdpSession.TYPE_MANAGEMENT)
        if (!plugged) {
            out.add(SessionEvent.FusionSocketDiagnostic("规范页 528/17 插头已拔出，阻断融合 cmdId=5 列表 socket 建连 (port=$port)"))
            return
        }
        val phoneHost = dmsdpConn?.remoteHost ?: control?.remoteHost
        val carHost = config.localIp
        val key = fusionSessionKey
        if (phoneHost.isNullOrBlank() || key == null) {
            out.add(
                SessionEvent.FusionSocketDiagnostic(
                    "融合列表 socket(cmdId=5) 缺少手机 IP 或 sessionKey(host=${phoneHost ?: "空"}, key=${key != null})，暂无法建连",
                ),
            )
            return
        }
        closeFusionSocket(out, reason = null)
        fusionSocketCmdId = cmdId
        fusionSocketPort = port
        fusionSocketLocalPort = 0
        fusionProbe = FusionAppSocketProbe(key)
        fusionSocket = connect(
            channel = SessionChannel.FUSION_APP_SOCKET,
            host = phoneHost,
            port = port,
            out = out,
            localHost = carHost,
            localPortMin = FUSION_SOCKET_LOCAL_PORT_MIN,
            localPortMax = FUSION_SOCKET_LOCAL_PORT_MAX,
        )
        out.add(
            SessionEvent.FusionSocketDiagnostic(
                "融合列表加密 socket(cmdId=5) 准备在 $carHost:$FUSION_SOCKET_LOCAL_PORT_MIN..$FUSION_SOCKET_LOCAL_PORT_MAX " +
                    "绑定源端口并回传 cmdId=5，再连手机 $phoneHost:$port（密钥=sessionKey前16字节，AES-GCM优先）",
            ),
        )
    }

    private fun onFusionSocketData(data: ByteArray, offset: Int, length: Int, out: Out) {
        val probe = fusionProbe ?: return
        try {
            val report = probe.feed(data, offset, length)
            out.add(SessionEvent.FusionSocketDataReceived(fusionSocketCmdId, fusionSocketPort, report))
        } catch (e: Throwable) {
            out.add(
                SessionEvent.FusionSocketDiagnostic(
                    "融合列表 socket 解析异常(不影响投屏主流程): ${e.javaClass.simpleName}: ${e.message}",
                ),
            )
        }
    }

    private fun onFusionSocketClosed(out: Out) {
        val cmdId = fusionSocketCmdId
        val port = fusionSocketPort
        val probe = fusionProbe
        if (probe != null) {
            try {
                probe.onEof()?.let { report ->
                    out.add(SessionEvent.FusionSocketDataReceived(cmdId, port, report))
                }
            } catch (e: Throwable) {
                out.add(
                    SessionEvent.FusionSocketDiagnostic(
                        "融合列表 socket EOF 兜底解析异常(不影响投屏主流程): ${e.javaClass.simpleName}: ${e.message}",
                    ),
                )
            }
            probe.clear()
        }
        fusionProbe = null
        fusionSocket = null
        out.add(SessionEvent.FusionSocketDiagnostic("融合列表加密 socket 已关闭 (cmdId=$cmdId, port=$port)，不影响投屏主流程"))
    }

    private fun closeFusionSocket(out: Out, reason: String?) {
        val ep = fusionSocket
        if (ep != null) close(ep, out)
        fusionSocket = null
        fusionProbe?.clear()
        fusionProbe = null
        if (reason != null) out.add(SessionEvent.FusionSocketDiagnostic(reason))
    }

    override fun toString() = "ReceiverSession(已结束=$ended, 认证=$authSucceeded, 投屏=${hisight != null}, 帧=$framesDelivered)"

    private companion object {
        /** 设备服务状态通知（命令 103）的动作：202 是服务暂停（投屏界面上点「车机」图标时，手机对显示服务发这个）。 */
        const val SERVICE_ACTION_PAUSE = 202

        /** 设备服务类型：显示（投屏画面）。 */
        const val SERVICE_TYPE_DISPLAY = 8L
        /** 音频端口从这个范围里挑偶数（本机的选择：RTP 习惯用偶数口，不是协议规定）。 */
        const val AUDIO_PORT_MIN = 20_000
        const val AUDIO_PORT_MAX = 59_998
        const val AUDIO_PORT_ATTEMPTS = 8

        /** 可见且开始播放后连续无完整帧的上限。 */
        const val VIDEO_TIMEOUT_MS = 15_000L

        /** 视频连续无数据达到该时长（毫秒）时触发一次关键帧与续流保活请求。 */
        const val VIDEO_STALL_THRESHOLD_MS = 3_000L

        /** 两次关键帧/续流恢复请求的最小间隔（毫秒）。 */
        const val VIDEO_RECOVERY_COOLDOWN_MS = 3_500L

        /** 单次静默期最多自动重试次数（避免静态画面无限重试；收到完整视频帧立即归零）。 */
        const val MAX_SILENT_RECOVERIES = 3

        /** 融合 cmdId=5 客户端随机绑定的车机源端口区间为 30000..59999。 */
        const val FUSION_SOCKET_LOCAL_PORT_MIN = 30_000
        const val FUSION_SOCKET_LOCAL_PORT_MAX = 59_999

        fun describe(e: Throwable): String = e.javaClass.simpleName + (e.message?.let { "：$it" } ?: "")
    }
}
