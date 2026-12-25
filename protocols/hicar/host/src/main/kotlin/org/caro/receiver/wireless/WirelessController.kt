package org.caro.receiver.wireless

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.caro.receiver.IdentityLoader
import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.audio.AudioOutput
import org.caro.receiver.audio.MicInput
import org.caro.receiver.audio.MicPermission
import org.caro.receiver.platform.vehicleui.DrivingReporter
import org.caro.receiver.vehicle.VehicleBridge
import org.caro.receiver.connection.BluetoothAddressPolicy
import org.caro.receiver.connection.BluetoothSource
import org.caro.receiver.connection.CarHome
import org.caro.receiver.connection.DeviceInfo
import org.caro.receiver.connection.DisplayPlan
import org.caro.receiver.connection.VideoClarity
import org.caro.receiver.connection.withClarity
import org.caro.receiver.core.common.identity.HostIdentity
import org.caro.receiver.core.hisight.AccessUnit
import org.caro.receiver.core.hisight.AccessUnitSink
import org.caro.receiver.core.nearby.BleAdvertisement
import org.caro.receiver.core.session.SessionEvent
import org.caro.receiver.core.session.SessionAction
import org.caro.receiver.core.session.SessionOutput
import org.caro.receiver.core.session.SocketRunner
import org.caro.receiver.core.session.VideoParameters
import org.caro.receiver.core.session.WirelessEndReason
import org.caro.receiver.core.session.WirelessEvent
import org.caro.receiver.core.session.WirelessReceiverConfig
import org.caro.receiver.core.session.WirelessReceiverSession
import org.caro.receiver.core.session.WirelessRunnerBridge
import org.caro.receiver.core.session.WirelessStep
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
import org.caro.receiver.platform.bluetooth.BleBeacon
import org.caro.receiver.platform.bluetooth.BluetoothStatus
import org.caro.receiver.platform.bluetooth.RfcommClient
import org.caro.receiver.platform.bluetooth.RfcommServer
import org.caro.receiver.platform.log.Log
import org.caro.receiver.platform.media.CongestionBitrateController
import org.caro.receiver.platform.media.ThreadBoost
import org.caro.receiver.platform.media.VideoDecoder
import org.caro.receiver.platform.media.VideoStats
import org.caro.receiver.platform.wifi.CarHotspot
import org.caro.receiver.platform.wifi.CarHotspotSettings
import org.caro.receiver.platform.wifi.CarHotspotSwitch
import org.caro.receiver.platform.wifi.LocalHotspotOwner
import org.caro.receiver.platform.wifi.MacText
import org.caro.receiver.platform.wifi.WifiBand
import org.caro.receiver.platform.wifi.DirectGroupStandby
import org.caro.receiver.platform.wifi.WifiDirectGroupOwner
import org.caro.receiver.platform.wifi.WifiStatus
import org.caro.receiver.settings.AppSettings
import org.caro.receiver.settings.AudioPreferences
import org.caro.receiver.settings.ClarityPreferences
import org.caro.receiver.settings.WirelessMode
import org.caro.receiver.settings.WirelessNetworkPreferences
import org.caro.receiver.settings.WirelessPreferences
import org.caro.receiver.startup.BluetoothSilentPolicy
import org.caro.receiver.startup.BootStartPolicy
import org.caro.receiver.trust.FileTrustStore
import org.caro.receiver.trust.TrustStoreCorruptException
import org.caro.receiver.wifi.CarHotspotAuto
import org.caro.receiver.wifi.CarHotspotAutoPreferences
import org.caro.receiver.wifi.HostHotspotProvisioner
import org.caro.receiver.wifi.ScanPause
import org.caro.receiver.wifi.hotspotOpenFailure
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import androidx.compose.runtime.Stable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 无线投屏（扫码 → 蓝牙 → 车机开热点 → 投屏）的总调度。进程内唯一（应用对象持有），有连接期间由前台服务
 * [WirelessService] 保活。和有线的 [org.caro.receiver.connection.ConnectionController] 互斥：同时只能有一种连接。
 *
 * 一次连接的接线：
 * 1. 检查条件（系统能开本地热点、身份资产、车机真实蓝牙地址、蓝牙开着、运行时权限、信任库、画布），
 *    建 [WirelessReceiverConfig]（声明接受触摸、声音按设置）；
 * 2. 起前台服务；[SocketRunner] 经 [WirelessRunnerBridge] 跑 [WirelessReceiverSession]：TCP 部分由执行器做，蓝牙、WiFi 动作
 *    交给 [WirelessPlatformExecutor] 接到平台层；
 * 3. 会话事件、无线事件归并成 [state]：PairingReady 时显示二维码和连接码；VideoNegotiated 时在协议线程上建 [VideoDecoder]，
 *    之后每帧同步送进解码器；声音沿用有线的 [AudioOutput]。
 *
 * 收尾：会话结束（WirelessEvent.Ended）或用户停止 → 执行器 close（会话按顺序发 TEARDOWN、关蓝牙、关热点）→ 声音、解码器关掉
 * → 平台资源兜底关闭 → 回到空闲，显示原因。和有线不同，没有「拔线重插」：结束后点开始就能再来一次（会出新的二维码）。
 *
 * 自动连接手机（设置「自动连接手机」，默认开；规则在 [ReconnectPolicy]、[ReconnectTriggers]）：只拨用无线连成功过的手机，
 * 由车机主动拨（车机当蓝牙客户端发起，[startReconnect][org.caro.receiver.core.session.WirelessReceiverSession.startReconnect]），
 * 手机热点关着时手机不弹框直接连。两个触发点：
 * - 手机的经典蓝牙连上车机（[onPhoneBluetooth]，系统广播经 [BluetoothConnectionReceiver] 转来，本应用没在运行时由系统拉起）；
 * - 界面回到前台（[onAppForeground]，含开机自动打开）：拨最近连成功的那台。一次蓝牙连接只拨一次，用户点了停止也不重拨。
 * 界面不在前台时先把它带到前台再拨（[surfaceUi]）：车主要看到投屏；而且安卓 10 起定位权限只在界面在前台时算数，否则开不了热点。
 * 有线在等插线时，认识的手机蓝牙连上就请有线停下、改走无线。拨号没成就回到空闲，界面上一行说明，不再等。
 * 用户点「开始无线连接」是扫码连接（新手机配对，配对过的手机扫码免输码）。被动等手机回连（「等已配对的手机回连」、BLE 广播）
 * 已不再自动进入，相关代码待删。
 *
 * WiFi（规则在 [WirelessNetworkPlan]）：车机开本地热点（[LocalHotspotOwner]，安卓 8.0 起才有，更早的车机用不了无线）。
 * 有连接在进行时就先把热点开好留着（车机主动回连要等车机连上手机的蓝牙控制通道之后才开，手机不在时不碰车机 WiFi），
 * 手机认证通过后直接用；连接结束就关（[syncHotspotStandby]），这期间车机自己的 WiFi 会被热点顶掉。
 * 「退出后恢复车机 WiFi」开着时，热点关掉后由 [wifiRestore] 把车机 WiFi 开回来（安卓 10 起改为提示车主）。
 *
 * 另一个设置：「只用数据线连接」开着时完全不做无线（不拨手机、开始不了，手机还没连上的扫码等待立刻停）。
 *
 * 线程：调度在自己的 [HandlerThread] 上串行执行，公开方法可以在任意线程调用（[sendInput] 在主线程，直接投到协议线程）。
 * 日志标签 `CarO-Wireless`。
 */
@Stable
class WirelessController(
    context: Context,
    private val wiredActive: () -> Boolean,
    /** 有线只是在等插线（手机还没插上）。 */
    private val wiredWaitingForPhone: () -> Boolean = { false },
    /** 请有线停下等插线（认识的手机蓝牙连上、要改走无线时）。 */
    private val stopWiredWaiting: () -> Unit = {},
    /** 让有线回到等插线（为无线让路之后，无线没拨成或连接结束时）。 */
    private val resumeWiredWaiting: () -> Unit = {},
    /**
     * 车机上插着能走有线的手机。插线会拉起有线，但有线的开始请求生效前有一小段时间状态还没变（[wiredActive] 为假），
     * 自动拨手机看这一项，免得和刚开始的有线同时进行。
     */
    private val phoneOnCable: () -> Boolean = { false },
    /** 其他投屏协议（如 CarPlay）正在连接或投屏：为真时 HiCar 自动连接、蓝牙回连与热点预热一律暂停，避免踢掉对方。 */
    private val otherProtocolActive: () -> Boolean = { false },
) {

    /** 前台服务监听：要不要留在前台、通知内容要不要更新。在主线程上回调。 */
    fun interface HostListener {
        fun onControllerChanged()
    }

    private val app: Context = context.applicationContext ?: context

    /** 「连接时暂停车机 WiFi 扫描」；单元测试里没有应用对象时为 null。 */
    private val scanPause: ScanPause? get() = org.caro.receiver.platform.host.HostRuntimeCallbacks.scanPause?.invoke() as? ScanPause
    private val carHotspotAuto: CarHotspotAuto? get() = org.caro.receiver.platform.host.HostRuntimeCallbacks.carHotspotAuto?.invoke() as? CarHotspotAuto
    private val fallbackHostHotspotProvisioner by lazy { HostHotspotProvisioner(app) }
    private val hostHotspotProvisioner: HostHotspotProvisioner
        get() = (org.caro.receiver.platform.host.HostRuntimeCallbacks.hostHotspotProvisioner?.invoke() as? HostHotspotProvisioner) ?: fallbackHostHotspotProvisioner
    private val settings = AppSettings(app)
    private val dataGrants = ProtocolDataGrants(app)
    private val worker = HandlerThread("CarO-Wireless").also { it.start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val trustDir by lazy { File(app.noBackupFilesDir, FileTrustStore.DIRECTORY_NAME) }

    private val mutableState = MutableStateFlow(WirelessUiState())

    /** 无线连接页看的状态。 */
    val state: StateFlow<WirelessUiState> = mutableState.asStateFlow()

    private val mutableMirror = MutableStateFlow<MirrorPresentation?>(null)
    val mirrorWindow = mutableMirror.asStateFlow()

    private val mutableFusion = MutableStateFlow<FusionPresentation?>(null)
    val fusionWindow = mutableFusion.asStateFlow()

    fun mirrorAction(id: Int, resolution: MirrorSize?) = post {
        attempt?.takeUnless { it.tearingDown }?.mirror?.userAction(id, resolution)
        org.caro.receiver.platform.host.HostRuntimeCallbacks.syncMirrorOverlay?.invoke("无线镜像本地操作")
    }

    fun fusionShowOverlay(id: Int) = post {
        Log.i(TAG, "[$id] [点击] 融合 收起投屏并回融合页 当前投屏=${mutableFusion.value?.projectionSource}")
        attempt?.takeUnless { it.tearingDown || it.finished }?.fusion?.showOverlay(id)
    }

    fun fusionShowProjection(id: Int) {
        Log.i(TAG, "[$id] [点击] 融合 进入 HiCar 当前投屏=${mutableFusion.value?.projectionSource}")
        fusionLaunchApp(id, FusionDesktopController.HICAR_DESKTOP_PACKAGE)
    }

    fun fusionRefreshApps(id: Int) = post {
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

    fun fusionSaveOrder(id: Int, packages: List<String>) = post {
        attempt?.takeUnless { it.tearingDown || it.finished }?.fusion?.saveOrder(id, packages)
    }

    fun fusionLaunchApp(id: Int, appPackage: String) = post {
        Log.i(TAG, "[$id] [点击] 融合 打开应用 $appPackage 当前投屏=${mutableFusion.value?.projectionSource}")
        val current = attempt?.takeUnless { it.tearingDown || it.finished } ?: return@post
        if (current.id != id || appPackage.isBlank()) return@post
        current.fusion.requestLaunch(appPackage) { launch -> sendApp529Operation(current, appPackage, launch) }
    }

    fun fusionDismissNavRelay(id: Int) = post {
        val current = attempt?.takeUnless { it.tearingDown || it.finished } ?: return@post
        if (current.id != id) return@post
        current.fusion.dismissNavRelay()
    }

    /** 融合桌面 531 授权/弹框消息用户点击按钮后的官方 MessageDataResp 回包入口。 */
    fun fusionReply531Message(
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
            current.runner.submit {
                val outputs = current.bridge.sendDeviceData(1L, 531, payload)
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
    fun sendFusionAppStart(appPackage: String) = post {
        val current = attempt?.takeUnless { it.tearingDown || it.finished } ?: return@post
        if (appPackage.isBlank()) return@post
        current.fusion.requestLaunch(appPackage) { launch -> sendApp529Operation(current, appPackage, launch) }
    }

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（回控刚就绪、或发送端报告状态对不上时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    /** 前台服务应该在前台：有连接期间为 true。 */
    @Volatile
    var wantsForeground: Boolean = false
        private set

    /** 前台服务真的进了前台（服务自己报）。开机静默连接据此判断后台等待建立起来没有。 */
    @Volatile
    var serviceInForeground: Boolean = false
        set

    /** 有一次无线连接在进行（含等已配对的手机回连）。 */
    val isActive: Boolean get() = state.value.active

    /** 有线要不要因为无线而不开始：扫码等待里手机还没连上时不挡（有线来了就让出）。 */
    val blocksWired: Boolean get() = ReconnectPolicy.blocksWired(state.value)

    /** 手机已经经蓝牙连上无线（正在连、投屏中）：这时插线不算数（多半是在充电），无线照常用。 */
    val phoneOnWireless: Boolean get() = ReconnectPolicy.phoneOnWireless(state.value)

    /** 自动回连排着下一次等待（两次等待之间）：前台服务的通知据此显示「正在等已配对的手机回连」。 */
    @Volatile
    var autoRetryPending: Boolean = false
        private set

    private val hostListeners = CopyOnWriteArrayList<HostListener>()
    private val wirelessPrefs = WirelessPreferences(app)
    private val networkPrefs = WirelessNetworkPreferences(app)

    /** 「退出后恢复车机 WiFi」：连接结束后复查车机 WiFi，安卓 10 起打不开时 [WifiRestorer.needsUser] 给无线页显示提示。 */
    val wifiRestore = WifiRestorer(app, handler, { networkPrefs.restoreWifiOnExit }) { Log.i(TAG, it) }

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    @Volatile
    private var attempt: Attempt? = null
    private var attemptCounter = 0
    private var attemptGeneration = 0L
    private val activeTeardowns = java.util.concurrent.atomic.AtomicInteger(0)
    private val teardownExecutor = java.util.concurrent.Executors.newCachedThreadPool { r ->
        Thread(r, "CarO-Wireless-Teardown").apply { isDaemon = true }
    }
    private val prewarmExecutor = java.util.concurrent.Executors.newCachedThreadPool { r ->
        Thread(r, "CarO-Wireless-Prewarm").apply { isDaemon = true }
    }
    private val directGroupStandby = DirectGroupStandby(app) { Log.i(TAG, "直连预热：$it") }
    @Volatile
    private var lastPrewarmAtMs: Long = 0L
    /** 车机主动回连什么时候拨、拨谁（冷却、一次蓝牙连接只拨一次）。 */
    private val triggers = ReconnectTriggers(RECONNECT_COOLDOWN_MS)

    /** 统一重试与熔断守卫：自动回连、认证失败、热点开启、蓝牙拨号四路计数/退避/上限/成功清零。 */
    private var pinRecoveryStarted: Long? = null
    private val retryGuard = WirelessRetryGuard(log = { Log.i(TAG, it) })

    /** 有线在等插线时来了要拨的手机：先请有线停下，等它停好再拨（[onWiredChanged]）。 */
    private var pendingAfterWired: PendingReconnect? = null

    /** 用户点了停止：空闲说明显示「手机蓝牙重新连上时再自动连」，下次开始连接时清掉。 */
    private var userStopped = false

    /** 正在等界面带到前台再拨（超时前界面回到前台会立即接续拨号，不再白等或误判失败）。 */
    private class PendingSurfaceDial(
        val target: ReconnectTarget,
        val resumeWiredAfter: Boolean,
        val manualReconnect: Boolean,
        val timeout: Runnable,
    )

    private var pendingSurfaceDial: PendingSurfaceDial? = null
    private val waitingForUi: Boolean get() = pendingSurfaceDial != null

    /** 收到手机蓝牙连上广播后的防抖待拨：等蓝牙链路稳定 [BLUETOOTH_SETTLE_MS] 再发起 RFCOMM，避免和车机解锁时的 HFP/A2DP 建链互抢。 */
    private class PendingBluetoothDial(
        val address: String,
        val runnable: Runnable,
    )

    private var pendingBluetoothDial: PendingBluetoothDial? = null
    private var autoRetry: Runnable? = null
    /** 记录本次蓝牙连接周期内已经执行过单次静默自动重拨的手机地址，防无限循环重拨。 */
    private var silentRetriedAddress: String? = null
    private var lastWiredActive = false

    /**
     * 热点提前开好：认证通过才申请时正赶上手机关掉自己的热点、车机 WiFi 刚断，实测安卓 10 车机上系统一直不回话。
     * 什么时候开、什么时候关见 [syncHotspotStandby]。
     */
    private var hotspotStandby = false

    /** 最近一次无线停下是不是用户点了停止（给「退出后恢复车机 WiFi」）。 */
    private var lastEndByUser = false

    /** 广播序列号：进程起来时随机取初值，每发布一次加 1。 */
    private var beaconSequence = SecureRandom().nextInt(SEQUENCE_RANGE)

    init {
        // 蓝牙打开时看看要不要进入等待（车机开机时蓝牙常常比应用晚就绪）。这是只有系统能发的广播，导出也无妨。
        val bluetoothState = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val on = intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON
                if (on) post { refreshIdleStatus("蓝牙打开了") }
            }
        }
        try {
            ContextCompat.registerReceiver(
                app, bluetoothState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED,
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "注册不了蓝牙开关的广播：${e.message}")
        }
        // 清单里「手机蓝牙连上」的入口按设置启停（安装后第一次启动、设置在别处被改过时对齐）。
        handler.post { syncBluetoothReceiver() }
    }

    /** 发触摸用，主线程读。 */
    @Volatile
    private var inputTarget: Attempt? = null


    // ---------------------------------------------------------------- 对外操作（任意线程）

    /**
     * 「开始无线连接」：亮二维码等扫码；最近连成功的那台手机蓝牙正连着车机时，同时由车机去拨它，谁先连上走谁
     * （手机自己回连在断开后一段时间内不会来，车机拨号不受这个限制）。运行时权限由界面先申请好（见 [WirelessStartFlow]）。
     */
    fun start() = post {
        if (attempt != null) return@post
        pinRecoveryStarted = null
        Log.i(TAG, "点击无线开始，等待蓝牙")
        retryGuard.onManualStart()
        cancelAutoRetry()
        cancelPendingSurfaceDial()
        cancelPendingBluetoothDial()
        begin(Kind.MANUAL, dial = manualDialTarget())
    }

    /**
     * 点「开始」时顺带拨的手机：最近连成功的那台、蓝牙正连着车机、读得到设备名才拨。是用户点的，不看「自动连接手机」开关、
     * 冷却和「一次蓝牙连接只拨一次」。
     */
    private fun manualDialTarget(): ReconnectTarget? {
        val last = wirelessPrefs.lastPhone ?: return null
        val adapter = BluetoothStatus.adapter(app) ?: return null
        if (phoneConnected(adapter, last) != true) return null
        val name = phoneName(adapter, last) ?: return null
        return ReconnectTarget(last, name)
    }

    /**
     * 让出后台等待/待机资源给其他投屏协议（如 CarPlay），不记作用户主动停止（避免污染 userStopped 导致退出 CarPlay 后 HiCar 无法自动回连）。
     */
    fun yieldToOtherProtocol() = post {
        cancelAutoRetry()
        cancelPendingSurfaceDial()
        cancelPendingBluetoothDial("其他投屏协议启动，让出待拨")
        yieldWaiting("其他投屏协议启动让出", anyKind = false)
        if (attempt == null) {
            setAutoHold(AutoHold.OTHER_PROTOCOL_ACTIVE)
            releaseForeground()
        }
    }

    /**
     * 已知手机蓝牙 ACL_CONNECTED 到达时立即并行预热（独立线程池，不占连接调度线程，幂等且失败仅记日志不弹窗）：
     * - 身份配置与加密曲线预热；
     * - 融合桌面缓存图标提前按目标尺寸预解码；
     * - WiFi 直连模式下提前并行准备直连组（不中断车机 WiFi），认证完直接 0ms 接管。
     */
    fun prewarmForKnownPhone(address: String, source: String) {
        if (wirelessPrefs.wiredOnly || wiredActive() || otherProtocolActive()) return
        if (org.caro.receiver.platform.host.HostRuntimeCallbacks.isAnyProjectionActive?.invoke() == true) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPrewarmAtMs < PREWARM_DEDUP_MS) {
            Log.i(TAG, "并行预热幂等跳过（来源=$source，距上次 ${now - lastPrewarmAtMs}ms）")
            return
        }
        lastPrewarmAtMs = now
        prewarmExecutor.execute {
            val t0 = SystemClock.elapsedRealtime()
            val mode = wirelessPrefs.wirelessMode
            val desktopMode = settings.desktopMode
            Log.i(TAG, "并行预热触发（来源=$source，无线方式=$mode，桌面档=$desktopMode）")
            // 1. 若走 WiFi 直连且未在连接中，提前并行拉起直连组（与蓝牙稳定/握手重叠）。
            val directWarmed = if (mode == WirelessMode.DIRECT && attempt == null) {
                runCatching { directGroupStandby.warm(source) }.getOrDefault(false)
            } else {
                false
            }
            // 2. 身份参数与认证曲线预加载。
            val idStart = SystemClock.elapsedRealtime()
            val idLoaded = runCatching { IdentityLoader.load(app) is IdentityLoader.Result.Loaded }.getOrDefault(false)
            runCatching { org.caro.receiver.core.auth.KotlinAccessoryAuthenticator.warmUp() }
            val idMs = (SystemClock.elapsedRealtime() - idStart).coerceAtLeast(0L)
            // 3. 融合模式提前预解码缓存图标。
            if (desktopMode == DesktopMode.FUSION && address.isNotBlank()) {
                val cache = FusionAppCache(File(app.noBackupFilesDir, "fusion-apps"))
                cache.read(address) { apps ->
                    if (apps.isNotEmpty()) {
                        val iconStart = SystemClock.elapsedRealtime()
                        org.caro.receiver.ui.FusionIcons.prewarm(
                            apps,
                            settings.fusionIconSizeDp,
                            app.resources.displayMetrics.density,
                        )
                        val iconMs = (SystemClock.elapsedRealtime() - iconStart).coerceAtLeast(0L)
                        Log.i(TAG, "并行预热融合图标完成（来源=$source，应用数=${apps.size}，耗时=${iconMs}ms）")
                    }
                }
            }
            val totalMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
            Log.i(TAG, "并行预热分发完成（来源=$source，身份=$idLoaded/${idMs}ms，直连预热=$directWarmed，总耗时=${totalMs}ms）")
        }
    }

    /** 「停止」：按顺序收尾。之后这次蓝牙连接里不再自动拨（手机蓝牙重新连上车机时再拨）。 */
    fun stop() = post {
        cancelPendingSurfaceDial()
        cancelPendingBluetoothDial()
        directGroupStandby.coolDown("用户停止")
        val current = attempt
        apply(WirelessSignal.StopRequested)
        if (current == null) {
            releaseForeground()
            return@post
        }
        Log.i(TAG, "用户停止第 ${current.id} 次无线连接")
        userStopped = true
        current.stopReason = StopReason.USER
        current.causes.onUserStop()
        teardown(current)
    }

    /** 界面回到前台（含开机自动打开）：若正在等界面出来拨号就立即接续；否则「自动连接手机」开着就拨最近连成功的那台。 */
    fun onAppForeground() = post {
        if (otherProtocolActive()) {
            cancelPendingSurfaceDial()
            cancelPendingBluetoothDial()
            refreshIdleStatus("其他投屏协议正在运行")
            return@post
        }
        val pending = pendingSurfaceDial
        if (pending != null) {
            pendingSurfaceDial = null
            handler.removeCallbacks(pending.timeout)
            if (attempt == null && !wiredActive() && !otherProtocolActive() && !phoneOnCable() &&
                BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly, wirelessPrefs.bluetoothSilentMode)
            ) {
                Log.i(TAG, "界面已到前台，继续主动拨手机（${(pending.target.address ?: "(无)")}）")
                begin(
                    Kind.RECONNECT,
                    reconnect = pending.target,
                    resumeWiredAfter = pending.resumeWiredAfter,
                    manualReconnect = pending.manualReconnect,
                )
                if (attempt == null && pending.resumeWiredAfter) {
                    Log.i(TAG, "这次没拨成，让有线回到等插线")
                    resumeWiredWaiting()
                }
            } else if (pending.resumeWiredAfter && attempt == null && !wiredActive()) {
                // 条件不再满足、待拨就此放弃：有线是为这次让出来的，按承诺让它回到等插线，不能静默丢掉。
                Log.i(TAG, "界面已到前台但拨号条件不满足，让有线回到等插线")
                resumeWiredWaiting()
            }
            syncHotspotStandby()
            return@post
        }
        dialFromUi("界面回到前台")
        // 在后台申请热点会被系统拒绝：回到前台时补一次（已经开着或在申请时什么都不做）。
        if (hotspotStandby) warmHotspot()
    }

    /** 其他投屏协议（如 CarPlay）开始或结束时调用：对方启动时立刻清空 HiCar 待拨任务并让出被动等待与热点。 */
    fun onOtherProtocolChanged() = post {
        if (otherProtocolActive()) {
            cancelAutoRetry()
            cancelPendingSurfaceDial()
            cancelPendingBluetoothDial("其他投屏协议正在运行，取消待拨")
            yieldWaiting("其他投屏协议开始运行", anyKind = false)
            if (attempt == null) {
                setAutoHold(AutoHold.OTHER_PROTOCOL_ACTIVE)
                releaseForeground()
            }
        } else {
            refreshIdleStatus("其他投屏协议已结束")
        }
    }

    /**
     * 开机静默连接（开机广播接收器转来，没有界面）：不拨手机（没有界面开不了热点），只把「自动连接手机」现在能不能起作用
     * 记在 [WirelessUiState.autoHold]，开机那边据此决定待命（等手机蓝牙连上时系统把本应用叫起来）还是改为打开界面。
     */
    fun onSilentBoot() = post {
        refreshIdleStatus("开机静默连接")
    }

    /** 有线的状态变了（主线程回调转来）：有线开始时让出扫码等待；有线停下后接着拨等着的手机，或更新空闲说明。 */
    fun onWiredChanged() = post {
        val active = wiredActive()
        if (active == lastWiredActive) return@post
        lastWiredActive = active
        if (active) {
            yieldWaiting("有线连接开始了")
            if (attempt == null) {
                setAutoHold(AutoHold.WIRED_ACTIVE)
                releaseForeground()
            }
        } else {
            val pending = pendingAfterWired
            if (pending != null) {
                pendingAfterWired = null
                Log.i(TAG, "有线已经停下，接着拨手机（${pending.why}）")
                beginReconnect(
                    pending.address,
                    pending.why,
                    preemptWired = false,
                    resumeWiredAfter = true,
                    manualReconnect = pending.manualReconnect,
                )
                return@post
            }
            refreshIdleStatus("有线连接结束了")
        }
    }

    /**
     * 有线马上要开始：手机还没连上的等待先让出。[plugged]（真插上了手机，插线优先）时扫码等待、车机在拨也让出；
     * 否则（点「开始」、开机等插线）只让出自动进入的等回连。
     */
    fun yieldToWired(plugged: Boolean = false) = post {
        yieldWaiting(if (plugged) "插上了手机" else "有线要开始", anyKind = plugged)
    }


    /** 从设置页回来：设置可能改了（例如刚打开「自动连接手机」），照界面回到前台一样看要不要拨。 */
    fun onSettingsClosed() = post {
        if (attempt == null) dialFromUi("从设置页回来")
    }

    /** 设置里切了「只用数据线连接」：开 → 手机还没连上的无线（等扫码、在拨）立刻停，之后不做无线；关 → 刷新空闲说明。 */
    fun onWiredOnlyChanged() = post {
        syncBluetoothReceiver()
        cancelAutoRetry()
        cancelPendingSurfaceDial()
        cancelPendingBluetoothDial()
        if (!wirelessPrefs.wiredOnly) {
            refreshIdleStatus("关掉了只用数据线连接")
            return@post
        }
        val current = attempt
        if (current != null && isWaiting(current)) {
            Log.i(TAG, "打开了只用数据线连接，停止第 ${current.id} 次无线连接（手机还没连上）")
            current.stopReason = StopReason.AUTO_OFF
            current.causes.onUserStop()
            apply(WirelessSignal.StopRequested)
            teardown(current)
        } else if (current == null) {
            setAutoHold(AutoHold.WIRED_ONLY)
            releaseForeground()
        }
        // 手机已经连上的无线连接照常进行到结束，之后不再做无线。
    }

    /** 设置里切了「自动连接手机」。 */
    fun onConnectOnBluetoothChanged() = post {
        syncBluetoothReceiver()
        if (!wirelessPrefs.connectOnBluetooth && !wirelessPrefs.bluetoothSilentMode) cancelPendingBluetoothDial()
        refreshIdleStatus("切了自动连接手机")
    }

    /** 设置里切了「蓝牙触发静默运行（免开机自启）」。 */
    fun onBluetoothSilentModeChanged() = post {
        syncBluetoothReceiver()
        if (!wirelessPrefs.connectOnBluetooth && !wirelessPrefs.bluetoothSilentMode) cancelPendingBluetoothDial()
        if (!wirelessPrefs.bluetoothSilentMode) cancelAutoRetry()
        refreshIdleStatus("切了蓝牙触发静默运行")
    }

    /** 用户手动从桌面打开 CarO：立即取消尚未开始的蓝牙静默待拨与静默重拨，交由前台交互路径接管。 */
    fun onManualForegroundOpen() = post {
        cancelPendingBluetoothDial("用户手动打开 CarO，取消待执行的蓝牙静默拨号")
        cancelAutoRetry()
    }

    /**
     * 手机的经典蓝牙连上 / 断开了车机（任意线程，[BluetoothConnectionReceiver] 转来，只报蓝牙设备类是手机的）。
     * 只在「自动连接手机」或「蓝牙触发静默运行」开着、没开「只用数据线连接」时有用：连上是一次新的蓝牙连接，认识的手机就拨（[ReconnectTriggers]）；
     * 断开清掉「这次蓝牙连接里拨过」。
     */
    fun onPhoneBluetooth(
        connected: Boolean,
        address: String,
        pendingResult: BroadcastReceiver.PendingResult? = null,
    ) {
        // 广播处理完立即 finish，不再 hold PendingResult 7.5s 阻塞广播队列。
        runCatching { pendingResult?.finish() }
        post {
            if (!BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly, wirelessPrefs.bluetoothSilentMode)) {
                return@post
            }
            if (connected) {
                if (org.caro.receiver.platform.host.HostRuntimeCallbacks.isAnyProjectionActive?.invoke() == true) {
                    Log.i(TAG, "已有投屏，忽略新蓝牙连接（${(address ?: "(无)")}）")
                    return@post
                }
                onPhoneBluetoothConnected(address)
            } else {
                onPhoneBluetoothDisconnected(address)
            }
        }
    }

    /** 界面那边就开始不了（例如权限被拒）。 */
    fun reportBlocked(notice: WirelessNotice) = post {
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
            block(WirelessNotice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
            return@post
        }
        cancelAutoRetry()
        begin(Kind.MANUAL)
    }

    /** 向正在进行的 HiCar 无线会话实时同步车机昼夜模式（module 1 / type 501）。同值自动去重；[force] 用于 501 重插时强制同步。 */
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
        current.runner.submit {
            runCatching { current.bridge.sendDayNightMode(night) }.getOrElse { emptyList() }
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
        Log.i(TAG, "[${current.id}] 同步车机昼夜模式到 HiCar 无线会话：${if (night) "夜间" else "日间"}${if (force) "（重插同步）" else ""}")
    }

    fun sendNavigationKey(keyCode: Int): Boolean {
        val current = inputTarget ?: return false
        if (current.tearingDown) return false
        val fusionActive = current.config.desktop?.fusionActive == true
        val fusionSource = mutableFusion.value?.takeIf { it.attempt == current.id }?.projectionSource
        current.runner.submit {
            if (inputTarget !== current || current.tearingDown || current.finished) emptyList()
            else current.navigationKeys.press(keyCode, fusionActive, fusionSource)
        }
        return true
    }

    /** 投屏视图换算好的触摸（主线程）。回控就绪前不发；高频同指 MOVE 经 [TouchInputCoalescer] 合并，发送在协议线程上做。 */
    fun sendInput(input: ProjectionInput) {
        val current = inputTarget ?: return
        if (!current.inputReady) return
        if (!current.touchCoalescer.offer(input)) return
        val downAt = if (input is ProjectionInput.Touch && input.action == ProjectionInput.Touch.Action.DOWN &&
            current.config.desktop?.mirrorActive == true
        ) SystemClock.elapsedRealtime() else null
        current.runner.submit {
            val dispatchedAt = if (downAt != null) SystemClock.elapsedRealtime() else 0L
            var batch: MutableList<SessionOutput>? = null
            var single: List<SessionOutput>? = null
            current.touchCoalescer.drain { item ->
                val outputs = try {
                    current.bridge.sendInput(item.toHiSightInput())
                } catch (e: IllegalStateException) {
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

    /** 前台服务起不来。自动进入的等待安静放弃，等界面回到前台再试。 */
    fun onServiceStartFailed(message: String) = post {
        wantsForeground = false
        // 两次等待之间、或自动进入的等待：都是自动回连这边的，安静放弃。
        val automatic = autoRetry != null || state.value.autoReconnect
        cancelAutoRetry()
        val current = attempt
        if (current == null) {
            if (automatic) setAutoHold(AutoHold.FOREGROUND_UNAVAILABLE) else block(WirelessNotice.StartFailed(message))
        } else if (current.kind == Kind.AUTO) {
            Log.w(TAG, "前台服务起不来（$message），放弃这次等待，界面回到前台时再试")
            current.stopReason = StopReason.SERVICE_GONE
            current.causes.onUserStop()
            apply(WirelessSignal.StopRequested)
            teardown(current)
        } else {
            current.causes.onFailure(message)
            apply(WirelessSignal.StopRequested)
            teardown(current)
        }
    }

    /** 前台服务不是自己要退出、却被销毁了：没有保活，停掉连接（自动回连等界面回到前台再试）。 */
    fun onServiceDestroyed() = post {
        if (!wantsForeground) return@post
        Log.w(TAG, "前台服务被系统结束，停止无线连接")
        wantsForeground = false
        cancelAutoRetry()
        val current = attempt ?: return@post
        apply(WirelessSignal.StopRequested)
        current.stopReason = StopReason.SERVICE_GONE
        current.causes.onUserStop()
        teardown(current)
    }

    // ---------------------------------------------------------------- 开始

    /**
     * 开一次连接。[kind] 是 [Kind.AUTO]（自动进入的等待）时开始不了只记日志、界面上一行说明（[AutoHold]），不报错。
     */
    private fun begin(
        kind: Kind,
        bluetoothTrigger: String? = null,
        reconnect: ReconnectTarget? = null,
        resumeWiredAfter: Boolean = false,
        dial: ReconnectTarget? = null,
        silentBackground: Boolean = false,
        /** 自动回退时指定这次用的无线方式；正常开始为 null（读设置页当前选择）。 */
        modeOverride: WirelessMode? = null,
        /** 自动回退时这次失败后还要继续尝试的方式队列。 */
        fallbackRemaining: List<WirelessMode> = emptyList(),
        /** 仅在 `Kind.RECONNECT` 且由用户手动入口触发时为 true；自动触发回连恒为 false。 */
        manualReconnect: Boolean = false,
    ) {
        if (attempt != null) return
        userStopped = false
        // 熄火不一定结束进程：之前暂停的车机 WiFi 扫描或自动打开的热点没恢复成的，有待恢复记号时才补一次。
        org.caro.receiver.platform.host.HostRuntimeCallbacks.recoverAdbSwitchesIfNeeded?.invoke("开始无线连接")
        if (wirelessPrefs.wiredOnly) return blocked(kind, WirelessNotice.WiredOnly, AutoHold.WIRED_ONLY)
        if (wiredActive()) return blocked(kind, WirelessNotice.WiredActive, AutoHold.WIRED_ACTIVE)
        if (otherProtocolActive()) {
            return blocked(kind, WirelessNotice.StartFailed("其他投屏协议正在运行，请先停止后再启动华为 HiCar"), AutoHold.OTHER_PROTOCOL_ACTIVE)
        }
        // 本地热点安卓 8.0 起才有，更早的车机用不了无线。不要求车机 WiFi 开着：开热点时单射频车机自己的 WiFi 本来就会断。
        if (!WirelessNetworkPlan.hotspotSupported(Build.VERSION.SDK_INT)) {
            return blocked(kind, WirelessNotice.HotspotUnsupported, AutoHold.HOTSPOT_UNSUPPORTED)
        }
        val wifi = WifiStatus.read(app)
        val requestedMode = modeOverride ?: wirelessPrefs.wirelessMode
        val selectedMode = WirelessPreferences.startMode(requestedMode, wifi.wifiEnabled)
        if (selectedMode != requestedMode) {
            val hint = "WiFi 已关闭，本次改用车机热点。使用直连请先打开 WiFi"
            Log.i(TAG, hint)
            if (kind == Kind.MANUAL || manualReconnect) {
                android.widget.Toast.makeText(app, hint, android.widget.Toast.LENGTH_LONG).show()
            }
        }
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return blocked(kind, WirelessNotice.IdentityMissing, AutoHold.IDENTITY_MISSING)
            is IdentityLoader.Result.Invalid ->
                return blocked(kind, WirelessNotice.IdentityInvalid(loaded.reason), AutoHold.IDENTITY_MISSING)
        }
        // 二维码、握手、认证里的车机身份都由它推出，必须是真实地址：仅等蓝牙 MAC 探测（不被慢速热点探测阻塞）。
        // 这是车主主动开始的连接：全部探测路拿不到真实地址时，允许向车机屏幕弹一次本机 ADB 授权框
        // （车主点一次「允许」后 dumpsys/settings 特权路立即拿到真实地址）；后台复核绝不弹框。
        org.caro.receiver.platform.host.HostRuntimeCallbacks.awaitBluetoothPreProbe?.invoke()
        val systemAddress = DeviceInfo.systemBluetoothAddressUserAction(app)
        val bluetooth = BluetoothAddressPolicy.chooseForWireless(systemAddress, settings.manualBluetoothAddress)
        DiagnosticDecisionLog.decisionIfChanged(
            "wireless_bt_mac",
            "无线蓝牙 MAC 决策：来源=${bluetooth.source}，地址=${bluetooth.address ?: "无"}",
        )
        val address = bluetooth.address
            ?: return blocked(kind, WirelessNotice.BluetoothAddressMissing, AutoHold.BLUETOOTH_ADDRESS_MISSING)
        // 无线用系统里读到的真实地址；手填的只在读不到时用。手填的像编出来的地址时，界面提醒一句。
        val manual = BluetoothAddressPolicy.normalize(settings.manualBluetoothAddress)
        if (bluetooth.source == BluetoothSource.SYSTEM_PROPERTY && manual != null && manual != address) {
            Log.i(TAG, "手填的蓝牙地址和系统里读到的不同：无线用系统里的真实地址，手填的只用于有线")
        }
        val addressMismatch = bluetooth.source == BluetoothSource.MANUAL && BluetoothAddressPolicy.isLocallyAdministered(address)
        if (addressMismatch) {
            Log.w(TAG, "读不到系统里的蓝牙地址，用的是手填的；它像是编出来的地址，不是车机真实地址时扫码后不会有反应")
        }
        val adapter = BluetoothStatus.adapter(app)
            ?: return blocked(kind, WirelessNotice.BluetoothUnsupported, AutoHold.BLUETOOTH_OFF)
        if (BluetoothStatus.state(adapter) != BluetoothStatus.State.ON) {
            return blocked(kind, WirelessNotice.BluetoothOff, AutoHold.BLUETOOTH_OFF)
        }
        val missing = WirelessPermissions.missing(Build.VERSION.SDK_INT) { granted(it) }
        if (missing.isNotEmpty()) {
            return blocked(kind, WirelessNotice.PermissionsDenied(missing, permanently = false), AutoHold.PERMISSIONS_MISSING)
        }
        val trustStore = try {
            FileTrustStore.open(trustDir)
        } catch (e: TrustStoreCorruptException) {
            return blocked(kind, WirelessNotice.TrustStoreCorrupt(e.message ?: ""), AutoHold.START_FAILED)
        } catch (e: IOException) {
            return blocked(kind, WirelessNotice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName), AutoHold.START_FAILED)
        }
        if (kind != Kind.MANUAL && trustStore.peerCount == 0) {
            return blocked(kind, WirelessNotice.StartFailed("没有配对过的手机"), AutoHold.NO_PAIRED_PHONE)
        }
        val fullScreen = settings.fullScreen
        val screenSpec = org.caro.receiver.connection.DisplayArea.screenFor(app, fullScreen)
        val display = try {
            DisplayPlan.resolve(
                screenSpec,
                org.caro.receiver.connection.ResolutionChoice.Auto,
                settings.fps,
                settings.uiScalePercent,
            )
        } catch (e: IllegalArgumentException) {
            return blocked(kind, WirelessNotice.StartFailed("屏幕参数不对：${e.message}"), AutoHold.START_FAILED)
        }
        org.caro.receiver.connection.DisplayArea.activeFullScreen = fullScreen
        Log.i(TAG, "画布 ${display.width}x${display.height}（全屏${if (fullScreen) "开" else "关"}）")
        val clarity = ClarityPreferences(app).clarity
        val audioPrefs = AudioPreferences(app)
        val audio = audioPrefs.toSettings()
        val micGranted = MicPermission.granted(app)
        val mic = audioPrefs.micSettings(micGranted)
        val beacon = if (kind == Kind.RECONNECT) null else beaconPlan(kind, adapter)
        if (kind == Kind.AUTO && beacon == null) {
            return blocked(kind, WirelessNotice.StartFailed("发不了 BLE 广播"), AutoHold.ADVERTISING_UNSUPPORTED)
        }
        val fallbackQueue = if (modeOverride != null) fallbackRemaining else WirelessPreferences.fallbackModesAfter(selectedMode)
        val useCarHotspot = selectedMode == WirelessMode.CAR_HOTSPOT
        val carHotspotBand = wirelessPrefs.carHotspotBand
        val manualCarHotspot = wirelessPrefs.carHotspotSettings(force = useCarHotspot)
        DiagnosticDecisionLog.decisionIfChanged(
            "wireless_plan",
            "无线档位与网络决策：网络=${when (selectedMode) { WirelessMode.CAR_HOTSPOT -> "车机自带热点(${carHotspotBand.label})"; WirelessMode.DIRECT -> "WiFi直连"; else -> "本地热点" }}，" +
                "屏幕=${screenSpec.width}x${screenSpec.height}@${screenSpec.autoFps}fps/${screenSpec.densityDpi}dpi，" +
                "画布=${display.width}x${display.height}@${display.fps}fps/dpi=${display.dpi}(缩放=${settings.uiScalePercent}%)，" +
                "清晰度=${clarity.key}(码率=${VideoClarity.describe(clarity.bitrate)})，声音=${audio != null}，麦克风=${mic != null}(权限=$micGranted)",
        )
        val (brandIdentity, brandSource) = org.caro.receiver.settings.BrandProfileStore.resolveIdentity(app, identity)
        val resolvedModel = org.caro.receiver.settings.ModelIdPolicy.resolve(brandIdentity, settings.modelIdOverride)
        val effectiveIdentity = resolvedModel.identity
        Log.i(TAG, "无线连接 ModelId=${resolvedModel.modelId} 来源=${resolvedModel.source}")
        val plug501Init = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(501)
        val plug502Init = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(502)
        val plug506Init = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(506)
        val initDayNight = if (plug501Init) {
            if (org.caro.receiver.ui.Palette.dark) "night" else "day"
        } else {
            "notsupport"
        }
        val desktopMode = settings.desktopMode
        val enableIntegration = desktopMode == DesktopMode.FUSION && settings.fusionEnableIntegration
        val classicAppsListProbe = desktopMode == DesktopMode.CLASSIC && settings.classicAppsListProbe
        DiagnosticDecisionLog.decision(
            "无线 HiCar 桌面模式=" + when (desktopMode) {
                DesktopMode.CLASSIC -> if (classicAppsListProbe) "经典（不声明，经典528探针=开）" else "经典（默认或用户选择，不声明）"
                DesktopMode.FUSION -> "融合（仅融合=${enableIntegration && settings.fusionOnly}，ENABLE_INTEGRATION=$enableIntegration）"
                DesktopMode.MIRROR -> "镜像（声明 currentDesktop=3，需两个共同桌面）"
            },
        )
        val hostSupportsUsb = app.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_USB_HOST)
        // 手动回连判定（对照原厂 HiCarAdapter.startReconnect(mac, isManualReconnect)）：
        // 用户点「开始」顺带拨已配对手机（Kind.MANUAL && dial != null）或手动调用 reconnectPhone（Kind.RECONNECT && manualReconnect）为 true；
        // 自动后台回连、蓝牙自动触发拨号、纯扫码配对均为 false。
        val isManualReconnect = (kind == Kind.MANUAL && dial != null) || (kind == Kind.RECONNECT && manualReconnect)
        val config = try {
            WirelessReceiverConfig(
                identity = effectiveIdentity,
                bluetoothAddress = address,
                display = display.withClarity(clarity),
                trustStore = SessionTrustStore(trustStore, dataGrants::revoke),
                supportsUsb = hostSupportsUsb,
                touchInput = true,
                // 投屏导航键也需要可选 UIBC 按键能力，独立于方向盘开关。
                mediaKeyInput = true,
                timeouts = WirelessNetworkPlan.timeouts(carHotspot = useCarHotspot),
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
                onlyParkAllow = plug506Init,
                initialDayNightMode = initDayNight,
                brandDisabled = !plug502Init,
                hardwareProfile = org.caro.receiver.protocolhost.FusionHardwareInfoProvider.collect(app),
                manualReconnect = isManualReconnect,
            )
        } catch (e: IllegalArgumentException) {
            return blocked(kind, WirelessNotice.StartFailed("配置不合法：${e.message}"), AutoHold.START_FAILED)
        }
        if (!requestForeground()) {
            return blocked(kind, WirelessNotice.StartFailed(FOREGROUND_FAILED), AutoHold.FOREGROUND_UNAVAILABLE)
        }

        cancelAutoRetry()
        cancelPendingBluetoothDial()
        val directGroup = selectedMode == WirelessMode.DIRECT
        // 和其他「下次连接生效」的设置一样，开始时读定。
        val carHotspotAutoOpen = useCarHotspot && CarHotspotAutoPreferences(app).enabled
        val current = Attempt(
            ++attemptCounter, kind, config, adapter, effectiveIdentity.host, beacon, bluetoothTrigger, reconnect, resumeWiredAfter, directGroup,
            useCarHotspot, carHotspotBand, manualCarHotspot, carHotspotAutoOpen, dial, silentBackground,
            mode = selectedMode, fallbackRemaining = fallbackQueue, classicAppsListProbe = classicAppsListProbe,
        )
        val brandBytes = effectiveIdentity.host.brand.toByteArray(Charsets.UTF_8).size
        Log.i(
            TAG,
            "[${current.id}] 无线连接初始化 InitialConfig：CAR_BRAND=${if (plug502Init) "source=$brandSource(${brandBytes}B)" else "notsupport(502拔出)"} " +
                "isOnlyParkAllow=${if (plug506Init) "1(仅P档可用娱乐应用)" else "0(506拔出)"} " +
                "DAY_NIGHT_MODE=$initDayNight",
        )
        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
            502,
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.WAITING,
            if (plug502Init) "初始化声明 CAR_BRAND source=$brandSource (${brandBytes}B)，等待手机下发 502 请求图标" else "502 已拔出：初始化声明 CAR_BRAND=notsupport",
            stepRaw = "无线连接初始化声明 CAR_BRAND (${if (plug502Init) "source=$brandSource, ${brandBytes}B" else "notsupport"})",
            stepTranslated = if (plug502Init) "品牌文字已随认证初始化声明，待 502 请求回传 PNG 图标" else "插头已拔出，未声明品牌文字",
        )
        // 开始连接即释放前台状态准备。
        attempt = current
        // 点「开始」顺带拨的也记进拨号规则：自动拨号不再叠着拨这台手机。
        (reconnect ?: dial)?.let { triggers.commitDial(it.address, SystemClock.elapsedRealtime()) }
        inputTarget = current
        Log.i(
            TAG,
            "第 ${current.id} 次无线连接（${when (kind) { Kind.AUTO -> "等已配对的手机回连"; Kind.RECONNECT -> "车机主动回连"; Kind.MANUAL -> "用户开始" }}）：" +
                "蓝牙地址来源 ${bluetooth.source}，deviceId ${config.deviceId.take(4)}…，" +
                "画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}（界面大小 ${settings.uiScalePercent}%），系统 ${Build.VERSION.SDK_INT}，$wifi，" +
                "已配对手机 ${trustStore.peerCount} 台，声音 ${audio ?: "关"}，手机加入的网络 ${when { useCarHotspot -> "车机自带热点（自动探测复用/默认配置，期望频段 ${carHotspotBand.label}${if (manualCarHotspot != null) "，已填手动回退" else ""}${if (carHotspotAutoOpen) "，自动打开" else ""}）"; directGroup -> "WiFi 直连组"; else -> "本地热点" }}，" +
                "广播 ${beacon?.let { "开（重新发布 ${it.republishMillis / 1000} 秒，GATT ${if (it.gatt) "开" else "关"}${if (it.declareRandomAddress) "，声明随机地址" else ""}）" } ?: "不发"}" +
                (dial?.let { "，同时车机拨手机（${(it.address ?: "(无)")}）" } ?: ""),
        )
        Log.i(TAG, "第 ${current.id} 次无线连接的清晰度：${clarity.key}，声明码率 ${VideoClarity.describe(config.display.bitrate)}")
        setAutoHold(null)
        apply(WirelessSignal.AttemptStarted(current.id, addressMismatch, autoReconnect = kind == Kind.AUTO, direct = directGroup))
        current.stageTracer.mark(
            ConnectStageTracer.STAGE_CONNECT_START,
            detail = "kind=$kind mode=${current.mode} desktop=$desktopMode silent=$silentBackground gen=${current.generation} inFlightTeardowns=${activeTeardowns.get()}",
        )
        // WiFi 直连模式：与蓝牙 RFCOMM/认证握手并行提前启动直连组，消除认证后现建直连组的 ~0.6s 串行等待。
        if (directGroup) {
            directGroupStandby.warm("连接开始#${current.id}")
        }
        current.runner.start()
    }

    /** 第 [id] 次连接用的「自动打开车机热点」：只关这次连接自己打开的。 */
    private fun hotspotSwitch(id: Int): CarHotspotSwitch? {
        val auto = carHotspotAuto ?: return null
        return object : CarHotspotSwitch {
            override fun open(): String? = auto.open(id).hotspotOpenFailure()
            override fun close() = auto.close(id)
        }
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED

    /** 开始不了：回到空闲，显示原因。 */
    private fun block(notice: WirelessNotice) {
        Log.w(TAG, "无线连接不能开始：$notice")
        apply(WirelessSignal.Blocked(notice))
        releaseForeground()
    }

    /** 开始不了：用户开始的显示原因；自动进入的只记日志、界面上一行说明。 */
    private fun blocked(kind: Kind, notice: WirelessNotice, hold: AutoHold) {
        if (kind == Kind.MANUAL) return block(notice)
        Log.i(TAG, "自动回连这次不进入等待：$hold（$notice）")
        setAutoHold(hold)
        releaseForeground()
    }

    /**
     * 这次连接发不发广播、怎么发：等扫码（用户点开始）和被动等手机回连（已不再自动进入）时发：没配对过、或者删了这辆车的
     * 手机靠广播弹「发现车机」，点连接、输入屏幕上的连接码就能连，不一定要扫码；配对过的手机也能靠它自己连上来。
     * 车机主动回连不发。还要有广播权限、车机支持；用户点开始时发不了只是少一条路，照样能扫码。不发返回 null。
     */
    private fun beaconPlan(kind: Kind, adapter: BluetoothAdapter): ReconnectBeacon.Options? {
        if (kind == Kind.RECONNECT) return null
        val missing = WirelessPermissions.advertise(Build.VERSION.SDK_INT).filterNot { granted(it) }
        if (missing.isNotEmpty()) {
            Log.i(TAG, "没有蓝牙广播权限，这次不发广播（${if (kind == Kind.AUTO) "不进入等待" else "只能扫码"}）")
            return null
        }
        val support = BleBeacon.support(adapter)
        if (support !is BleBeacon.Support.Available) {
            Log.w(TAG, "这台车机发不了 BLE 广播：$support，已配对的手机不能自动回连，只能扫码")
            return null
        }
        return ReconnectBeacon.Options(
            gatt = wirelessPrefs.gattServer,
            republishMillis = wirelessPrefs.republishSeconds * 1000L,
            declareRandomAddress = wirelessPrefs.declareRandomAddress,
        )
    }

    // ---------------------------------------------------------------- 自动连接手机

    /** 更新空闲时的一行说明（「自动连接手机」能不能起作用）；没有连接时退出前台。 */
    private fun refreshIdleStatus(why: String) {
        if (attempt != null) return
        lastWiredActive = wiredActive()
        var hold = ReconnectPolicy.hold(reconnectConditions())
        if (hold == AutoHold.READY) {
            hold = retryGuard.activeHold() ?: if (userStopped) AutoHold.PAUSED_BY_USER else AutoHold.READY
        }
        if (hold != state.value.autoHold) Log.i(TAG, "自动连接手机（$why）：$hold")
        setAutoHold(hold)
        releaseForeground()
    }

    /**
     * 界面在前台时（回到前台、开机自动打开、从设置页回来）拨最近连成功的那台。能查到手机蓝牙连没连着车机时只在连着时拨，
     * 有线在等插线也请它让出；查不到时照拨（手机不在就连不上，热点要等连上手机的蓝牙才开，不碰车机 WiFi），但不打断有线。
     */
    private fun dialFromUi(why: String) {
        refreshIdleStatus(why)
        if (attempt != null || waitingForUi || pendingBluetoothDial != null || !wirelessPrefs.connectOnBluetooth || wirelessPrefs.wiredOnly || otherProtocolActive()) return
        if (userStopped) {
            Log.i(TAG, "点过停止，回到界面不自动拨；手机蓝牙重新连上车机时再拨（$why）")
            return
        }
        val last = wirelessPrefs.lastPhone ?: return
        val connected = BluetoothStatus.adapter(app)?.let { phoneConnected(it, last) }
        if (connected == false) {
            Log.i(TAG, "最近那台手机的蓝牙没连着车机，不拨（$why）")
            return
        }
        if (connected == null && wiredActive()) {
            Log.i(TAG, "查不到手机蓝牙连没连着、有线在进行：不拨（$why）")
            return
        }
        when (val decision = triggers.onUiShown(last, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
            is ReconnectTriggers.Decision.Dial ->
                beginReconnect(decision.address, "$why（手机蓝牙${if (connected == true) "连着" else "连没连着查不到"}）", preemptWired = connected == true)
            is ReconnectTriggers.Decision.Skip -> Log.i(TAG, "不自动拨（$why）：${decision.reason}")
        }
    }

    private fun onPhoneBluetoothConnected(address: String) {
        val key = address.trim().uppercase()
        if (otherProtocolActive()) {
            Log.i(TAG, "其他投屏协议正在运行，忽略 HiCar 蓝牙自动回连（${(address ?: "(无)")}）")
            return
        }
        if (wirelessPrefs.knownPhones.none { it.trim().equals(key, ignoreCase = true) }) {
            Log.i(TAG, "手机蓝牙连上了车机（${(address ?: "(无)")}），不是用无线连成功过的手机，不拨")
            return
        }
        cancelPendingBluetoothDial()
        Log.i(TAG, "手机蓝牙连上了车机（${(address ?: "(无)")}），等待 ${BLUETOOTH_SETTLE_MS} 毫秒确认蓝牙链路稳定后再拨")
        scheduleBluetoothDialCheck(key, delayMillis = BLUETOOTH_SETTLE_MS)
    }

    /**
     * 蓝牙稳定等待后直接发起拨号：
     * 无障碍服务绑定已移出连接关键链（不再轮询等待最长 8 秒），未绑定时照常出画面，绑定完成后方向盘键自动生效。
     */
    private fun scheduleBluetoothDialCheck(key: String, delayMillis: Long) {
        val task = object : Runnable {
            override fun run() {
                val pending = pendingBluetoothDial ?: return
                if (pending.runnable !== this) return
                pendingBluetoothDial = null
                if (otherProtocolActive()) {
                    Log.i(TAG, "稳定等待结束后其他投屏协议正在运行，取消 HiCar 自动回连（${(key ?: "(无)")}）")
                    syncHotspotStandby()
                    return
                }
                if (!BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly, wirelessPrefs.bluetoothSilentMode)) return
                val connected = BluetoothStatus.adapter(app)?.let { phoneConnected(it, key) }
                if (connected == false) {
                    Log.i(TAG, "稳定等待结束后检测到手机蓝牙已断开（${(key ?: "(无)")}），取消待拨，不占冷却")
                    syncHotspotStandby()
                    return
                }
                val a11yBound = (org.caro.receiver.platform.host.HostRuntimeCallbacks.wheelKeyConnected?.invoke() == true)
                val silentDecision = BluetoothSilentPolicy.evaluateTrigger(
                    silentEnabled = wirelessPrefs.bluetoothSilentMode,
                    bootStartEnabled = (org.caro.receiver.platform.host.HostRuntimeCallbacks.bootStartEnabled?.invoke(app) == true),
                    appInForeground = uiVisible(),
                    wiredOnly = wirelessPrefs.wiredOnly,
                    accessibilityBound = a11yBound,
                )
                when (silentDecision) {
                    BluetoothSilentPolicy.TriggerDecision.BLOCKED_ACCESSIBILITY_UNBOUND -> {
                        val bindState = org.caro.receiver.platform.host.HostRuntimeCallbacks.wheelKeyBindState?.invoke(app) ?: "UNKNOWN"
                        Log.i(
                            TAG,
                            "蓝牙触发静默运行：无障碍服务暂未绑定（状态=$bindState），不阻塞连接主链，继续直连（绑定后方向盘键自动生效）",
                        )
                        if (bindState == "DISABLED") {
                            notifySilentAccessibilityUnbound(bindState)
                        }
                        when (val decision = triggers.onBluetoothConnected(key, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
                            is ReconnectTriggers.Decision.Dial ->
                                beginReconnect(decision.address, "蓝牙触发静默运行（无障碍未就绪不阻塞）", preemptWired = true, silentBackground = true)
                            is ReconnectTriggers.Decision.Skip -> Log.i(TAG, "蓝牙触发静默运行跳过：${decision.reason}")
                        }
                        syncHotspotStandby()
                        return
                    }
                    BluetoothSilentPolicy.TriggerDecision.RUN_SILENT -> {
                        when (val decision = triggers.onBluetoothConnected(key, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
                            is ReconnectTriggers.Decision.Dial ->
                                beginReconnect(decision.address, "蓝牙触发静默运行（手机蓝牙已稳定连上）", preemptWired = true, silentBackground = true)
                            is ReconnectTriggers.Decision.Skip -> Log.i(TAG, "蓝牙触发静默运行跳过：${decision.reason}")
                        }
                        syncHotspotStandby()
                        return
                    }
                    BluetoothSilentPolicy.TriggerDecision.INHIBITED_BY_BOOT_START -> {
                        Log.i(TAG, "开机自启已开启，蓝牙静默运行互斥让出")
                        if (!wirelessPrefs.connectOnBluetooth) {
                            syncHotspotStandby()
                            return
                        }
                    }
                    BluetoothSilentPolicy.TriggerDecision.INHIBITED_BY_FOREGROUND -> {
                        Log.i(TAG, "应用已在前台，蓝牙静默运行自动让出给前台自动连接流程")
                        if (!wirelessPrefs.connectOnBluetooth) {
                            syncHotspotStandby()
                            return
                        }
                    }
                    BluetoothSilentPolicy.TriggerDecision.DISABLED -> {
                        if (!wirelessPrefs.connectOnBluetooth) {
                            syncHotspotStandby()
                            return
                        }
                    }
                }
                when (val decision = triggers.onBluetoothConnected(key, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
                    is ReconnectTriggers.Decision.Dial -> beginReconnect(decision.address, "手机蓝牙已稳定连上", preemptWired = true)
                    is ReconnectTriggers.Decision.Skip -> Log.i(TAG, "手机蓝牙已稳定连上，不拨：${decision.reason}")
                }
                syncHotspotStandby()
            }
        }
        pendingBluetoothDial = PendingBluetoothDial(key, task)
        handler.postDelayed(task, delayMillis)
    }

    private fun onPhoneBluetoothDisconnected(address: String) {
        val key = address.trim().uppercase()
        if (silentRetriedAddress.equals(key, ignoreCase = true)) {
            silentRetriedAddress = null
            cancelAutoRetry()
        }
        if (pendingBluetoothDial?.address.equals(key, ignoreCase = true)) {
            cancelPendingBluetoothDial("手机蓝牙在稳定等待期内断开（${(key ?: "(无)")}），取消待拨，不占冷却")
            directGroupStandby.coolDown("手机蓝牙在待拨期断开")
        }
        val surface = pendingSurfaceDial
        if (surface != null && surface.target.address.equals(key, ignoreCase = true)) {
            Log.i(TAG, "等界面前台期间手机蓝牙已断开（${(key ?: "(无)")}），取消待拨")
            cancelPendingSurfaceDial()
            if (surface.resumeWiredAfter && attempt == null && !wirelessPrefs.wiredOnly && !wiredActive()) {
                resumeWiredWaiting()
            }
        }
        triggers.onBluetoothDisconnected(key)
        retryGuard.onBluetoothDisconnected()
        // 认识的手机蓝牙断开：点过的停止只管到这次蓝牙连接为止。
        if (userStopped && wirelessPrefs.knownPhones.any { it.trim().equals(key, ignoreCase = true) }) {
            userStopped = false
            refreshIdleStatus("手机蓝牙断开了")
        }
    }

    /**
     * 车机主动回连（任意线程）：马上拨蓝牙地址为 [address] 的手机，不看「自动连接手机」开关和记录。给调试入口用；
     * 真的拨出去了同样计入冷却和这次蓝牙连接（[ReconnectTriggers.commitDial]，在 [begin] 里记）。
     */
    fun reconnectPhone(address: String, why: String) = post {
        beginReconnect(address, why, preemptWired = true, manualReconnect = true)
    }

    /**
     * 拨 [address]：先判前置条件（不满足只在界面上一行说明，不弹界面），有线在等插线时按 [preemptWired] 请它让出，
     * 界面不在前台先带到前台、等 [SURFACE_WAIT_MS] 后确认界面真出来了再拨（出不来就不拨：开不了热点，拨了也白拨、手机还会记一次失败）。
     * [resumeWiredAfter]：有线是为这次让出来的，这次没拨成、或连接结束后让有线回到等插线。
     * 真的开始拨了才记进拨号规则（[begin] 里 [ReconnectTriggers.commitDial]），没拨成不占名额。
     */
    private fun beginReconnect(
        address: String,
        why: String,
        preemptWired: Boolean,
        resumeWiredAfter: Boolean = false,
        silentBackground: Boolean = false,
        manualReconnect: Boolean = false,
    ) {
        fun giveUp() {
            if (resumeWiredAfter) {
                Log.i(TAG, "这次没拨成，让有线回到等插线")
                resumeWiredWaiting()
            }
        }
        if (attempt != null || waitingForUi) {
            Log.i(TAG, "已经有连接在进行或在等界面，不拨手机（$why）")
            return giveUp()
        }
        if (otherProtocolActive()) {
            Log.i(TAG, "其他投屏协议正在运行，不拨手机（$why）")
            setAutoHold(AutoHold.OTHER_PROTOCOL_ACTIVE)
            return giveUp()
        }
        val hold = ReconnectPolicy.hold(reconnectConditions(forDial = true)).takeUnless { it == AutoHold.READY }
        if (hold != null) {
            Log.i(TAG, "不拨手机（$why）：$hold")
            setAutoHold(hold)
            return giveUp()
        }
        when (val gate = retryGuard.canAutoReconnect(SystemClock.elapsedRealtime())) {
            is WirelessRetryGuard.CheckResult.Blocked -> {
                Log.i(TAG, "重试门禁拦截自动回连（$why）：${gate.reason}")
                gate.hold?.let { setAutoHold(it) }
                return giveUp()
            }
            WirelessRetryGuard.CheckResult.Allowed -> Unit
        }
        if (wiredActive()) {
            if (preemptWired && wiredWaitingForPhone()) {
                Log.i(TAG, "有线在等插线：请它先停下，改为车机主动拨手机（$why）")
                pendingAfterWired = PendingReconnect(address, why, manualReconnect)
                stopWiredWaiting()
            } else {
                Log.i(TAG, "有线连接在进行，不拨手机（$why）")
                setAutoHold(AutoHold.WIRED_ACTIVE)
            }
            return
        }
        if (phoneOnCable()) {
            Log.i(TAG, "手机插着数据线，有线优先，不拨手机（$why）")
            return giveUp()
        }
        val adapter = BluetoothStatus.adapter(app)
        val name = adapter?.let { phoneName(it, address) }
        if (name == null) {
            Log.i(TAG, "${if (adapter == null) "车机没有蓝牙" else "读不到这台手机的蓝牙名"}，不拨（$why）")
            return giveUp()
        }
        cancelAutoRetry()
        val target = ReconnectTarget(address, name)
        if (silentBackground) {
            Log.i(TAG, "蓝牙触发静默运行：后台直接拨手机（${(address ?: "(无)")}），投屏就绪后再自动弹出画面（$why）")
            begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter, silentBackground = true, manualReconnect = manualReconnect)
            if (attempt == null) giveUp()
            return
        }
        if (!surfaceUi(why)) {
            Log.i(TAG, "车机主动拨手机（${(address ?: "(无)")}）：$why")
            begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter, manualReconnect = manualReconnect)
            if (attempt == null) giveUp()
            return
        }
        Log.i(TAG, "车机主动拨手机（${(address ?: "(无)")}）：$why；等界面带到前台（最多 $SURFACE_WAIT_MS 毫秒）后再拨")
        val timeout = object : Runnable {
            override fun run() {
                val pending = pendingSurfaceDial ?: return
                if (pending.timeout !== this) return
                pendingSurfaceDial = null
                when {
                    attempt != null -> Log.i(TAG, "等界面时已经有连接在进行，不拨了")
                    !uiVisible() -> {
                        Log.i(TAG, "界面没能打开（多半缺悬浮窗权限或被系统拦了），这次不拨：开不了热点")
                        setAutoHold(AutoHold.UI_NOT_SHOWN)
                        giveUp()
                    }
                    else -> {
                        begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter, manualReconnect = manualReconnect)
                        if (attempt == null) giveUp()
                    }
                }
                syncHotspotStandby()
            }
        }
        pendingSurfaceDial = PendingSurfaceDial(target, resumeWiredAfter, manualReconnect, timeout)
        handler.postDelayed(timeout, SURFACE_WAIT_MS)
    }

    private fun cancelPendingSurfaceDial() {
        val pending = pendingSurfaceDial ?: return
        pendingSurfaceDial = null
        handler.removeCallbacks(pending.timeout)
        // 待拨取消 = 这次没拨成：按承诺让有线回到等插线（与蓝牙断开取消待拨的处理一致；
        // 有线已自己回来、只跑有线模式或还有连接在跑时不补）。
        if (pending.resumeWiredAfter && attempt == null && !wirelessPrefs.wiredOnly && !wiredActive()) {
            Log.i(TAG, "待拨任务已取消，让有线回到等插线")
            resumeWiredWaiting()
        }
    }

    private fun cancelPendingBluetoothDial(logReason: String? = null) {
        val pending = pendingBluetoothDial ?: return
        pendingBluetoothDial = null
        handler.removeCallbacks(pending.runnable)
        if (logReason != null) Log.i(TAG, logReason)
    }

    private fun uiVisible(): Boolean = org.caro.receiver.platform.host.HostRuntimeCallbacks.uiVisible?.invoke() != false

    /**
     * 车机主动回连前把界面带到前台；界面已经在前台返回 false，否则发出打开请求后返回 true。
     *
     * 一是车主要看到投屏；二是安卓 10 起定位权限是「使用期间允许」，只有界面在前台才算数（前台服务不算），
     * 界面不在前台时系统不让开热点（2026-11-22 实车：手机蓝牙连上触发、界面在后台，认证通过后开热点被拒
     * 「does not have Coarse/Fine Location permission」）。安卓 10 起后台打开界面要悬浮窗权限，没有时请求不报错、界面不出来。
     */
    private fun surfaceUi(why: String): Boolean {
        if (uiVisible()) return false
        Log.i(
            TAG,
            "车机主动回连：界面不在前台，先带到前台（$why）" + if (overlayGranted()) "" else "；没有悬浮窗权限，多半被系统拦下",
        )
        try {
            app.startActivity(org.caro.receiver.platform.host.HostRuntimeCallbacks.bootStartSurfaceIntent?.invoke(app) ?: Intent())
        } catch (e: RuntimeException) {
            Log.w(TAG, "带不到前台：${e.javaClass.simpleName}：${e.message}")
        }
        return true
    }

    private fun overlayGranted(): Boolean = !BootStartPolicy.overlayRequired(Build.VERSION.SDK_INT) || (org.caro.receiver.platform.host.HostRuntimeCallbacks.bootStartCanDrawOverlays?.invoke(app) == true)

    /** 车机蓝牙记下的这台手机的名字（请手机开认证子通道时当业务标签；实车只验证过和手机蓝牙名一致的情况）。 */
    @SuppressLint("MissingPermission")
    private fun phoneName(adapter: BluetoothAdapter, address: String): String? = try {
        adapter.getRemoteDevice(address).name?.takeIf { it.isNotBlank() }
    } catch (e: IllegalArgumentException) {
        null
    } catch (e: SecurityException) {
        null
    }

    /**
     * 这台手机的经典蓝牙现在连没连着车机。用的是系统的隐藏接口（BluetoothDevice.isConnected），拿不到时返回 null（不知道）。
     */
    private fun phoneConnected(adapter: BluetoothAdapter, address: String): Boolean? {
        val method = bluetoothIsConnectedMethod
        if (method == null) {
            Log.i(TAG, "查不到手机蓝牙连没连着（接口不可用）")
            return null
        }
        return try {
            val device = adapter.getRemoteDevice(address)
            (method.invoke(device) as? Boolean).also {
                Log.i(TAG, "手机蓝牙连着车机：$it（${(address ?: "(无)")}）")
            }
        } catch (e: ReflectiveOperationException) {
            Log.i(TAG, "查不到手机蓝牙连没连着（${e.javaClass.simpleName}）")
            null
        } catch (e: RuntimeException) {
            Log.i(TAG, "查不到手机蓝牙连没连着（${e.javaClass.simpleName}）")
            null
        }
    }

    /** 清单里「手机蓝牙连上」的入口：「自动连接手机」「蓝牙触发静默运行」任一开启时启用。 */
    private fun syncBluetoothReceiver() {
        org.caro.receiver.platform.host.HostRuntimeCallbacks.syncBluetoothReceiver?.invoke(
            app,
            BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly, wirelessPrefs.bluetoothSilentMode),
        )
    }

    /** 蓝牙触发静默运行因无障碍服务未真实绑定被拦截时，发出可点击直达无障碍开关的系统提醒（绝不静默失败）。 */
    @SuppressLint("MissingPermission")
    private fun notifySilentAccessibilityUnbound(bindState: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            val nm = NotificationManagerCompat.from(app)
            val channel = NotificationChannelCompat.Builder(SILENT_ALERT_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(app.getString(R.string.wireless_silent_alert_channel))
                .build()
            nm.createNotificationChannel(channel)
            val pm = app.packageManager
            val targetIntent = (org.caro.receiver.platform.host.HostRuntimeCallbacks.accessibilityIntents?.invoke(app).orEmpty()).firstOrNull { candidate ->
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.resolveActivity(candidate, PackageManager.ResolveInfoFlags.of(0)) != null
                    } else {
                        @Suppress("DEPRECATION")
                        pm.resolveActivity(candidate, 0) != null
                    }
                } catch (_: RuntimeException) {
                    false
                }
            }?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: (org.caro.receiver.platform.host.HostRuntimeCallbacks.bootStartSurfaceIntent?.invoke(app) ?: Intent())
            val pi = PendingIntent.getActivity(
                app,
                SILENT_A11Y_NOTIFICATION_ID,
                targetIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val textRes = if (bindState == "ENABLED_NOT_BOUND") {
                R.string.wireless_silent_a11y_stale_text
            } else {
                R.string.wireless_silent_a11y_disabled_text
            }
            val notification = NotificationCompat.Builder(app, SILENT_ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(app.getString(R.string.wireless_silent_a11y_title))
                .setContentText(app.getString(textRes))
                .setStyle(NotificationCompat.BigTextStyle().bigText(app.getString(textRes)))
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(SILENT_A11Y_NOTIFICATION_ID, notification)
        } catch (e: RuntimeException) {
            Log.w(TAG, "发送蓝牙静默无障碍未绑定提醒失败：${e.message}")
        }
    }

    /**
     * 判断「自动连接手机」时的条件快照。[forDial]：马上要拨（触发规则已经定了拨谁），不再看开关、记录和悬浮窗（悬浮窗另看界面出没出来），
     * 有线在进行另外处理。
     */
    private fun reconnectConditions(forDial: Boolean = false): ReconnectPolicy.Conditions {
        val adapter = BluetoothStatus.adapter(app)
        val sdk = Build.VERSION.SDK_INT
        val address = BluetoothAddressPolicy.chooseForWireless(DeviceInfo.systemBluetoothAddress(app), settings.manualBluetoothAddress).address
        return ReconnectPolicy.Conditions(
            enabled = forDial || wirelessPrefs.connectOnBluetooth || wirelessPrefs.bluetoothSilentMode,
            wiredOnly = wirelessPrefs.wiredOnly,
            wiredActive = !forDial && wiredActive(),
            otherProtocolActive = otherProtocolActive(),
            hotspotSupported = WirelessNetworkPlan.hotspotSupported(sdk),
            identityLoaded = IdentityLoader.load(app) is IdentityLoader.Result.Loaded,
            bluetoothAddressKnown = address != null,
            bluetoothOn = BluetoothStatus.state(adapter) == BluetoothStatus.State.ON,
            permissionsGranted = WirelessPermissions.missing(sdk) { granted(it) }.isEmpty(),
            knownPhones = if (forDial) 1 else wirelessPrefs.knownPhones.size,
            overlayGranted = forDial || overlayGranted(),
        )
    }

    private fun cancelAutoRetry() {
        val retry = autoRetry ?: return
        handler.removeCallbacks(retry)
        autoRetry = null
        autoRetryPending = false
    }

    private fun setAutoHold(hold: AutoHold?) {
        apply(WirelessSignal.AutoHoldChanged(hold))
    }

    /** 这次连接还在等手机经蓝牙连上（没在收尾）。 */
    private fun isWaiting(current: Attempt): Boolean = !current.phoneSeen && !current.tearingDown

    /** 让出还在等手机的无线连接：默认只让自动进入的等回连，[anyKind] 时扫码等待、车机在拨也让；让了返回 true。 */
    private fun yieldWaiting(why: String, anyKind: Boolean = false): Boolean {
        if (pendingBluetoothDial != null) {
            cancelPendingBluetoothDial("$why，取消蓝牙稳定等待期内的待拨，让给有线")
        }
        if (pendingSurfaceDial != null) {
            Log.i(TAG, "$why，取消待界面回来的主动回连，让给有线")
            cancelPendingSurfaceDial()
        }
        val current = attempt ?: return false
        if (!anyKind && current.kind != Kind.AUTO) return false
        if (!isWaiting(current)) return false
        Log.i(TAG, "$why，停止第 ${current.id} 次无线连接（${current.kind}，手机还没连上），让给有线")
        current.stopReason = StopReason.YIELD
        current.causes.onUserStop()
        apply(WirelessSignal.StopRequested)
        teardown(current)
        return true
    }

    /** 下一个广播序列号。 */
    private fun nextBeaconSequence(): Int {
        beaconSequence = BleAdvertisement.nextSequence(beaconSequence)
        return beaconSequence
    }

    // ---------------------------------------------------------------- 一次连接

    /** 这次连接是怎么开始的。 */
    private enum class Kind {
        /** 用户点了开始（或清除配对记录后重新开始）。 */
        MANUAL,

        /** 自动进入的「等已配对的手机回连」。 */
        AUTO,

        /** 车机主动回连：车机去拨已配对的手机（手机蓝牙连上车机时、或调试入口），不发广播、不出二维码。 */
        RECONNECT,
    }

    /** 车机主动回连要拨的手机：蓝牙地址和设备名（请手机开认证子通道时的业务标签）。 */
    private class ReconnectTarget(val address: String, val name: String)

    /** 有线在等插线时来了要拨的手机：等有线停好后再拨。 */
    private class PendingReconnect(val address: String, val why: String, val manualReconnect: Boolean = false)

    /** 本机为什么停掉这次连接（会话自己结束的为 null）。决定之后自动回连多久再来。 */
    private enum class StopReason {
        USER,

        /** 让给有线。 */
        YIELD,

        /** 按新设置重开等待。 */
        RESTART,

        /** 关掉了自动回连。 */
        AUTO_OFF,

        /** 前台服务起不来或被系统结束：等界面回到前台再试。 */
        SERVICE_GONE,
    }

    private inner class Attempt(
        val id: Int,
        val kind: Kind,
        val config: WirelessReceiverConfig,
        adapter: BluetoothAdapter,
        val host: HostIdentity,
        beaconOptions: ReconnectBeacon.Options?,
        /** 这次等待是这台手机的经典蓝牙连上才开始的（地址），其他为 null。 */
        val bluetoothTrigger: String?,
        /** 车机主动回连的目标（[Kind.RECONNECT]），其他为 null。 */
        reconnect: ReconnectTarget?,
        /** 有线是为这次让出来的：结束后让有线回到等插线。 */
        val resumeWiredAfter: Boolean = false,
        /** 这次不开本地热点，改建 WiFi 直连组（设置里「无线方式」选了直连）。 */
        val directGroup: Boolean = false,
        /** 这次不开本地热点，使用车机自带热点（多路探测复用已有或手动配置）。 */
        val useCarHotspot: Boolean = false,
        /** 车机自带热点期望频段。 */
        val carHotspotBand: WifiBand = WifiBand.GHZ_5,
        /** 设置页手动填写的车机自带热点配置（仅作系统探测受限时的只读回退，不覆盖系统热点）。 */
        val manualCarHotspot: CarHotspotSettings? = null,
        /** 车机自带热点没开着时经车机本机 ADB 自动打开、结束时关掉（设置里「自动打开车机热点」）。 */
        val carHotspotAutoOpen: Boolean = false,
        /** 扫码等待时同时由车机去拨的手机（[Kind.MANUAL] 点「开始」时），其他为 null。 */
        val dial: ReconnectTarget? = null,
        /** 是否由「蓝牙触发静默运行」发起的后台静默连接（失败时允许单次冷却后自动重拨）。 */
        val silentBackground: Boolean = false,
        /** 这次实际使用的无线方式（可能是自动回退后的方式）。 */
        val mode: WirelessMode = WirelessMode.DIRECT,
        /** 这次失败后还要继续自动尝试的无线方式队列。 */
        val fallbackRemaining: List<WirelessMode> = emptyList(),
        /** 经典档 528 应用列表探针开关（开始连接时读定）。 */
        val classicAppsListProbe: Boolean = false,
    ) {
        val reconnectTarget: ReconnectTarget? = reconnect
        val dialTarget: ReconnectTarget? = dial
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
                runner.submit { mirror.send(raw, bridge::sendDeviceData) }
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
            post {
                if (this === attempt && !finished && config.desktop?.fusionActive == true) {
                    fusion.onDrivingStateChanged(mode, plugged)
                }
            }
        }
        /** 投屏开始过。 */
        var projected = false

        /** 这次连的手机的蓝牙地址：主动回连时是拨的那台，扫码时手机经蓝牙连上来才知道；投屏开始后记进「连成功过的手机」。 */
        var phoneAddress: String? = reconnect?.address

        val sink = ForwardingSink()
        val startedAt = SystemClock.elapsedRealtime()
        val generation: Long = ++attemptGeneration
        val stageTracer = ConnectStageTracer(
            connectId = ConnectStageTracer.nextConnectId("W", id),
            transport = "wireless/${mode.name.lowercase()}",
        )

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到协议线程上经桥接发给手机；语音唤醒走 HiCar 专用指令。 */
        val keyLabel = "无线 #$id"
        val wakeVoice: () -> Unit = {
            if (!tearingDown) runner.submit { org.caro.receiver.protocolhost.ProtocolKeyChannel.sendVoiceWakeupNow(keyLabel) { bridge.sendVoiceWakeup(true) } }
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
                if (!tearingDown) runner.submit {
            MediaKeys.sendNow(
                label = keyLabel,
                key = key,
                send = { k -> bridge.sendInput(k.toHiSightInput()) },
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
        val mediaKeysDeclared = config.mediaKeyInput

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。日志里的连接编号加上偏移，和有线的区分开。
         * 车机这边的焦点变化投到协议线程上经桥接发给手机。
         */
        val audio: AudioOutput = AudioOutput(
            app, AUDIO_ID_BASE + id,
            wireless = true, restartMic = { mic.modeChanged() },
            mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) },
            voiceStateChanged = { active -> MediaKeys.onPhoneVoiceState(active) },
        ) { change -> runner.submit { bridge.sendAudioFocus(change) } }
        /** 车机麦克风入口：无线投屏时与有线一样采集并经协议线程回传给手机，支持免提通话与语音助手。 */
        val mic: MicInput = MicInput(
            context = app,
            attemptId = AUDIO_ID_BASE + id,
            farEndPeak = { audio.activeFarEndPeak() },
            callAudioActive = { audio.isCallAudioActive() },
            audioStateSummary = { audio.audioRouteSummary() },
            onMicActiveChanged = { active -> audio.onMicActive(active) },
        )
        val session: WirelessReceiverSession = WirelessReceiverSession(config, sink, audio, mic)
        private val results = RunnerResults()
        val executor = WirelessPlatformExecutor(
            openRfcomm = { name, uuid, events -> RfcommServer(adapter, name, uuid, events, "CarO-Rfcomm-$id") },
            dialRfcomm = { address, uuid, channel, secure, events ->
                val byChannel = channel.takeUnless { DebugOverrides.forceRfcommSdp }
                if (channel != null && byChannel == null) Log.i(TAG, "[$id] 调试开关：认证子通道改按 SDP 查")
                RfcommClient(adapter, address, uuid, events, "CarO-Wireless-$id-dial", byChannel, secure)
            },
            // 会话在手机认证通过后才要热点；无线开着时热点已经先开好留着，这里直接接手。之前排的「恢复车机 WiFi」作废。
            startHotspot = { events ->
                if (useCarHotspot) {
                    // 车机自带热点走七路探测 + 交叉验证（复用已有 / 手动配置）：不开本地热点，也不排「恢复车机 WiFi」。
                    CarHotspot(
                        context = app,
                        initialSettings = manualCarHotspot,
                        events = events,
                        switch = if (carHotspotAutoOpen) hotspotSwitch(id) else null,
                        prepare = { cancelled ->
                            org.caro.receiver.platform.host.HostRuntimeCallbacks.awaitHotspotPreProbe?.invoke()
                            hostHotspotProvisioner.prepare(
                                preferredBand = carHotspotBand,
                                canOpen = { carHotspotAuto?.canOpenQuietly()?.hotspotOpenFailure() ?: "自动打开车机热点不可用" },
                                allowAutoOpen = carHotspotAutoOpen,
                                cancelled = cancelled,
                                manualFallback = manualCarHotspot,
                            )
                        },
                    ) {
                        Log.i(TAG, "[$id] 车机热点：$it")
                    }
                } else {
                    // 收尾已经开始（停止之前排着的认证通过才走到这里）：别把收尾马上要排的复查取消掉。
                    if (!tearingDown) wifiRestore.onHotspotRequested()
                    LocalHotspotOwner.get(app).create(events) { Log.i(TAG, "[$id] 热点：$it") }
                }
            },
            // 直连：优先接管并行预热好的直连组（0ms），未命中时自动回落现建；不开热点、不动车机 WiFi。
            startDirect = if (directGroup) {
                { events -> directGroupStandby.takeOrCreate(events) { Log.i(TAG, "[$id] 直连：$it") } }
            } else {
                null
            },
            results = results,
            onEvent = { event -> onWirelessEvent(this, event) },
            log = { Log.i(TAG, "[$id] $it") },
        )
        val bridge: WirelessRunnerBridge = WirelessRunnerBridge(
            session,
            reconnect?.let { target -> { now: Long -> session.startReconnect(target.address, target.name, now) } }
                ?: dial?.let { target -> { now: Long -> session.startWithDial(target.address, target.name, now) } }
                ?: session::start,
        ) { output -> executor.execute(output) }
        val runner: SocketRunner = SocketRunner(
            bridge,
            { event -> onProtocolEvent(this, event) },
            SocketRunner.Options(
                threadName = "CarO-Wireless-$id",
                videoReceiveBytes = if (org.caro.receiver.settings.VideoPreferences(app).smallWirelessBuffer) 512 * 1024 else 2 * 1024 * 1024,
                log = { Log.i(TAG, "[$id] 执行器：$it") },
                onThreadStart = { ThreadBoost.boostNetworkThread(it) },
                onTerminated = { post { onRunnerTerminated(this) } },
            ),
        )
        private val videoPreferences = org.caro.receiver.settings.VideoPreferences(app).decoderOptions()
        // 创建 Attempt 时尚未完成桌面协商，首次创建解码器时才能确定实际桌面。
        val videoOptions by lazy {
            if (config.desktop?.mirrorActive == true) VideoDecoder.Options(
                framePacing = videoPreferences.framePacing, jitterBuffer = videoPreferences.jitterBuffer, mirror = true,
            ) else videoPreferences
        }
        val bitrateController = CongestionBitrateController(
            config.display.bitrate ?: CongestionBitrateController.DEFAULT_FULL_BITRATE_BPS,
        )
        val videoActivity = org.caro.receiver.platform.media.VideoActivityDetector()
        val causes = WirelessEndTracker()
        var meta514Acked = false
        var meta514DelayTask: Runnable? = null
        var meta514Scheduled = false
        var meta514VideoRetrySent = false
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
        var nav503PolicySent = false
        @Volatile
        var lastNightModeSent: Boolean? = null
        @Volatile
        var codec535Supported: Boolean = false
        @Volatile
        var codec535BlockingReported: Boolean = false
        var plugListener: ((Int, Boolean) -> Unit)? = null
        val navigationKeys = ProtocolNavigationKeys(
            returnHome = { expectedSource, reason ->
                Log.i("CarO-Keys", reason)
                handler.post {
                    if (inputTarget === this && !tearingDown && !finished) {
                        fusion.returnHomeIfShowing(expectedSource, reason)
                    }
                }
            },
            source = "无线 #$id",
            input = bridge::sendInput,
            virtual = bridge::sendVirtualKeyEvent,
            schedule = { delay, task ->
                handler.postDelayed({
                    if (inputTarget === this && !tearingDown && !finished) {
                        runner.submit {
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

        /** 手机经蓝牙连上过。 */
        var phoneSeen = false
        var stopReason: StopReason? = null

        /** BLE 广播和 GATT 服务端；这次不发广播为 null。只在调度线程上用。 */
        val beacon: ReconnectBeacon? = beaconOptions?.let { options ->
            ReconnectBeacon(
                context = app,
                adapter = adapter,
                host = host,
                options = options,
                sequence = { nextBeaconSequence() },
                handler = handler,
                onStatus = { status -> onBeaconStatus(this, status) },
                log = { Log.i(TAG, "[$id] 广播：$it") },
            )
        }

        /**
         * 协议线程建、调度线程收尾时关，两边都在 [decoderLock] 里改。收尾在关执行器之前就置了 [tearingDown]：
         * 执行器关闭超时、强行放弃时协议线程可能还在建解码器，靠这把锁保证建了的一定被收尾关掉，收尾之后不再建。
         */
        @Volatile
        var videoDecoder: VideoDecoder? = null
        val decoderLock = Any()

        @Volatile
        var inputReady = false
        val touchCoalescer = TouchInputCoalescer()

        init {
            results.runner = runner
            results.bridge = bridge
            bridge.attach(runner)
            // 车机麦克风采到的 PCM 经协议线程送给手机（与有线 ConnectionController 保持一致）。
            mic.attach { bytes, done ->
                runner.submit { now ->
                    done()
                    bridge.sendMicAudio(bytes, 0, bytes.size, now)
                }
            }
        }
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

    /** 会话事件（TCP 段与认证），在协议线程上。统一用 INFO 级别双写 logcat 与诊断日志，防止车机过滤 DEBUG 丢轨迹。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        current.navigationKeys.observe(event)
        Log.i(TAG, "[${current.id}] $event")
        // 在协议线程上同步建好解码器：之后的帧也在这个线程上送，保证第一帧到时解码器已经接上。
        if (event is SessionEvent.VideoNegotiated) prepareDecoder(current, event.video)
        post { onSessionEvent(current, event) }
    }

    /** 无线事件，在协议线程上（经执行器转来）。 */
    private fun onWirelessEvent(current: Attempt, event: WirelessEvent) {
        Log.i(TAG, "[${current.id}] $event")
        // 结束原因按发生的先后记，不等调度线程排到。
        // 在协议线程先记录，避免握手早于调度线程处理蓝牙事件。
        if (event is WirelessEvent.PhoneBluetoothConnected) {
            current.config.desktop?.onPhoneAddress(event.address)
            current.stageTracer.mark(ConnectStageTracer.STAGE_BT_CONNECTED)
        }
        when (event) {
            is WirelessEvent.BluetoothHandshakeCompleted ->
                current.stageTracer.mark(ConnectStageTracer.STAGE_BT_HANDSHAKE, detail = "encrypted=${event.encrypted}")
            is WirelessEvent.WifiNetworkReady -> {
                val mhz = event.frequencyMhz
                val channel = when (mhz) {
                    2484 -> 14
                    in 2412..2472 -> (mhz - 2407) / 5
                    in 5000..5895 -> (mhz - 5000) / 5
                    else -> -1
                }
                current.stageTracer.mark(ConnectStageTracer.STAGE_HOTSPOT_READY, detail = "freq=${mhz}MHz channel=$channel")
            }
            else -> Unit
        }
        if (event is WirelessEvent.Ended) {
            current.causes.onSessionEnded(event.reason)
            if (!current.projected) {
                current.stageTracer.mark(
                    ConnectStageTracer.STAGE_CONNECT_ENDED,
                    result = "ended",
                    detail = event.reason.toString(),
                )
            }
        }
        post {
            if (current !== attempt || current.finished) return@post
            Log.i(TAG, "[${current.id}] 无线阶段=${event.javaClass.simpleName} elapsed=${SystemClock.elapsedRealtime() - current.startedAt}ms")
            when (event) {
                // 蓝牙控制监听开好了，手机连上来有地方接：这时才挂 GATT、发广播。
                is WirelessEvent.PairingReady -> current.beacon?.onListenerReady()
                is WirelessEvent.PhoneBluetoothConnected -> {
                    current.phoneSeen = true
                    current.phoneAddress = event.address
                    retryGuard.onPhoneBluetoothConnected()
                    current.beacon?.stop("手机经蓝牙连上了")
                }
                is WirelessEvent.WifiNetworkReady -> retryGuard.onWifiNetworkReady()
                is WirelessEvent.Ended -> current.beacon?.stop("连接结束")
                else -> Unit
            }
            apply(WirelessSignal.Wireless(event))
            if (event is WirelessEvent.Ended) {
                if (current.tearingDown) maybeFinish(current) else teardown(current)
            }
        }
    }

    /** 广播的情况（调度线程上，ReconnectBeacon 回调）。 */
    private fun onBeaconStatus(current: Attempt, status: BeaconStatus) {
        if (current !== attempt || current.finished) return
        if (status is BeaconStatus.Failed) Log.w(TAG, "[${current.id}] 广播发不了：${status.reason}，已配对的手机不能自动回连，只能扫码")
        apply(WirelessSignal.Beacon(status))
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
        apply(WirelessSignal.Session(event))
        when (event) {
            // 投屏开始了才算连成功：记下这台手机，之后「自动连接手机」就会拨它。
            is SessionEvent.PhoneConnected ->
                current.stageTracer.mark(ConnectStageTracer.STAGE_TCP_CONNECTED)
            is SessionEvent.ControlHandshakeCompleted ->
                current.stageTracer.mark(ConnectStageTracer.STAGE_WIFI_HANDSHAKE, detail = "encrypted=${event.encrypted}")
            is SessionEvent.AuthStarted -> current.stageTracer.mark("auth_started", detail = "mode=${event.mode}")
            is SessionEvent.Authenticated -> {
                current.stageTracer.mark(ConnectStageTracer.STAGE_AUTH_DONE, detail = "mode=${event.mode}")
                pinRecoveryStarted?.let {
                    Log.i(TAG, "PIN 重连认证成功 mode=${event.mode} 等待=${SystemClock.elapsedRealtime() - it}ms")
                    pinRecoveryStarted = null
                }
                retryGuard.onAuthenticated()
                if (event.mode == org.caro.receiver.core.auth.AuthMode.TRUSTED_RECONNECT) {
                    current.phoneAddress?.let { wirelessPrefs.rememberPhone(it, current.sessionTrust.sessionPeer) }
                }
            }
            is SessionEvent.VideoStarted -> {
                current.projected = true
                val videoDetail = event.video?.let { "${it.width}x${it.height}@${it.fps}" } ?: "unknown"
                current.stageTracer.mark(
                    ConnectStageTracer.STAGE_FIRST_FRAME,
                    detail = videoDetail,
                )
                current.stageTracer.markMilestone(
                    "a11y_at_first_frame",
                    detail = "bound=${(org.caro.receiver.platform.host.HostRuntimeCallbacks.wheelKeyConnected?.invoke() == true)}",
                )
                if (!current.tearingDown) {
                    current.mirror.show()
                    org.caro.receiver.platform.host.HostRuntimeCallbacks.syncMirrorOverlay?.invoke("无线首帧就绪")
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
                retryGuard.onProjectionStarted()
                // 直连投屏期间车机 WiFi 没连网络、系统会定时扫描；用车机自带热点时，有的车机自己的 WiFi 还开着、没连网络，
                // 也会一边开热点一边搜（多数车机开热点时 WiFi 是关的，就不用管）。设置打开时暂停（见 [ScanPause]）。
                val searchingBesideHotspot = current.useCarHotspot && WifiStatus.clientSearching(app)
                if (current.useCarHotspot) {
                    Log.i(TAG, "[${current.id}] 投屏开始：车机自己的 WiFi${if (searchingBesideHotspot) "开着、没连网络（会一直搜）" else "没在搜"}")
                }
                scanPause?.sessionStarted(current.id)
                current.phoneAddress?.let { address ->
                    if (wirelessPrefs.rememberPhone(address, current.sessionTrust.sessionPeer)) Log.i(TAG, "记下连成功的手机，之后会自动连它")
                }
            }
            is SessionEvent.VideoNegotiated -> {
                current.stageTracer.mark(
                    ConnectStageTracer.STAGE_NEGOTIATION_DONE,
                    detail = "${event.video.width}x${event.video.height}@${event.video.fps}",
                )
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                MediaKeys.negotiated(current.keys, current.mediaKeysDeclared, event.video.keyInput)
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
                Log.i(TAG, "[${current.id}] 无线设备会话就绪：plug=[${org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.plugSummary()}]")
                attachHotPlugListener(current)
                if (!current.tearingDown) current.driving.start(app) { drivingMode, allowWhenUnplugged ->
                    current.runner.submit { current.bridge.sendDrivingMode(drivingMode, allowWhenUnplugged) }
                }
                Log.i(TAG, "[${current.id}] 设备就绪 entryMode=${current.config.desktop?.entryMode ?: DesktopMode.CLASSIC}")
                CarHome.onDeviceSessionReady()
                app.let { VehicleBridge.appYieldAuthenticated(it, "无线 HiCar #${current.id}") }
                val dark = org.caro.receiver.ui.Palette.dark
                val sysNight = app.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
                val plug501 = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(501)
                val plug503 = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(503)
                val mode501 = if (dark) "night" else "day"
                if (plug501) current.lastNightModeSent = dark
                if (plug503) current.nav503PolicySent = true
                val desktop = current.config.desktop
                val fusionActive = desktop?.fusionActive == true
                current.runner.submit {
                    val dayNight = if (plug501) runCatching { current.bridge.sendDayNightMode(dark) }.getOrElse { emptyList() } else emptyList()
                    val nav503 = if (plug503) runCatching { current.bridge.sendNavFocusPolicy(2) }.getOrElse { emptyList() } else emptyList()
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
                    current.runner.submit {
                        val outputs = runCatching { current.bridge.sendBrandIconPng(resolved.bytes) }.getOrElse { err ->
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
                    // 官方规范 518：收到手机主动断开后不应自动回连；标记用户主动停止并取消待拨队列。
                    cancelPendingSurfaceDial()
                    cancelPendingBluetoothDial("手机 518 主动断开")
                    userStopped = true
                    current.stopReason = StopReason.USER
                    current.causes.onUserStop()
                    apply(WirelessSignal.StopRequested)
                    teardown(current)
                }
            }
            is SessionEvent.AppsListReceived -> {
                FusionProbeLogger.record528Recv(TAG, current.id, current.config.desktop, current.classicAppsListProbe, event)
                current.fusion.onDmsdp528Received(event.data, event.receiptAction)?.let { sendListReceipt(current, it) }
                if (current.fusion.listLoaded) {
                    current.listRequests.stop()
                    val count = mutableFusion.value?.apps?.size ?: 0
                    if (count > 0) {
                        current.stageTracer.markMilestone(
                            ConnectStageTracer.STAGE_FUSION_ICONS_SHOWN,
                            detail = "apps=$count source=528",
                        )
                    }
                }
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
                if (current.fusion.listLoaded) {
                    current.listRequests.stop()
                    val count = mutableFusion.value?.apps?.size ?: 0
                    if (count > 0) {
                        current.stageTracer.markMilestone(
                            ConnectStageTracer.STAGE_FUSION_ICONS_SHOWN,
                            detail = "apps=$count source=cmd5",
                        )
                    }
                }
            }
            SessionEvent.PeerDeviceInfoExchanged -> {
                if (current.peer101AtMillis == 0L) {
                    current.peer101AtMillis = SystemClock.elapsedRealtime()
                }
                val phoneMac = current.config.desktop?.pairedPhoneAddress
                    ?: current.bluetoothTrigger
                app.let {
                    VehicleBridge.callLinkChanged(it, current, active = true, phoneAddress = phoneMac)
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
                // 即使 535 当前拔出也缓存手机能力，中途重插可立即生效。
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
                    val yieldApp: android.content.Context? = app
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
                    val phoneMac = current.config.desktop?.pairedPhoneAddress
                        ?: current.bluetoothTrigger
                    app.let {
                        VehicleBridge.callLinkChanged(it, current, active = true, phoneAddress = phoneMac)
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
                        org.caro.receiver.platform.host.HostRuntimeCallbacks.syncMirrorOverlay?.invoke("无线收到546")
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
                if (plugged) app.let { VehicleBridge.showClusterSong(it, event.title, event.artist, event.playing) }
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
                    CarHome.onProjectionPaused("无线 #${current.id} 投屏 entryMode=$entry")
                }
                current.videoActivity.onPaused()?.let { active -> current.audio.onVideoActive(active) }
            }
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
                        current.runner.submit {
                            val out = runCatching { current.bridge.sendNavFocusPolicy(2) }.getOrElse { emptyList() }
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
                        VehicleBridge.clearClusterSong(app)
                    }
                    556 -> if (plugged) {
                        sendMedia556Query(current, "插头重插查询", force = true)
                    } else {
                        sendMedia556Unregister(current)
                    }
                    535 -> if (!plugged && current.codec535BlockingReported) {
                        current.codec535BlockingReported = false
                        current.runner.submit {
                            val out = runCatching { current.bridge.sendCodecBlocking(false, allowWhenUnplugged = true) }.getOrElse { emptyList() }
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
        current.runner.submit {
            val outputs = if (plug511) {
                runCatching { current.bridge.sendNetServiceRequest(enable = enable) }.getOrElse { emptyList() }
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
        current.runner.submit {
            val outputs = runCatching {
                current.bridge.sendNetServiceRequest(enable = false, allowWhenUnplugged = true)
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
        current.runner.submit {
            val out = runCatching {
                current.bridge.sendMetaDataAbilityRequest(abilityMask = 0, allowWhenUnplugged = true)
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
        current.runner.submit {
            val now = SystemClock.elapsedRealtime()
            val rel101 = current.peer101AtMillis.takeIf { it > 0L }?.let { "${(now - it).coerceAtLeast(0L)}ms" } ?: "未到101"
            val meta514 = if (plug514) {
                runCatching { current.bridge.sendMetaDataAbilityRequest(abilityMask = mask) }.getOrElse { emptyList() }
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
        current.runner.submit {
            val outputs = runCatching { current.bridge.sendShortcutKey(keyCode509, allowWhenUnplugged = explicit) }.getOrElse { emptyList() }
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
        current.runner.submit {
            val outputs = runCatching { current.bridge.sendMediaControl(command) }.getOrElse { emptyList() }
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
        current.runner.submit {
            val outputs = if (plug556) {
                runCatching { current.bridge.sendMediaPlaybackStateQuery() }.getOrElse { emptyList() }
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
        current.runner.submit {
            val outputs = runCatching {
                current.bridge.sendMediaPlaybackStateQuery(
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
        val payload = current.fusion.receiptPayload(current.host.fullModel, action)
        current.runner.submit {
            val outputs = current.bridge.sendDeviceData(1L, 528, payload)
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
            current.runner.submit {
                val outputs = current.bridge.sendDeviceData(1L, 515, replyPayload)
                val queued = outputs.any { it is SessionAction.Write }
                FusionProbeLogger.recordFusion515Frame(TAG, current.id, mediaEvent, plugged = true, replyQueued = queued)
                outputs
            }
            if (mediaEvent.trackOrStatusChanged) {
                app.let {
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
            current.runner.submit {
                val outputs = current.bridge.sendDeviceData(1L, 530, payload)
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
        current.runner.submit {
            val outputs = current.bridge.sendDeviceData(1L, 531, payload)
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
        val callerModel = current.host.fullModel
        val model2003 = current.config.identity.host.fullModel
        val carModeId = current.config.identity.host.fullModel
        val cmd5Port = current.fusionCmd5Port
        current.runner.submit {
            val out528 = if (plug528) {
                runCatching { current.bridge.sendAppsListRequest(callerModel, requestCode = requestCode) }.getOrElse { emptyList() }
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
        current.runner.submit {
            val out529 = if (plug529) runCatching { current.bridge.sendAppOperation(appPackage, action) }.getOrElse { emptyList() } else emptyList()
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

    private fun prepareDecoder(current: Attempt, video: VideoParameters) {
        val decoder = synchronized(current.decoderLock) {
            if (current.tearingDown) return
            current.videoDecoder ?: VideoDecoder(
                DecoderListener(current.id),
                current.videoOptions,
            ).also {
                val classic = (current.config.desktop?.mode ?: DesktopMode.CLASSIC) == DesktopMode.CLASSIC
                it.playoutDelayMs = { current.audio.videoDelayMs(classic) }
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
            Log.i("CarO-HiCarCaps", "无线 #$attemptId 视频实际尺寸变化 ${width}x$height")
            post {
                val current = attempt
                if (current?.id == attemptId) {
                    apply(WirelessSignal.VideoSize(width, height))
                    if (current.config.desktop?.mirrorActive == true) {
                        current.mirror.onDecoderVideoSizeChanged(width, height)
                        org.caro.receiver.platform.host.HostRuntimeCallbacks.syncMirrorOverlay?.invoke("无线视频尺寸变更")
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
            current.runner.submit {
                runCatching { current.bridge.requestVideoBitrate(targetBitrate) }
                    .onFailure { Log.w(TAG, "HiSight 请求码率失败 ${it.javaClass.simpleName}") }
                    .getOrElse { emptyList() }
                    .also { Log.i(TAG, "[$attemptId] HiSight 请求=$targetBitrate bps 请求前窗口实收=${stats.inputBitrateBps}bps 输出动作数=${it.size}") }
            }
            reportCodecBlockingIfNeeded(current, stats, decision, targetBitrate)
        }

        override fun onKeyFrameNeeded(reason: VideoDecoder.ResyncReason) {
            val current = inputTarget ?: return
            if (current.id != attemptId || current.tearingDown || current.finished) return
            Log.i(TAG, "[$attemptId] 解码器请求关键帧同步（$reason），向手机发送 HiSight 恢复提示")
            current.runner.submit { now ->
                runCatching { current.bridge.requestVideoRecovery(now) }.getOrElse { emptyList() }
            }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt?.id == attemptId) apply(WirelessSignal.DecoderProblem(detail)) }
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
        current.runner.submit {
            val outputs = runCatching { current.bridge.sendCodecBlocking(wantBlocking) }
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

    private fun onRunnerTerminated(current: Attempt) {
        if (current.finished) return
        current.runner.failure?.let { failure ->
            Log.e(TAG, "第 ${current.id} 次无线连接的执行器意外结束", failure)
            current.causes.onFailure("执行器意外结束：${failure.javaClass.simpleName}：${failure.message}")
        }
        if (current.tearingDown) {
            maybeFinish(current)
        } else {
            apply(WirelessSignal.StopRequested)
            teardown(current)
        }
    }

    /**
     * 快速解绑当前连接并将阻塞清理移出 CarO-Wireless 调度线程，避免断开后重连排队等待旧清理（最长曾达 6～7.5s）。
     * 旧连接通过 [Attempt.generation] 与 `attempt === current` 严格隔离，异步收尾完成时不会干扰新会话状态。
     */
    private fun teardown(current: Attempt) {
        if (current.tearingDown) return
        val handlerStart = SystemClock.elapsedRealtime()
        current.tearingDown = true
        app.let {
            VehicleBridge.callLinkChanged(it, current, active = false, phoneAddress = null)
        }
        if (current.config.desktop?.mirrorActive == true) current.mirror.clear()
        mutableMirror.value = null
        org.caro.receiver.platform.host.HostRuntimeCallbacks.syncMirrorOverlay?.invoke("无线连接收尾")
        current.fusion.clear()
        mutableFusion.value = null
        current.plugListener?.let {
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.removePlugListener(it)
            current.plugListener = null
        }
        current.driving.stop()
        stopFusionRequests(current)
        current.inputReady = false
        MediaKeys.gone(current.keys)
        current.beacon?.stop("连接收尾")
        val decoder = synchronized(current.decoderLock) {
            current.sink.target = null
            mutableDecoder.value = null
            current.videoDecoder.also { current.videoDecoder = null }
        }
        // 若认证前提前结束导致预热直连组尚未被会话接管，立即释放避免悬挂。
        if (current.directGroup) directGroupStandby.coolDown("连接收尾#${current.id}")
        // 非阻塞先通知协议线程停止，释放当前槽位让新连接立即可发起，所有阻塞 close 丢到独立清理线程池。
        current.runner.stop()
        finishAttemptState(current)
        val handlerBlockMs = (SystemClock.elapsedRealtime() - handlerStart).coerceAtLeast(0L)
        current.stageTracer.markTeardown(
            ConnectStageTracer.STAGE_TEARDOWN_START,
            detail = "offHandler=true handlerBlockMs=${handlerBlockMs}ms gen=${current.generation}",
        )
        activeTeardowns.incrementAndGet()
        teardownExecutor.execute {
            try {
                val decoderCloseThread = decoder?.let { d ->
                    Thread({ runCatching { d.close() } }, "CarO-WDecoderClose-${current.id}").apply {
                        isDaemon = true
                        start()
                    }
                }
                // 1. 协议层（短 stopGrace + interrupt，绝不卡调度线程）。
                runCatching { current.runner.close() }
                current.stageTracer.markTeardown(ConnectStageTracer.STAGE_TEARDOWN_RUNNER)
                // 2. 先关麦克风再关音频输出，避免退出通话模式瞬间触发 restartMic，再兜底关解码器。
                runCatching { current.mic.close() }
                runCatching { current.audio.close() }
                val lateDecoder = synchronized(current.decoderLock) {
                    current.sink.target = null
                    current.videoDecoder.also { current.videoDecoder = null }
                }
                runCatching { lateDecoder?.close() }
                decoderCloseThread?.let { runCatching { it.join(500L) } }
                current.stageTracer.markTeardown(ConnectStageTracer.STAGE_TEARDOWN_MEDIA)
                // 3. 平台资源兜底：撤掉旧连接自己的服务记录/端口；直连组按 generation 保护绝不误拆新会话组。
                runCatching { current.executor.closeAll() }
                runCatching { current.beacon?.stop("兜底") }
                if (current.beacon?.isClean == false) Log.e(TAG, "[${current.id}] 广播资源没有收干净")
                current.stageTracer.markTeardown(ConnectStageTracer.STAGE_TEARDOWN_PLATFORM)
                current.stageTracer.markTeardown(
                    ConnectStageTracer.STAGE_TEARDOWN_DONE,
                    detail = "gen=${current.generation} offHandler=true",
                )
            } finally {
                activeTeardowns.decrementAndGet()
            }
        }
    }

    private fun maybeFinish(current: Attempt) {
        if (current.finished || !current.tearingDown) return
        finishAttemptState(current)
    }

    private fun finishAttemptState(current: Attempt) {
        if (current.finished) return
        current.finished = true
        VehicleBridge.clearClusterSong(app)
        (org.caro.receiver.platform.host.HostRuntimeCallbacks.scanPauseIfCreated?.invoke() as? ScanPause)?.sessionEnded(current.id)
        if (attempt === current) {
            attempt = null
            inputTarget = null
        }
        val cause = current.causes.result()
        Log.i(TAG, "第 ${current.id} 次无线连接已收尾（异步清理后台进行中）：$cause")
        apply(WirelessSignal.AttemptFinished(cause))
        app.let { appInst ->
            VehicleBridge.appYieldEnded(appInst, "无线 HiCar #${current.id}") { org.caro.receiver.platform.host.HostRuntimeCallbacks.isAnyProjectionActive?.invoke() == true }
        }
        afterAttempt(current)
    }

    /** 一次连接收尾之后：回到空闲（更新空闲说明、退出前台）。 */
    private fun afterAttempt(current: Attempt) {
        // 热点跟着连接走：连接结束就关、复查车机 WiFi（见 [syncHotspotStandby]）。不再自动回到等待。
        lastEndByUser = current.stopReason == StopReason.USER
        current.phoneAddress?.let {
            triggers.onSessionEnded(it, current.projected, stoppedByUser = lastEndByUser, nowMillis = SystemClock.elapsedRealtime())
        }
        if (current.resumeWiredAfter && !wirelessPrefs.wiredOnly && !wiredActive() && !otherProtocolActive()) {
            Log.i(TAG, "无线连接结束，让有线回到等插线（之前为无线让出来的）")
            resumeWiredWaiting()
        }
        if (current.stopReason == StopReason.SERVICE_GONE) {
            setAutoHold(AutoHold.FOREGROUND_UNAVAILABLE)
            releaseForeground()
            return
        }
        // 点「开始」时车机拨通了手机、手机却没跟着连（没确认、要输码……）：再亮一次二维码等扫码，这次不拨，不会来回重复。
        val reason = (current.causes.result() as? WirelessEndCause.Session)?.reason
        val recovery = pinRecoveryStarted
        pinRecoveryStarted = null
        if (recovery != null) Log.i(TAG, "PIN 等待结束，耗时=${SystemClock.elapsedRealtime() - recovery}ms，结果=$reason")
        if (recovery == null && reason is WirelessEndReason.ReconnectFailed && reason.needsPairing &&
            current.stopReason == null && !current.projected && !wirelessPrefs.wiredOnly &&
            !wiredActive() && !otherProtocolActive()
        ) {
            if (reason.stalePeer) {
                current.sessionTrust.sessionPeer?.let { peer ->
                    try {
                        FileTrustStore.open(trustDir).removePairedPeers(peer)
                        dataGrants.revoke(peer)
                        wirelessPrefs.forgetPhones(peer)
                    } catch (e: IOException) {
                        Log.w(TAG, "旧配对清理失败：${e.javaClass.simpleName}")
                    }
                }
                android.widget.Toast.makeText(app, "请在手机删除旧车机记录，再输入连接码配对", android.widget.Toast.LENGTH_LONG).show()
            }
            pinRecoveryStarted = SystemClock.elapsedRealtime()
            Log.i(TAG, "${reason.detail}，结束旧链路 → 重新广播二维码/连接码，等待 has_pin=true")
            retryGuard.onManualStart()
            begin(Kind.MANUAL)
            if (attempt != null) return
            pinRecoveryStarted = null
        }
        if (tryModeFallback(current, reason)) return
        val retryDecision = retryGuard.onAttemptEnded(
            reason = reason,
            projected = current.projected,
            stoppedByUser = lastEndByUser || current.stopReason != null,
            automatic = current.kind != Kind.MANUAL,
            nowMillis = SystemClock.elapsedRealtime(),
        )
        if (current.dial != null && current.stopReason == null && !current.projected && reason is WirelessEndReason.ReconnectFailed &&
            !wirelessPrefs.wiredOnly && !wiredActive() && !otherProtocolActive()
        ) {
            Log.i(TAG, "车机拨通了手机但没连成（$reason），改为只等扫码")
            begin(Kind.MANUAL)
            if (attempt != null) return
        }
        if (current.projected) {
            silentRetriedAddress = null
        } else if (current.silentBackground && current.stopReason == null && current.phoneAddress != null &&
            !silentRetriedAddress.equals(current.phoneAddress, ignoreCase = true) &&
            retryDecision !is org.caro.receiver.diagnostics.RetryCounter.Decision.Exhausted &&
            retryGuard.activeHold() == null &&
            !wirelessPrefs.wiredOnly && !wiredActive() && !otherProtocolActive()
        ) {
            val retryAddr = current.phoneAddress!!
            silentRetriedAddress = retryAddr
            val delayMs = maxOf(
                SILENT_RETRY_DELAY_MS,
                (retryDecision as? org.caro.receiver.diagnostics.RetryCounter.Decision.Retry)?.delayMillis ?: 0L,
            )
            scheduleSilentRetry(retryAddr, delayMs)
        }
        refreshIdleStatus("上一次连接结束")
    }

    /**
     * 无线方式的自动回退：本次在 WiFi 组网或手机加入 WiFi 阶段失败（不是用户停止、还没投屏成功）时，
     * 按 5 GHz 直连 → 车机自带热点 → 车机开热点 的顺序改试下一种，并把设置页的无线方式更新为回退后的方式；
     * 回退到车机自带热点时需要车主在设置里配好热点（必要时填写热点名与密码）。
     */
    private fun tryModeFallback(current: Attempt, reason: WirelessEndReason?): Boolean {
        if (current.projected || current.stopReason != null || current.fallbackRemaining.isEmpty()) return false
        val step = (reason as? WirelessEndReason.Failed)?.step ?: return false
        if (step != WirelessStep.WIFI_NETWORK && step != WirelessStep.PHONE_JOIN) return false
        val next = current.fallbackRemaining.first()
        val remaining = current.fallbackRemaining.drop(1)
        val from = modeName(current.mode)
        val to = modeName(next)
        Log.i(TAG, "第 ${current.id} 次无线连接无线方式回退：$from 失败（$reason），自动改试 $to")
        DiagnosticDecisionLog.decision("无线方式自动回退：$from 失败 -> $to（${reason}）")
        wirelessPrefs.wirelessMode = next
        begin(
            kind = current.kind,
            bluetoothTrigger = current.bluetoothTrigger,
            reconnect = current.reconnectTarget,
            resumeWiredAfter = current.resumeWiredAfter,
            dial = current.dialTarget,
            silentBackground = current.silentBackground,
            modeOverride = next,
            fallbackRemaining = remaining,
        )
        return true
    }

    private fun modeName(mode: WirelessMode): String = when (mode) {
        WirelessMode.DIRECT -> "5 GHz 直连"
        WirelessMode.LOCAL_HOTSPOT -> "车机开热点"
        WirelessMode.CAR_HOTSPOT -> "车机自带热点"
    }

    /** 蓝牙触发静默连接首次失败后（非用户停止且未触达重试上限），遵守退避与全局冷却后执行单次后台自动重拨。 */
    private fun scheduleSilentRetry(address: String, delayMillis: Long = SILENT_RETRY_DELAY_MS) {
        cancelAutoRetry()
        Log.i(TAG, "蓝牙触发静默运行首拨未成，${delayMillis / 1000} 秒后执行单次自动重拨（${(address ?: "(无)")}）")
        val retry = Runnable {
            autoRetry = null
            autoRetryPending = false
            if (attempt != null || wiredActive() || otherProtocolActive() || phoneOnCable()) return@Runnable
            val decision = BluetoothSilentPolicy.evaluateTrigger(
                silentEnabled = wirelessPrefs.bluetoothSilentMode,
                bootStartEnabled = (org.caro.receiver.platform.host.HostRuntimeCallbacks.bootStartEnabled?.invoke(app) == true),
                appInForeground = uiVisible(),
                wiredOnly = wirelessPrefs.wiredOnly,
                accessibilityBound = (org.caro.receiver.platform.host.HostRuntimeCallbacks.wheelKeyConnected?.invoke() == true),
            )
            if (decision != BluetoothSilentPolicy.TriggerDecision.RUN_SILENT &&
                decision != BluetoothSilentPolicy.TriggerDecision.BLOCKED_ACCESSIBILITY_UNBOUND
            ) {
                Log.i(TAG, "蓝牙静默自动重拨取消：当前条件变为 $decision")
                return@Runnable
            }
            val connected = BluetoothStatus.adapter(app)?.let { phoneConnected(it, address) }
            if (connected == false) {
                Log.i(TAG, "蓝牙静默自动重拨取消：手机蓝牙已断开（${(address ?: "(无)")}）")
                return@Runnable
            }
            beginReconnect(address, "蓝牙静默失败后单次自动重拨", preemptWired = true, silentBackground = true)
        }
        autoRetry = retry
        // 置位「两次等待之间」标志：前台服务通知靠它显示「正在等已配对的手机回连」。
        // 之前全工程只有置 false 的地方（声明与 cancelAutoRetry），这个标志从未生效过。
        autoRetryPending = true
        handler.postDelayed(retry, delayMillis)
    }

    // ---------------------------------------------------------------- 前台服务

    private fun requestForeground(): Boolean {
        if (wantsForeground) return true
        wantsForeground = true
        val started = org.caro.receiver.platform.host.HostRuntimeCallbacks.startWirelessService?.invoke(app) == true
        if (!started) wantsForeground = false
        return started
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

    private fun apply(signal: WirelessSignal) {
        val before = mutableState.value
        val after = WirelessReducer.reduce(before, signal)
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
        handler.post {
            block()
            syncHotspotStandby()
        }
    }

    /**
     * 按现在的情况开着或关掉留着的热点。有连接在进行就开着（车机主动回连要等连上手机的蓝牙控制通道）；连接结束
     * （或切到仅有线、有线接手）就关掉，「退出后恢复车机 WiFi」开着时复查车机 WiFi（下一次又开热点时作废）。
     */
    private fun syncHotspotStandby() {
        val current = attempt
        // 车机主动回连要等车机连上手机的蓝牙控制通道才开：手机不在旁边时不顶掉车机自己的 WiFi。
        // 建直连组的连接不开热点（开热点会停掉车机 WiFi，组就建不起来了）。
        // 用车机自带热点的连接也不开：开本地热点会把车主开的热点挤掉。
        val wanted = current != null && !current.directGroup && !current.useCarHotspot &&
            (current.kind != Kind.RECONNECT || current.phoneSeen) &&
            !wirelessPrefs.wiredOnly && !wiredActive() && !otherProtocolActive()
        if (wanted == hotspotStandby) return
        hotspotStandby = wanted
        DiagnosticDecisionLog.stateIfChanged(
            "hotspot_standby",
            "本地热点预热状态：${if (wanted) "开启预热" else "释放预热"}（尝试=${current?.id ?: "无"}，车机热点=${current?.useCarHotspot == true}，直连=${current?.directGroup == true}）",
        )
        if (wanted) {
            warmHotspot()
        } else {
            LocalHotspotOwner.existing()?.coolDown()
            wifiRestore.onConnectionOver(userStopped = lastEndByUser)
        }
    }

    /** 申请把热点开好留着；之前排的「恢复车机 WiFi」复查作废（WiFi 马上又会被热点顶掉）。 */
    private fun warmHotspot() {
        wifiRestore.onHotspotRequested()
        LocalHotspotOwner.get(app).keepWarm { Log.i(TAG, "热点：$it") }
    }

    private companion object {
        /** 已知手机 ACL_CONNECTED 并行预热的幂等防抖窗口。 */
        const val PREWARM_DEDUP_MS = 3_000L

        /** 收到手机经典蓝牙连上广播后先等待链路稳定再发起 RFCOMM（由 2500ms 压至 800ms，期间并行预热已完成准备）。 */
        const val BLUETOOTH_SETTLE_MS = 800L

        /** 蓝牙静默首拨失败后的单次重拨延迟（略大于 60 秒全局冷却）。 */
        const val SILENT_RETRY_DELAY_MS = 65_000L

        /** 同一台手机两次车机主动回连之间至少隔这么久。 */
        const val RECONNECT_COOLDOWN_MS = 60_000L

        /** 车机主动回连时界面不在前台：带到前台后最多等这么久再判打不开（期间界面一到前台会提前立即拨）。 */
        const val SURFACE_WAIT_MS = 3_500L

        const val TAG = "CarO-Wireless"
        const val SILENT_ALERT_CHANNEL_ID = "caro_silent_alert"
        const val SILENT_A11Y_NOTIFICATION_ID = 4102

        /** 与有线共用同一份配对记录：同一台手机有线、无线配一次就行。 */

        /** 声音日志里的连接编号：无线的从 1001 起，和有线的 1、2、3… 分开。 */
        const val AUDIO_ID_BASE = 1000

        /** 广播序列号的取值个数（1 字节）。 */
        const val SEQUENCE_RANGE = 256
        const val FOREGROUND_FAILED = "前台服务启动失败"

        val bluetoothIsConnectedMethod: java.lang.reflect.Method? by lazy {
            try {
                android.bluetooth.BluetoothDevice::class.java.getMethod("isConnected")
            } catch (_: ReflectiveOperationException) {
                null
            } catch (_: RuntimeException) {
                null
            }
        }
    }
}
