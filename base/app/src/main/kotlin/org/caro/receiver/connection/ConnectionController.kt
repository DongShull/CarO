package org.caro.receiver.connection

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import org.caro.receiver.AppIntents
import org.caro.receiver.IdentityLoader
import org.caro.receiver.audio.AudioOutput
import org.caro.receiver.audio.MicInput
import org.caro.receiver.audio.MicPermission
import org.caro.receiver.platform.vehicleui.DrivingReporter
import org.caro.receiver.vehicle.VehicleBridge
import org.caro.receiver.connection.stack.UsbSocketRunner
import org.caro.receiver.core.auth.AuthFailure
import org.caro.receiver.core.common.identity.IdentityAssets
import org.caro.receiver.core.hisight.AccessUnit
import org.caro.receiver.core.hisight.AccessUnitSink
import org.caro.receiver.core.nearby.NearbySession
import org.caro.receiver.core.session.EndReason
import org.caro.receiver.core.session.ReceiverConfig
import org.caro.receiver.core.session.ReceiverSession
import org.caro.receiver.core.session.SessionEvent
import org.caro.receiver.core.session.SessionAction
import org.caro.receiver.core.session.SessionOutput
import org.caro.receiver.core.session.SocketRunner
import org.caro.receiver.core.session.VideoParameters
import org.caro.receiver.protocolhost.FusionAppCache
import org.caro.receiver.protocolhost.FusionMessageItem
import org.caro.receiver.protocolhost.ProtocolDataGrants
import org.caro.receiver.protocolhost.Message531Decision
import org.caro.receiver.trust.SessionTrustStore
import org.caro.receiver.protocolhost.FusionDesktopController
import org.caro.receiver.protocolhost.ProtocolNavigationKeys
import org.caro.receiver.protocolhost.FusionPresentation
import org.caro.receiver.protocolhost.FusionProbeLogger
import org.caro.receiver.protocolhost.FusionListRequests
import org.caro.receiver.protocolhost.MirrorController
import org.caro.receiver.projection.api.MirrorPresentation
import org.caro.receiver.core.session.DesktopMode
import org.caro.receiver.projection.api.MirrorSize
import org.caro.receiver.projection.api.ProjectionInput
import org.caro.receiver.projection.toHiSightInput
import org.caro.receiver.core.session.DesktopSession
import org.caro.receiver.diagnostics.ConnectStageTracer
import org.caro.receiver.diagnostics.DiagnosticDecisionLog
import org.caro.receiver.input.MediaKeys
import org.caro.receiver.input.TouchInputCoalescer
import org.caro.receiver.platform.log.Log
import org.caro.receiver.platform.media.CongestionBitrateController
import org.caro.receiver.platform.media.ThreadBoost
import org.caro.receiver.platform.media.VideoDecoder
import org.caro.receiver.platform.media.VideoStats
import org.caro.receiver.platform.net.NtbPort
import org.caro.receiver.platform.net.VpnConsent
import org.caro.receiver.platform.usb.PhoneUsbMode
import org.caro.receiver.platform.usb.UsbDescriber
import org.caro.receiver.platform.usb.UsbStage
import org.caro.receiver.platform.usb.WiredNetwork
import org.caro.receiver.platform.usb.WiredSession
import org.caro.receiver.platform.usb.WiredEndReason
import org.caro.receiver.platform.usb.WiredSessionConfig
import org.caro.receiver.platform.usb.WiredState
import org.caro.receiver.platform.usb.WiredTimeouts
import org.caro.receiver.settings.AppSettings
import org.caro.receiver.settings.AudioPreferences
import org.caro.receiver.settings.ClarityPreferences
import org.caro.receiver.settings.VideoPreferences
import org.caro.receiver.settings.WiredNetworkPreferences
import org.caro.receiver.settings.WiredRoute
import org.caro.receiver.settings.WiredRoutePolicy
import org.caro.receiver.trust.FileTrustStore
import org.caro.receiver.trust.TrustStoreCorruptException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import androidx.compose.runtime.Stable

/**
 * 有线投屏的总调度：一次连接从开始到收尾、拔线重插的闸门、界面状态。进程内唯一（应用对象持有），
 * 有连接要求期间由前台服务 [ConnectionService] 保活，切到后台也不断。
 *
 * 一次连接里各零件的接线顺序：
 * 1. 读身份资产、查 VPN 授权、打开信任库、定蓝牙地址和画布、选控制端口，建 [ReceiverConfig]（声明接受触摸）；
 * 2. 起前台服务；用 [SocketRunner] 跑 [ReceiverSession]：控制监听绑通配地址，只接受连到车机 IP 的连接；
 * 3. 收到 ControlListening(端口) 后，用 nearby 按这个端口和配置里同一个蓝牙地址生成 carInfo，开 [WiredSession] 等手机
 *    （监听事先绑在通配地址上，网卡就绪时不用再绑）；
 * 4. 收到 VideoNegotiated 时在协议线程上建 [VideoDecoder] 接到会话的视频回调，之后每帧同步送进解码器；
 * 5. 会话事件、有线状态映射成 [ConnectionSignal]，归并成 [state] 给界面。
 *
 * 收尾（不管哪头先结束，都要带走另一头）：执行器 close（趁链路还在发 TEARDOWN、关全部连接）→ 解码器 close →
 * 稍等让最后几个包经 USB 发出 → 有线会话 stop → 等到它报 Ended 才算结束，之后才能开下一次
 * （同一进程同时只能有一个有线会话）。界面显示最先结束的那一头的原因。
 *
 * 发过 carInfo 的连接结束后不立刻重开：手机约 1.5 秒后才退回普通状态，这时发 carInfo 它不理。
 * 要用户拔线等 5 秒再插，手机离开够久后自动开始下一次（[ReplugGate]）。
 *
 * 线程：除 [sendInput]（主线程，直接投到协议线程）外，调度都在自己的 [HandlerThread] 上串行执行；
 * 公开方法可以在任意线程调用。
 */
@Stable
class ConnectionController(context: Context) {

    /** 前台服务监听：要不要留在前台、通知内容要不要更新。在主线程上回调。 */
    fun interface HostListener {
        fun onControllerChanged()
    }

    private val app: Context = context.applicationContext ?: context
    private val settings = AppSettings(app)
    private val dataGrants = ProtocolDataGrants(app)
    private val worker = HandlerThread("CarO-Connection").also { it.start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val usbManager = app.getSystemService(Context.USB_SERVICE) as? UsbManager
    /** 信任库目录：不参与备份的应用私有目录。第一次取会建目录，所以留到调度线程上用到时再取。 */
    private val trustDir by lazy { File(app.noBackupFilesDir, FileTrustStore.DIRECTORY_NAME) }

    private val mutableState = MutableStateFlow(ConnectionUiState())

    /** 界面看的连接状态。 */
    val state: StateFlow<ConnectionUiState> = mutableState.asStateFlow()

    private val mutableMirror = MutableStateFlow<MirrorPresentation?>(null)
    internal val mirrorWindow = mutableMirror.asStateFlow()

    private val mutableFusion = MutableStateFlow<FusionPresentation?>(null)
    internal val fusionWindow = mutableFusion.asStateFlow()

    internal fun mirrorAction(id: Int, resolution: MirrorSize?) = post {
        attempt?.takeUnless { it.tearingDown }?.mirror?.userAction(id, resolution)
        (app as? org.caro.receiver.CaroApp)?.syncMirrorOverlay("有线镜像本地操作")
    }

    internal fun fusionShowOverlay(id: Int) = post {
        Log.i(TAG, "[$id] [点击] 融合 收起投屏并回融合页 当前投屏=${mutableFusion.value?.projectionSource}")
        attempt?.takeUnless { it.tearingDown || it.finished }?.fusion?.showOverlay(id)
    }

    internal fun fusionShowProjection(id: Int) {
        Log.i(TAG, "[$id] [点击] 融合 进入 HiCar 当前投屏=${mutableFusion.value?.projectionSource}")
        fusionLaunchApp(id, FusionDesktopController.HICAR_DESKTOP_PACKAGE)
    }

    internal fun fusionRefreshApps(id: Int) = post {
        Log.i(TAG, "[$id] [点击] 融合 刷新列表 当前投屏=${mutableFusion.value?.projectionSource}")
        val current = attempt?.takeUnless { it.tearingDown || it.finished } ?: return@post
        if (current.id != id) return@post
        if (!current.listRequests.started && !current.fusion.listLoaded) {
            current.fusion.notifyWaitingForHandshake(id)
            return@post
        }
        if (current.config.desktop?.fusionActive != true) return@post
        if (current.fusion.listLoaded) {
            sendApps528ListRequest(current, "融合页手动刷新")
        } else {
            // 自动请求采用 SDK 无缓存格式，手动重试用开发指南中的两字段请求。
            sendApps528ListRequest(current, "手动刷新（两字段）", requestCode = null)
        }
    }

    internal fun fusionSaveOrder(id: Int, packages: List<String>) = post {
        attempt?.takeUnless { it.tearingDown || it.finished }?.fusion?.saveOrder(id, packages)
    }

    internal fun fusionLaunchApp(id: Int, appPackage: String) = post {
        Log.i(TAG, "[$id] [点击] 融合 打开应用 $appPackage 当前投屏=${mutableFusion.value?.projectionSource}")
        val current = attempt?.takeUnless { it.tearingDown || it.finished } ?: return@post
        if (current.id != id || appPackage.isBlank()) return@post
        current.fusion.requestLaunch(appPackage) { launch -> sendApp529Operation(current, appPackage, launch) }
    }

    internal fun fusionDismissNavRelay(id: Int) = post {
        val current = attempt?.takeUnless { it.tearingDown || it.finished } ?: return@post
        if (current.id != id) return@post
        current.fusion.dismissNavRelay()
    }

    /** 融合桌面 531 授权/弹框消息用户点击按钮后的官方 MessageDataResp 回包入口。 */
    internal fun fusionReply531Message(
        id: Int,
        message: FusionMessageItem,
        buttonIndex: Int,
        buttonLabel: String,
    ) = post {
        val current = attempt?.takeUnless { it.tearingDown || it.finished } ?: return@post
        val state = mutableFusion.value ?: return@post
        if (current.id != id || state.attempt != id || message !in state.messages) return@post
        current.fusion.dismissMessage531(message.id)
        if (dataGrants.rememberChoice(current.sessionTrust.sessionPeer, message, buttonIndex, buttonLabel)) {
            Log.i(TAG, "[$id] 531 已记住本配对手机的数据访问授权")
        }
        send531Choice(current, message.id, message.type, buttonIndex, buttonLabel, remembered = false)
    }

    private fun send531Choice(
        current: Attempt,
        messageId: Int,
        messageType: Int?,
        buttonIndex: Int,
        buttonLabel: String,
        remembered: Boolean,
    ) {
        val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(531)
        val replyJson = org.caro.receiver.protocolhost.FusionMessage531Parser.buildRespJson(
            id = messageId,
            type = messageType,
            clickedButtonIndex = buttonIndex,
        )
        if (plugged) {
            val payload = replyJson.encodeToByteArray()
            current.post {
                val outputs = current.session.sendDeviceData(1L, 531, payload)
                FusionProbeLogger.recordFusion531UserAction(
                    TAG, current.id, messageId, messageType, buttonIndex, buttonLabel, remembered = remembered,
                    plugged = true, replyJson = replyJson, replyQueued = outputs.any { it is SessionAction.Write },
                )
                outputs
            }
        } else {
            FusionProbeLogger.recordFusion531UserAction(
                TAG, current.id, messageId, messageType, buttonIndex, buttonLabel, remembered = remembered,
                plugged = false, replyJson = replyJson, replyQueued = false,
            )
        }
    }

    /** 融合桌面 529 应用启动发送入口。 */
    internal fun sendFusionAppStart(appPackage: String) = post {
        val current = attempt?.takeUnless { it.tearingDown || it.finished } ?: return@post
        if (appPackage.isBlank()) return@post
        current.fusion.requestLaunch(appPackage) { launch -> sendApp529Operation(current, appPackage, launch) }
    }

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（发送端报告状态对不上、或回控刚就绪时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    /** 前台服务应该在前台：用户要求连接期间为 true。 */
    @Volatile
    var wantsForeground: Boolean = false
        private set

    /** 前台服务真的进了前台（服务自己报）。开机静默连接据此判断后台等待建立起来没有。 */
    @Volatile
    var serviceInForeground: Boolean = false
        internal set

    private val hostListeners = CopyOnWriteArrayList<HostListener>()

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    /** 用户要求连接（从开始到停止，含等拔线重插）。 */
    private var connectionWanted = false

    /** 用户在手机插着时点了「停止」：界面回到前台时不再自动开始（见 [startIfPlugged]）。只在 [handler] 线程上读写。 */
    private var stoppedWhilePlugged = false
    @Volatile
    private var attempt: Attempt? = null
    private var attemptCounter = 0
    private val teardownExecutor = java.util.concurrent.Executors.newCachedThreadPool { r ->
        Thread(r, "CarO-Wired-Teardown").apply { isDaemon = true }
    }
    private val gate = ReplugGate(REPLUG_ABSENT_MS)
    private var gatePolling = false

    /** 发触摸用，主线程读。 */
    @Volatile
    private var inputTarget: Attempt? = null

    // ---------------------------------------------------------------- 对外操作（任意线程）

    /** 首页「开始」。 */
    fun start() = post {
        stoppedWhilePlugged = false
        onStartRequest(StartTrigger.BUTTON)
    }

    /** 应用被「设备接入」拉起（插线）。手机重新枚举也会走到这里，按 [StartPolicy] 忽略。 */
    fun onUsbAttached() = post {
        // 闸门关着时的「接入」多半是手机切换模式的重新枚举（例如用户点了停止之后手机退回普通状态），不算重新插线。
        if (gateOpen()) stoppedWhilePlugged = false
        onStartRequest(StartTrigger.USB_ATTACH)
    }

    /**
     * 这次「设备接入」算不算真的插上了手机：没在连接，闸门开着（这次插入没用过，或手机拔下够久）。手机切换模式时的
     * 重新枚举闸门关着，不算。结果在主线程回调。
     */
    fun checkPlug(result: (Boolean) -> Unit) = post {
        val real = attempt == null && !connectionWanted && gateOpen()
        mainHandler.post { result(real) }
    }

    /**
     * 界面回到前台时：手机插着、没在连接、闸门开着、用户也没在这次插入上点过「停止」，就在主线程上调 [start]（当作刚插上）。
     */
    fun startIfPlugged(start: () -> Unit) = post {
        if (!phonePresent()) {
            stoppedWhilePlugged = false
            return@post
        }
        if (attempt == null && !connectionWanted && !stoppedWhilePlugged && gateOpen()) {
            Log.i(TAG, "界面回到前台时手机插着：当作刚插上")
            mainHandler.post(start)
        }
    }

    /** 车机上插着华为 / 荣耀手机（首页据此给出「连接插着的手机」）。任意线程可调。 */
    fun phonePlugged(): Boolean = phonePresent()

    /** 等拔线重插时，用户坚持马上再试（例如手机其实已经换过）。 */
    fun retryNow() = post {
        if (attempt != null) return@post
        gate.disarm()
        connectionWanted = true
        beginAttempt()
    }

    /** 首页「停止」：本次连接按顺序收尾，不再自动重连。 */
    fun stop() = post {
        connectionWanted = false
        // 手机还插着时用户点了停止：这次插入不再自动开始，拔下重插（或点开始）再说。
        stoppedWhilePlugged = phonePresent()
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current == null) {
            releaseForeground()
            return@post
        }
        Log.i(TAG, "用户停止第 ${current.id} 次连接")
        current.causes.onUserStop()
        teardown(current)
    }

    /** 界面那边就开始不了（例如用户没同意 VPN 授权）。 */
    fun reportBlocked(notice: Notice) = post {
        if (attempt == null) block(notice)
    }

    /** 用户确认清除损坏的配对记录：把文件改名留存，然后重新开始。 */
    fun resetTrustStoreAndStart() = post {
        if (attempt != null) return@post
        try {
            FileTrustStore.setAside(trustDir, System.currentTimeMillis())?.let {
                Log.w(TAG, "损坏的配对记录已改名留存为 ${it.name}，之后手机要重新配对")
            }
        } catch (e: IOException) {
            block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
            return@post
        }
        gate.disarm()
        connectionWanted = true
        beginAttempt()
    }

    /** 向正在进行的 HiCar 有线会话实时同步车机昼夜模式（module 1 / type 501）。同值自动去重；[force] 用于 501 重插时强制同步。 */
    fun setNightMode(night: Boolean, force: Boolean = false) {
        val current = inputTarget ?: return
        if (current.tearingDown || current.finished) return
        val mode = if (night) "night" else "day"
        val rawDesc = "Palette.dark=$night"
        val translatedDesc = "dayNightMode=$mode"
        if (!org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(501)) {
            current.lastNightModeSent = null
            Log.i(TAG, "[${current.id}] BLOCKED(插头已拔出) module=1 type=501 $rawDesc -> $translatedDesc 未发给手机")
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                501,
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                "插头已拔出：已感知 $rawDesc -> $translatedDesc，未发给手机",
                stepRaw = rawDesc,
                stepTranslated = translatedDesc,
                stepSend = "已阻断（插头已拔出，未发 {\"dayNightMode\":\"$mode\"}）",
                stepAck = "未发送（插头断开）",
            )
            return
        }
        if (!force && current.lastNightModeSent == night) return
        current.lastNightModeSent = night
        current.post {
            runCatching { current.session.sendDayNightMode(night) }.getOrElse { emptyList() }
        }
        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
            501,
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
            "SEND dayNightMode=$mode${if (force) " (重插同步)" else ""}",
            stepRaw = rawDesc,
            stepTranslated = translatedDesc,
            stepSend = "已发送 {\"dayNightMode\":\"$mode\"}",
            stepAck = "单向通知（官方无 ACK）",
        )
        Log.i(TAG, "[${current.id}] 同步车机昼夜模式到 HiCar 有线会话：${if (night) "夜间" else "日间"}${if (force) "（重插同步）" else ""}")
    }

    fun sendNavigationKey(keyCode: Int): Boolean {
        val current = inputTarget ?: return false
        if (current.tearingDown) return false
        val fusionActive = current.config.desktop?.fusionActive == true
        val fusionSource = mutableFusion.value?.takeIf { it.attempt == current.id }?.projectionSource
        current.post {
            if (inputTarget !== current || current.tearingDown || current.finished) emptyList()
            else current.navigationKeys.press(keyCode, fusionActive, fusionSource)
        }
        return true
    }

    /**
     * 投屏视图换算好的触摸（主线程）。回控就绪前不发；高频同指 MOVE 经 [TouchInputCoalescer] 合并，
     * 通过 [Attempt.post] 投递到当前活跃执行器（TUN 或免 VPN 用户态协议栈）。
     */
    fun sendInput(input: ProjectionInput) {
        val current = inputTarget ?: return
        if (!current.inputReady) return
        if (!current.touchCoalescer.offer(input)) return
        val downAt = if (input is ProjectionInput.Touch && input.action == ProjectionInput.Touch.Action.DOWN &&
            current.config.desktop?.mirrorActive == true
        ) SystemClock.elapsedRealtime() else null
        current.post {
            val dispatchedAt = if (downAt != null) SystemClock.elapsedRealtime() else 0L
            var batch: MutableList<SessionOutput>? = null
            var single: List<SessionOutput>? = null
            current.touchCoalescer.drain { item ->
                val outputs = try {
                    current.session.sendInput(item.toHiSightInput())
                } catch (e: IllegalStateException) {
                    // 两边的按下状态对不上（例如回控就绪前的按下没发出去）：清本地状态，下一次按下重新开始。
                    Log.d(TAG, "触摸状态对不上，清掉重来：${e.message}")
                    mutableTouchResets.update { it + 1 }
                    emptyList()
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "触摸不合法，丢弃：${e.message}")
                    emptyList()
                }
                if (outputs.isNotEmpty()) {
                    if (batch != null) {
                        batch!!.addAll(outputs)
                    } else if (single == null) {
                        single = outputs
                    } else {
                        batch = ArrayList<SessionOutput>(single!!.size + outputs.size).apply {
                            addAll(single!!)
                            addAll(outputs)
                        }
                        single = null
                    }
                }
            }
            val result = batch ?: single ?: emptyList()
            if (downAt == null) result else current.mirror.traceTouchBatch(result, downAt, dispatchedAt)
        }
    }

    fun addHostListener(listener: HostListener) {
        hostListeners += listener
    }

    fun removeHostListener(listener: HostListener) {
        hostListeners -= listener
    }

    /** 前台服务起不来（例如安卓 14 起前台服务的前置条件不满足）。 */
    fun onServiceStartFailed(message: String) = post {
        wantsForeground = false
        connectionWanted = false
        val current = attempt
        if (current == null) {
            block(Notice.StartFailed(message))
        } else {
            current.causes.onFailure(message)
            apply(ConnectionSignal.StopRequested)
            teardown(current)
        }
    }

    /** 前台服务不是自己要退出、却被销毁了：没有保活，停掉连接。 */
    fun onServiceDestroyed() = post {
        if (!wantsForeground) return@post
        Log.w(TAG, "前台服务被系统结束，停止连接")
        wantsForeground = false
        connectionWanted = false
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current != null) {
            current.causes.onUserStop()
            teardown(current)
        }
    }

    // ---------------------------------------------------------------- 开始

    private fun onStartRequest(trigger: StartTrigger) {
        val decision = StartPolicy.decide(trigger, connectionWanted || attempt != null, gateOpen())
        Log.i(TAG, "开始请求（$trigger）：$decision")
        when (decision) {
            StartDecision.IGNORE -> Unit
            StartDecision.START -> {
                gate.disarm()
                connectionWanted = true
                beginAttempt()
            }
            StartDecision.WAIT_FOR_REPLUG -> {
                connectionWanted = true
                if (!requestForeground()) {
                    block(Notice.StartFailed(FOREGROUND_FAILED))
                    return
                }
                apply(ConnectionSignal.ReplugWaiting(unplugged = gate.phoneAway))
                ensureGatePolling()
            }
        }
    }

    private fun beginAttempt() {
        if (attempt != null) return
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return block(Notice.IdentityMissing)
            is IdentityLoader.Result.Invalid -> return block(Notice.IdentityInvalid(loaded.reason))
        }
        // 有线路由在此算一次并存进 Attempt.route：自动档无 VPN 授权时自动降级到免 VPN 用户态协议栈。
        val vpnGranted = VpnConsent.isGranted(app)
        val wiredRoute = WiredRoutePolicy.decide(WiredNetworkPreferences(app).mode, vpnGranted)
        Log.i(TAG, "VPN 授权：${if (vpnGranted) "有" else "无"}；有线方式：${wiredRoute.reason}")
        if (!wiredRoute.userStack) {
            when (val consent = VpnConsent.check(app)) {
                VpnConsent.Status.Granted -> Unit
                is VpnConsent.Status.NeedsUserConsent -> return block(Notice.VpnConsentRequired)
                is VpnConsent.Status.Unavailable -> return block(Notice.VpnUnavailable(consent.reason))
            }
        }
        val trustStore = try {
            FileTrustStore.open(trustDir)
        } catch (e: TrustStoreCorruptException) {
            return block(Notice.TrustStoreCorrupt(e.message ?: ""))
        } catch (e: IOException) {
            return block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
        }
        (app as? org.caro.receiver.CaroApp)?.awaitBluetoothPreProbe()
        val bluetooth = BluetoothAddressPolicy.choose(DeviceInfo.systemBluetoothAddress(app), settings.manualBluetoothAddress)
        DiagnosticDecisionLog.decisionIfChanged(
            "wired_bt_mac",
            "有线蓝牙 MAC 决策：来源=${bluetooth.source}，地址=${bluetooth.address}",
        )
        val fullScreen = settings.fullScreen
        val screenSpec = DisplayArea.screenFor(app, fullScreen)
        val display = try {
            DisplayPlan.resolve(screenSpec, ResolutionChoice.Auto, settings.fps, settings.uiScalePercent)
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("屏幕参数不对：${e.message}"))
        }
        DisplayArea.activeFullScreen = fullScreen
        val clarity = ClarityPreferences(app).clarity
        DiagnosticDecisionLog.decisionIfChanged(
            "wired_plan",
            "有线档位与路由决策：模式=${WiredNetworkPreferences(app).mode}(userStack=${wiredRoute.userStack})，" +
                "屏幕=${screenSpec.width}x${screenSpec.height}@${screenSpec.autoFps}fps/${screenSpec.densityDpi}dpi，" +
                "画布=${display.width}x${display.height}@${display.fps}fps/dpi=${display.dpi}(缩放=${settings.uiScalePercent}%)，" +
                "清晰度=${clarity.key}(码率=${VideoClarity.describe(clarity.bitrate)})",
        )
        val port = try {
            pickControlPort()
        } catch (e: IOException) {
            return block(Notice.StartFailed("找不到能用的端口：${e.message}"))
        }
        val (brandIdentity, brandSource) = org.caro.receiver.settings.BrandProfileStore.resolveIdentity(app, identity)
        val resolvedModel = org.caro.receiver.settings.ModelIdPolicy.resolve(brandIdentity, settings.modelIdOverride)
        val effectiveIdentity = resolvedModel.identity
        Log.i(TAG, "有线连接 ModelId=${resolvedModel.modelId} 来源=${resolvedModel.source}")
        val audio = AudioPreferences(app).toSettings()
        val micGranted = MicPermission.granted(app)
        val mic = AudioPreferences(app).micSettings(micGranted)
        val desktopMode = settings.desktopMode
        val enableIntegration = desktopMode == DesktopMode.FUSION && settings.fusionEnableIntegration
        val classicAppsListProbe = desktopMode == DesktopMode.CLASSIC && settings.classicAppsListProbe
        DiagnosticDecisionLog.decision(
            "有线 HiCar 桌面模式=" + when (desktopMode) {
                DesktopMode.CLASSIC -> if (classicAppsListProbe) "经典（不声明，经典528探针=开）" else "经典（默认或用户选择，不声明）"
                DesktopMode.FUSION -> "融合（仅融合=${enableIntegration && settings.fusionOnly}，ENABLE_INTEGRATION=$enableIntegration）"
                DesktopMode.MIRROR -> "镜像（声明 currentDesktop=3，需两个共同桌面）"
            },
        )
        val config = try {
            ReceiverConfig(
                identity = effectiveIdentity,
                bluetoothAddress = bluetooth.address,
                localIp = CAR_IP,
                controlPort = port,
                display = display.withClarity(clarity),
                authEnvelopeVersion = effectiveIdentity.authEnvelopeVersion,
                trustStore = SessionTrustStore(trustStore, dataGrants::revoke),
                touchInput = true,
                // 投屏导航键也需要可选 UIBC 按键能力，独立于方向盘开关。
                mediaKeyInput = true,
                audio = audio,
                mic = mic,
                desktop = DesktopSession(
                    desktopMode,
                    settings::rememberedDesktop,
                    settings::rememberDesktop,
                    enableIntegration = enableIntegration,
                    fusionOnly = enableIntegration && settings.fusionOnly,
                    fusionDpi = if (desktopMode == DesktopMode.FUSION) settings.fusionDpiForConnection()
                        else DesktopSession.DEFAULT_FUSION_DPI,
                ),
                traceHiCar = { Log.i("CarO-HiCarCaps", it) },
                modemProbe = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.modemProbe,
                isDataTypePlugged = { org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(it) },
                onlyParkAllow = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(506),
                initialDayNightMode = if (org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(501)) {
                    if (org.caro.receiver.ui.Palette.dark) "night" else "day"
                } else {
                    "notsupport"
                },
                brandDisabled = !org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(502),
                hardwareProfile = org.caro.receiver.protocolhost.FusionHardwareInfoProvider.collect(app),
            )
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("配置不合法：${e.message}"))
        }
        if (!requestForeground()) return block(Notice.StartFailed(FOREGROUND_FAILED))

        val grace = UsbAutoConnectPolicy.permissionGraceMs(UsbAutoConnect.isEnabled(app), settings.usbAttachAccepted)
        val current = Attempt(++attemptCounter, effectiveIdentity, config, grace, classicAppsListProbe)
        attempt = current
        inputTarget = current
        val brandBytes = effectiveIdentity.host.brand.toByteArray(Charsets.UTF_8).size
        Log.i(
            TAG,
            "第 ${current.id} 次连接 InitialConfig：CAR_BRAND=${if (!config.brandDisabled) "source=$brandSource(${brandBytes}B)" else "notsupport(502拔出)"} " +
                "isOnlyParkAllow=${if (config.onlyParkAllow == true) "1(仅P档可用娱乐应用)" else "0(506拔出)"} " +
                "DAY_NIGHT_MODE=${config.initialDayNightMode}",
        )
        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
            502,
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.WAITING,
            if (!config.brandDisabled) "初始化声明 CAR_BRAND source=$brandSource (${brandBytes}B)，等待手机下发 502 请求图标" else "502 已拔出：初始化声明 CAR_BRAND=notsupport",
            stepRaw = "连接初始化声明 CAR_BRAND (${if (!config.brandDisabled) "source=$brandSource, ${brandBytes}B" else "notsupport"})",
            stepTranslated = if (!config.brandDisabled) "品牌文字已随认证初始化声明，待 502 请求回传 PNG 图标" else "插头已拔出，未声明品牌文字",
        )
        Log.i(
            TAG,
            "第 ${current.id} 次连接：蓝牙地址来源 ${bluetooth.source}，deviceId=${config.deviceId}，" +
                "画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}（界面大小 ${settings.uiScalePercent}%）GOP ${display.gop}" +
                "（全屏${if (DisplayArea.activeFullScreen) "开" else "关，让出底部导航栏 ${DisplayArea.navigationBarHeight(app)} 像素"}），控制端口 $port，" +
                "已配对手机 ${trustStore.peerCount} 台，USB 授权宽限 ${grace}ms",
        )
        Log.i(TAG, "第 ${current.id} 次连接的清晰度：${clarity.key}，声明码率 ${VideoClarity.describe(config.display.bitrate)}")
        Log.i(TAG, "第 ${current.id} 次连接的声音设置：${audio ?: "关（不声明扬声器）"}")
        Log.i(
            TAG,
            "第 ${current.id} 次连接的车机麦克风：" +
                (mic?.toString() ?: if (micGranted) "关（设置里关了，不声明麦克风）" else "不声明（没有录音权限）"),
        )
        apply(ConnectionSignal.AttemptStarted(current.id))
        current.route = wiredRoute
        current.userStackMode = wiredRoute.userStack
        current.stageTracer.mark(
            ConnectStageTracer.STAGE_CONNECT_START,
            detail = "userStack=${current.userStackMode} desktop=$desktopMode",
        )
        if (current.userStackMode) {
            // 用户态协议栈模式没有内核监听，直接发 carInfo 推起有线流程，待 USB 网卡就绪后启动 UsbSocketRunner。
            startWired(current, port)
        } else {
            current.runner.start()
        }
    }

    /** 开始不了：回到空闲，显示原因。 */
    private fun block(notice: Notice) {
        Log.w(TAG, "不能开始：$notice")
        connectionWanted = false
        apply(ConnectionSignal.Blocked(notice))
        releaseForeground()
    }

    // ---------------------------------------------------------------- 一次连接

    /** 一次连接持有的全部资源。 */
    private inner class Attempt(
        val id: Int,
        val identity: IdentityAssets,
        val config: ReceiverConfig,
        val permissionGraceMs: Long,
        val classicAppsListProbe: Boolean,
    ) {
        val mirror: MirrorController by lazy {
            val dm = app.resources.displayMetrics
            val spec = VehicleBridge.mirrorFrame(app)
            val statusBar = org.caro.receiver.platform.display.MirrorFrameGeometry.readSystemBarPx(app, "status_bar_height")
            val navBar = org.caro.receiver.platform.display.MirrorFrameGeometry.readSystemBarPx(app, "navigation_bar_height")
            val fullH = maxOf(config.display.height, dm.heightPixels)
            val fullW = maxOf(config.display.width, dm.widthPixels)
            MirrorController(
                attempt = id,
                desktop = config.desktop,
                display = config.display,
                trace = config.traceHiCar,
                presentation = mutableMirror,
                schedule = { ms, task -> handler.postDelayed(task, ms) },
                renderedNanos = { mutableDecoder.value?.lastRenderedNanos ?: 0L },
                frameInsets = { org.caro.receiver.platform.display.MirrorFrameGeometry.insetsPx(spec, dm.density) },
                boundsComputation = org.caro.receiver.platform.display.MirrorFrameGeometry.calcSmallWindowBounds(
                    spec, fullW, fullH, statusBar, navBar,
                ),
            ) { raw ->
                post { mirror.send(raw, session::sendDeviceData) }
            }
        }
        val sessionTrust = config.trustStore as SessionTrustStore
        val fusion: FusionDesktopController by lazy {
            FusionDesktopController(
                id, config.desktop, mutableFusion,
                cache = if (config.desktop?.mode == DesktopMode.FUSION) {
                    FusionAppCache(java.io.File(app.noBackupFilesDir, "fusion-apps"))
                } else null,
                schedule = { ms, task -> handler.postDelayed(task, ms) },
                readOrder = { settings.fusionAppOrder },
                writeOrder = { settings.fusionAppOrder = it },
                renderedNanos = { mutableDecoder.value?.lastRenderedNanos ?: 0L },
                trace = { Log.i(TAG, "[$id] 融合 $it") },
                prewarmIcons = { apps ->
                    org.caro.receiver.ui.FusionIcons.prewarm(
                        apps, settings.fusionIconSizeDp, app.resources.displayMetrics.density,
                    )
                },
                requireVideoReady = true,
                hasPhoneDataGrant = {
                    !tearingDown && !finished && org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(531) &&
                        dataGrants.has(sessionTrust.sessionPeer)
                },
            )
        }
        val driving = DrivingReporter(VehicleBridge.signals(app)) { mode, plugged ->
            this@ConnectionController.post {
                if (this === attempt && !finished && config.desktop?.fusionActive == true) {
                    fusion.onDrivingStateChanged(mode, plugged)
                }
            }
        }
        val sink = ForwardingSink()
        val stageTracer = ConnectStageTracer(
            connectId = ConnectStageTracer.nextConnectId("U", id),
            transport = "wired",
        )

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到当前活跃执行器上发给手机；语音唤醒走 HiCar 专用指令。 */
        val keyLabel = "有线 #$id"
        val wakeVoice: () -> Unit = {
            if (!tearingDown) post { org.caro.receiver.protocolhost.ProtocolKeyChannel.sendVoiceWakeupNow(keyLabel) { session.sendVoiceWakeup(true) } }
        }
        val keys = MediaKeys.Target(
            label = keyLabel,
            protocolKeys = object : MediaKeys.ProtocolKeys {
                override fun voiceWakePlugged(): Boolean = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(2)

                override fun onVoiceKeyBlocked(rawKeyCode: Int, sourceLabel: String, eventTime: Long, down: Boolean, repeatCount: Int) {
                    org.caro.receiver.protocolhost.ProtocolKeyChannel.onVoiceKeyBlocked(rawKeyCode, sourceLabel, eventTime, down, repeatCount)
                }

                override fun sendDedicatedVoiceWake(keyCode: Int, rawKeyCode: Int, eventTime: Long, sourceLabel: String, doubleTap: Boolean) {
                    org.caro.receiver.protocolhost.ProtocolKeyChannel.sendDedicatedVoiceWake(
                        label = keyLabel,
                        keyCode = keyCode,
                        rawKeyCode = rawKeyCode,
                        eventTime = eventTime,
                        sourceLabel = sourceLabel,
                        doubleTap = doubleTap,
                        wake = wakeVoice,
                    )
                }

                override fun navigationAction(keyCode: Int): Int? =
                    org.caro.receiver.protocolhost.ProtocolMediaChannelHelper.mapKeyCodeTo550Action(keyCode)

                override fun shortcutKeyCode(keyCode: Int): String? =
                    org.caro.receiver.protocolhost.ProtocolMediaChannelHelper.mapExplicitShortcutTo509(keyCode)
            },
            send = { key ->
                if (!tearingDown) post {
            MediaKeys.sendNow(
                label = keyLabel,
                key = key,
                send = { k -> session.sendInput(k.toHiSightInput()) },
                bytesWritten = { outputs -> outputs.sumOf { (it as? SessionAction.Write)?.bytes?.size ?: 0 } },
            ) ?: emptyList()
        }
            },
            sendNavigationKey = { keyCode ->
                if (tearingDown) false else sendNavigationKey(keyCode)
            },
            sendShortcutKey = { rawKey, resolvedKey, key509 ->
                if (tearingDown || finished) false
                else {
                    sendShortcut509Key(this, rawKey, resolvedKey, key509, explicit = true)
                    true
                }
            },
            onHiCarParallelKey = { rawKey, resolvedKey ->
                if (!tearingDown) handleParallelWheelKey(this, rawKey, resolvedKey)
            },
        )

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。车机这边的焦点变化
         * 投到当前活跃执行器上发给手机；媒体焦点拿着与否报给 [MediaKeys]。
         */
        val audio: AudioOutput = AudioOutput(
            app,
            id,
            restartMic = { mic.modeChanged() },
            mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) },
            voiceStateChanged = { active -> MediaKeys.onPhoneVoiceState(active) },
        ) { change ->
            post { session.sendAudioFocus(change) }
        }

        /** 车机麦克风入口：麦克风回调在协议线程上，采到的声音经当前活跃执行器投回协议线程送出。 */
        val mic: MicInput = MicInput(
            context = app,
            attemptId = id,
            farEndPeak = { audio.activeFarEndPeak() },
            callAudioActive = { audio.isCallAudioActive() },
            audioStateSummary = { audio.audioRouteSummary() },
            onMicActiveChanged = { active -> audio.onMicActive(active) },
        )
        val session: ReceiverSession = ReceiverSession(config, sink, audio, mic)
        /** 有线用户态协议栈执行器（免 VPN 模式）；TUN 模式下为 null，由 [usbRunnerLock] 保护与收尾竞态。 */
        val usbRunnerLock = Any()
        @Volatile
        var usbRunner: UsbSocketRunner? = null
        @Volatile
        var userStackMode: Boolean = false
        var route: WiredRoute = WiredRoute(userStack = false, reason = "")
        val runner: SocketRunner = SocketRunner(
            session,
            { event -> onProtocolEvent(this, event) },
            SocketRunner.Options(
                threadName = "CarO-Session-$id",
                log = { Log.i(TAG_SESSION, "[$id] $it") },
                onThreadStart = { ThreadBoost.boostNetworkThread(it) },
                onTerminated = { this@ConnectionController.post { onRunnerTerminated(this) } },
            ),
        )
        val bitrateController = CongestionBitrateController(
            config.display.bitrate ?: CongestionBitrateController.DEFAULT_FULL_BITRATE_BPS,
        )
        val videoActivity = org.caro.receiver.platform.media.VideoActivityDetector()

        /** 统一把任务投到当前真正在跑的协议执行器（TUN → runner，免 VPN → usbRunner）。 */
        fun post(task: (Long) -> List<SessionOutput>) {
            if (!userStackMode) {
                runner.submit(task)
                return
            }
            (usbRunner ?: return).submit(task)
        }

        init {
            mic.attach { bytes, done ->
                post { now ->
                    done()
                    session.sendMicAudio(bytes, 0, bytes.size, now)
                }
            }
        }
        val causes = EndCauseTracker()
        var meta514Acked: Boolean = false
        var meta514DelayTask: Runnable? = null
        var meta514Scheduled: Boolean = false
        var meta514VideoRetrySent: Boolean = false
        @Volatile
        var peer101AtMillis: Long = 0L
        @Volatile
        var meta514SentAtMillis: Long = 0L
        @Volatile
        var last515Snapshot = org.caro.receiver.protocolhost.ProtocolMediaChannelHelper.Last515Snapshot()
        @Volatile
        var last556QueryAtMillis: Long = 0L
        val listRequests = FusionListRequests(
            schedule = { task, ms -> handler.postDelayed(task, ms) },
            cancel = { handler.removeCallbacks(it) },
            request = { trigger ->
                if (attempt === this && !finished && !tearingDown && config.desktop?.fusionActive == true) {
                    sendApps528ListRequest(this, trigger)
                }
            },
        )
        var peer101FusionScheduled: Boolean = false
        @Volatile
        var fusionCmd5Port: Int? = null
        var nav503PolicySent: Boolean = false
        @Volatile
        var lastNightModeSent: Boolean? = null
        @Volatile
        var codec535Supported: Boolean = false
        @Volatile
        var codec535BlockingReported: Boolean = false
        var plugListener: ((Int, Boolean) -> Unit)? = null
        var wired: WiredSession? = null
        var wiredEnded = false
        var replugRequired = false
        var wiredDrainStop: Runnable? = null
        var wiredStopTimeout: Runnable? = null

        /** 有线会话走到过「发 carInfo」或之后的状态：可能已经用掉了这次插入（有线会话没按时报结束时据此判断要不要拔线重插）。 */
        var carInfoMaybeSent = false
        val navigationKeys = ProtocolNavigationKeys(
            returnHome = { expectedSource, reason ->
                Log.i("CarO-Keys", reason)
                handler.post {
                    if (inputTarget === this && !tearingDown && !finished) {
                        fusion.returnHomeIfShowing(expectedSource, reason)
                    }
                }
            },
            source = "有线 #$id",
            input = session::sendInput,
            virtual = { action, written -> session.sendVirtualKeyEvent(action, written).ifEmpty { null } },
            schedule = { delay, task ->
                handler.postDelayed({
                    if (inputTarget === this && !tearingDown && !finished) {
                        post {
                            if (inputTarget === this && !tearingDown && !finished) task() else emptyList()
                        }
                    }
                }, delay)
            },
        )
        var touchNegotiated = false
        var keyNegotiated = false
        @Volatile
        var tearingDown = false
        @Volatile
        var finished = false

        /** 有线会话在等手机切成 USB 网卡（已发 carInfo）。 */
        var waitingForSwitch = false
        var switchWatchRunning = false
        val switchAbsence = AbsenceTimer()

        /** 等切换时手机已经连续拔下够久：拔线重插的要求已经满足，下一次不用再等。 */
        var replugSatisfied = false

        /**
         * 协议线程建、调度线程收尾时关，两边都在 [decoderLock] 里改。收尾在关执行器之前就置了 [tearingDown]：
         * 执行器关闭超时、强行放弃时协议线程可能还在建解码器，靠这把锁保证建了的一定被收尾关掉，收尾之后不再建。
         */
        @Volatile
        var videoDecoder: VideoDecoder? = null
        val decoderLock = Any()

        /** 解码器选项（上屏节拍开关），开始连接时在调度线程上读一次设置。 */
        private val videoPreferences = VideoPreferences(app).decoderOptions()
        // 创建 Attempt 时尚未完成桌面协商，首次创建解码器时才能确定实际桌面。
        val videoOptions by lazy {
            if (config.desktop?.mirrorActive == true) VideoDecoder.Options(
                framePacing = videoPreferences.framePacing, jitterBuffer = videoPreferences.jitterBuffer, mirror = true,
            ) else videoPreferences
        }

        @Volatile
        var inputReady = false
        val touchCoalescer = TouchInputCoalescer()
    }

    /** 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。 */
    private class ForwardingSink : AccessUnitSink {
        @Volatile
        var target: VideoDecoder? = null

        override fun onAccessUnit(unit: AccessUnit) {
            target?.queueAccessUnit(
                data = unit.data,
                offset = unit.offset,
                length = unit.length,
                streamPtsUs = unit.presentationTimeUs,
                afterGap = unit.gapBefore != null,
            )
        }
    }

    /** 会话事件，在协议线程上。统一用 INFO 级别双写 logcat 与诊断日志，防止车机系统过滤 DEBUG 丢失关键协议轨迹。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        current.navigationKeys.observe(event)
        Log.i(TAG_SESSION, "[${current.id}] $event")
        when (event) {
            // 在协议线程上同步建好解码器：之后的帧也在这个线程上送，保证第一帧到时解码器已经接上。
            is SessionEvent.VideoNegotiated -> prepareDecoder(current, event.video)
            // 结束原因按发生的先后记，不等调度线程排到。
            is SessionEvent.Ended -> current.causes.onSessionEnded(event.reason)
            else -> Unit
        }
        post { onSessionEvent(current, event) }
    }

    private fun prepareDecoder(current: Attempt, video: VideoParameters) {
        val decoder = synchronized(current.decoderLock) {
            if (current.tearingDown) return
            current.videoDecoder ?: VideoDecoder(DecoderListener(current.id), current.videoOptions).also {
                current.videoDecoder = it
                current.sink.target = it
                mutableDecoder.value = it
            }
        }
        current.audio.onVideoActive(true)
        decoder.prepare(video.width, video.height, video.fps)
    }

    private inner class DecoderListener(private val attemptId: Int) : VideoDecoder.Listener {
        override fun onVideoSizeChanged(width: Int, height: Int) {
            Log.i("CarO-HiCarCaps", "有线 #$attemptId 视频实际尺寸变化 ${width}x$height")
            post {
                val current = attempt
                if (current?.id == attemptId) {
                    apply(ConnectionSignal.VideoSize(width, height))
                    if (current.config.desktop?.mirrorActive == true) {
                        current.mirror.onDecoderVideoSizeChanged(width, height)
                        (app as? org.caro.receiver.CaroApp)?.syncMirrorOverlay("有线视频尺寸变更")
                    }
                }
            }
        }

        private var renderedLogged = false

        override fun onStats(stats: VideoStats) {
            if (stats.totalInput == 0L) return
            val current = inputTarget ?: return
            if (current.id != attemptId || current.tearingDown || current.finished) return
            if (current.config.desktop?.mirrorActive == true) {
                post {
                    if (attempt === current && !current.tearingDown && !current.finished) {
                        current.mirror.onDecoderStats(stats)
                    }
                }
            }
            if (!renderedLogged && stats.renderedFps > 0f) {
                renderedLogged = true
                current.stageTracer.markMilestone("first_rendered_window", detail = "fps=${stats.renderedFps}")
                current.driving.onFrameRendered()
            }
            current.videoActivity.onStats(stats.inputFps)?.let { active ->
                current.audio.onVideoActive(active)
            }
            Log.i(TAG, "t=${SystemClock.elapsedRealtime()} HiSight 目标=${current.bitrateController.currentBitrateBps} 实收=${stats.inputBitrateBps}bps 重放=${stats.replayed} 待送=${stats.waitingForInput} 抖动=${stats.maxArrivalJitterMs}ms")
            val decision = current.bitrateController.onStats(
                replaying = stats.replayed > 0,
                inputFps = stats.inputFps,
                waitingForInput = stats.waitingForInput,
                maxArrivalJitterMs = stats.maxArrivalJitterMs,
                nowMillis = SystemClock.elapsedRealtime(),
            )
            val targetBitrate = decision.targetBitrateBps ?: return
            Log.i(TAG, "[$attemptId] ${decision.reason}")
            current.post {
                runCatching { current.session.requestVideoBitrate(targetBitrate) }
                    .onFailure { Log.w(TAG, "HiSight 请求码率失败 ${it.javaClass.simpleName}") }
                    .getOrElse { emptyList() }
                    .also { Log.i(TAG, "[$attemptId] HiSight 请求=$targetBitrate bps 输出动作数=${it.size}") }
            }
            reportCodecBlockingIfNeeded(current, stats, decision, targetBitrate)
        }

        override fun onKeyFrameNeeded(reason: VideoDecoder.ResyncReason) {
            val current = inputTarget ?: return
            if (current.id != attemptId || current.tearingDown || current.finished) return
            Log.i(TAG, "[$attemptId] 解码器请求关键帧同步（$reason），向手机发送 HiSight 恢复提示")
            current.post { now ->
                runCatching { current.session.requestVideoRecovery(now) }.getOrElse { emptyList() }
            }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt?.id == attemptId) apply(ConnectionSignal.DecoderProblem(detail)) }
        }
    }

    /** 535 CODEC_ABILITY：拥塞降码率/恢复时，守 535 插拔开关与手机 isSupport=true 门控，上报 isBlocking 并记录五步日志。 */
    private fun reportCodecBlockingIfNeeded(
        current: Attempt,
        stats: VideoStats,
        decision: CongestionBitrateController.Decision,
        targetBitrate: Int,
    ) {
        val wantBlocking = !decision.restored
        if (wantBlocking == current.codec535BlockingReported) return
        val rawSummary = "解码统计 inputFps=${"%.1f".format(java.util.Locale.ROOT, stats.inputFps)} " +
            "waitingForInput=${stats.waitingForInput} maxJitterMs=${"%.0f".format(java.util.Locale.ROOT, stats.maxArrivalJitterMs)} " +
            "targetBitrate=${targetBitrate / 1000}kbps restored=${decision.restored}"
        val translated = "${if (wantBlocking) "拥塞降码率" else "恢复升码率"} -> 期望上报 535 isBlocking=$wantBlocking" +
            "（phoneIsSupport=${current.codec535Supported}）"
        if (!org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(535)) {
            Log.i(
                TAG,
                "[${current.id}] BLOCKED(插头断开) SEND module=1 type=535 raw=[$rawSummary] translated=[$translated] -> 插头 535 已断开，未发送 {\"isBlocking\":$wantBlocking}",
            )
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                535,
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                "SEND 535 isBlocking=$wantBlocking（插头已拔出阻断）",
                stepRaw = rawSummary,
                stepTranslated = translated,
                stepSend = "已阻断（插头 535 已断开，未发 {\"isBlocking\":$wantBlocking}）",
                stepAck = "未发送（插头断开）",
            )
            return
        }
        if (!current.codec535Supported) {
            Log.i(
                TAG,
                "[${current.id}] SKIP SEND module=1 type=535 raw=[$rawSummary] translated=[$translated] -> 手机未声明 isSupport=true，跳过发送 {\"isBlocking\":$wantBlocking}",
            )
            return
        }
        val payloadJson = """{"isBlocking":$wantBlocking}"""
        Log.i(
            TAG,
            "[${current.id}] PREPARE SEND module=1 type=535 raw=[$rawSummary] translated=[$translated] payload=$payloadJson",
        )
        current.post {
            val outputs = runCatching { current.session.sendCodecBlocking(wantBlocking) }
                .onFailure {
                    Log.w(TAG, "[${current.id}] SEND module=1 type=535 payload=$payloadJson 异常：${it.message}")
                }
                .getOrElse { emptyList() }
            val sent = outputs.isNotEmpty()
            if (sent) {
                current.codec535BlockingReported = wantBlocking
            }
            Log.i(
                TAG,
                "[${current.id}] SEND module=1 type=535 payload=$payloadJson -> sent=$sent ack=协议无单向ACK",
            )
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                535,
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                "SEND 535 isBlocking=$wantBlocking sent=$sent",
                stepRaw = rawSummary,
                stepTranslated = translated,
                stepSend = if (sent) "已发 $payloadJson" else "未发出（会话未加密/已关闭/未支持）",
                stepAck = if (sent) "已送出（535 规范车→手无独立 ACK，待手机动态调帧生效）" else "未送出",
            )
            outputs
        }
    }

    private fun onSessionEvent(current: Attempt, event: SessionEvent) {
        if (current !== attempt || current.finished) return
        // 认证后可预读本机配对缓存，529 必须等 DeviceSessionReady。
        // 先发布融合等待页，再允许视频事件把界面切入 PROJECTING。
        if (!current.tearingDown && (event is SessionEvent.Authenticated ||
                event is SessionEvent.VideoNegotiated || event is SessionEvent.VideoStarted) &&
            current.config.desktop?.fusionActive == true
        ) {
            current.fusion.activateIfFusion()
            val shownApps = mutableFusion.value?.apps?.size ?: 0
            if (shownApps > 0) {
                current.stageTracer.markMilestone(
                    ConnectStageTracer.STAGE_FUSION_ICONS_SHOWN,
                    detail = "apps=$shownApps source=cache",
                )
            }
        }
        apply(ConnectionSignal.Session(event))
        when (event) {
            is SessionEvent.ControlListening -> startWired(current, event.port)
            is SessionEvent.PhoneConnected ->
                current.stageTracer.mark(ConnectStageTracer.STAGE_TCP_CONNECTED)
            is SessionEvent.ControlHandshakeCompleted ->
                current.stageTracer.mark(ConnectStageTracer.STAGE_WIFI_HANDSHAKE, detail = "encrypted=${event.encrypted}")
            is SessionEvent.AuthStarted -> current.stageTracer.mark("auth_started", detail = "mode=${event.mode}")
            is SessionEvent.Authenticated ->
                current.stageTracer.mark(ConnectStageTracer.STAGE_AUTH_DONE, detail = "mode=${event.mode}")
            is SessionEvent.VideoStarted -> {
                val videoDetail = event.video?.let { "${it.width}x${it.height}@${it.fps}" } ?: "unknown"
                current.stageTracer.mark(
                    ConnectStageTracer.STAGE_FIRST_FRAME,
                    detail = videoDetail,
                )
                if (!current.tearingDown) {
                    current.mirror.show()
                    (app as? org.caro.receiver.CaroApp)?.syncMirrorOverlay("有线首帧就绪")
                    current.config.desktop?.onVideoStarted(current.config.traceHiCar)
                    current.driving.onProjectionStarted()
                    if (current.config.desktop?.fusionActive == true) current.fusion.onVideoReady()
                    if (!current.meta514Acked && !current.meta514VideoRetrySent &&
                        current.config.desktop?.fusionActive != true &&
                        (!current.meta514Scheduled || current.meta514SentAtMillis > 0L)
                    ) {
                        current.meta514VideoRetrySent = true
                        sendMeta514Ability(current, "补发/VideoStarted")
                    }
                }
            }
            is SessionEvent.VideoNegotiated -> {
                current.stageTracer.mark(
                    ConnectStageTracer.STAGE_NEGOTIATION_DONE,
                    detail = "${event.video.width}x${event.video.height}@${event.video.fps}",
                )
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                MediaKeys.negotiated(current.keys, current.config.mediaKeyInput, event.video.keyInput)
            }
            // PLAY 只在回控连上后才发：手机接受了 PLAY，回控就绪。
            SessionEvent.PlayAccepted -> {
                current.inputReady = current.touchNegotiated && !current.tearingDown
                if (current.keyNegotiated && !current.tearingDown) {
                    MediaKeys.ready(app, current.keys)
                }
            }
            is SessionEvent.DeviceSessionReady -> {
                current.stageTracer.mark(ConnectStageTracer.STAGE_SESSION_READY, detail = "keepAlive=${event.keepAlive}")
                Log.i(TAG, "[${current.id}] 有线设备会话就绪：plug=[${org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.plugSummary()}]")
                attachHotPlugListener(current)
                if (!current.tearingDown) current.driving.start(app) { drivingMode, allowWhenUnplugged ->
                    current.post { current.session.sendDrivingMode(drivingMode, allowWhenUnplugged) }
                }
                Log.i(TAG, "[${current.id}] 设备就绪 entryMode=${current.config.desktop?.entryMode ?: DesktopMode.CLASSIC}")
                CarHome.onDeviceSessionReady()
                (app as? org.caro.receiver.CaroApp)?.let { VehicleBridge.appYieldAuthenticated(it, "有线 HiCar #${current.id}") }
                val dark = org.caro.receiver.ui.Palette.dark
                val sysNight = app.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
                val plug501 = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(501)
                val plug503 = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(503)
                val mode501 = if (dark) "night" else "day"
                if (plug501) current.lastNightModeSent = dark
                if (plug503) current.nav503PolicySent = true
                val desktop = current.config.desktop
                val fusionActive = desktop?.fusionActive == true
                current.post {
                    val dayNight = if (plug501) runCatching { current.session.sendDayNightMode(dark) }.getOrElse { emptyList() } else emptyList()
                    val nav503 = if (plug503) runCatching { current.session.sendNavFocusPolicy(2) }.getOrElse { emptyList() } else emptyList()
                    val sent501 = dayNight.any { it is SessionAction.Write }
                    val sent503 = nav503.any { it is SessionAction.Write }
                    Log.i(TAG, "[${current.id}] ${if (sent501) "QUEUED" else "BLOCKED(未生成报文)"} module=1 type=501 sysUiNightMode=$sysNight Palette.dark=$dark -> payload={\"dayNightMode\":\"$mode501\"}")
                    Log.i(TAG, "[${current.id}] ${if (sent503) "QUEUED" else "BLOCKED(未生成报文)"} module=1 type=503 payload={\"navFocusPolicy\":2}")
                    Log.i(
                        TAG,
                        "[${current.id}] 514 统一等待 101 完成后 +500ms 首发（mode=${desktop?.mode ?: DesktopMode.CLASSIC}，未 ack 时经典/镜像在 VideoStarted 补发一次）",
                    )
                    if (fusionActive) {
                        Log.i(TAG, "[${current.id}] 融合档等待 101，514 延迟 500ms，528 等能力和网络应答入队")
                    }
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                        501,
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.WAITING,
                        if (sent501) "sysUiNight=$sysNight Palette.dark=$dark -> QUEUED dayNightMode=$mode501" else "未接通或未生成报文：未发 dayNightMode=$mode501",
                        missingSignal = if (plug501) "握手已声明 DAY_NIGHT_MODE=$mode501，等待写入" else "501 插头已拔出（握手声明 notsupport）",
                        stepRaw = "sysUiNightMode=$sysNight, Palette.dark=$dark",
                        stepTranslated = "dayNightMode=$mode501",
                        stepSend = if (sent501) "等待写入 {\"dayNightMode\":\"$mode501\"}" else "已阻断（未接通或未生成报文，未发送）",
                        stepAck = if (sent501) "单向通知（官方无 ACK）" else "未发送（未生成报文）",
                    )
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                        503,
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.WAITING,
                        if (sent503) "QUEUED navFocusPolicy=2（连接协商完成）" else "未接通或未生成报文：未发 navFocusPolicy=2",
                        missingSignal = "等待手机导航通知",
                        stepRaw = "连接就绪触发导航策略协商",
                        stepTranslated = "navFocusPolicy=2(仅与投屏导航互斥)",
                        stepSend = if (sent503) "等待写入 {\"navFocusPolicy\":2}" else "已阻断（未接通或未生成报文，未发送）",
                        stepAck = if (sent503) "等待手机推送 HICAR/HICAR_STOP" else "未发送（未生成报文）",
                    )
                    fun track(type: Int, outputs: List<SessionOutput>) = outputs.map { output ->
                        if (output !is SessionAction.Write) output else SessionAction.Write(output.id, output.bytes) {
                            post {
                                if (attempt === current && !current.finished && !current.tearingDown) {
                                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.markWritten(type)
                                }
                            }
                        }
                    }
                    track(501, dayNight) + track(503, nav503)
                }
                val trigger528 = FusionProbeLogger.appsListTrigger(desktop, current.classicAppsListProbe)
                if (fusionActive) {
                    current.fusion.activateIfFusion()
                    current.fusion.onControlReady()
                } else if (trigger528 != null) {
                    sendApps528ListRequest(current, trigger528)
                } else if (desktop?.mode == DesktopMode.FUSION) {
                    Log.i(TAG, "[${current.id}] 融合档未协商成 currentDesktop=2（active=${desktop.activeDesktop}），跳过主动 528 请求")
                }
                if (org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(511)) {
                    sendNet511Negotiation(current, "连接就绪协商", enable = true)
                }
            }
            is SessionEvent.BrandIconRequested -> {
                if (!org.caro.receiver.settings.BrandProfileStore.isSupportedRequestFormat(event.format)) {
                    Log.w(TAG, "[${current.id}] 502 未识别请求格式 format=${event.format}，未回图 payload=${event.rawPreview}")
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                        502,
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                        "RECV 502 未识别格式 format=${event.format ?: "-"}",
                        stepRaw = "RECV 502 ${event.rawPreview}",
                        stepTranslated = "不支持的品牌图标格式 format=${event.format ?: "-"}",
                        stepSend = "未发送（格式非 PNG）",
                        stepAck = "跳过",
                    )
                    return
                }
                val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(502)
                if (!plugged) {
                    Log.i(TAG, "[${current.id}] BLOCKED(插头断开) RECV module=1 type=502 rx=${event.rawPreview} plugged=false -> 未回 PNG")
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                        502,
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                        "RECV 502（插头已拔出阻断）",
                        missingSignal = "插头已拔出，未回 PNG",
                        stepRaw = "RECV 502 ${event.rawPreview}",
                        stepTranslated = "手机请求品牌图标 format=${event.format ?: "-"}",
                        stepSend = "已阻断（插头已拔出，未发送 PNG）",
                        stepAck = "未发送（插头断开）",
                    )
                } else {
                    val resolved = org.caro.receiver.settings.BrandProfileStore.resolveIconPng(app)
                    val dim = "${resolved.width}x${resolved.height}"
                    current.post {
                        val outputs = runCatching { current.session.sendBrandIconPng(resolved.bytes) }.getOrElse { err ->
                            Log.w(TAG, "[${current.id}] SEND module=1 type=502 异常：${err.message}")
                            emptyList()
                        }
                        val wrote = outputs.sumOf { (it as? SessionAction.Write)?.bytes?.size ?: 0 }
                        val sent = wrote > 0
                        Log.i(
                            TAG,
                            "[${current.id}] RECV module=1 type=502 rx=${event.rawPreview} plugged=true " +
                                "source=${resolved.source} pngBytes=${resolved.bytes.size} wireBytes=$wrote dim=$dim sent=$sent",
                        )
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                            502,
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                            "502 回图 source=${resolved.source} ${resolved.bytes.size}B ($dim) sent=$sent",
                            missingSignal = "无缺失（已按两层优先级回传 PNG 原始字节）",
                            stepRaw = "RECV 502 ${event.rawPreview}",
                            stepTranslated = "品牌图标 PNG source=${resolved.source} ($dim, ${resolved.bytes.size}B)",
                            stepSend = if (sent) "等待写入原始 PNG 字节 (${resolved.bytes.size}B, source=${resolved.source})" else "发送失败（通道未就绪或被拦截）",
                            stepAck = if (sent) "已回复 PNG 字节（官方无 ACK）" else "未送达",
                        )
                        outputs.map { output ->
                            if (output !is SessionAction.Write) output else SessionAction.Write(output.id, output.bytes) {
                                post {
                                    if (attempt === current && !current.finished && !current.tearingDown) {
                                        Log.i(TAG, "[${current.id}] 502 PNG 已写出传输层：source=${resolved.source} dim=$dim pngBytes=${resolved.bytes.size}")
                                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.markWritten(502)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            is SessionEvent.MetaDataAbilityReceived -> {
                val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(514)
                val rxNow = SystemClock.elapsedRealtime()
                val txToRxMs = current.meta514SentAtMillis.takeIf { it > 0L }?.let { (rxNow - it).coerceAtLeast(0L) }
                if (!plugged) {
                    Log.i(TAG, "[${current.id}] BLOCKED(插头断开) RECV module=1 type=514 payload=${event.rawPreview} -> 已拦截，未更新元数据类型能力表")
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                        514,
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                        "RECV 514（插头已拔出阻断）",
                        stepRaw = "RECV 514 ${event.rawPreview}",
                        stepTranslated = "插头已拔出，未解析开放能力表",
                        stepSend = "已阻断（插头已拔出）",
                        stepAck = "已拦截",
                    )
                } else {
                    current.meta514Acked = true
                    val abilitiesLine = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.formatMeta514AbilitiesLine(event.abilities)
                    val rttDesc = txToRxMs?.let { "${it}ms" } ?: "未知"
                    Log.i(TAG, "[${current.id}] 514 RX payload=${event.rawPreview} txToRx=$rttDesc")
                    Log.i(TAG, "[${current.id}] $abilitiesLine txToRx=$rttDesc")
                    org.caro.receiver.platform.vehicleui.VehicleMetricLog.record(app, "HiCar 514", "$abilitiesLine txToRx=$rttDesc")
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.applyMetaDataAbilities(event.abilities, event.rawPreview, txToRxMs)
                }
            }
            is SessionEvent.UserActiveDisconnect -> {
                val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(518)
                Log.i(TAG, "[${current.id}] RECV module=1 type=518 payload=${event.rawPreview} -> ${if (plugged) "REPLY {\"isUserDisconnect\":1} -> 执行正常断开" else "BLOCKED(插头断开，不回包不断开)"}")
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                    518,
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                    if (plugged) "RECV 518 ${event.rawPreview} -> REPLY isUserDisconnect=1" else "RECV 518 ${event.rawPreview}（插头已拔出，未响应）",
                    stepRaw = "RECV 518 ${event.rawPreview}",
                    stepTranslated = "手机发起主动断开",
                    stepSend = if (plugged) "已回 {\"isUserDisconnect\":1} 并断开" else "已阻断（插头已拔出，未回包）",
                    stepAck = if (plugged) "已确认完成断开" else "已拦截",
                )
                if (plugged && !current.tearingDown) {
                    // 官方规范 518：收到手机主动断开后不应自动回连；按用户停止收尾，拔线重插或手动点开始后再连。
                    connectionWanted = false
                    stoppedWhilePlugged = phonePresent()
                    current.causes.onUserStop()
                    apply(ConnectionSignal.StopRequested)
                    teardown(current)
                }
            }
            is SessionEvent.AppsListReceived -> {
                FusionProbeLogger.record528Recv(TAG, current.id, current.config.desktop, current.classicAppsListProbe, event)
                current.fusion.onDmsdp528Received(event.data, event.receiptAction)?.let { sendListReceipt(current, it) }
                if (current.fusion.listLoaded) current.listRequests.stop()
            }
            is SessionEvent.AppOperationResult -> {
                FusionProbeLogger.record529Recv(TAG, current.id, event)
                current.fusion.on529Result(event.appPackage, event.respCode, event.description)
            }
            is SessionEvent.ScreenCastBackgroundChanged -> {
                FusionProbeLogger.record532Recv(TAG, current.id, current.config.desktop, current.classicAppsListProbe, event)
                if (org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(532)) {
                    current.fusion.on532BackgroundChanged(
                        background = event.background,
                        rawPayload = event.rawPreview,
                        form = event.form,
                        authorized = event.authorized,
                        respCode = event.respCode,
                    )
                }
            }
            is SessionEvent.FusionManagementMessage -> {
                FusionProbeLogger.recordType17Recv(TAG, current.id, current.config.desktop, current.classicAppsListProbe, event)
                if (event.replyQueued && current.config.desktop?.fusionActive == true) {
                    current.fusion.onReplyQueued(event.cmdId)
                    current.listRequests.onReplyQueued(event.cmdId)
                }
            }
            is SessionEvent.FusionSocketPortAnnounced -> {
                if (event.cmdId == "5" && event.port != null) current.fusionCmd5Port = event.port
                FusionProbeLogger.recordType17SocketPort(TAG, current.id, current.config.desktop, current.classicAppsListProbe, event)
                current.fusion.onCmd5PortAnnounced(event.cmdId, event.port)
            }
            is SessionEvent.FusionSocketDiagnostic -> {
                FusionProbeLogger.recordFusionSocketDiagnostic(TAG, current.id, event)
                current.fusion.onSocketDiagnostic(event.message)
            }
            is SessionEvent.FusionSocketDataReceived -> {
                val dispatch = current.fusion.onSocketData(event.report)
                FusionProbeLogger.recordFusionSocketData(TAG, current.id, event, dispatch.receipts528)
                dispatch.receipts528.forEach { sendListReceipt(current, it) }
                dispatch.media515.forEach { handleFusion515Media(current, it) }
                dispatch.scene530.forEach { handleFusion530Scene(current, it) }
                dispatch.message531.forEach { handleFusion531Message(current, it) }
                if (current.fusion.listLoaded) current.listRequests.stop()
            }
            SessionEvent.PeerDeviceInfoExchanged -> {
                if (current.peer101AtMillis == 0L) {
                    current.peer101AtMillis = SystemClock.elapsedRealtime()
                }
                (app as? org.caro.receiver.CaroApp)?.let {
                    VehicleBridge.callLinkChanged(it, current, active = true, phoneAddress = current.config.desktop?.pairedPhoneAddress)
                }
                if (!current.meta514Scheduled) {
                    current.meta514Scheduled = true
                    schedulePost101Meta514(current)
                }
                if (current.config.desktop?.fusionActive == true && !current.peer101FusionScheduled) {
                    current.peer101FusionScheduled = true
                    current.listRequests.onDeviceInfo()
                    Log.i(TAG, "[${current.id}] 101 完成，528 等两项应答入队后 250ms 首发，最多等待约 6 秒")
                }
            }
            is SessionEvent.MessageMetaDataReceived -> {
                val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(531)
                val decision = current.fusion.onDmsdp531Message(
                    id = event.id,
                    msgType = event.msgType,
                    status = event.status,
                    appName = event.appName,
                    title = event.title,
                    mainText = event.mainText,
                    subText = event.subText,
                    optText = event.optText,
                    appPackage = event.appPackage,
                    button1 = event.button1,
                    button2 = event.button2,
                    button3 = event.button3,
                    canReply = plugged && !event.autoReplied,
                )
                if (decision == Message531Decision.ALLOW_REMEMBERED) {
                    send531Choice(current, requireNotNull(event.id), event.msgType, 1, "允许", remembered = true)
                    return
                }
                val queuedForUser = decision == Message531Decision.ASK
                val respSummary = buildString {
                    append("""{"MessageDataResp":{"RespCode":100000""")
                    if (event.id != null) append(""","Id":${event.id}""")
                    if (event.msgType != null) append(""","Type":${event.msgType}""")
                    append("}}")
                }
                val actionDesc = when {
                    !plugged -> "BLOCKED(插头断开)"
                    !event.autoReplied && queuedForUser -> "WAIT_USER_CONFIRM(融合弹框待用户点击)"
                    !event.autoReplied -> "NO_AUTO_REPLY"
                    else -> "REPLY $respSummary"
                }
                Log.i(
                    TAG,
                    "[${current.id}] RECV module=1 type=531 payload=${event.rawPreview} -> " +
                        "type=${event.msgType} status=${event.status} id=${event.id} appName=${event.appName ?: "-"} " +
                        "title=${event.title ?: "-"} main=${event.mainText ?: "-"} " +
                        "buttons=[1:${event.button1 ?: "-"},2:${event.button2 ?: "-"},3:${event.button3 ?: "-"}] -> $actionDesc",
                )
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                    531,
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                    "RECV 531 type=${event.msgType} id=${event.id} -> $actionDesc",
                    missingSignal = if (queuedForUser) "等待用户在车机弹框点击确认/拒绝" else "无缺失（手机已推送 531）",
                    stepRaw = "RECV 531 ${event.rawPreview}",
                    stepTranslated = "Type=${event.msgType} Status=${event.status} Id=${event.id} Title=${event.title ?: event.appName ?: "-"} Main=${event.mainText ?: "-"}",
                    stepSend = when {
                        !plugged -> "已阻断（插头已拔出，未回 100000）"
                        queuedForUser -> "等待用户点击融合弹框按钮后再回 MessageDataResp"
                        event.autoReplied -> "已回 $respSummary"
                        else -> "未发送"
                    },
                    stepAck = when {
                        !plugged -> "未应答（插头断开）"
                        queuedForUser -> "待用户操作"
                        event.autoReplied -> "已应答 100000"
                        else -> "未应答"
                    },
                )
            }
            is SessionEvent.ForegroundAppUpdated -> {
                val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(533)
                val mapsCarInstalled = runCatching {
                    @Suppress("DEPRECATION")
                    app.packageManager.getPackageInfo(org.caro.receiver.protocolhost.Protocol533Policy.HUAWEI_CAR_MAPS_PACKAGE, 0)
                }.isSuccess
                val decision = org.caro.receiver.protocolhost.Protocol533Policy.evaluate(
                    status = event.status,
                    appType = event.appType,
                    huaweiCarMapsInstalled = mapsCarInstalled,
                )
                val replyDesc = event.replyPayload ?: """{"RespCode":"100000"}"""
                Log.i(
                    TAG,
                    "[${current.id}] RECV module=1 type=533 payload=${event.rawPreview} -> " +
                        "status=${event.status} appType=${event.appType} appName=${event.appName} " +
                        "mapsCarInstalled=$mapsCarInstalled -> 原厂分支=${decision.branch} targetDelayBuffer=${decision.delayBuffer} -> " +
                        if (plugged) "REPLY $replyDesc" else "BLOCKED(插头断开)",
                )
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                    533,
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                    "RECV 533 status=${event.status} type=${event.appType} app=${event.appName} buf=${decision.delayBuffer} -> ${if (plugged) "REPLY $replyDesc" else "插头阻断"}",
                    stepRaw = "RECV 533 ${event.rawPreview}",
                    stepTranslated = "status=${event.status} appType=${event.appType} app=${event.appName} | mapsCar=$mapsCarInstalled -> ${decision.branch}",
                    stepSend = if (plugged) "已回 $replyDesc" else "已阻断（插头已拔出，未回 $replyDesc）",
                    stepAck = if (plugged) "已应答 $replyDesc" else "未应答（插头断开）",
                )
                if (org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(532)) {
                    current.fusion.onExternalForegroundApp(
                        appPackage = event.appName,
                        source = "533",
                        enteringForeground = event.status == 1,
                        rawPayload = event.rawPreview,
                    )
                }
            }
            is SessionEvent.NavRelayReceived -> {
                val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(542)
                val replyDesc = event.replyPayload ?: """{"errorCode":"100000"}"""
                Log.i(
                    TAG,
                    "[${current.id}] RECV module=1 type=542 payload=${event.rawPreview} -> " +
                        "address=${event.address ?: "-"} lat=${event.latitude} lng=${event.longitude} -> " +
                        if (plugged) "REPLY $replyDesc" else "BLOCKED(插头断开)",
                )
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                    542,
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                    "RECV 542 addr=${event.address ?: "-"} (${event.latitude},${event.longitude}) -> ${if (plugged) "REPLY $replyDesc" else "插头阻断"}",
                    missingSignal = "无缺失（手机已下发 542 导航接力地址）",
                    stepRaw = "RECV 542 ${event.rawPreview}",
                    stepTranslated = "address=${event.address ?: "-"} lat=${event.latitude} lng=${event.longitude}",
                    stepSend = if (plugged) "已回 $replyDesc" else "已阻断（插头已拔出，未回 $replyDesc）",
                    stepAck = if (plugged) "已应答 $replyDesc" else "未应答（插头断开）",
                )
                if (plugged) {
                    current.fusion.onNavRelayReceived(event.address, event.latitude, event.longitude)
                }
            }
            is SessionEvent.CodecAbilityReceived -> {
                val supported = event.isSupport == true
                current.codec535Supported = supported
                val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(535)
                if (!plugged) {
                    Log.i(TAG, "[${current.id}] BLOCKED(插头断开) RECV module=1 type=535 payload=${event.rawPreview} -> 已缓存 isSupport=${event.isSupport}，未启用上报")
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                        535,
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                        "RECV 535（插头已拔出阻断，已缓存 isSupport=${event.isSupport}）",
                        stepRaw = "RECV 535 ${event.rawPreview}",
                        stepTranslated = "插头已拔出（缓存手机能力 isSupport=${event.isSupport}）",
                        stepSend = "已阻断（插头已拔出）",
                        stepAck = "已缓存（重插即生效）",
                    )
                } else {
                    Log.i(
                        TAG,
                        "[${current.id}] RECV module=1 type=535 payload=${event.rawPreview} -> isSupport=${event.isSupport}（" +
                            "${if (supported) "已接拥塞控制，降码率/恢复时自动上报 isBlocking" else "手机不支持动态调帧，不会上报 isBlocking"}）",
                    )
                    org.caro.receiver.platform.vehicleui.VehicleMetricLog.record(app, "HiCar 535", "isSupport=${event.isSupport}")
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                        535,
                        if (supported) org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE else org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.PHONE_NOT_OPENED,
                        "RECV 535 isSupport=${event.isSupport}",
                        stepRaw = "RECV 535 ${event.rawPreview}",
                        stepTranslated = "手机动态调帧能力 isSupport=${event.isSupport}",
                        stepSend = if (supported) "待拥塞触发上报 isBlocking(true/false)" else "手机未支持，不上报 isBlocking",
                        stepAck = "手机已宣告 isSupport=${event.isSupport}",
                    )
                }
            }
            is SessionEvent.ControlDataHandled -> {
                if (event.type in org.caro.receiver.core.dmsdp.DmsdpSession.RESERVED_UNSPECIFIED_TYPES) {
                    val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(event.type)
                    if (!plugged) {
                        Log.i(TAG, "[${current.id}] 预留通道 ${event.type} 已中断（插头已拔出，停止日志探针）")
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                            event.type,
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.RESERVED,
                            "已中断（插头已拔出，停止日志探针）",
                            stepRaw = "已中断（插头已拔出，停止日志探针）",
                            stepTranslated = "${event.name} · 华为官方预留、无定义",
                            stepSend = "已阻断（探针已停，不回编造ACK）",
                            stepAck = "已中断",
                        )
                    } else {
                        org.caro.receiver.vehicle.VehicleBridge.noteVehicleData(app, 1L, event.type, event.rawPreview.toByteArray(), "${event.name}(${event.disposition})", null)
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                            event.type,
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.RESERVED,
                            "RECV ${event.type} 探针(${event.disposition}) head200=${event.rawPreview.take(80)}",
                            stepRaw = "RECV module=1 type=${event.type} head200=${event.rawPreview}",
                            stepTranslated = "${event.name} · ${event.disposition}",
                            stepSend = "不回编造 ACK（华为官方预留、无定义）",
                            stepAck = "无 ACK",
                        )
                    }
                    return
                }
                if (event.type == 503 && org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(503)) {
                    val focus = runCatching { org.json.JSONObject(event.rawPreview).optString("navFocus") }.getOrNull()
                    val yieldApp = app as? org.caro.receiver.CaroApp
                    when (focus) {
                        "HICAR" -> yieldApp?.let { VehicleBridge.appYieldAuthenticated(it, "503 HICAR") }
                        "HICAR_STOP" -> yieldApp?.let { VehicleBridge.appYieldEnded(it, "503 HICAR_STOP") { false } }
                        else -> Log.i(TAG, "503 不切换本地导航 focus=$focus")
                    }
                }
                if (event.type == 537 && org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(532)) {
                    val (pkg, entering) = org.caro.receiver.protocolhost.FusionDesktopController.parse537ForegroundChange(event.rawPreview)
                    if (pkg != null) {
                        current.fusion.onExternalForegroundApp(
                            appPackage = pkg,
                            source = "537",
                            enteringForeground = entering,
                            rawPayload = event.rawPreview,
                        )
                    }
                }
                if (event.type == 523) {
                    Log.i(
                        TAG,
                        "[${current.id}] 523 RX payload=${event.rawPreview} -> TX payload=${event.replyPayload ?: "未回复"} (${event.disposition})",
                    )
                    (app as? org.caro.receiver.CaroApp)?.let {
                        VehicleBridge.callLinkChanged(it, current, active = true, phoneAddress = current.config.desktop?.pairedPhoneAddress)
                    }
                }
                if (event.type == 545) {
                    val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(545)
                    if (!plugged) {
                        Log.i(TAG, "[${current.id}] BLOCKED(插头断开) RECV module=1 type=545 payload=${event.rawPreview} -> 未清理融合缓存")
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                            545,
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                            "RECV 545（插头已拔出阻断，未清缓存）",
                            stepRaw = "RECV 545 ${event.rawPreview}",
                            stepTranslated = "插头已拔出，未重置缓存",
                            stepAck = "原厂无回包",
                        )
                    } else {
                        val (beforeApps, beforeIcons) = current.fusion.onResetSdkData(
                            clearMemoryIcons = { org.caro.receiver.ui.FusionIcons.clear() },
                            onRefreshApps = {
                                if (current.config.desktop?.fusionActive == true) {
                                    sendApps528ListRequest(
                                        current,
                                        "545重置重拉列表",
                                        requestCode = org.caro.receiver.core.dmsdp.DmsdpSession.APPS_LIST_REQUEST_CODE_NO_CACHE,
                                    )
                                }
                            },
                        )
                        Log.i(
                            TAG,
                            "[${current.id}] RECV module=1 type=545 payload=${event.rawPreview} -> " +
                                "已清缓存(内存应用 $beforeApps->0, 内存图标 $beforeIcons->0, 磁盘缓存已清) 并刷新融合桌面",
                        )
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                            545,
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                            "RECV 545 已清缓存(应用 $beforeApps->0, 图标 $beforeIcons->0)",
                            missingSignal = "无缺失（收到 545 已清缓存并重拉列表）",
                            stepRaw = "RECV 545 ${event.rawPreview}",
                            stepTranslated = "清理内存应用 $beforeApps->0、内存图标 $beforeIcons->0 及磁盘缓存",
                            stepSend = if (current.config.desktop?.fusionActive == true) "已重新触发 528 全量拉取（原厂 545 无回包）" else "下次融合连接自动重拉（原厂 545 无回包）",
                            stepAck = "单向通知（原厂无回包）",
                        )
                    }
                    return
                }
                if (event.type == 561) {
                    val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(561)
                    if (!plugged) {
                        Log.i(TAG, "[${current.id}] 561 探针已中断（插头已拔出，停止日志探针）")
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                            561,
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.RESERVED,
                            "已中断（插头已拔出，停止日志探针）",
                            stepRaw = "已中断（插头已拔出，停止日志探针）",
                            stepTranslated = "QUERY_REMAINING_561 · 官方未公开定义/SDK未查到",
                            stepSend = "已阻断（探针已停，不回编造ACK）",
                            stepAck = "已中断",
                        )
                    } else {
                        Log.i(TAG, "[${current.id}] 561 RX 探针 payload=${event.rawPreview} (${event.disposition})")
                        org.caro.receiver.vehicle.VehicleBridge.noteVehicleData(app, 1L, 561, event.rawPreview.toByteArray(), "${event.name}(${event.disposition})", null)
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                            561,
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.RESERVED,
                            "RECV 561 探针 payload=${event.rawPreview.take(120)}（不编造回包）",
                            stepRaw = "RECV module=1 type=561 ${event.rawPreview}",
                            stepTranslated = "${event.name} · ${event.disposition}",
                            stepSend = "未发送（官方未公开定义、SDK未查到，禁止编造回包）",
                            stepAck = "无回包（仅探针）",
                        )
                    }
                    return
                }
                org.caro.receiver.vehicle.VehicleBridge.noteVehicleData(app, 1L, event.type, event.rawPreview.toByteArray(), "${event.name}(${event.disposition})", event.replyPayload)
                val state = when (event.type) {
                    500, 507, 510, 521, 522 -> org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.MISSING_VEHICLE_SIGNAL
                    508 -> org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.MISSING_BACKEND
                    511 -> {
                        val err = runCatching { org.json.JSONObject(event.rawPreview).optInt("errorCode", -1) }.getOrDefault(-1)
                        when {
                            err == 100000 || event.replyPayload != null -> org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE
                            err > 0 -> org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.PHONE_NOT_OPENED
                            else -> org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.WAITING
                        }
                    }
                    503, 509, 516, 517, 519, 523, 530, 537, 555 -> org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE
                    else -> org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.UNSUPPORTED_BY_POLICY
                }
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                    event.type,
                    state,
                    "RECV ${event.type}: ${event.rawPreview.take(80)} (${event.disposition})",
                    stepRaw = "RECV ${event.type} ${event.rawPreview.take(120)}",
                    stepTranslated = "${event.name} · ${event.disposition}",
                    stepSend = if (event.type == 509 || event.type == 555) null else (event.replyPayload?.let { "已回复 $it" } ?: "未发送（${event.disposition}）"),
                    stepAck = when {
                        event.type == 509 || event.type == 555 -> "RECV ${event.type} ${event.rawPreview}"
                        event.type == 511 -> event.replyPayload?.let { "已回 $it" } ?: "RECV 511 ${event.disposition}"
                        else -> event.replyPayload?.let { "已回包" } ?: "单向/无回包"
                    },
                )
            }
            is SessionEvent.DeviceData -> {
                if (event.module == 1L && event.type == 546) {
                    if (!current.tearingDown) {
                        current.mirror.receive(event.data)
                        (app as? org.caro.receiver.CaroApp)?.syncMirrorOverlay("有线收到546")
                    }
                } else if (event.module == 1L && event.type == 506) {
                    if (org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(506)) {
                        current.driving.ack(event.data)
                    } else {
                        val rawAck = runCatching { String(event.data, Charsets.UTF_8) }.getOrDefault("")
                        Log.i(TAG, "[${current.id}] BLOCKED(插头断开) RECV module=1 type=506 ACK payload=$rawAck -> 已拦截")
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                            506,
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                            "RECV 506 ACK（插头已拔出阻断）",
                            stepAck = "已阻断（插头已拔出，未处理 ACK）",
                        )
                    }
                } else {
                    org.caro.receiver.vehicle.VehicleBridge.noteVehicleData(app, event.module, event.type, event.data)
                }
            }
            is SessionEvent.MediaMetadataUpdated -> {
                val prev515 = current.last515Snapshot
                val next515 = org.caro.receiver.protocolhost.ProtocolMediaChannelHelper.Last515Snapshot(
                    title = event.title ?: prev515.title,
                    artist = event.artist ?: prev515.artist,
                    rawStatus = event.rawStatus ?: prev515.rawStatus,
                    playing = event.playing,
                )
                current.last515Snapshot = next515
                val trackChanged = (event.title != null && event.title != prev515.title) ||
                    (event.artist != null && event.artist != prev515.artist)
                val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(515)
                Log.i(TAG, "[${current.id}] RECV module=1 type=515 payload=${event.rawPreview} -> 翻译(歌名=${event.title}, 歌手=${event.artist}, 原始Status=${event.rawStatus} -> playing=${event.playing}) -> ${if (plugged) "REPLY {\"MediaDataResp\":{\"RespCode\":100000}} + 推仪表" else "BLOCKED(插头断开，不回100000不推仪表)"}")
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                    515,
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                    "RECV 515 title=${event.title} status=${event.rawStatus}->playing=${event.playing} -> ${if (plugged) "REPLY 100000" else "插头阻断"}",
                    missingSignal = "无缺失（手机已推送 515 音频元数据）",
                    stepRaw = "RECV 515 ${event.rawPreview.take(140)}",
                    stepTranslated = "歌名=${event.title ?: "-"} 歌手=${event.artist ?: "-"} Status=${event.rawStatus} -> playing=${event.playing}",
                    stepSend = if (plugged) "已回 MediaDataResp=100000 并推仪表" else "已阻断（插头已拔出，未回100000未推仪表）",
                    stepAck = if (plugged) "已回 100000" else "未应答（插头断开）",
                )
                val appInst = app as? org.caro.receiver.CaroApp
                if (plugged) appInst?.let { VehicleBridge.showClusterSong(it, event.title, event.artist, event.playing) }
                if (trackChanged && org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(556)) {
                    sendMedia556Query(current, "515切歌查询")
                }
            }
            is SessionEvent.MediaPlaybackStateReceived -> {
                val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(556)
                val summary = org.caro.receiver.protocolhost.ProtocolMediaChannelHelper.format556Summary(event)
                val compare515 = current.last515Snapshot.describe()
                if (!plugged) {
                    Log.i(TAG, "[${current.id}] BLOCKED(插头断开) RECV module=1 type=556 payload=${event.rawPreview} -> 已拦截，未更新 556 状态")
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                        556,
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.WAITING,
                        "RECV 556（插头已拔出阻断）",
                        stepRaw = "RECV 556 ${event.rawPreview}",
                        stepTranslated = "插头已拔出，未解析",
                        stepAck = "已拦截",
                    )
                } else {
                    Log.i(TAG, "[${current.id}] 556 RX payload=${event.rawPreview} -> $summary | 对照 $compare515（不覆盖 515 仪表链路）")
                    org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                        556,
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                        "RECV 556 $summary | 对照 $compare515",
                        missingSignal = "无缺失（手机已响应 556 播控能力与播放态）",
                        stepRaw = "RECV 556 ${event.rawPreview}",
                        stepTranslated = "$summary | 对照 $compare515",
                        stepAck = "RECV 556 $summary",
                    )
                }
            }
            SessionEvent.ProjectionPaused -> {
                val entry = current.config.desktop?.entryMode ?: DesktopMode.CLASSIC
                if (entry == DesktopMode.FUSION) {
                    current.fusion.onProjectionPaused()
                } else {
                    CarHome.onProjectionPaused("有线 #${current.id} 投屏 entryMode=$entry")
                }
                current.videoActivity.onPaused()?.let { active -> current.audio.onVideoActive(active) }
            }
            is SessionEvent.Ended -> if (current.tearingDown) maybeFinish(current) else teardown(current)
            else -> Unit
        }
    }

    private fun attachHotPlugListener(current: Attempt) {
        if (current.plugListener != null) return
        val listener: (Int, Boolean) -> Unit = { type, plugged ->
            post {
                if (attempt !== current || current.tearingDown || current.finished) return@post
                when (type) {
                    546 -> current.mirror.plugChanged(plugged)
                    501 -> if (plugged) {
                        setNightMode(org.caro.receiver.ui.Palette.dark, force = true)
                    } else {
                        current.lastNightModeSent = null
                    }
                    503 -> if (plugged && !current.nav503PolicySent) {
                        current.nav503PolicySent = true
                        current.post {
                            val out = runCatching { current.session.sendNavFocusPolicy(2) }.getOrElse { emptyList() }
                            Log.i(TAG, "[${current.id}] [插拔开关] 503 重插补发 navFocusPolicy=2 -> sent=${out.any { it is SessionAction.Write }}")
                            out
                        }
                    }
                    511 -> if (plugged) {
                        sendNet511Negotiation(current, "插头重插协商", enable = true)
                    } else {
                        sendNet511Stop(current)
                    }
                    514 -> if (plugged) {
                        sendMeta514Ability(current, "插头重插补发")
                    } else {
                        sendMeta514Close(current)
                    }
                    528 -> if (plugged) {
                        val trigger = FusionProbeLogger.appsListTrigger(current.config.desktop, current.classicAppsListProbe)
                        if (trigger != null) sendApps528ListRequest(current, "插头重插补发/$trigger")
                    }
                    515 -> if (!plugged) {
                        Log.i(TAG, "[${current.id}] [插拔开关] 515 已拔出，清空仪表盘残留歌名")
                        (app as? org.caro.receiver.CaroApp)?.let { VehicleBridge.clearClusterSong(it) }
                    }
                    556 -> if (plugged) {
                        sendMedia556Query(current, "插头重插查询", force = true)
                    } else {
                        sendMedia556Unregister(current)
                    }
                    535 -> if (!plugged && current.codec535BlockingReported) {
                        current.codec535BlockingReported = false
                        current.post {
                            val out = runCatching { current.session.sendCodecBlocking(false, allowWhenUnplugged = true) }.getOrElse { emptyList() }
                            Log.i(TAG, "[${current.id}] [插拔开关] 535 在阻塞态拔出，先发 isBlocking=false 解除降帧 -> sent=${out.isNotEmpty()}")
                            out
                        }
                    } else if (plugged && current.codec535Supported) {
                        Log.i(TAG, "[${current.id}] [插拔开关] 535 重插，沿用已缓存手机能力 isSupport=true")
                        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                            535,
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                            "535 重插：沿用已缓存 isSupport=true",
                            stepSend = "待拥塞触发上报 isBlocking(true/false)",
                            stepAck = "手机已宣告 isSupport=true",
                        )
                    }
                }
            }
        }
        current.plugListener = listener
        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.addPlugListener(listener)
    }

    private fun sendNet511Negotiation(current: Attempt, trigger: String, enable: Boolean) {
        val plug511 = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(511)
        val enableInt = if (enable) 1 else 0
        val payloadJson = """{"service":"net","subService":"internetShare","command":0,"data":{"enable":$enableInt}}"""
        current.post {
            val outputs = if (plug511) {
                runCatching { current.session.sendNetServiceRequest(enable = enable) }.getOrElse { emptyList() }
            } else {
                emptyList()
            }
            val sent = outputs.any { it is SessionAction.Write }
            Log.i(
                TAG,
                "[${current.id}] ${if (sent) "511 TX($trigger)" else "511 BLOCKED($trigger, plug511=$plug511)"} " +
                    "payload=$payloadJson（仅协议协商与日志观测，不修改车机路由/热点配置）",
            )
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                511,
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.WAITING,
                if (sent) "TX($trigger) $payloadJson" else "未发送($trigger, plug511=$plug511)",
                stepRaw = "触发=$trigger enable=$enableInt",
                stepTranslated = "511 共享上网协商（不改车机路由/热点）",
                stepSend = if (sent) "等待写入 $payloadJson" else "已阻断（$trigger, plug=$plug511）",
                stepAck = if (sent) "等待手机 511 授权回包(errorCode/gateway/dns)..." else "未发送",
            )
            outputs.map { output ->
                if (output !is SessionAction.Write) output else SessionAction.Write(output.id, output.bytes) {
                    post {
                        if (attempt === current && !current.finished && !current.tearingDown) {
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.markWritten(511)
                        }
                    }
                }
            }
        }
    }

    private fun sendNet511Stop(current: Attempt) {
        val payloadJson = """{"service":"net","subService":"internetShare","command":0,"data":{"enable":0}}"""
        current.post {
            val outputs = runCatching {
                current.session.sendNetServiceRequest(enable = false, allowWhenUnplugged = true)
            }.getOrElse { emptyList() }
            val sent = outputs.any { it is SessionAction.Write }
            Log.i(TAG, "[${current.id}] [插拔开关] 511 拔出，发送 $payloadJson 通知停止共享上网 -> sent=$sent（未改车机路由/热点）")
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                511,
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.WAITING,
                "511 已拔出：发送 enable=0 停止共享上网 (sent=$sent)",
                stepSend = if (sent) "已发 enable=0 停止，后续已阻断" else "已阻断（插头已拔出）",
                stepAck = "已请求停止 511 共享上网",
            )
            outputs
        }
    }

    private fun sendMeta514Close(current: Attempt) {
        current.meta514Acked = false
        current.post {
            val out = runCatching {
                current.session.sendMetaDataAbilityRequest(abilityMask = 0, allowWhenUnplugged = true)
            }.getOrElse { emptyList() }
            val sent = out.any { it is SessionAction.Write }
            Log.i(TAG, "[${current.id}] [插拔开关] 514 拔出，发送 payload={\"RequestAAData\":0} 通知手机停止推送元数据 -> sent=$sent")
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                514,
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.AVAILABLE,
                "514 已拔出：发送 RequestAAData=0 关闭元数据推送 (sent=$sent)",
                stepSend = if (sent) "已发 {\"RequestAAData\":0} 停推，后续已阻断" else "已阻断（插头已拔出）",
                stepAck = "已请求手机停推元数据",
            )
            out
        }
    }

    private fun sendMeta514Ability(current: Attempt, trigger: String) {
        val plug514 = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(514)
        val maskConfig = settings.resolveMeta514RequestMask(current.config.desktop?.mode ?: DesktopMode.CLASSIC)
        val mask = maskConfig.mask
        val source = maskConfig.source
        val payloadJson = """{"RequestAAData":$mask}"""
        val maskDesc = if (mask == AppSettings.META_514_MASK_MEDIA_ONLY) "1(仅媒体原厂)" else "63(音频/通话/导航/日历/天气/情景全请)"
        current.post {
            val now = SystemClock.elapsedRealtime()
            val rel101 = current.peer101AtMillis.takeIf { it > 0L }?.let { "${(now - it).coerceAtLeast(0L)}ms" } ?: "未到101"
            val meta514 = if (plug514) {
                runCatching { current.session.sendMetaDataAbilityRequest(abilityMask = mask) }.getOrElse { emptyList() }
            } else {
                emptyList()
            }
            val sent514 = meta514.any { it is SessionAction.Write }
            if (sent514) current.meta514SentAtMillis = now
            Log.i(
                TAG,
                "[${current.id}] ${if (sent514) "514 TX" else "514 BLOCKED(plug514=$plug514)"} " +
                    "payload=$payloadJson mask=$mask 来源=$source 相对101=$rel101 阶段=$trigger",
            )
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                514,
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.WAITING,
                if (sent514) "TX($trigger) $payloadJson mask=$mask 来源=$source 相对101=$rel101" else "未接通或插头断开($trigger)：未发 $payloadJson",
                stepRaw = "触发=$trigger, mask=$mask, 来源=$source, 相对101=$rel101",
                stepTranslated = "RequestAAData=$maskDesc（无 RequestCaller）",
                stepSend = if (sent514) "等待写入 $payloadJson" else "已阻断（$trigger, plug=$plug514）",
                stepAck = if (sent514) "等待手机 ResponseAAData..." else "未发送",
            )
            meta514.map { output ->
                if (output !is SessionAction.Write) output else SessionAction.Write(output.id, output.bytes) {
                    post {
                        if (attempt === current && !current.finished && !current.tearingDown) {
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.markWritten(514)
                        }
                    }
                }
            }
        }
    }

    private fun schedulePost101Meta514(current: Attempt) {
        val task514 = Runnable {
            if (attempt !== current || current.finished || current.tearingDown) return@Runnable
            if (!current.meta514Acked) sendMeta514Ability(current, "首发/101完成后+500ms")
            if (org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(556)) {
                sendMedia556Query(current, "连接后101+500ms查询", force = true)
            }
        }
        current.meta514DelayTask = task514
        handler.postDelayed(task514, FusionProbeLogger.FUSION_514_DELAY_AFTER_101_MS)
        Log.i(TAG, "[${current.id}] 101 完成，已排程 514 +500ms 首发（mode=${current.config.desktop?.mode ?: DesktopMode.CLASSIC}）")
    }

    /** 方向盘物理键并行分发给 509（快捷键）与 555（媒体控制）：仅各自规范页插头插通时发送，绝不动现有 UIBC 路径。 */
    private fun handleParallelWheelKey(current: Attempt, rawKeyCode: Int, resolvedKeyCode: Int) {
        if (current.tearingDown || current.finished) return
        val key509 = org.caro.receiver.protocolhost.ProtocolMediaChannelHelper.mapWheelKeyTo509(rawKeyCode, resolvedKeyCode)
        if (key509 != null && org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(509)) {
            sendShortcut509Key(current, rawKeyCode, resolvedKeyCode, key509)
        }
        val cmd555 = org.caro.receiver.protocolhost.ProtocolMediaChannelHelper.mapWheelKeyTo555Command(
            resolvedKeyCode,
            current.last515Snapshot.playing,
        )
        if (cmd555 != null && org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(555)) {
            sendMedia555Command(current, rawKeyCode, resolvedKeyCode, cmd555)
            if ((cmd555 == "playNext" || cmd555 == "playPrevious") &&
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(556)
            ) {
                sendMedia556Query(current, "555切歌查询/$cmd555")
            }
        }
    }

    private fun sendShortcut509Key(
        current: Attempt,
        rawKeyCode: Int,
        resolvedKeyCode: Int,
        keyCode509: String,
        explicit: Boolean = false,
    ) {
        val rawDesc = "rawKey=${org.caro.receiver.platform.media.MediaKeyForwarder.label(rawKeyCode)} resolved=${org.caro.receiver.platform.media.MediaKeyForwarder.label(resolvedKeyCode)}"
        val payloadJson = """{"KEYCODE":"$keyCode509"}"""
        current.post {
            val outputs = runCatching { current.session.sendShortcutKey(keyCode509, allowWhenUnplugged = explicit) }.getOrElse { emptyList() }
            val sent = outputs.any { it is SessionAction.Write }
            Log.i(TAG, "[${current.id}] 509 TX $rawDesc -> KEYCODE=$keyCode509 -> payload=$payloadJson sent=$sent ack=单向无ACK(若有回包另记)")
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                509,
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.WAITING,
                if (sent) "TX 509 $rawDesc -> $payloadJson" else "未发出 509 $payloadJson",
                stepRaw = rawDesc,
                stepTranslated = "509 KEYCODE=$keyCode509",
                stepSend = if (sent) "等待写入 $payloadJson" else "未发送（会话未加密或插头断开）",
                stepAck = if (sent) "单向通道（官方无 ACK，若有手机回包自动记录）" else "未发送",
            )
            outputs.map { output ->
                if (output !is SessionAction.Write) output else SessionAction.Write(output.id, output.bytes) {
                    post {
                        if (attempt === current && !current.finished && !current.tearingDown) {
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.markWritten(509)
                        }
                    }
                }
            }
        }
    }

    private fun sendMedia555Command(current: Attempt, rawKeyCode: Int, resolvedKeyCode: Int, command: String) {
        val rawDesc = "rawKey=${org.caro.receiver.platform.media.MediaKeyForwarder.label(rawKeyCode)} resolved=${org.caro.receiver.platform.media.MediaKeyForwarder.label(resolvedKeyCode)} last515Playing=${current.last515Snapshot.playing}"
        val payloadJson = """{"command":"$command","parameter":{}}"""
        current.post {
            val outputs = runCatching { current.session.sendMediaControl(command) }.getOrElse { emptyList() }
            val sent = outputs.any { it is SessionAction.Write }
            Log.i(TAG, "[${current.id}] 555 TX $rawDesc -> command=$command -> payload=$payloadJson sent=$sent（并行通道，UIBC不动）")
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                555,
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.WAITING,
                if (sent) "TX 555 command=$command ($rawDesc)" else "未发出 555 command=$command",
                stepRaw = rawDesc,
                stepTranslated = "555 command=$command",
                stepSend = if (sent) "等待写入 $payloadJson" else "未发送（会话未加密或插头断开）",
                stepAck = if (sent) "已送出（等待手机回包或 515 状态变化）" else "未发送",
            )
            outputs.map { output ->
                if (output !is SessionAction.Write) output else SessionAction.Write(output.id, output.bytes) {
                    post {
                        if (attempt === current && !current.finished && !current.tearingDown) {
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.markWritten(555)
                        }
                    }
                }
            }
        }
    }

    private fun sendMedia556Query(current: Attempt, trigger: String, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - current.last556QueryAtMillis < 1_000L) return
        current.last556QueryAtMillis = now
        val plug556 = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(556)
        val payloadJson = """{"MediaDataReq":{"action":"${org.caro.receiver.core.dmsdp.DmsdpSession.MEDIA_PLAYBACK_STATE_ACTION_REGISTER}"}}"""
        current.post {
            val outputs = if (plug556) {
                runCatching { current.session.sendMediaPlaybackStateQuery() }.getOrElse { emptyList() }
            } else {
                emptyList()
            }
            val sent = outputs.any { it is SessionAction.Write }
            Log.i(TAG, "[${current.id}] ${if (sent) "556 TX($trigger)" else "556 BLOCKED($trigger, plug556=$plug556)"} payload=$payloadJson")
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                556,
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.WAITING,
                if (sent) "TX($trigger) $payloadJson" else "未发送($trigger, plug556=$plug556)",
                stepRaw = "触发=$trigger",
                stepTranslated = "556 注册/查询播控能力与播放态",
                stepSend = if (sent) "等待写入 $payloadJson" else "已阻断（$trigger, plug=$plug556）",
                stepAck = if (sent) "等待手机 556 validCommands/playbackState 回包..." else "未发送",
            )
            outputs.map { output ->
                if (output !is SessionAction.Write) output else SessionAction.Write(output.id, output.bytes) {
                    post {
                        if (attempt === current && !current.finished && !current.tearingDown) {
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.markWritten(556)
                        }
                    }
                }
            }
        }
    }

    private fun sendMedia556Unregister(current: Attempt) {
        val payloadJson = """{"MediaDataReq":{"action":"${org.caro.receiver.core.dmsdp.DmsdpSession.MEDIA_PLAYBACK_STATE_ACTION_UNREGISTER}"}}"""
        current.post {
            val outputs = runCatching {
                current.session.sendMediaPlaybackStateQuery(
                    action = org.caro.receiver.core.dmsdp.DmsdpSession.MEDIA_PLAYBACK_STATE_ACTION_UNREGISTER,
                    allowWhenUnplugged = true,
                )
            }.getOrElse { emptyList() }
            val sent = outputs.any { it is SessionAction.Write }
            Log.i(TAG, "[${current.id}] [插拔开关] 556 拔出，发送 $payloadJson 取消监听 -> sent=$sent")
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                556,
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.WAITING,
                "556 已拔出：发送 unregister 取消监听 (sent=$sent)",
                stepSend = if (sent) "已发 unregister 释放，后续已阻断" else "已阻断（插头已拔出）",
                stepAck = "已请求取消 556 监听",
            )
            outputs
        }
    }

    private fun stopFusionRequests(current: Attempt) {
        current.meta514DelayTask?.let(handler::removeCallbacks)
        current.meta514DelayTask = null
        current.listRequests.stop()
    }

    private fun sendListReceipt(current: Attempt, action: String) {
        if (!org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(528)) return
        val payload = current.fusion.receiptPayload(current.identity.host.fullModel, action)
        current.post {
            val outputs = current.session.sendDeviceData(1L, 528, payload)
            Log.i(TAG, "[${current.id}] 528 列表确认 ReceiptAction=$action 已入队=${outputs.any { it is SessionAction.Write }}")
            outputs
        }
    }

    private fun handleFusion515Media(current: Attempt, mediaEvent: org.caro.receiver.protocolhost.FusionMedia515Event) {
        val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(515)
        val merged = mediaEvent.merged
        if (merged != null) {
            current.last515Snapshot = org.caro.receiver.protocolhost.ProtocolMediaChannelHelper.Last515Snapshot(
                title = merged.name ?: current.last515Snapshot.title,
                artist = merged.artist ?: current.last515Snapshot.artist,
                rawStatus = merged.status ?: current.last515Snapshot.rawStatus,
                playing = merged.playing,
            )
        }
        if (plugged) {
            val replyPayload = """{"MediaDataResp":{"RespCode":100000}}""".encodeToByteArray()
            current.post {
                val outputs = current.session.sendDeviceData(1L, 515, replyPayload)
                val queued = outputs.any { it is SessionAction.Write }
                FusionProbeLogger.recordFusion515Frame(TAG, current.id, mediaEvent, plugged = true, replyQueued = queued)
                outputs
            }
            if (mediaEvent.trackOrStatusChanged) {
                (app as? org.caro.receiver.CaroApp)?.let {
                    VehicleBridge.showClusterSong(
                        it,
                        title = merged?.name,
                        artist = merged?.artist,
                        playing = merged?.playing ?: false,
                        positionSec = merged?.elapsedSec,
                        durationSec = merged?.totalSec,
                    )
                }
            }
        } else {
            FusionProbeLogger.recordFusion515Frame(TAG, current.id, mediaEvent, plugged = false, replyQueued = false)
        }
        if (mediaEvent.trackChanged && org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(556)) {
            sendMedia556Query(current, "融合515切歌查询")
        }
    }

    private fun handleFusion530Scene(current: Attempt, sceneEvent: org.caro.receiver.protocolhost.FusionScene530Event) {
        val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(530)
        val replyJson = org.caro.receiver.protocolhost.FusionScene530Parser.buildRespJson(
            id = sceneEvent.parsed.id,
            type = sceneEvent.parsed.type,
            cardClick = false,
        )
        if (plugged) {
            val payload = replyJson.encodeToByteArray()
            current.post {
                val outputs = current.session.sendDeviceData(1L, 530, payload)
                FusionProbeLogger.recordFusion530Frame(
                    TAG, current.id, sceneEvent, plugged = true, replyJson = replyJson,
                    replyQueued = outputs.any { it is SessionAction.Write },
                )
                outputs
            }
        } else {
            FusionProbeLogger.recordFusion530Frame(
                TAG, current.id, sceneEvent, plugged = false, replyJson = replyJson, replyQueued = false,
            )
        }
    }

    private fun handleFusion531Message(current: Attempt, msgEvent: org.caro.receiver.protocolhost.FusionMessage531Event) {
        val plugged = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(531)
        val awaitingUserConfirm = msgEvent.item?.needsUserConfirmation == true
        if (!plugged) {
            FusionProbeLogger.recordFusion531Frame(
                TAG, current.id, msgEvent, plugged = false, replyJson = null,
                replyQueued = false, awaitingUserConfirm = awaitingUserConfirm,
            )
            return
        }
        if (awaitingUserConfirm && !msgEvent.remembered) {
            FusionProbeLogger.recordFusion531Frame(
                TAG, current.id, msgEvent, plugged = true, replyJson = null,
                replyQueued = false, awaitingUserConfirm = true,
            )
            return
        }
        val replyJson = org.caro.receiver.protocolhost.FusionMessage531Parser.buildRespJson(
            id = msgEvent.parsed.id,
            type = msgEvent.parsed.type,
            clickedButtonIndex = if (msgEvent.remembered) 1 else null,
        )
        val payload = replyJson.encodeToByteArray()
        current.post {
            val outputs = current.session.sendDeviceData(1L, 531, payload)
            FusionProbeLogger.recordFusion531Frame(
                TAG, current.id, msgEvent, plugged = true, replyJson = replyJson,
                replyQueued = outputs.any { it is SessionAction.Write }, awaitingUserConfirm = false,
            )
            outputs
        }
    }

    private fun sendApps528ListRequest(
        current: Attempt,
        trigger: String,
        requestCode: Int? = org.caro.receiver.core.dmsdp.DmsdpSession.APPS_LIST_REQUEST_CODE_NO_CACHE,
    ) {
        val plug528 = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(528)
        if (current.config.desktop?.fusionActive == true) {
            if (!current.listRequests.started && !current.fusion.listLoaded) {
                Log.i(TAG, "[${current.id}] 528 等待首次请求条件，合并 $trigger")
                return
            }
            current.fusion.onRequestAttempt(plug528, trigger)
        }
        val callerModel = current.identity.host.fullModel
        val model2003 = current.config.identity.host.fullModel
        val carModeId = current.config.identity.host.fullModel
        val cmd5Port = current.fusionCmd5Port
        current.post {
            val out528 = if (plug528) {
                runCatching { current.session.sendAppsListRequest(callerModel, requestCode = requestCode) }.getOrElse { emptyList() }
            } else {
                emptyList()
            }
            val sent528 = out528.any { it is SessionAction.Write }
            FusionProbeLogger.record528Send(
                TAG,
                current.id,
                trigger,
                callerModel,
                plug528,
                sent528,
                requestCode = requestCode,
                modelId2003 = model2003,
                carModeId = carModeId,
                cmd5PortReceived = cmd5Port,
            )
            out528.map { output ->
                if (output !is SessionAction.Write) output else SessionAction.Write(output.id, output.bytes) {
                    post {
                        if (attempt === current && !current.finished && !current.tearingDown) {
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.markWritten(528)
                        }
                    }
                }
            }
        }
    }

    private fun sendApp529Operation(
        current: Attempt,
        appPackage: String,
        launch: Long,
        action: String = org.caro.receiver.core.dmsdp.DmsdpSession.APP_OP_ACTION_START,
    ) {
        val plug529 = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(529)
        current.post {
            val out529 = if (plug529) runCatching { current.session.sendAppOperation(appPackage, action) }.getOrElse { emptyList() } else emptyList()
            val sent529 = out529.any { it is SessionAction.Write }
            FusionProbeLogger.record529Send(TAG, current.id, appPackage, action, plug529, sent529)
            if (!sent529) post { current.fusion.on529Queued(launch, false, plug529) }
            out529.map { output ->
                if (output !is SessionAction.Write) output else SessionAction.Write(output.id, output.bytes) {
                    post {
                        if (attempt === current && !current.finished && !current.tearingDown) {
                            current.fusion.on529Queued(launch, true, plug529)
                            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.markWritten(529)
                        }
                    }
                }
            }
        }
    }

    private fun startWired(current: Attempt, port: Int) {
        if (current.tearingDown || current.wired != null) return
        val carInfo = try {
            // 端口取监听实际开在的端口；蓝牙地址必须和会话配置里的是同一个，几处的 deviceId 才同源。
            NearbySession.carInfo(current.identity.host, current.config.bluetoothAddress, CAR_IP, port)
        } catch (e: IllegalArgumentException) {
            current.causes.onFailure("生成 carInfo 失败：${e.message}")
            teardown(current)
            return
        }
        val route = current.route
        val wiredConfig = WiredSessionConfig(
            carInfo = carInfo,
            carAddress = CAR_ADDRESS,
            networkMode = if (route.userStack) {
                WiredSessionConfig.NetworkMode.USER_STACK
            } else {
                WiredSessionConfig.NetworkMode.VPN_TUN
            },
            timeouts = WiredTimeouts(permissionGraceMs = current.permissionGraceMs),
            vpnSessionName = VPN_SESSION_NAME,
            vpnConfigureIntent = AppIntents.openApp(app),
        )
        val wired = WiredSession(app, wiredConfig, object : WiredSession.Callback {
            override fun onStateChanged(state: WiredState) {
                post { onWiredState(current, state) }
            }

            override fun onUsbLinkReady(network: WiredNetwork, link: NtbPort) {
                val usbRunner = synchronized(current.usbRunnerLock) {
                    if (current.tearingDown || current.finished) {
                        Log.i(TAG, "连接已在收尾，跳过启动用户态协议栈")
                        return
                    }
                    UsbSocketRunner(
                        current.session,
                        { event -> onProtocolEvent(current, event) },
                        link,
                        CAR_ADDRESS.address,
                        UsbSocketRunner.Options(
                            threadName = "CarO-UsbStack-${current.id}",
                            log = { Log.i(TAG_SESSION, "[${current.id}] 用户态栈: $it") },
                            onThreadStart = { ThreadBoost.boostNetworkThread(it) },
                            onTerminated = { post { onRunnerTerminated(current) } },
                        ),
                    ).also { current.usbRunner = it }
                }
                usbRunner.start()
                Log.i(TAG, "用户态协议栈已启动（免 VPN 授权），开始处理手机连接")
            }

            override fun onUsbLinkClosing() {
                val runner = synchronized(current.usbRunnerLock) { current.usbRunner }
                runner?.close()
            }
        })
        current.wired = wired
        Log.i(TAG, "控制监听已就绪（端口 $port），carInfo ${carInfo.size} 字节已生成，开始等手机")
        wired.start()
    }

    private fun onWiredState(current: Attempt, state: WiredState) {
        if (current !== attempt || current.finished) return
        state.toProgress()?.let { apply(ConnectionSignal.Wired(it)) }
        if (state is WiredState.SendingCarInfo || state is WiredState.WaitingForPhoneSwitch ||
            state is WiredState.OpeningNetwork || state is WiredState.Connected
        ) {
            current.carInfoMaybeSent = true
        }
        current.waitingForSwitch = state is WiredState.WaitingForPhoneSwitch
        if (current.waitingForSwitch) watchUnplugWhileSwitching(current)
        if (state is WiredState.Connected) {
            current.stageTracer.mark(ConnectStageTracer.STAGE_TCP_CONNECTED, detail = "wired_network")
        }
        if (state is WiredState.Ended) {
            current.wiredEnded = true
            current.replugRequired = state.replugRequired
            current.causes.onWiredEnded(state.reason, state.detail)
            if (current.tearingDown) maybeFinish(current) else teardown(current)
        }
    }

    /**
     * 等手机切成 USB 网卡时，平台层对拔线只记一笔、对重插回来的普通状态手机也不理，要等满切换上限（90 秒）才结束。
     * 界面这时让用户「拔线等 5 秒再插」，所以这里自己看：手机连续不在 [REPLUG_ABSENT_MS] 就结束这次连接，
     * 这段离开算作已经满足拔线重插，马上开始下一次等插线。正常切换只断开一两秒，等用户在手机上点「连接」时手机一直在。
     */
    private fun watchUnplugWhileSwitching(current: Attempt) {
        if (current.switchWatchRunning) return
        current.switchWatchRunning = true
        current.switchAbsence.reset()
        handler.post(object : Runnable {
            override fun run() {
                if (current.finished || current.tearingDown || !current.waitingForSwitch) {
                    current.switchWatchRunning = false
                    return
                }
                val now = SystemClock.elapsedRealtime()
                current.switchAbsence.update(phonePresent(), now)
                if (current.switchAbsence.awayFor(now) >= REPLUG_ABSENT_MS) {
                    current.switchWatchRunning = false
                    Log.i(TAG, "等手机切换时手机已拔下 ${REPLUG_ABSENT_MS / 1000} 秒以上：结束这次连接，重新等插线")
                    current.replugSatisfied = true
                    current.causes.onWiredEnded(WiredEndReason.PHONE_UNPLUGGED, null)
                    apply(ConnectionSignal.StopRequested)
                    teardown(current)
                    return
                }
                handler.postDelayed(this, GATE_POLL_MS)
            }
        })
    }

    private fun onRunnerTerminated(current: Attempt) {
        if (current.finished) return
        val failure = if (current.userStackMode) current.usbRunner?.failure else current.runner.failure
        failure?.let {
            Log.e(TAG, "第 ${current.id} 次连接的执行器意外结束", it)
            current.causes.onFailure("执行器意外结束：${it.javaClass.simpleName}：${it.message}")
        }
        if (current.tearingDown) {
            maybeFinish(current)
        } else {
            apply(ConnectionSignal.StopRequested)
            teardown(current)
        }
    }

    /** 按顺序收尾：快速解绑并将阻塞 close 移出调度线程，避免卡住后续调度与状态切换。可重复调用。 */
    private fun teardown(current: Attempt) {
        if (current.tearingDown) return
        val handlerStart = SystemClock.elapsedRealtime()
        (app as? org.caro.receiver.CaroApp)?.let {
            VehicleBridge.callLinkChanged(it, current, active = false, phoneAddress = null)
        }
        if (current.config.desktop?.mirrorActive == true) current.mirror.clear()
        mutableMirror.value = null
        (app as? org.caro.receiver.CaroApp)?.syncMirrorOverlay("有线连接收尾")
        current.fusion.clear()
        mutableFusion.value = null
        val usbRunnerToClose = synchronized(current.usbRunnerLock) {
            current.tearingDown = true
            current.plugListener?.let {
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.removePlugListener(it)
                current.plugListener = null
            }
            current.driving.stop()
            stopFusionRequests(current)
            current.usbRunner
        }
        current.inputReady = false
        MediaKeys.gone(current.keys)
        // 0. 立即解绑视频解码器并先发非阻塞 stop。
        val decoder = synchronized(current.decoderLock) {
            current.sink.target = null
            mutableDecoder.value = null
            current.videoDecoder.also { current.videoDecoder = null }
        }
        usbRunnerToClose?.stop()
        current.runner.stop()
        // 3. 有线链路：稍等一下，让 TEARDOWN 和关连接的包经 TUN、USB 发到手机，再停。
        val wired = current.wired
        if (wired != null && !current.wiredEnded) {
            val drainStop = Runnable { if (!current.wiredEnded) wired.stop() }
            val stopTimeout = Runnable {
                if (!current.finished && !current.wiredEnded) {
                    Log.w(TAG, "有线会话 ${WIRED_STOP_TIMEOUT_MS / 1000} 秒内没有结束，不再等（下次开始可能报「已有有线会话」）")
                    current.wiredEnded = true
                    // 它的结束报告之后才到也没人收了：发 carInfo 时就当这次插入已经用掉，宁可多要一次拔线重插。
                    current.replugRequired = current.carInfoMaybeSent
                    maybeFinish(current)
                }
            }
            current.wiredDrainStop = drainStop
            current.wiredStopTimeout = stopTimeout
            handler.postDelayed(drainStop, LINK_DRAIN_MS)
            handler.postDelayed(stopTimeout, WIRED_STOP_TIMEOUT_MS)
        }
        val handlerBlockMs = (SystemClock.elapsedRealtime() - handlerStart).coerceAtLeast(0L)
        current.stageTracer.markTeardown(
            ConnectStageTracer.STAGE_TEARDOWN_START,
            detail = "offHandler=true handlerBlockMs=${handlerBlockMs}ms",
        )
        teardownExecutor.execute {
            val decoderCloseThread = decoder?.let { d ->
                Thread({ runCatching { d.close() } }, "CarO-DecoderClose-${current.id}").apply {
                    isDaemon = true
                    start()
                }
            }
            // 1. 协议层（独立清理线程上等待，不堵调度线程）。
            runCatching { usbRunnerToClose?.close() }
            runCatching { current.runner.close() }
            current.stageTracer.markTeardown(ConnectStageTracer.STAGE_TEARDOWN_RUNNER)
            // 2. 声音：先关麦克风再关音频输出，避免 audio.close 退出通话模式时反调 restartMic 重启录音。
            runCatching { current.mic.close() }
            runCatching { current.audio.close() }
            val lateDecoder = synchronized(current.decoderLock) {
                current.sink.target = null
                current.videoDecoder.also { current.videoDecoder = null }
            }
            runCatching { lateDecoder?.close() }
            decoderCloseThread?.let { runCatching { it.join(500L) } }
            current.stageTracer.markTeardown(ConnectStageTracer.STAGE_TEARDOWN_MEDIA)
            current.stageTracer.markTeardown(ConnectStageTracer.STAGE_TEARDOWN_DONE, detail = "offHandler=true")
            post { maybeFinish(current) }
        }
    }

    private fun maybeFinish(current: Attempt) {
        if (current.finished || !current.tearingDown) return
        if (current.userStackMode) {
            if (current.usbRunner?.isTerminated == false) return
        } else if (!current.runner.isTerminated) {
            return
        }
        if (current.wired != null && !current.wiredEnded) return
        current.finished = true
        (app as? org.caro.receiver.CaroApp)?.let { VehicleBridge.clearClusterSong(it) }
        current.wiredDrainStop?.let(handler::removeCallbacks)
        current.wiredStopTimeout?.let(handler::removeCallbacks)
        stopFusionRequests(current)
        current.wiredDrainStop = null
        current.wiredStopTimeout = null
        if (attempt === current) {
            attempt = null
            inputTarget = null
        }
        val cause = current.causes.result()
        // 手机要求免码回连但车机没有配对记录：拔线重插无法解决，直接提示在手机上删除车机重新配对。
        val authNotTrusted = (cause as? EndCause.Session)?.reason.let {
            it is EndReason.AuthFailed && it.failure === AuthFailure.NotTrusted
        }
        val keepConnecting = connectionWanted && current.replugRequired && cause !is EndCause.UserStop && !authNotTrusted
        // 等切换时已经拔下够久：不用再等拔线重插。
        val replugPending = current.replugRequired && !current.replugSatisfied && !authNotTrusted
        Log.i(
            TAG,
            "第 ${current.id} 次连接已收尾：$cause；" + when {
                authNotTrusted -> "手机要求免码回连但车机没有它的配对记录，请在手机上删除这台车机再重新配对"
                !current.replugRequired -> "没有发过 carInfo"
                replugPending -> "这次插入已经用过，要拔线等 5 秒再插"
                else -> "手机已经拔下够久，可以直接再插"
            },
        )
        if (replugPending) gate.arm(SystemClock.elapsedRealtime(), phonePresent())
        if (!keepConnecting) connectionWanted = false
        apply(ConnectionSignal.AttemptFinished(cause, replugPending, keepConnecting))
        (app as? org.caro.receiver.CaroApp)?.let { appInst ->
            VehicleBridge.appYieldEnded(appInst, "有线 HiCar #${current.id}") { appInst.hasAnyProjectionActive() }
        }
        if (!keepConnecting) {
            releaseForeground()
        } else if (!replugPending) {
            beginAttempt()
        }
        ensureGatePolling()
    }

    // ---------------------------------------------------------------- 拔线重插

    private fun gateOpen(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (gate.isArmed) gate.onPresence(phonePresent(), now)
        return gate.isOpen(now)
    }

    /** 闸门关着时每半秒查一次手机在不在：用户没在连接时也查，好判断下一次插线是不是拔够了时间。 */
    private fun ensureGatePolling() {
        if (gatePolling || !gate.isArmed) return
        gatePolling = true
        handler.post(gatePoll)
    }

    private val gatePoll = object : Runnable {
        override fun run() {
            gatePolling = false
            if (!gate.isArmed) return
            val now = SystemClock.elapsedRealtime()
            val present = phonePresent()
            gate.onPresence(present, now)
            if (gate.isOpen(now)) {
                gate.disarm()
                Log.i(TAG, "手机已拔下 ${REPLUG_ABSENT_MS / 1000} 秒以上，可以重新连接")
                if (connectionWanted && attempt == null) beginAttempt()
                return
            }
            if (connectionWanted && attempt == null) apply(ConnectionSignal.ReplugWaiting(unplugged = !present))
            gatePolling = true
            handler.postDelayed(this, GATE_POLL_MS)
        }
    }

    /** 车机上插着处于可用状态（普通、USB 调试、USB 网卡）的华为 / 荣耀手机。 */
    private fun phonePresent(): Boolean {
        val usb = usbManager ?: return false
        return try {
            usb.deviceList.values.any { UsbDescriber.phoneMode(it) in PRESENT_MODES }
        } catch (e: RuntimeException) {
            false
        }
    }

    // ---------------------------------------------------------------- 前台服务

    private fun requestForeground(): Boolean {
        if (wantsForeground) return true
        // 先置位：服务起来时据此决定留在前台还是退出。
        wantsForeground = true
        return try {
            ContextCompat.startForegroundService(app, Intent(app, ConnectionService::class.java))
            true
        } catch (e: RuntimeException) {
            // 例如安卓 12 起应用在后台时不能起前台服务。
            Log.e(TAG, "起不了前台服务", e)
            wantsForeground = false
            false
        }
    }

    private fun releaseForeground() {
        if (!wantsForeground) return
        wantsForeground = false
        notifyHost()
    }

    private fun notifyHost() {
        mainHandler.post { for (listener in hostListeners) listener.onControllerChanged() }
    }

    // ---------------------------------------------------------------- 工具

    private fun apply(signal: ConnectionSignal) {
        val before = mutableState.value
        val after = ConnectionReducer.reduce(before, signal)
        if (after == before) return
        mutableState.value = after
        // 回控刚就绪：清一次本地触摸状态，就绪前按下的手指不会接着发 MOVE。
        if (after.inputReady && !before.inputReady) mutableTouchResets.update { it + 1 }
        if (after.phase != before.phase || after.step != before.step) {
            Log.i(TAG, "状态 ${before.phase}/${before.step} → ${after.phase}/${after.step}")
            notifyHost()
        }
    }

    private fun post(block: () -> Unit) {
        handler.post(block)
    }

    private fun WiredState.toProgress(): WiredProgress? = when (this) {
        WiredState.Idle -> null
        WiredState.WaitingForPhone -> WiredProgress.WaitingForPhone
        WiredState.UsbDebuggingOn -> WiredProgress.UsbDebuggingOn
        is WiredState.WaitingForUsbPermission -> WiredProgress.WaitingForUsbPermission(forNetwork = stage == UsbStage.USB_NETWORK)
        WiredState.SendingCarInfo -> WiredProgress.SendingCarInfo
        is WiredState.WaitingForPhoneSwitch -> WiredProgress.WaitingForPhoneSwitch(slow)
        WiredState.OpeningNetwork -> WiredProgress.OpeningNetwork
        is WiredState.Connected -> WiredProgress.NetworkReady
        is WiredState.Ended -> WiredProgress.Ended(reason, replugRequired, detail)
    }

    /** 选一个空闲端口作控制监听端口（配置要求具体端口）。之后执行器在同一端口上开监听，中间被占的概率可以忽略。 */
    @Throws(IOException::class)
    private fun pickControlPort(): Int = ServerSocket().use { probe ->
        probe.reuseAddress = true
        probe.bind(InetSocketAddress(InetAddress.getByAddress(ByteArray(4)), 0))
        probe.localPort
    }

    companion object {
        private const val TAG = "CarO-Connection"
        private const val TAG_SESSION = "CarO-Session"

        /** 车机在 USB 网卡上的地址：carInfo 里这个字段定长 14 个字符，取 192.168.66.x 里正好 14 个字符的一个。 */
        const val CAR_IP = "192.168.66.150"
        private val CAR_ADDRESS =
            InetAddress.getByAddress(CAR_IP.split('.').map { it.toInt().toByte() }.toByteArray()) as Inet4Address

        private const val VPN_SESSION_NAME = "CarO"

        /** 执行器收尾后再等这么久才停有线链路，让 TEARDOWN 等最后几个包经 USB 发出去。 */
        private const val LINK_DRAIN_MS = 200L

        /** 停有线会话后等它报结束的上限。 */
        private const val WIRED_STOP_TIMEOUT_MS = 15_000L

        /** 手机要连续拔下这么久，才自动开始下一次连接。 */
        private const val REPLUG_ABSENT_MS = 5_000L
        /** 结合插线系统广播即时响应，拔线闸门与切网卡离开检测兜底轮询周期收敛至 500ms（原 2000ms）。 */
        private const val GATE_POLL_MS = 500L

        private const val FOREGROUND_FAILED = "前台服务启动失败"

        private val PRESENT_MODES = setOf(PhoneUsbMode.NORMAL, PhoneUsbMode.USB_DEBUGGING, PhoneUsbMode.NCM)
    }
}
