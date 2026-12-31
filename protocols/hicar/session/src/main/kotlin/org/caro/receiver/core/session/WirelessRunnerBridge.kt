package org.caro.receiver.core.session

import org.caro.receiver.core.dmsdp.MirrorCommand

import org.caro.receiver.core.dmsdp.audio.CarAudioFocus
import org.caro.receiver.core.hisight.HiSightInput
import java.util.ArrayDeque

/**
 * 用 [SocketRunner] 执行 [WirelessReceiverSession]：[WirelessOutput.Common]（TCP 动作和会话事件）交给执行器，
 * 蓝牙、WiFi 动作和无线事件（[WirelessAction] / [WirelessEvent]）交给 [platform]。
 *
 * 两边严格按会话给出的顺序执行：一批输出里排在 TCP 动作后面的平台输出，要等执行器做完前面那段 TCP 动作再交出
 * （例如收尾时先发完投屏的 TEARDOWN，再拆 WiFi 网络）。做法是把剩下的部分经 [SocketRunner.submit] 排到协议线程上，
 * 排队期间新产生的输出接在后面，不插队。
 *
 * ```
 * val bridge = WirelessRunnerBridge(session) { output -> bluetoothAndWifi.execute(output) }
 * val runner = SocketRunner(bridge, events = { event -> ui.show(event) })
 * bridge.attach(runner)
 * runner.start()
 * // 平台交回蓝牙、WiFi 的结果一律经协议线程（数据要先复制一份）：
 * runner.submit { now -> bridge.onData(id, copy, 0, copy.size, now) }
 * runner.submit { now -> bridge.onWifiNetworkReady(id, network, now) }
 * ```
 *
 * [platform] 在协议线程上调用，里面不要阻塞，也不要直接调本类的方法（结果一律经 `runner.submit` 交回）。
 * 所有方法都在协议线程上串行调用，不是线程安全的。
 */
class WirelessRunnerBridge(
    private val session: WirelessReceiverSession,
    /** 会话怎么开始：默认开蓝牙控制监听等手机（[WirelessReceiverSession.start]）；车机主动回连时传它的 startReconnect。 */
    private val begin: (Long) -> List<WirelessOutput> = session::start,
    private val platform: (WirelessOutput) -> Unit,
) : SessionLogic {
    private var submit: ((Long) -> List<SessionOutput>) -> Unit = { throw IllegalStateException("先调用 attach") }

    /** 还没交出的输出，按会话给出的顺序。 */
    private val backlog = ArrayDeque<WirelessOutput>()
    private var drainScheduled = false

    /** 接上执行器，在 `runner.start()` 之前调用。 */
    fun attach(runner: SocketRunner) {
        submit = { task -> runner.submit(task) }
    }

    /** 测试用：自己提供「排到协议线程上稍后执行」的办法。 */
    internal fun attach(submit: ((Long) -> List<SessionOutput>) -> Unit) {
        this.submit = submit
    }

    override val nextTickAtMillis: Long? get() = session.nextTickAtMillis

    /** 会话结束、而且最后一批输出都交出去了，执行器才收工。 */
    override val isEnded: Boolean get() = session.isEnded && backlog.isEmpty() && !drainScheduled

    override fun start(nowMillis: Long) = route(begin(nowMillis))

    override fun onListening(id: Int, port: Int, nowMillis: Long) = route(session.onListening(id, port, nowMillis))

    override fun onAccepted(id: Int, remoteHost: String, nowMillis: Long) =
        route(session.onAccepted(id, remoteHost, nowMillis))

    override fun onLocalPortBound(id: Int, localPort: Int, nowMillis: Long) =
        route(session.onLocalPortBound(id, localPort, nowMillis))

    override fun onConnected(id: Int, nowMillis: Long) = route(session.onConnected(id, nowMillis))

    override fun onData(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long) =
        route(session.onData(id, data, offset, length, nowMillis))

    override fun onDatagram(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long) =
        route(session.onDatagram(id, data, offset, length, nowMillis))

    override fun onClosed(id: Int, nowMillis: Long) = route(session.onClosed(id, nowMillis))

    override fun onIoError(id: Int, message: String, nowMillis: Long) = route(session.onIoError(id, message, nowMillis))

    override fun onTick(nowMillis: Long) = route(session.onTick(nowMillis))

    override fun stop(nowMillis: Long) = route(session.stop(nowMillis))

    /** 平台建好了网络，见 [WirelessReceiverSession.onWifiNetworkReady]。 */
    fun onWifiNetworkReady(id: Int, network: WifiNetwork, nowMillis: Long): List<SessionOutput> =
        route(session.onWifiNetworkReady(id, network, nowMillis))

    /** 发触摸或按键，见 [WirelessReceiverSession.sendInput]；在协议线程上调用，例如 `runner.submit { bridge.sendInput(input) }`。 */
    fun sendInput(input: HiSightInput): List<SessionOutput> {
        if (backlog.isEmpty() && !drainScheduled) return session.sendInputDirect(input)
        return route(session.sendInput(input))
    }

    /** 把车机的音频焦点变化告诉手机，见 [WirelessReceiverSession.sendAudioFocus]；在协议线程上调用。 */
    fun sendAudioFocus(change: CarAudioFocus): List<SessionOutput> = route(session.sendAudioFocus(change))

    /** 送一块车机麦克风声音，见 [WirelessReceiverSession.sendMicAudio]；在协议线程上调用。 */
    fun sendMicAudio(data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> =
        route(session.sendMicAudio(data, offset, length, nowMillis))

    /** 把车机昼夜模式同步给 HiCar 手机，见 [WirelessReceiverSession.sendDayNightMode]；在协议线程上调用。 */
    fun sendDayNightMode(night: Boolean): List<SessionOutput> = route(session.sendDayNightMode(night))

    fun sendDrivingMode(drivingMode: Int, allowWhenUnplugged: Boolean = false): List<SessionOutput> =
        route(session.sendDrivingMode(drivingMode, allowWhenUnplugged))

    fun sendBrandIconPng(pngBytes: ByteArray): List<SessionOutput> = route(session.sendBrandIconPng(pngBytes))

    fun sendNavFocusPolicy(policy: Int = 2): List<SessionOutput> = route(session.sendNavFocusPolicy(policy))

    fun sendNavFocus(navFocus: String): List<SessionOutput> = route(session.sendNavFocus(navFocus))

    fun sendCallAvailable(available: Boolean): List<SessionOutput> = route(session.sendCallAvailable(available))

    fun sendServiceChannelInfo(
        permission: String,
        carBrand: String,
        carModel: String,
        version: String,
    ): List<SessionOutput> = route(session.sendServiceChannelInfo(permission, carBrand, carModel, version))

    fun sendServiceChannelDataToApp(dataToApp: String): List<SessionOutput> =
        route(session.sendServiceChannelDataToApp(dataToApp))

    fun sendServiceChannelResponse(
        sessionId: String,
        result: String,
        responseInfo: String = "",
        channelInfo: String = "",
    ): List<SessionOutput> = route(session.sendServiceChannelResponse(sessionId, result, responseInfo, channelInfo))

    fun sendNetServiceRequest(enable: Boolean, allowWhenUnplugged: Boolean = false): List<SessionOutput> =
        route(session.sendNetServiceRequest(enable, allowWhenUnplugged))

    fun sendShortcutKey(keyCode: String, allowWhenUnplugged: Boolean = false): List<SessionOutput> =
        route(session.sendShortcutKey(keyCode, allowWhenUnplugged))

    /** null 表示未生成按键包。排队成功时 route 也可能返回空列表，不能再补发 UIBC。 */
    fun sendVirtualKeyEvent(actionCode: Int, onWritten: (() -> Unit)? = null): List<SessionOutput>? =
        session.sendVirtualKeyEvent(actionCode, onWritten).takeIf { it.isNotEmpty() }?.let(::route)

    fun sendMediaControl(
        command: String,
        seekPositionMs: Long? = null,
        progressPercentage: Double? = null,
    ): List<SessionOutput> = route(session.sendMediaControl(command, seekPositionMs, progressPercentage))

    fun sendMediaPlaybackStateQuery(
        action: String = org.caro.receiver.core.dmsdp.DmsdpSession.MEDIA_PLAYBACK_STATE_ACTION_REGISTER,
        allowWhenUnplugged: Boolean = false,
    ): List<SessionOutput> = route(session.sendMediaPlaybackStateQuery(action, allowWhenUnplugged))

    fun sendSensorData(
        timestampMs: Long,
        speedKmh: Int? = null,
        illuminationLx: Pair<Int, Int>? = null,
        acc: Triple<Double, Double, Double>? = null,
        gry: Triple<Double, Double, Double>? = null,
    ): List<SessionOutput> = route(session.sendSensorData(timestampMs, speedKmh, illuminationLx, acc, gry))

    fun sendCodecBlocking(blocking: Boolean, allowWhenUnplugged: Boolean = false): List<SessionOutput> =
        route(session.sendCodecBlocking(blocking, allowWhenUnplugged))

    fun sendMetaDataAbilityRequest(
        abilityMask: Int = org.caro.receiver.core.dmsdp.DmsdpSession.META_ABILITY_DEFAULT_MASK,
        allowWhenUnplugged: Boolean = false,
    ): List<SessionOutput> = route(session.sendMetaDataAbilityRequest(abilityMask, allowWhenUnplugged))

    fun sendAppsListRequest(
        requestCaller: String,
        requestData: String = org.caro.receiver.core.dmsdp.DmsdpSession.APPS_LIST_REQUEST_ALL,
        requestCode: Int? = org.caro.receiver.core.dmsdp.DmsdpSession.APPS_LIST_REQUEST_CODE_NO_CACHE,
    ): List<SessionOutput> = route(session.sendAppsListRequest(requestCaller, requestData, requestCode))

    fun sendAppOperation(
        appPackage: String,
        action: String = org.caro.receiver.core.dmsdp.DmsdpSession.APP_OP_ACTION_START,
    ): List<SessionOutput> = route(session.sendAppOperation(appPackage, action))

    /** 向 HiCar 手机发送专用语音唤醒指令，见 [WirelessReceiverSession.sendVoiceWakeup]；在协议线程上调用。 */
    fun sendVoiceWakeup(start: Boolean = true): List<SessionOutput> = route(session.sendVoiceWakeup(start))

    /** 发送通用设备控制数据（如 HiCar 融合桌面通道）；在协议线程上调用。 */
    fun sendMirror(command: MirrorCommand): List<SessionOutput> = route(session.sendMirror(command))

    fun sendDeviceData(module: Long, type: Int, data: ByteArray): List<SessionOutput> =
        route(session.sendDeviceData(module, type, data))

    fun setProjectionVisible(visible: Boolean, nowMillis: Long): List<SessionOutput> =
        route(session.setProjectionVisible(visible, nowMillis))

    /** 请求 HiSight 投屏通道发送关键帧刷新与续流提示；在协议线程上调用。 */
    fun requestVideoRecovery(nowMillis: Long): List<SessionOutput> =
        route(session.requestVideoRecovery(nowMillis))

    /** 拥塞/全景共存时的纯码率提示（bit/s，绝不改变分辨率）；在协议线程上调用。 */
    fun requestVideoBitrate(bitrateBps: Int): List<SessionOutput> =
        route(session.requestVideoBitrate(bitrateBps))

    private fun route(outputs: List<WirelessOutput>): List<SessionOutput> {
        if (outputs.isEmpty() && backlog.isEmpty()) return emptyList()
        if (outputs.isNotEmpty()) backlog.addAll(outputs)
        return if (drainScheduled) emptyList() else drain()
    }

    /**
     * 交出开头连续的平台输出，再把紧接着的一段 TCP 输出交给执行器；后面还有就排一个任务，
     * 等执行器做完这段再从这里继续。
     */
    private fun drain(): List<SessionOutput> {
        while (true) {
            val head = backlog.peekFirst() ?: return emptyList()
            if (head is WirelessOutput.Common) break
            backlog.removeFirst()
            platform(head)
        }
        val common = ArrayList<SessionOutput>()
        while (true) {
            val head = backlog.peekFirst() as? WirelessOutput.Common ?: break
            backlog.removeFirst()
            common += head.output
        }
        if (backlog.isNotEmpty()) {
            drainScheduled = true
            submit {
                drainScheduled = false
                drain()
            }
        }
        return common
    }

    override fun toString() = "WirelessRunnerBridge($session, 待交出 ${backlog.size})"
}
