package io.github.dongshull.caro.wireless

import io.github.dongshull.caro.core.nearby.NearbySession
import io.github.dongshull.caro.net.ProjectionWifiQuality
import io.github.dongshull.caro.root.RootOptions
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
import io.github.dongshull.caro.IdentityLoader
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.audio.AudioOutput
import io.github.dongshull.caro.audio.MicInput
import io.github.dongshull.caro.audio.MicPermission
import io.github.dongshull.caro.byd.BydPanoramaMonitor
import io.github.dongshull.caro.connection.BluetoothAddressPolicy
import io.github.dongshull.caro.connection.BluetoothSource
import io.github.dongshull.caro.connection.CarHome
import io.github.dongshull.caro.connection.DeviceInfo
import io.github.dongshull.caro.connection.DisplayPlan
import io.github.dongshull.caro.connection.VideoBenchmarkSessionPlan
import io.github.dongshull.caro.core.common.identity.HostIdentity
import io.github.dongshull.caro.core.hisight.AccessUnit
import io.github.dongshull.caro.core.hisight.AccessUnitSink
import io.github.dongshull.caro.core.hisight.HiSightInput
import io.github.dongshull.caro.core.nearby.BleAdvertisement
import io.github.dongshull.caro.core.session.DisplaySettings
import io.github.dongshull.caro.core.session.SessionEvent
import io.github.dongshull.caro.core.session.SocketRunner
import io.github.dongshull.caro.core.session.VideoParameters
import io.github.dongshull.caro.core.session.WirelessEndReason
import io.github.dongshull.caro.core.session.WirelessEvent
import io.github.dongshull.caro.core.session.WirelessOutput
import io.github.dongshull.caro.core.session.WirelessReceiverConfig
import io.github.dongshull.caro.core.session.WirelessReceiverSession
import io.github.dongshull.caro.core.session.WirelessRunnerBridge
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.input.MediaKeys
import io.github.dongshull.caro.input.TouchInputCoalescer
import io.github.dongshull.caro.platform.bluetooth.BleBeacon
import io.github.dongshull.caro.platform.bluetooth.BluetoothStatus
import io.github.dongshull.caro.platform.bluetooth.CarBluetoothMusicDrop
import io.github.dongshull.caro.platform.bluetooth.RfcommClient
import io.github.dongshull.caro.platform.bluetooth.RfcommServer
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.media.CongestionBitrateController
import io.github.dongshull.caro.platform.media.ThreadBoost
import io.github.dongshull.caro.platform.media.VideoDecoder
import io.github.dongshull.caro.platform.media.VideoStats
import io.github.dongshull.caro.platform.wifi.CarHotspot
import io.github.dongshull.caro.platform.wifi.CarHotspotSettings
import io.github.dongshull.caro.platform.wifi.CarHotspotSwitch
import io.github.dongshull.caro.platform.wifi.LocalHotspotOwner
import io.github.dongshull.caro.platform.wifi.MacText
import io.github.dongshull.caro.platform.wifi.WifiDirectGroupOwner
import io.github.dongshull.caro.platform.wifi.WifiStatus
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.AudioPreferences
import io.github.dongshull.caro.settings.MediaKeyPreferences
import io.github.dongshull.caro.settings.WirelessNetworkPreferences
import io.github.dongshull.caro.settings.WirelessPreferences
import io.github.dongshull.caro.startup.BluetoothSilentPolicy
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.startup.BootStartPolicy
import io.github.dongshull.caro.trust.FileTrustStore
import io.github.dongshull.caro.trust.TrustStoreCorruptException
import io.github.dongshull.caro.wifi.CarHotspotAuto
import io.github.dongshull.caro.wifi.CarHotspotAutoPreferences
import io.github.dongshull.caro.wifi.ScanPause
import io.github.dongshull.caro.wifi.hotspotOpenFailure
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
 * [WirelessService] 保活。和有线的 [io.github.dongshull.caro.connection.ConnectionController] 互斥：同时只能有一种连接。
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
 * 由车机主动拨（车机当蓝牙客户端发起，[startReconnect][io.github.dongshull.caro.core.session.WirelessReceiverSession.startReconnect]），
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
    private val caroApp: CaroApp? get() = app as? CaroApp

    /** 「连接时暂停车机 WiFi 扫描」；单元测试里没有应用对象时为 null。 */
    private val scanPause: ScanPause? get() = caroApp?.scanPause
    private val carHotspotAuto: CarHotspotAuto? get() = caroApp?.carHotspotAuto
    private val settings = AppSettings(app)
    private val worker = HandlerThread("CarO-Wireless").also { it.start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val trustDir by lazy { File(app.noBackupFilesDir, TRUST_DIR) }

    private val mutableState = MutableStateFlow(WirelessUiState())

    /** 无线连接页看的状态。 */
    val state: StateFlow<WirelessUiState> = mutableState.asStateFlow()

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（回控刚就绪、或发送端报告状态对不上时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    private val foregroundLease = ForegroundLease()

    /** 前台服务应该在前台：有连接期间为 true。 */
    val wantsForeground: Boolean get() = foregroundLease.wantsForeground

    /** 前台服务真的进了前台（服务自己报）。开机静默连接据此判断后台等待建立起来没有。 */
    var serviceInForeground: Boolean
        get() = foregroundLease.serviceInForeground
        internal set(value) {
            foregroundLease.serviceInForeground = value
        }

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
    internal val wifiRestore = WifiRestorer(app, handler, { networkPrefs.restoreWifiOnExit }) { Log.i(TAG, it) }

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    @Volatile
    private var attempt: Attempt? = null
    private var attemptCounter = 0
    /** 车机主动回连什么时候拨、拨谁（冷却、一次蓝牙连接只拨一次）。 */
    private val triggers = ReconnectTriggers(RECONNECT_COOLDOWN_MS)

    /** 有线在等插线时来了要拨的手机：先请有线停下，等它停好再拨（[onWiredChanged]）。 */
    private var pendingAfterWired: PendingReconnect? = null

    /** 用户点了停止：空闲说明显示「手机蓝牙重新连上时再自动连」，下次开始连接时清掉。 */
    private var userStopped = false

    /** 正在等界面带到前台再拨（超时前界面回到前台会立即接续拨号，不再白等或误判失败）。 */
    private class PendingSurfaceDial(
        val target: ReconnectTarget,
        val resumeWiredAfter: Boolean,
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
    private val bluetoothBroadcast = BluetoothBroadcastHold(handler)
    private var autoRetry: Runnable? = null
    private var recoveryHotspotExpiresAt = 0L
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
                when (intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_ON -> post { refreshIdleStatus("蓝牙打开了") }
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> post {
                        cancelProjectionRecovery("蓝牙关闭")
                    }
                }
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

    /** 比亚迪 AVM 全景状态轻量探测（只读，绝不暂停投屏，仅作纯码率自适应辅助信号）。 */
    private val panoramaMonitor = BydPanoramaMonitor(app)

    // ---------------------------------------------------------------- 对外操作（任意线程）

    /**
     * 「开始无线连接」：亮二维码等扫码；最近连成功的那台手机蓝牙正连着车机时，同时由车机去拨它，谁先连上走谁
     * （手机自己回连在断开后一段时间内不会来，车机拨号不受这个限制）。运行时权限由界面先申请好（见 [WirelessStartFlow]）。
     */
    fun start() = post {
        io.github.dongshull.caro.connection.ManualStopGuard.clearUserStopped(app, "手动发起无线连接")
        userStopped = false
        if (attempt != null) return@post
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
     * 多手机优先级调度专用：主动回连指定的华为/荣耀蓝牙地址。
     * 若未处于活跃态则直接对目标蓝牙发起回连（不改写 userStopped 标志）。
     */
    fun connectSpecificPhone(address: String, displayName: String? = null) = post {
        if (otherProtocolActive()) return@post
        if (attempt != null) {
            if (state.value.phase == WirelessPhase.PROJECTING) return@post
            yieldWaiting("切换多手机目标设备", anyKind = true)
            if (attempt != null) return@post
        }
        cancelAutoRetry()
        cancelPendingSurfaceDial()
        cancelPendingBluetoothDial()
        val adapter = BluetoothStatus.adapter(app)
        val resolvedName = displayName?.takeIf { it.isNotBlank() }
            ?: adapter?.let { phoneName(it, address) }
            ?: "华为手机"
        Log.i(TAG, "多手机优先级调度：主动拨号华为 HiCar（${MacText.mask(address)}）")
        begin(Kind.RECONNECT, reconnect = ReconnectTarget(address, resolvedName))
    }

    /**
     * 多手机优先级调度专用：终止当前尚未进入投屏态的任意尝试（AUTO / RECONNECT / MANUAL），
     * 不污染 `userStopped`，确保降级到下一台设备时 HiCar 能立即彻底释放并落回 IDLE。
     */
    fun abortForMultiDevice(why: String, afterAttempt: Int? = null) = post {
        if (afterAttempt != null && (attempt?.id ?: 0) <= afterAttempt) return@post
        cancelAutoRetry()
        cancelPendingSurfaceDial()
        cancelPendingBluetoothDial("$why，取消待拨")
        val current = attempt
        if (current == null) {
            releaseForeground()
            return@post
        }
        if (state.value.phase == WirelessPhase.PROJECTING) return@post
        if (current.tearingDown) {
            // 正在异步收尾时标为让出，防止收尾完成后 afterAttempt 自动续开扫码/恢复重拨。
            if (current.stopReason == null) current.stopReason = StopReason.YIELD
            return@post
        }
        Log.i(TAG, "$why，终止第 ${current.id} 次未投屏无线尝试（${current.kind}）")
        current.stopReason = StopReason.YIELD
        current.causes.onUserStop()
        apply(WirelessSignal.StopRequested)
        teardown(current)
    }

    /**
     * 让出后台等待/待机资源给其他投屏协议（如 CarPlay），不记作用户主动停止（避免污染 userStopped 导致退出 CarPlay 后 HiCar 无法自动回连）。
     */
    fun yieldToOtherProtocol() = post {
        cancelProjectionRecovery("其他协议开始")
        cancelAutoRetry()
        cancelPendingSurfaceDial()
        cancelPendingBluetoothDial("其他投屏协议启动，让出待拨")
        yieldWaiting("其他投屏协议启动让出", anyKind = false)
        if (attempt == null) {
            setAutoHold(AutoHold.OTHER_PROTOCOL_ACTIVE)
            releaseForeground()
        }
    }

    /** 「停止」：按顺序收尾。[userInitiated]=true 时置位持久化手动停止抑制，直至手动连接或重启 App 才恢复自动重连。 */
    fun stop(userInitiated: Boolean = true) = post {
        pendingAfterWired = null
        cancelPendingSurfaceDial()
        cancelPendingBluetoothDial()
        cancelAutoRetry()
        setRecoveryStatus(WirelessRecoveryStatus.IDLE)
        val current = attempt
        apply(WirelessSignal.StopRequested)
        if (userInitiated) {
            userStopped = true
            io.github.dongshull.caro.connection.ManualStopGuard.markUserStopped(app, "手动停止无线连接")
        }
        if (current == null) {
            releaseForeground()
            return@post
        }
        Log.i(TAG, "用户停止第 ${current.id} 次无线连接（手动抑制=$userInitiated）")
        current.stopReason = StopReason.USER
        current.causes.onUserStop()
        teardown(current)
    }

    /** 界面回到前台（含开机自动打开）：若正在等界面出来拨号就立即接续；否则「自动连接手机」开着就拨最近连成功的那台。 */
    fun onAppForeground() = post {
        if (io.github.dongshull.caro.connection.ManualStopGuard.isSuppressed(app)) {
            cancelPendingSurfaceDial()
            cancelPendingBluetoothDial()
            io.github.dongshull.caro.connection.ManualStopGuard.logSuppressed(TAG, "界面回到前台")
            refreshIdleStatus("用户已手动停止")
            return@post
        }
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
                Log.i(TAG, "界面已到前台，继续主动拨手机（${MacText.mask(pending.target.address)}）")
                begin(Kind.RECONNECT, reconnect = pending.target, resumeWiredAfter = pending.resumeWiredAfter)
                if (attempt == null && pending.resumeWiredAfter) {
                    Log.i(TAG, "这次没拨成，让有线回到等插线")
                    resumeWiredWaiting()
                }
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
        if (io.github.dongshull.caro.connection.ManualStopGuard.isSuppressed(app)) {
            io.github.dongshull.caro.connection.ManualStopGuard.logSuppressed(TAG, "开机静默连接")
            refreshIdleStatus("用户已手动停止")
            return@post
        }
        refreshIdleStatus("开机静默连接")
    }

    /** 有线的状态变了（主线程回调转来）：有线开始时让出扫码等待；有线停下后接着拨等着的手机，或更新空闲说明。 */
    fun onWiredChanged() = post {
        val active = wiredActive()
        if (active == lastWiredActive) return@post
        lastWiredActive = active
        if (active) {
            cancelProjectionRecovery("有线连接开始")
            yieldWaiting("有线连接开始了")
            if (attempt == null) {
                setAutoHold(AutoHold.WIRED_ACTIVE)
                releaseForeground()
            }
        } else {
            val pending = pendingAfterWired
            if (pending != null) {
                pendingAfterWired = null
                if (SystemClock.elapsedRealtime() - pending.createdAtMs <= PENDING_AFTER_WIRED_TTL_MS) {
                    Log.i(TAG, "有线已经停下，接着拨手机（${pending.why}）")
                    beginReconnect(pending.address, pending.why, preemptWired = false, resumeWiredAfter = true)
                    return@post
                }
                bluetoothBroadcast.finish()
                Log.i(TAG, "等待有线让出的无线拨号已过期")
            }
            refreshIdleStatus("有线连接结束了")
        }
    }

    /**
     * 有线马上要开始：手机还没连上的等待先让出。[plugged]（真插上了手机，插线优先）时扫码等待、车机在拨也让出；
     * 否则（点「开始」、开机等插线）只让出自动进入的等回连。
     */
    fun yieldToWired(plugged: Boolean = false) = post {
        if (plugged) cancelProjectionRecovery("插上数据线")
        yieldWaiting(if (plugged) "插上了手机" else "有线要开始", anyKind = plugged)
    }


    /** 真插线：等待协议执行器及平台资源完成收尾，再交给有线控制器。 */
    fun handoffToWired(onReleased: () -> Unit) = post {
        pendingAfterWired = null
        cancelPendingSurfaceDial()
        cancelPendingBluetoothDial()
        cancelAutoRetry()
        val current = attempt
        if (current == null) {
            mainHandler.post { onReleased() }
            return@post
        }
        Log.i(TAG, "USB 手机插入：无线连接 #${current.id} 开始让出")
        current.onWiredHandoffReleased = onReleased
        current.stopReason = StopReason.YIELD
        current.causes.onUserStop()
        apply(WirelessSignal.StopRequested)
        teardown(current)
    }

    fun onProjectionRecoverySettingChanged() = post {
        if (!wirelessPrefs.recoverInterruptedProjection) cancelProjectionRecovery("已关闭断线恢复")
    }

    /** 从设置页回来：设置可能改了（例如刚打开「自动连接手机」），照界面回到前台一样看要不要拨。 */
    fun onSettingsClosed() = post {
        if (attempt == null) dialFromUi("从设置页回来")
    }

    /** 设置里切了「只用数据线连接」：开 → 手机还没连上的无线（等扫码、在拨）立刻停，之后不做无线；关 → 刷新空闲说明。 */
    fun onWiredOnlyChanged() = post {
        pendingAfterWired = null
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
        val hadPendingRetry = autoRetryPending
        cancelAutoRetry()
        if (hadPendingRetry) refreshIdleStatus("用户手动打开 CarO")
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
    ) = post {
        if (!BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly, wirelessPrefs.bluetoothSilentMode)) {
            runCatching { pendingResult?.finish() }
            return@post
        }
        if (connected) {
            bluetoothBroadcast.hold(pendingResult)
            onPhoneBluetoothConnected(address)
        } else {
            runCatching { pendingResult?.finish() }
            onPhoneBluetoothDisconnected(address)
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

    /** 向正在进行的 HiCar 无线会话实时同步车机昼夜模式（module 1 / type 501）。 */
    fun setNightMode(night: Boolean) {
        val current = inputTarget ?: return
        if (current.tearingDown || current.finished) return
        current.runner.submit {
            runCatching { current.bridge.sendDayNightMode(night) }
                        .getOrElse { error ->
                            Log.w(TAG, "[${current.id}] 下发投屏昼夜模式失败", error)
                            emptyList()
                        }
        }
        Log.i(TAG, "[${current.id}] 同步车机昼夜模式到 HiCar 无线会话：${if (night) "夜间" else "日间"}")
    }

    /** 投屏视图换算好的触摸（主线程）。回控就绪前不发；高频同指 MOVE 经 [TouchInputCoalescer] 合并，发送在协议线程上做。 */
    fun sendInput(input: HiSightInput) {
        val current = inputTarget ?: return
        if (!current.inputReady) return
        if (!current.touchCoalescer.offer(input)) return
        current.runner.submit {
            current.touchCoalescer.drainOutputs { item ->
                try {
                    current.bridge.sendInput(item)
                } catch (e: IllegalStateException) {
                    Log.d(TAG, "触摸状态对不上，清掉重来：${e.message}")
                    mutableTouchResets.update { it + 1 }
                    emptyList()
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "触摸不合法，丢弃：${e.message}")
                    emptyList()
                }
            }
        }
    }

    fun addHostListener(listener: HostListener) {
        hostListeners += listener
    }

    fun removeHostListener(listener: HostListener) {
        hostListeners -= listener
    }

    /** 前台服务起不来。自动进入的等待安静放弃，等界面回到前台再试。 */
    fun onServiceStartFailed(message: String) {
        val lostGen = foregroundLease.onServiceLost() ?: return
        post {
            if (!foregroundLease.isCurrent(lostGen)) return@post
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
    }

    /** 前台服务不是自己要退出、却被销毁了：没有保活，停掉连接（自动回连等界面回到前台再试）。 */
    fun onServiceDestroyed() {
        val lostGen = foregroundLease.onServiceLost() ?: return
        post {
            if (!foregroundLease.isCurrent(lostGen)) return@post
            Log.w(TAG, "前台服务被系统结束，停止无线连接")
            cancelAutoRetry()
            val current = attempt ?: return@post
            apply(WirelessSignal.StopRequested)
            current.stopReason = StopReason.SERVICE_GONE
            current.causes.onUserStop()
            teardown(current)
        }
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
        recoveryAttempt: Int = 0,
    ) {
        if (attempt != null) return
        if (recoveryAttempt == 0) setRecoveryStatus(WirelessRecoveryStatus.IDLE)
        userStopped = false
        // 熄火不一定结束进程：之前暂停的车机 WiFi 扫描或自动打开的热点没恢复成的，有待恢复记号时才补一次。
        caroApp?.recoverAdbSwitchesIfNeeded("开始无线连接")
        caroApp?.localAdbManager?.checkAuthBeforeProjection("无线 HiCar")
        if (wirelessPrefs.wiredOnly) return blocked(kind, WirelessNotice.WiredOnly, AutoHold.WIRED_ONLY)
        if (wiredActive()) return blocked(kind, WirelessNotice.WiredActive, AutoHold.WIRED_ACTIVE)
        if (otherProtocolActive()) {
            return blocked(kind, WirelessNotice.StartFailed("其他投屏协议正在运行，请先停止后再启动华为 HiCar"), AutoHold.OTHER_PROTOCOL_ACTIVE)
        }
        // 本地热点安卓 8.0 起才有，更早的车机用不了无线。不要求车机 WiFi 开着：开热点时单射频车机自己的 WiFi 本来就会断。
        if (!WirelessNetworkPlan.hotspotSupported(Build.VERSION.SDK_INT)) {
            return blocked(kind, WirelessNotice.HotspotUnsupported, AutoHold.HOTSPOT_UNSUPPORTED)
        }
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return blocked(kind, WirelessNotice.IdentityMissing, AutoHold.IDENTITY_MISSING)
            is IdentityLoader.Result.Invalid ->
                return blocked(kind, WirelessNotice.IdentityInvalid(loaded.reason), AutoHold.IDENTITY_MISSING)
        }
        // 二维码、握手、认证里的车机身份都由它推出，必须是真实地址：读不到时异步经本机 ADB 补查，仍缺失才让车主填。
        val systemAddress = DeviceInfo.systemBluetoothAddress(app)
        val bluetooth = BluetoothAddressPolicy.chooseForWireless(systemAddress, settings.manualBluetoothAddress)
        val address = bluetooth.address
        if (address == null) {
            caroApp?.localAdbManager?.syncDeviceConfigsAsync("无线连接缺失蓝牙地址")
            return blocked(kind, WirelessNotice.BluetoothAddressMissing, AutoHold.BLUETOOTH_ADDRESS_MISSING)
        }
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
        val wifi = WifiStatus.read(app)
        val missing = WirelessPermissions.missing(Build.VERSION.SDK_INT) { granted(it) }
        if (missing.isNotEmpty()) {
            return blocked(kind, WirelessNotice.PermissionsDenied(missing, permanently = false), AutoHold.PERMISSIONS_MISSING)
        }
        val trustStore = try {
            FileTrustStore.openShared(trustDir)
        } catch (e: TrustStoreCorruptException) {
            return blocked(kind, WirelessNotice.TrustStoreCorrupt(e.message ?: ""), AutoHold.START_FAILED)
        } catch (e: IOException) {
            return blocked(kind, WirelessNotice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName), AutoHold.START_FAILED)
        }
        if (kind != Kind.MANUAL && trustStore.peerCount == 0) {
            return blocked(kind, WirelessNotice.StartFailed("没有配对过的手机"), AutoHold.NO_PAIRED_PHONE)
        }
        val fullScreen = settings.fullScreen
        io.github.dongshull.caro.device.DeviceProfile.ensureDecodeBenchmark(app)
        val rawDisplay: DisplaySettings
        val display = try {
            rawDisplay = DisplayPlan.resolve(
                io.github.dongshull.caro.connection.DisplayArea.screenFor(app, fullScreen),
                io.github.dongshull.caro.connection.ResolutionChoice.Auto,
                settings.fps,
                settings.uiScalePercent,
            )
            DisplayPlan.capByTier(
                rawDisplay,
                io.github.dongshull.caro.platform.device.ActiveDeviceTier.hardwareTier,
                io.github.dongshull.caro.platform.device.ActiveDeviceTier.allow60Fps,
                manualFps = settings.fps.takeIf { it > 0 },
                benchmarkLimits = io.github.dongshull.caro.device.DeviceProfile.current.manualTierOverride == null,
            )
        } catch (e: IllegalArgumentException) {
            return blocked(kind, WirelessNotice.StartFailed("屏幕参数不对：${e.message}"), AutoHold.START_FAILED)
        }
        io.github.dongshull.caro.connection.DisplayArea.activeFullScreen = fullScreen
        Log.i(TAG, "画布 ${display.width}x${display.height}（全屏${if (fullScreen) "开" else "关"}）")
        val audioPrefs = AudioPreferences(app)
        val audio = audioPrefs.toSettings()
        val micGranted = MicPermission.granted(app)
        val mic = audioPrefs.micSettings(micGranted)
        val beacon = if (kind == Kind.RECONNECT) null else beaconPlan(kind, adapter)
        if (kind == Kind.AUTO && beacon == null) {
            return blocked(kind, WirelessNotice.StartFailed("发不了 BLE 广播"), AutoHold.ADVERTISING_UNSUPPORTED)
        }
        val config = try {
            WirelessReceiverConfig(
                identity = identity,
                bluetoothAddress = address,
                display = display,
                trustStore = trustStore,
                supportsUsb = true,
                touchInput = true,
                mediaKeyInput = MediaKeyPreferences(app).anyEnabled,
                timeouts = WirelessNetworkPlan.timeouts(),
                audio = audio,
                mic = mic,
                virtualModem = true,
            )
        } catch (e: IllegalArgumentException) {
            return blocked(kind, WirelessNotice.StartFailed("配置不合法：${e.message}"), AutoHold.START_FAILED)
        }
        if (!requestForeground()) {
            return blocked(kind, WirelessNotice.StartFailed(FOREGROUND_FAILED), AutoHold.FOREGROUND_UNAVAILABLE)
        }

        var carHotspot = wirelessPrefs.carHotspotSettings()
        if (wirelessPrefs.carHotspot && carHotspot == null) {
            // 先试零授权应用侧读取（兼容部分 Android 6–9 车机），同时触发后台本机 ADB 自动同步。
            DeviceInfo.readCarHotspotWithoutAdb(app)?.let { cfg ->
                if (cfg.ssid.isNotBlank()) wirelessPrefs.carHotspotName = cfg.ssid
                if (cfg.passphrase.isNotEmpty()) wirelessPrefs.carHotspotPassword = cfg.passphrase
                wirelessPrefs.carHotspotFiveGhz = cfg.fiveGhz
                carHotspot = wirelessPrefs.carHotspotSettings()
            }
            if (carHotspot == null) {
                caroApp?.localAdbManager?.syncDeviceConfigsAsync("无线连接缺失热点配置")
                return blocked(kind, WirelessNotice.StartFailed(CAR_HOTSPOT_MISSING), AutoHold.START_FAILED)
            }
        }
        cancelAutoRetry()
        if (recoveryAttempt == 0) recoveryHotspotExpiresAt = 0L
        cancelPendingBluetoothDial()
        val directGroup = carHotspot == null && wirelessPrefs.usesWifiDirect
        // 和其他「下次连接生效」的设置一样，开始时读定。
        val carHotspotAutoOpen = carHotspot != null && CarHotspotAutoPreferences(app).enabled
        val current = Attempt(
            ++attemptCounter, kind, config, adapter, identity.host, beacon, bluetoothTrigger, reconnect, resumeWiredAfter, directGroup,
            carHotspot, carHotspotAutoOpen, dial, silentBackground, recoveryAttempt, rawDisplay,
        )
        // 已开始连接（并已申请前台服务），可以安全释放 ACL_CONNECTED 广播保活句柄。
        bluetoothBroadcast.finish()
        attempt = current
        // 点「开始」顺带拨的也记进拨号规则：自动拨号不再叠着拨这台手机。
        (reconnect ?: dial)?.let { triggers.commitDial(it.address, SystemClock.elapsedRealtime()) }
        inputTarget = current
        Log.i(
            TAG,
            "第 ${current.id} 次无线连接（${when (kind) { Kind.AUTO -> "等已配对的手机回连"; Kind.RECONNECT -> "车机主动回连"; Kind.MANUAL -> "用户开始" }}）：" +
                "蓝牙地址来源 ${bluetooth.source}，deviceId ${config.deviceId.take(4)}…，" +
                "画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}（界面大小 ${settings.uiScalePercent}%），系统 ${Build.VERSION.SDK_INT}，$wifi，" +
                "已配对手机 ${trustStore.peerCount} 台，声音 ${audio ?: "关"}，手机加入的网络 ${when { carHotspot != null -> "车机自带热点（$carHotspot${if (carHotspotAutoOpen) "，自动打开" else ""}）"; directGroup -> "WiFi 直连组"; else -> "本地热点" }}，" +
                "广播 ${beacon?.let { "开（重新发布 ${it.republishMillis / 1000} 秒，GATT ${if (it.gatt) "开" else "关"}${if (it.declareRandomAddress) "，声明随机地址" else ""}）" } ?: "不发"}" +
                (dial?.let { "，同时车机拨手机（${MacText.mask(it.address)}）" } ?: ""),
        )
        setAutoHold(null)
        apply(WirelessSignal.AttemptStarted(current.id, addressMismatch, autoReconnect = kind == Kind.AUTO, direct = directGroup))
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
        if (hold == AutoHold.READY && userStopped) hold = AutoHold.PAUSED_BY_USER
        if (hold != state.value.autoHold) Log.i(TAG, "自动连接手机（$why）：$hold")
        setAutoHold(hold)
        if (!autoRetryPending) releaseForeground()
    }

    /**
     * 界面在前台时（回到前台、开机自动打开、从设置页回来）拨最近连成功的那台。能查到手机蓝牙连没连着车机时只在连着时拨，
     * 有线在等插线也请它让出；查不到时照拨（手机不在就连不上，热点要等连上手机的蓝牙才开，不碰车机 WiFi），但不打断有线。
     */
    private fun dialFromUi(why: String) {
        refreshIdleStatus(why)
        if (attempt != null || autoRetryPending || waitingForUi || pendingBluetoothDial != null || !wirelessPrefs.connectOnBluetooth || wirelessPrefs.wiredOnly || otherProtocolActive()) return
        if (io.github.dongshull.caro.connection.ManualStopGuard.isSuppressed(app)) {
            io.github.dongshull.caro.connection.ManualStopGuard.logSuppressed(TAG, why)
            return
        }
        if (userStopped) {
            io.github.dongshull.caro.connection.ManualStopGuard.logSuppressed(TAG, why)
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
        if (io.github.dongshull.caro.connection.ManualStopGuard.isSuppressed(app)) {
            io.github.dongshull.caro.connection.ManualStopGuard.logSuppressed(TAG, "手机蓝牙连上 ${MacText.mask(address)}")
            bluetoothBroadcast.finish()
            return
        }
        if (otherProtocolActive()) {
            Log.i(TAG, "其他投屏协议正在运行，忽略 HiCar 蓝牙自动回连（${MacText.mask(address)}）")
            bluetoothBroadcast.finish()
            return
        }
        if (wirelessPrefs.knownPhones.none { it.trim().equals(key, ignoreCase = true) }) {
            Log.i(TAG, "手机蓝牙连上了车机（${MacText.mask(address)}），不是用无线连成功过的手机，不拨")
            bluetoothBroadcast.finish()
            return
        }
        cancelPendingBluetoothDial()
        Log.i(TAG, "手机蓝牙连上了车机（${MacText.mask(address)}），等待 ${BLUETOOTH_SETTLE_MS} 毫秒确认蓝牙链路稳定后再拨")
        scheduleBluetoothDialCheck(key, delayMillis = BLUETOOTH_SETTLE_MS, a11yWaitStep = 0)
    }

    /**
     * 蓝牙稳定等待与冷启动无障碍绑定等待：
     * 冷启动拉起进程场景下，系统 AMS 异步绑定 CaroWheelKeyService 可能晚于 2.5s 蓝牙稳定等待；
     * 若系统列表显示已启用（ENABLED_NOT_BOUND），最多再宽限 8 秒轮询等待真实 Bound 完成后立即放行，避免误判失效。
     */
    private fun scheduleBluetoothDialCheck(key: String, delayMillis: Long, a11yWaitStep: Int) {
        val task = object : Runnable {
            override fun run() {
                val pending = pendingBluetoothDial ?: return
                if (pending.runnable !== this) return
                pendingBluetoothDial = null
                if (io.github.dongshull.caro.connection.ManualStopGuard.isSuppressed(app)) {
                    io.github.dongshull.caro.connection.ManualStopGuard.logSuppressed(TAG, "蓝牙稳定等待结束 ${MacText.mask(key)}")
                    bluetoothBroadcast.finish()
                    syncHotspotStandby()
                    return
                }
                if (otherProtocolActive()) {
                    Log.i(TAG, "稳定等待结束后其他投屏协议正在运行，取消 HiCar 自动回连（${MacText.mask(key)}）")
                    bluetoothBroadcast.finish()
                    syncHotspotStandby()
                    return
                }
                if (!BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly, wirelessPrefs.bluetoothSilentMode)) {
                    bluetoothBroadcast.finish()
                    return
                }
                val connected = BluetoothStatus.adapter(app)?.let { phoneConnected(it, key) }
                if (connected == false) {
                    Log.i(TAG, "稳定等待结束后检测到手机蓝牙已断开（${MacText.mask(key)}），取消待拨，不占冷却")
                    bluetoothBroadcast.finish()
                    syncHotspotStandby()
                    return
                }
                val silentDecision = BluetoothSilentPolicy.evaluateTrigger(
                    silentEnabled = wirelessPrefs.bluetoothSilentMode,
                    bootStartEnabled = BootStart.isEnabled(app),
                    appInForeground = uiVisible(),
                    wiredOnly = wirelessPrefs.wiredOnly,
                    accessibilityBound = CaroWheelKeyService.isConnected,
                )
                when (silentDecision) {
                    BluetoothSilentPolicy.TriggerDecision.BLOCKED_ACCESSIBILITY_UNBOUND -> {
                        val bindState = CaroWheelKeyService.queryBindState(app)
                        if (bindState == CaroWheelKeyService.BindState.ENABLED_NOT_BOUND && a11yWaitStep < SILENT_A11Y_WAIT_MAX_STEPS) {
                            if (a11yWaitStep == 0) {
                                Log.i(TAG, "蓝牙触发静默运行：系统无障碍列表已启用但尚未完成冷启动绑定，宽限等待最多 ${(SILENT_A11Y_WAIT_MAX_STEPS * SILENT_A11Y_WAIT_POLL_MS) / 1000} 秒")
                            }
                            scheduleBluetoothDialCheck(key, delayMillis = SILENT_A11Y_WAIT_POLL_MS, a11yWaitStep = a11yWaitStep + 1)
                            return
                        }
                        Log.w(
                            TAG,
                            "蓝牙触发静默运行已拦截：方向盘按键无障碍服务未真实绑定（状态=$bindState，已等待 ${a11yWaitStep * SILENT_A11Y_WAIT_POLL_MS}ms），请先打开无障碍开关并重开 CarO 无障碍服务",
                        )
                        notifySilentAccessibilityUnbound(bindState)
                        bluetoothBroadcast.finish()
                        syncHotspotStandby()
                        return
                    }
                    BluetoothSilentPolicy.TriggerDecision.RUN_SILENT -> {
                        when (val decision = triggers.onBluetoothConnected(key, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
                            is ReconnectTriggers.Decision.Dial ->
                                beginReconnect(decision.address, "蓝牙触发静默运行（手机蓝牙已稳定连上）", preemptWired = true, silentBackground = true)
                            is ReconnectTriggers.Decision.Skip -> {
                                Log.i(TAG, "蓝牙触发静默运行跳过：${decision.reason}")
                                bluetoothBroadcast.finish()
                            }
                        }
                        syncHotspotStandby()
                        return
                    }
                    BluetoothSilentPolicy.TriggerDecision.INHIBITED_BY_BOOT_START -> {
                        Log.i(TAG, "开机自启已开启，蓝牙静默运行互斥让出")
                        if (!wirelessPrefs.connectOnBluetooth) {
                            bluetoothBroadcast.finish()
                            syncHotspotStandby()
                            return
                        }
                    }
                    BluetoothSilentPolicy.TriggerDecision.INHIBITED_BY_FOREGROUND -> {
                        Log.i(TAG, "应用已在前台，蓝牙静默运行自动让出给前台自动连接流程")
                        if (!wirelessPrefs.connectOnBluetooth) {
                            bluetoothBroadcast.finish()
                            syncHotspotStandby()
                            return
                        }
                    }
                    BluetoothSilentPolicy.TriggerDecision.DISABLED -> {
                        if (!wirelessPrefs.connectOnBluetooth) {
                            bluetoothBroadcast.finish()
                            syncHotspotStandby()
                            return
                        }
                    }
                }
                when (val decision = triggers.onBluetoothConnected(key, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
                    is ReconnectTriggers.Decision.Dial -> beginReconnect(decision.address, "手机蓝牙已稳定连上", preemptWired = true)
                    is ReconnectTriggers.Decision.Skip -> {
                        Log.i(TAG, "手机蓝牙已稳定连上，不拨：${decision.reason}")
                        bluetoothBroadcast.finish()
                    }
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
            val hadPendingRetry = autoRetryPending
            cancelAutoRetry()
            if (hadPendingRetry) refreshIdleStatus("静默重拨目标手机蓝牙已断开")
        }
        if (pendingBluetoothDial?.address.equals(key, ignoreCase = true)) {
            cancelPendingBluetoothDial("手机蓝牙在稳定等待期内断开（${MacText.mask(key)}），取消待拨，不占冷却")
        }
        val surface = pendingSurfaceDial
        if (surface != null && surface.target.address.equals(key, ignoreCase = true)) {
            Log.i(TAG, "等界面前台期间手机蓝牙已断开（${MacText.mask(key)}），取消待拨")
            cancelPendingSurfaceDial()
            if (surface.resumeWiredAfter && attempt == null && !wirelessPrefs.wiredOnly && !wiredActive()) {
                resumeWiredWaiting()
            }
        }
        triggers.onBluetoothDisconnected(key)
        // 0.3.54 改进 1：蓝牙断开不再解除手动停止抑制（仅手动连接或重启 App 解除）。
        if (!io.github.dongshull.caro.connection.ManualStopGuard.isSuppressed(app) &&
            userStopped && wirelessPrefs.knownPhones.any { it.trim().equals(key, ignoreCase = true) }
        ) {
            userStopped = false
            refreshIdleStatus("手机蓝牙断开了")
        }
    }

    /**
     * 车机主动回连（任意线程）：马上拨蓝牙地址为 [address] 的手机，不看「自动连接手机」开关和记录。给调试入口用；
     * 真的拨出去了同样计入冷却和这次蓝牙连接（[ReconnectTriggers.commitDial]，在 [begin] 里记）。
     */
    fun reconnectPhone(address: String, why: String) = post {
        io.github.dongshull.caro.connection.ManualStopGuard.clearUserStopped(app, "手动回连手机（$why）")
        userStopped = false
        beginReconnect(address, why, preemptWired = true)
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
    ) {
        fun giveUp() {
            bluetoothBroadcast.finish()
            if (resumeWiredAfter) {
                Log.i(TAG, "这次没拨成，让有线回到等插线")
                resumeWiredWaiting()
            }
        }
        if (attempt != null || waitingForUi) {
            Log.i(TAG, "已经有连接在进行或在等界面，不拨手机（$why）")
            bluetoothBroadcast.finish()
            return
        }
        if (otherProtocolActive()) {
            Log.i(TAG, "其他投屏协议正在运行，不拨手机（$why）")
            setAutoHold(AutoHold.OTHER_PROTOCOL_ACTIVE)
            bluetoothBroadcast.finish()
            return
        }
        val hold = ReconnectPolicy.hold(reconnectConditions(forDial = true)).takeUnless { it == AutoHold.READY }
        if (hold != null) {
            Log.i(TAG, "不拨手机（$why）：$hold")
            setAutoHold(hold)
            return giveUp()
        }
        if (wiredActive()) {
            if (preemptWired && wiredWaitingForPhone()) {
                Log.i(TAG, "有线在等插线：请它先停下，改为车机主动拨手机（$why）")
                pendingAfterWired = PendingReconnect(address, why, SystemClock.elapsedRealtime())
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
            Log.i(TAG, "蓝牙触发静默运行：后台直接拨手机（${MacText.mask(address)}），投屏就绪后再自动弹出画面（$why）")
            begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter, silentBackground = true)
            if (attempt == null) giveUp()
            return
        }
        if (!surfaceUi(why)) {
            Log.i(TAG, "车机主动拨手机（${MacText.mask(address)}）：$why")
            begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter)
            if (attempt == null) giveUp()
            return
        }
        Log.i(TAG, "车机主动拨手机（${MacText.mask(address)}）：$why；等界面带到前台（最多 $SURFACE_WAIT_MS 毫秒）后再拨")
        val timeout = object : Runnable {
            override fun run() {
                val pending = pendingSurfaceDial ?: return
                if (pending.timeout !== this) return
                pendingSurfaceDial = null
                when {
                    attempt != null -> {
                        Log.i(TAG, "等界面时已经有连接在进行，不拨了")
                        bluetoothBroadcast.finish()
                    }
                    !uiVisible() -> {
                        Log.i(TAG, "界面没能打开（多半缺悬浮窗权限或被系统拦了），这次不拨：开不了热点")
                        setAutoHold(AutoHold.UI_NOT_SHOWN)
                        giveUp()
                    }
                    else -> {
                        begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter)
                        if (attempt == null) giveUp()
                    }
                }
                syncHotspotStandby()
            }
        }
        pendingSurfaceDial = PendingSurfaceDial(target, resumeWiredAfter, timeout)
        handler.postDelayed(timeout, SURFACE_WAIT_MS)
    }

    private fun cancelPendingSurfaceDial() {
        val pending = pendingSurfaceDial ?: return
        pendingSurfaceDial = null
        handler.removeCallbacks(pending.timeout)
        bluetoothBroadcast.finish()
    }

    private fun cancelPendingBluetoothDial(logReason: String? = null) {
        val pending = pendingBluetoothDial ?: return
        pendingBluetoothDial = null
        handler.removeCallbacks(pending.runnable)
        bluetoothBroadcast.finish()
        if (logReason != null) Log.i(TAG, logReason)
    }

    private fun uiVisible(): Boolean = (app as? CaroApp)?.uiVisibility?.visible != false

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
            app.startActivity(BootStart.surfaceIntent(app))
        } catch (e: RuntimeException) {
            Log.w(TAG, "带不到前台：${e.javaClass.simpleName}：${e.message}")
        }
        return true
    }

    private fun overlayGranted(): Boolean = !BootStartPolicy.overlayRequired(Build.VERSION.SDK_INT) || BootStart.canDrawOverlays(app)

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
                Log.i(TAG, "手机蓝牙连着车机：$it（${MacText.mask(address)}）")
            }
        } catch (e: ReflectiveOperationException) {
            Log.i(TAG, "查不到手机蓝牙连没连着（${e.javaClass.simpleName}）")
            null
        } catch (e: RuntimeException) {
            Log.i(TAG, "查不到手机蓝牙连没连着（${e.javaClass.simpleName}）")
            null
        }
    }

    /** 清单里「手机蓝牙连上」的入口：「自动连接手机」「蓝牙触发静默运行」或「多手机优先级」任一开启时启用。 */
    private fun syncBluetoothReceiver() {
        val multiDeviceOn = io.github.dongshull.caro.multidevice.MultiDevicePreferences(app).enabled
        BluetoothConnectionReceiver.sync(
            app,
            multiDeviceOn || BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly, wirelessPrefs.bluetoothSilentMode),
        )
    }

    /** 蓝牙触发静默运行因无障碍服务未真实绑定被拦截时，发出可点击直达无障碍开关的系统提醒（绝不静默失败）。 */
    @SuppressLint("MissingPermission")
    private fun notifySilentAccessibilityUnbound(bindState: CaroWheelKeyService.BindState) {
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
            val targetIntent = CaroWheelKeyService.accessibilitySettingsIntents(app).firstOrNull { candidate ->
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
            }?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: BootStart.appDetailsIntent(app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(
                app,
                SILENT_A11Y_NOTIFICATION_ID,
                targetIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val textRes = if (bindState == CaroWheelKeyService.BindState.ENABLED_NOT_BOUND) {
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
        if (autoRetryPending) recoveryHotspotExpiresAt = 0L
        if (autoRetryPending) setRecoveryStatus(WirelessRecoveryStatus.IDLE)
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
    private class PendingReconnect(val address: String, val why: String, val createdAtMs: Long)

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
        config: WirelessReceiverConfig,
        adapter: BluetoothAdapter,
        host: HostIdentity,
        beaconOptions: ReconnectBeacon.Options?,
        /** 这次等待是这台手机的经典蓝牙连上才开始的（地址），其他为 null。 */
        val bluetoothTrigger: String?,
        /** 车机主动回连的目标（[Kind.RECONNECT]），其他为 null。 */
        reconnect: ReconnectTarget?,
        /** 有线是为这次让出来的：结束后让有线回到等插线。 */
        val resumeWiredAfter: Boolean = false,
        /** 这次不开本地热点，改建 WiFi 直连组（设置里「无线方式」选了直连）。 */
        val directGroup: Boolean = false,
        /** 这次不开本地热点，用车主已经打开的车机自带热点（设置里「无线方式」选了车机自带热点）。 */
        val carHotspot: CarHotspotSettings? = null,
        /** 车机自带热点没开着时经车机本机 ADB 自动打开、结束时关掉（设置里「自动打开车机热点」）。 */
        val carHotspotAutoOpen: Boolean = false,
        /** 扫码等待时同时由车机去拨的手机（[Kind.MANUAL] 点「开始」时），其他为 null。 */
        val dial: ReconnectTarget? = null,
        /** 是否由「蓝牙触发静默运行」发起的后台静默连接（失败时允许单次冷却后自动重拨）。 */
        val silentBackground: Boolean = false,
        val recoveryAttempt: Int = 0,
        rawDisplay: DisplaySettings,
    ) {
        /** 投屏开始过。 */
        var projected = false

        @Volatile
        var wifiLocalAddress: String? = null
        val bandFallbackNotified = java.util.concurrent.atomic.AtomicBoolean()

        /** 这次连的手机的蓝牙地址：主动回连时是拨的那台，扫码时手机经蓝牙连上来才知道；投屏开始后记进「连成功过的手机」。 */
        var phoneAddress: String? = reconnect?.address

        val sink = ForwardingSink()
        val startedAt = SystemClock.elapsedRealtime()

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到协议线程上经桥接发给手机；语音唤醒走 HiCar 专用指令。 */
        val keys = MediaKeys.Target(
            label = "无线 #$id",
            send = { key ->
                if (!tearingDown) runner.submit { MediaKeys.sendNow("无线 #$id", key, bridge::sendInput) }
            },
            wakeVoice = {
                if (!tearingDown) runner.submit { MediaKeys.sendVoiceWakeupNow("无线 #$id") { bridge.sendVoiceWakeup(true) } }
            },
        )
        val targetFps = config.display.fps
        val mediaKeysDeclared = config.mediaKeyInput

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。日志里的连接编号加上偏移，和有线的区分开。
         * 车机这边的焦点变化投到协议线程上经桥接发给手机。
         */
        val audio: AudioOutput = AudioOutput(
            app, AUDIO_ID_BASE + id,
            wireless = true,
            mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) },
            callActiveChanged = { active -> CarBluetoothMusicDrop.callStateChanged(this, active) },
            modemAudioReady = { CarBluetoothMusicDrop.callAudioReady(this) },
        ) { change -> runner.submit { bridge.sendAudioFocus(change) } }
        /** 车机麦克风入口：无线投屏时与有线一样采集并经协议线程回传给手机，支持免提通话与语音助手。 */
        val mic: MicInput = MicInput(app, AUDIO_ID_BASE + id) { audio.callActive }
        val session: WirelessReceiverSession = WirelessReceiverSession(config, sink, audio, mic)
        private val results = RunnerResults()
        val executor = WirelessPlatformExecutor(
            openRfcomm = { name, uuid, events -> RfcommServer(adapter, name, uuid, events, "CarO-Rfcomm-$id") },
            dialRfcomm = { address, uuid, channel, secure, events ->
                val byChannel = channel.takeUnless { DebugOverrides.forceRfcommSdp }
                if (channel != null && byChannel == null) Log.i(TAG, "[$id] 调试开关：认证子通道改按 SDP 查")
                RfcommClient(
                    adapter, address, uuid, events, "CarO-Wireless-$id-dial", byChannel, secure,
                    requireDirectChannel = uuid == NearbySession.BLUETOOTH_SERVICE_UUID,
                )
            },
            // 会话在手机认证通过后才要热点；无线开着时热点已经先开好留着，这里直接接手。之前排的「恢复车机 WiFi」作废。
            startHotspot = { events ->
                val car = carHotspot
                if (car != null) {
                    // 车机自带热点是车主开的：不开本地热点，也不排「恢复车机 WiFi」。
                    CarHotspot(app, car, events, if (carHotspotAutoOpen) hotspotSwitch(id) else null) {
                        Log.i(TAG, "[$id] 车机热点：$it")
                    }
                } else {
                    // 收尾已经开始（停止之前排着的认证通过才走到这里）：别把收尾马上要排的复查取消掉。
                    if (!tearingDown) wifiRestore.onHotspotRequested()
                    val owner = LocalHotspotOwner.get(app)
                    owner.preferredBand = RootOptions.projectionWifiBand(app)
                    owner.create(events) { Log.i(TAG, "[$id] 热点：$it") }
                }
            },
            // 直连：不开热点、不动车机自己的 WiFi，所以也不排「恢复车机 WiFi」。
            startDirect = if (directGroup) {
                { events ->
                    val bandPref = RootOptions.projectionWifiBand(app)
                    WifiDirectGroupOwner(app, events, { Log.i(TAG, "[$id] 直连：$it") }, bandPref)
                }
            } else {
                null
            },
            results = results,
            onEvent = { event -> onWirelessEvent(this, event) },
            log = { Log.i(TAG, "[$id] $it") },
        )
        val bridge: WirelessRunnerBridge = WirelessRunnerBridge(
            session,
            reconnect?.let { target ->
                val direct = RfcommClient.supportsDirectChannel && !DebugOverrides.forceRfcommSdp
                val remembered = if (direct) reconnectChannels.getInt(target.address.uppercase(), 0) else null
                val start: (Long) -> List<WirelessOutput> = { now ->
                    session.startReconnect(target.address, target.name, now, remembered, scanChannels = direct)
                }
                start
            }
                ?: dial?.let { target ->
                    val direct = RfcommClient.supportsDirectChannel && !DebugOverrides.forceRfcommSdp
                    val remembered = if (direct) reconnectChannels.getInt(target.address.uppercase(), 0) else null
                    { now: Long -> session.startWithDial(target.address, target.name, now, remembered) }
                }
                ?: session::start,
        ) { output -> executor.execute(output) }
        val runner: SocketRunner = SocketRunner(
            bridge,
            { event -> onProtocolEvent(this, event) },
            SocketRunner.Options(
                threadName = "CarO-Wireless-$id",
                log = { Log.i(TAG, "[$id] 执行器：$it") },
                onThreadStart = { ThreadBoost.boostNetworkThread(it) },
                onTerminated = { post { onRunnerTerminated(this) } },
            ),
        )
        val videoOptions: VideoDecoder.Options = io.github.dongshull.caro.settings.VideoPreferences(app).decoderOptions(wirelessPlayoutBuffer = true)
        val bitrateController = CongestionBitrateController(
            config.display.bitrate ?: CongestionBitrateController.DEFAULT_FULL_BITRATE_BPS,
        )
        val videoBenchmarkPlan = VideoBenchmarkSessionPlan(rawDisplay, config.display)
        val performanceCalibrator = io.github.dongshull.caro.platform.device.VideoPerformanceCalibrator()
        val videoActivity = io.github.dongshull.caro.platform.media.VideoActivityDetector()
        val causes = WirelessEndTracker()
        var touchNegotiated = false
        var keyNegotiated = false
        @Volatile
        var tearingDown = false
        @Volatile
        var finished = false
        var onWiredHandoffReleased: (() -> Unit)? = null
        var teardownWatchdog: Runnable? = null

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
            mic.attach { bytes, done, isCurrent ->
                runner.submit { now ->
                    done()
                    if (isCurrent()) bridge.sendMicAudio(bytes, 0, bytes.size, now) else emptyList()
                }
            }
        }
    }

    /** 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。 */
    private class ForwardingSink : AccessUnitSink {
        @Volatile
        var target: AccessUnitSink? = null

        override fun onAccessUnit(unit: AccessUnit) {
            target?.onAccessUnit(unit)
        }
    }

    /** 会话事件（TCP 段与认证），在协议线程上。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        if (event is SessionEvent.Diagnostic) Log.d(TAG, "[${current.id}] $event") else Log.i(TAG, "[${current.id}] $event")
        // 在协议线程上同步建好解码器：之后的帧也在这个线程上送，保证第一帧到时解码器已经接上。
        if (event is SessionEvent.VideoNegotiated) prepareDecoder(current, event.video)
        post { onSessionEvent(current, event) }
    }

    private val reconnectChannels by lazy {
        app.getSharedPreferences("hicar_rfcomm_channels", android.content.Context.MODE_PRIVATE)
    }

    /** 无线事件，在协议线程上（经执行器转来）。 */
    private fun onWirelessEvent(current: Attempt, event: WirelessEvent) {
        Log.i(TAG, "[${current.id}] $event")
        // 结束原因按发生的先后记，不等调度线程排到。
        if (event is WirelessEvent.Ended) current.causes.onSessionEnded(event.reason)
        post {
            if (current !== attempt || current.finished) return@post
            when (event) {
                // 蓝牙控制监听开好了，手机连上来有地方接：这时才挂 GATT、发广播。
                is WirelessEvent.PairingReady -> current.beacon?.onListenerReady()
                is WirelessEvent.PhoneBluetoothConnected -> {
                    current.phoneSeen = true
                    current.phoneAddress = event.address
                    current.beacon?.stop("手机经蓝牙连上了")
                }
                is WirelessEvent.WifiNetworkReady -> current.wifiLocalAddress = event.localIp
                is WirelessEvent.ReconnectChannelLearned ->
                    reconnectChannels.edit().putInt(event.address, event.channel).apply()
                is WirelessEvent.ReconnectChannelStale -> {
                    // 蓝牙关闭/不在范围也会连不上；此时不能把记住的通道当成失效删掉。
                    val bluetoothOn = BluetoothStatus.adapter(app)?.isEnabled == true
                    if (bluetoothOn && reconnectChannels.getInt(event.address, 0) == event.channel) {
                        reconnectChannels.edit().remove(event.address).apply()
                    }
                }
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
        apply(WirelessSignal.Session(event))
        when (event) {
            // 投屏开始了才算连成功：记下这台手机，之后「自动连接手机」就会拨它。
            is SessionEvent.VideoStarted -> {
                current.projected = true
                // 直连投屏期间车机 WiFi 没连网络、系统会定时扫描；用车机自带热点时，有的车机自己的 WiFi 还开着、没连网络，
                // 也会一边开热点一边搜（多数车机开热点时 WiFi 是关的，就不用管）。设置打开时暂停（见 [ScanPause]）。
                val searchingBesideHotspot = current.carHotspot != null && WifiStatus.clientSearching(app)
                if (current.carHotspot != null) {
                    Log.i(TAG, "[${current.id}] 投屏开始：车机自己的 WiFi${if (searchingBesideHotspot) "开着、没连网络（会一直搜）" else "没在搜"}")
                }
                if (current.directGroup || searchingBesideHotspot) scanPause?.sessionStarted(current.id)
                val audioPrefs = AudioPreferences(app)
                val dropCall = audioPrefs.dropCarBluetoothCall && audioPrefs.micEnabled && MicPermission.granted(app)
                CarBluetoothMusicDrop.start(
                    context = app,
                    owner = current,
                    enabled = audioPrefs.dropCarBluetoothMusic,
                    audioMutedToCar = !audioPrefs.enabled,
                    address = current.phoneAddress,
                    stillActive = { attempt === current && !current.finished && !current.tearingDown },
                    dropCallLink = dropCall,
                    callActive = current.audio.callActive,
                    canDropCallLink = { current.audio.modemCallAudioReady },
                )
                current.phoneAddress?.let { address ->
                    if (wirelessPrefs.rememberPhone(address)) Log.i(TAG, "记下连成功的手机（${MacText.mask(address)}），之后会自动连它")
                }
            }
            is SessionEvent.VideoNegotiated -> {
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                MediaKeys.negotiated(current.keys, current.mediaKeysDeclared, event.video.keyInput)
            }
            // PLAY 只在回控连上后才发：手机接受了 PLAY，回控就绪。
            SessionEvent.PlayAccepted -> {
                current.inputReady = current.touchNegotiated && !current.tearingDown
                if (current.keyNegotiated && !current.tearingDown) MediaKeys.ready(app, current.keys)
            }
            is SessionEvent.DeviceSessionReady -> {
                CarHome.onDeviceSessionReady()
                caroApp?.bydAppYield?.onProjectionAuthenticated("无线 HiCar #${current.id}")
                caroApp?.localAdbManager?.onProjectionAuthenticated("无线 HiCar #${current.id}")
                val dark = io.github.dongshull.caro.ui.Palette.dark
                current.runner.submit {
                    runCatching { current.bridge.sendDayNightMode(dark) }
                        .getOrElse { error ->
                            Log.w(TAG, "[${current.id}] 下发投屏昼夜模式失败", error)
                            emptyList()
                        }
                }
                Log.i(TAG, "[${current.id}] HiCar 无线加密通道就绪，已同步昼夜模式：${if (dark) "夜间" else "日间"}")
            }
            is SessionEvent.MediaMetadataUpdated -> {
                if (AppSettings(app).bydClusterSong) {
                    caroApp?.bydClusterSong?.onMetadata(event.title, event.artist, event.playing)
                }
            }
            SessionEvent.ProjectionPaused -> {
                CarHome.onProjectionPaused("无线 #${current.id}")
                current.videoActivity.onPaused()?.let { active -> current.audio.onVideoActive(active) }
            }
            else -> Unit
        }
    }

    private fun prepareDecoder(current: Attempt, video: VideoParameters) {
        try {
            synchronized(current.decoderLock) {
                if (current.tearingDown) return
                val decoder = current.videoDecoder ?: VideoDecoder(
                    DecoderListener(current.id),
                    current.videoOptions,
                ).also {
                    current.videoDecoder = it
                    current.sink.target = it
                    mutableDecoder.value = it
                }
                decoder.prepare(video.width, video.height, video.fps)
            }
            if (!current.tearingDown) current.audio.onVideoActive(true)
        } catch (e: RuntimeException) {
            Log.e(TAG, "[${current.id}] 准备视频解码器失败", e)
            post {
                if (attempt === current && !current.tearingDown && !current.finished) {
                    apply(WirelessSignal.DecoderProblem("准备视频解码器失败：${e.message ?: e.javaClass.simpleName}"))
                }
            }
        }
    }

    private inner class DecoderListener(private val attemptId: Int) : VideoDecoder.Listener {
        override fun onVideoSizeChanged(width: Int, height: Int) {
            post { if (attempt?.id == attemptId) apply(WirelessSignal.VideoSize(width, height)) }
        }

        override fun onStats(stats: VideoStats) {
            if (stats.totalInput == 0L) return
            val current = inputTarget ?: return
            if (current.id != attemptId || current.tearingDown || current.finished) return
            val panoActive = panoramaMonitor.isPanoramaActive()
            current.videoActivity.onStats(stats.inputFps)?.let { active ->
                current.audio.onVideoActive(active)
            }
            val profile = io.github.dongshull.caro.device.DeviceProfile.current
            val automatic = AppSettings(app).fps == 0 && profile.manualTierOverride == null
            val decision = current.bitrateController.onStats(
                inputFps = stats.inputFps,
                waitingForInput = stats.waitingForInput,
                maxArrivalJitterMs = stats.maxInterFrameJitterMs,
                panoramaActive = panoActive,
                nowMillis = SystemClock.elapsedRealtime(),
                droppedInWindow = stats.dropped,
                decodedFps = stats.decodedFps,
                suspended = current.videoDecoder?.isDecodingSuspended != false,
                waitingForKeyFrame = stats.waitingForKeyFrame,
                wirelessSignalWeak = automatic && ProjectionWifiQuality.isWeak(current.wifiLocalAddress),
            )
            io.github.dongshull.caro.device.DeviceProfile.updateProjectionTelemetry(
                fps = stats.decodedFps.toInt().takeIf { it > 0 } ?: stats.inputFps.toInt(),
                bitrateBps = current.bitrateController.currentBitrateBps,
                linkSummary = when {
                    current.directGroup -> "Wi-Fi 直连"
                    current.carHotspot != null -> "车机热点"
                    else -> "本地热点"
                },
            )
            io.github.dongshull.caro.widget.CaroWidgetUpdater.updateTelemetryThrottled(app)
            val verdict = current.performanceCalibrator.onStats(
                stats = stats,
                targetFps = current.videoBenchmarkPlan.targetFormat?.fps ?: current.targetFps,
                panoramaActive = panoActive,
                automatic = automatic && current.videoDecoder?.isDecodingSuspended == false,
                nowMs = SystemClock.elapsedRealtime(),
                previous = profile.sample.runtimeCalibration,
            )
            if (verdict != null) {
                io.github.dongshull.caro.device.DeviceProfile.recordRuntimeCalibration(app, verdict.calibration, verdict.reason)
            }
            val benchmarkChanged = stats.inputFps > 0f && !stats.waitingForKeyFrame && !panoActive &&
                current.videoDecoder?.isDecodingSuspended == false && automatic &&
                current.videoBenchmarkPlan.applyBenchmark(
                    io.github.dongshull.caro.device.DeviceProfile.current,
                    current.bitrateController,
                )
            if (decision.targetBitrateBps == null && verdict == null && !benchmarkChanged) return
            val targetBitrate = current.bitrateController.currentBitrateBps
            val calibration = verdict?.calibration ?: profile.sample.runtimeCalibration
            val fpsCap = when {
                !automatic -> null
                calibration == io.github.dongshull.caro.platform.device.DeviceProfilePolicy.RuntimeCalibration.DEMOTED_30FPS -> 30
                else -> current.bitrateController.fpsCap
            }
            val reduceResolution = automatic && current.bitrateController.reduceResolution
            val formatTarget = current.videoBenchmarkPlan.targetFormat
            if (formatTarget != null) {
                val fps = minOf(formatTarget.fps, fpsCap ?: formatTarget.fps)
                current.videoDecoder?.updateFrameRateHint(fps)
            }
            if (benchmarkChanged) Log.i(TAG, "[$attemptId] 解码基准更新当前投屏请求：$formatTarget，${targetBitrate / 1000} kbps")
            if (decision.reason.isNotEmpty()) Log.i(TAG, "[$attemptId] ${decision.reason}")
            if (targetBitrate <= current.bitrateController.floorBitrateBps &&
                stats.maxArrivalJitterMs >= 350f &&
                RootOptions.projectionWifiBand(app) == io.github.dongshull.caro.projection.api.ProjectionWifiBand.AUTO &&
                (current.directGroup || io.github.dongshull.caro.platform.wifi.WifiFiveGhzProbe.cached(app) == true)
            ) {
                io.github.dongshull.caro.platform.wifi.WifiFiveGhzProbe.noteFiveGhzFailedOrDegraded(
                    "HiCar 无线视频持续抖动（${stats.maxArrivalJitterMs}ms）且已触达最低码率，下轮自动回退 2.4 GHz",
                )
                if (current.bandFallbackNotified.compareAndSet(false, true)) {
                    handler.post {
                        android.widget.Toast.makeText(
                            app,
                            "当前无线连接不稳，下次连接将自动尝试 2.4 GHz",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
            current.runner.submit {
                runCatching { current.bridge.requestVideoBitrate(targetBitrate, fpsCap, reduceResolution, formatTarget) }
                    .getOrElse { error ->
                        Log.w(TAG, "[${current.id}] 发送码率调整请求失败", error)
                        emptyList()
                    }
            }
        }

        override fun onKeyFrameNeeded(reason: VideoDecoder.ResyncReason) {
            val current = inputTarget ?: return
            if (current.id != attemptId || current.tearingDown || current.finished) return
            Log.i(TAG, "[$attemptId] 解码器请求关键帧同步（$reason），向手机发送 HiSight 恢复提示")
            current.runner.submit { now ->
                runCatching { current.bridge.requestVideoRecovery(now) }
                    .getOrElse { error ->
                        Log.w(TAG, "[${current.id}] 发送关键帧恢复请求失败", error)
                        emptyList()
                    }
            }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt?.id == attemptId) apply(WirelessSignal.DecoderProblem(detail)) }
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

    /** 按顺序收尾，见类注释。可重复调用；调度线程上绝不阻塞等待协议线程退出，超时由看门狗强制兜底。 */
    private fun teardown(current: Attempt) {
        val decoder = synchronized(current.decoderLock) {
            if (current.tearingDown) return
            current.tearingDown = true
            current.sink.target = null
            mutableDecoder.value = null
            current.videoDecoder.also { current.videoDecoder = null }
        }
        current.inputReady = false
        MediaKeys.gone(current.keys)
        // 0. 同步只做非阻塞收尾（停广播、摘解码器并异步释放），避免阻塞 CarO-Wireless 调度线程饿死广播与多设备切换。
        current.beacon?.stop("连接收尾")
        decoder?.let { d ->
            Thread({ runCatching { d.close() } }, "CarO-WDecoderClose-${current.id}").apply {
                isDaemon = true
                start()
            }
        }
        // 1. 非阻塞通知协议线程按协议收尾（TEARDOWN、关蓝牙、拆 WiFi 网络）；结束回调 onRunnerTerminated 再完成资源释放。
        current.runner.stop()
        if (!current.runner.isTerminated && current.teardownWatchdog == null) {
            val watchdog = Runnable {
                if (current.finished) return@Runnable
                Log.w(TAG, "第 ${current.id} 次无线连接收尾超过 ${TEARDOWN_WATCHDOG_MS / 1000} 秒未结束，强制清理平台资源并收尾")
                current.causes.onFailure("连接收尾超时")
                Thread({ runCatching { current.runner.close() } }, "CarO-WRunnerForceClose-${current.id}").apply {
                    isDaemon = true
                    start()
                }
                maybeFinish(current, force = true)
                syncHotspotStandby()
            }
            current.teardownWatchdog = watchdog
            handler.postDelayed(watchdog, TEARDOWN_WATCHDOG_MS)
        }
        maybeFinish(current)
    }

    private fun maybeFinish(current: Attempt, force: Boolean = false) {
        if (current.finished || !current.tearingDown) return
        if (!force && !current.runner.isTerminated) return
        current.finished = true
        current.teardownWatchdog?.let(handler::removeCallbacks)
        current.teardownWatchdog = null
        // 2. 执行器已终止（或看门狗强退）后关闭音频、麦克风、兜底解码器与平台资源。
        val lateDecoder = synchronized(current.decoderLock) {
            current.sink.target = null
            mutableDecoder.value = null
            current.videoDecoder.also { current.videoDecoder = null }
        }
        lateDecoder?.let { d ->
            Thread({ runCatching { d.close() } }, "CarO-WDecoderCloseLate-${current.id}").apply {
                isDaemon = true
                start()
            }
        }
        runCatching { current.audio.close() }.onFailure { Log.w(TAG, "[${current.id}] 关闭音频失败：${it.message}") }
        runCatching { current.mic.close() }.onFailure { Log.w(TAG, "[${current.id}] 关闭麦克风失败：${it.message}") }
        runCatching { current.executor.closeAll() }.onFailure { Log.w(TAG, "[${current.id}] 兜底关闭平台资源失败：${it.message}") }
        CarBluetoothMusicDrop.stop(app, owner = current)
        caroApp?.bydClusterSongIfCreated?.clear()
        caroApp?.scanPauseIfCreated?.sessionEnded(current.id)
        // 兜底：广播、GATT、定时一样不留。
        current.beacon?.stop("兜底")
        if (current.beacon?.isClean == false) Log.e(TAG, "[${current.id}] 广播资源没有收干净")
        if (attempt === current) {
            attempt = null
            inputTarget = null
        }
        val cause = current.causes.result()
        Log.i(TAG, "第 ${current.id} 次无线连接已收尾：$cause")
        val recoveryDelay = if (current.stopReason == null && wirelessPrefs.recoverInterruptedProjection &&
            current.phoneAddress != null
        ) {
            ProjectionRecovery.delayAfter(current.projected, current.recoveryAttempt, (cause as? WirelessEndCause.Session)?.reason)
        } else {
            null
        }
        val recoveryStatus = when {
            recoveryDelay != null -> WirelessRecoveryStatus.RECOVERING
            current.recoveryAttempt > 0 && current.stopReason == null && !current.projected -> WirelessRecoveryStatus.FAILED
            else -> WirelessRecoveryStatus.IDLE
        }
        apply(WirelessSignal.AttemptFinished(cause), recoveryStatus)
        caroApp?.let { appInst ->
            if (appInst.bydAppYieldIfCreated != null || io.github.dongshull.caro.byd.BydAppYieldController.hasPendingRestore(app)) {
                appInst.bydAppYield.onProjectionEnded("无线 HiCar #${current.id}") { appInst.hasAnyProjectionActive() }
            }
        }
        afterAttempt(current, recoveryDelay)
        current.onWiredHandoffReleased?.also { released ->
            current.onWiredHandoffReleased = null
            mainHandler.post { released() }
        }
    }

    /** 一次连接收尾之后：回到空闲（更新空闲说明、退出前台）。 */
    private fun afterAttempt(current: Attempt, recoveryDelay: Long?) {
        // 热点跟着连接走：连接结束就关、复查车机 WiFi（见 [syncHotspotStandby]）。不再自动回到等待。
        lastEndByUser = current.stopReason == StopReason.USER
        current.phoneAddress?.let {
            triggers.onSessionEnded(it, current.projected, stoppedByUser = lastEndByUser, nowMillis = SystemClock.elapsedRealtime())
        }
        if (current.onWiredHandoffReleased == null && current.resumeWiredAfter && !wirelessPrefs.wiredOnly && !wiredActive() && !otherProtocolActive()) {
            Log.i(TAG, "无线连接结束，让有线回到等插线（之前为无线让出来的）")
            resumeWiredWaiting()
        }
        if (current.stopReason == StopReason.SERVICE_GONE) {
            setAutoHold(AutoHold.FOREGROUND_UNAVAILABLE)
            releaseForeground()
            return
        }
        if (recoveryDelay != null) {
            if (scheduleProjectionRecovery(current, recoveryDelay)) return
            setRecoveryStatus(WirelessRecoveryStatus.FAILED)
        }
        if (current.recoveryAttempt > 0) {
            recoveryHotspotExpiresAt = 0L
            if (current.stopReason == null && !current.projected) {
                block(WirelessNotice.StartFailed("恢复投屏未成功，可在首页重新连接"))
            }
            refreshIdleStatus("投屏恢复结束")
            return
        }
        // 点「开始」时车机拨通了手机、手机却没跟着连（没确认、要输码……）：再亮一次二维码等扫码，这次不拨，不会来回重复。
        val reason = (current.causes.result() as? WirelessEndCause.Session)?.reason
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
            !wirelessPrefs.wiredOnly && !wiredActive() && !otherProtocolActive()
        ) {
            val retryAddr = current.phoneAddress!!
            if (scheduleSilentRetry(retryAddr)) {
                silentRetriedAddress = retryAddr
            }
        }
        refreshIdleStatus("上一次连接结束")
    }

    private fun cancelProjectionRecovery(reason: String) {
        if (autoRetryPending) {
            cancelAutoRetry()
            refreshIdleStatus(reason)
        }
        val current = attempt ?: return
        if (current.recoveryAttempt == 0 || current.projected || current.tearingDown) return
        recoveryHotspotExpiresAt = 0L
        current.stopReason = StopReason.YIELD
        current.causes.onUserStop()
        apply(WirelessSignal.StopRequested)
        teardown(current)
    }

    private fun scheduleProjectionRecovery(previous: Attempt, delayMs: Long): Boolean {
        val address = previous.phoneAddress ?: return false
        fun allowed(): Boolean = wirelessPrefs.recoverInterruptedProjection &&
            !userStopped && !waitingForUi && !io.github.dongshull.caro.connection.ManualStopGuard.isSuppressed(app) &&
            !wiredActive() && !otherProtocolActive() && !phoneOnCable() &&
            ReconnectPolicy.hold(reconnectConditions(forDial = true)) == AutoHold.READY
        if (!allowed()) return false

        cancelAutoRetry()
        if (!requestForeground()) return false
        val number = if (previous.projected) 1 else previous.recoveryAttempt + 1
        if (number == 1 && hotspotStandby && !previous.directGroup && previous.carHotspot == null) {
            val holdMs = 15_000L
            recoveryHotspotExpiresAt = SystemClock.elapsedRealtime() + holdMs
            handler.postDelayed({ syncHotspotStandby() }, holdMs)
        }
        autoRetryPending = true
        setRecoveryStatus(WirelessRecoveryStatus.RECOVERING)
        Log.i(TAG, "投屏意外断开，${delayMs / 1000} 秒后执行第 $number 次恢复")
        val retry = Runnable {
            autoRetry = null
            autoRetryPending = false
            val adapter = BluetoothStatus.adapter(app)
            val name = adapter?.let { phoneName(it, address) }
            if (attempt == null && allowed() && name != null && phoneConnected(checkNotNull(adapter), address) != false) {
                begin(
                    Kind.RECONNECT,
                    reconnect = ReconnectTarget(address, name),
                    silentBackground = previous.silentBackground,
                    recoveryAttempt = number,
                )
            }
            if (attempt == null) {
                recoveryHotspotExpiresAt = 0L
                setRecoveryStatus(WirelessRecoveryStatus.FAILED)
                refreshIdleStatus("投屏恢复未启动")
            }
            syncHotspotStandby()
            notifyHost()
        }
        autoRetry = retry
        handler.postDelayed(retry, delayMs)
        notifyHost()
        return true
    }

    /** 蓝牙触发静默连接首次失败后（非用户停止），遵守全局冷却 65 秒后执行单次后台自动重拨。 */
    private fun scheduleSilentRetry(address: String): Boolean {
        cancelAutoRetry()
        if (!requestForeground()) {
            Log.w(TAG, "蓝牙触发静默运行无法保持前台服务，放弃单次自动重拨（${MacText.mask(address)}）")
            setAutoHold(AutoHold.FOREGROUND_UNAVAILABLE)
            return false
        }
        autoRetryPending = true
        Log.i(TAG, "蓝牙触发静默运行首拨未成，${SILENT_RETRY_DELAY_MS / 1000} 秒后执行单次自动重拨（${MacText.mask(address)}）")
        val retry = Runnable {
            autoRetry = null
            autoRetryPending = false
            if (attempt != null || wiredActive() || otherProtocolActive() || phoneOnCable()) {
                refreshIdleStatus("蓝牙静默自动重拨跳过")
                notifyHost()
                return@Runnable
            }
            val decision = BluetoothSilentPolicy.evaluateTrigger(
                silentEnabled = wirelessPrefs.bluetoothSilentMode,
                bootStartEnabled = BootStart.isEnabled(app),
                appInForeground = uiVisible(),
                wiredOnly = wirelessPrefs.wiredOnly,
                accessibilityBound = CaroWheelKeyService.isConnected,
            )
            if (decision != BluetoothSilentPolicy.TriggerDecision.RUN_SILENT) {
                Log.i(TAG, "蓝牙静默自动重拨取消：当前条件变为 $decision")
                refreshIdleStatus("蓝牙静默自动重拨取消")
                notifyHost()
                return@Runnable
            }
            val connected = BluetoothStatus.adapter(app)?.let { phoneConnected(it, address) }
            if (connected == false) {
                Log.i(TAG, "蓝牙静默自动重拨取消：手机蓝牙已断开（${MacText.mask(address)}）")
                refreshIdleStatus("蓝牙静默自动重拨取消")
                notifyHost()
                return@Runnable
            }
            beginReconnect(address, "蓝牙静默失败后单次自动重拨", preemptWired = true, silentBackground = true)
            if (attempt == null) {
                refreshIdleStatus("蓝牙静默自动重拨未启动")
            }
            syncHotspotStandby()
            notifyHost()
        }
        autoRetry = retry
        handler.postDelayed(retry, SILENT_RETRY_DELAY_MS)
        notifyHost()
        return true
    }

    // ---------------------------------------------------------------- 前台服务

    private fun requestForeground(): Boolean {
        val generation = foregroundLease.acquire() ?: return true
        return try {
            ContextCompat.startForegroundService(app, Intent(app, WirelessService::class.java))
            true
        } catch (e: RuntimeException) {
            // 例如安卓 12 起应用在后台时不能起前台服务。
            Log.e(TAG, "起不了前台服务", e)
            foregroundLease.rollback(generation)
            false
        }
    }

    private fun releaseForeground() {
        if (foregroundLease.release()) notifyHost()
    }

    private fun notifyHost() {
        mainHandler.post { for (listener in hostListeners) listener.onControllerChanged() }
    }

    // ---------------------------------------------------------------- 工具

    private fun setRecoveryStatus(status: WirelessRecoveryStatus) {
        mutableState.update { it.copy(recoveryStatus = status) }
    }

    private fun apply(signal: WirelessSignal, recoveryStatus: WirelessRecoveryStatus = mutableState.value.recoveryStatus) {
        val before = mutableState.value
        val status = if (recoveryStatus == WirelessRecoveryStatus.RECOVERING &&
            signal is WirelessSignal.Session && signal.event is SessionEvent.VideoStarted
        ) WirelessRecoveryStatus.RECOVERED else recoveryStatus
        val after = WirelessReducer.reduce(before, signal).copy(recoveryStatus = status)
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
        val normalStandby = current != null && !current.directGroup && current.carHotspot == null &&
            (current.kind != Kind.RECONNECT || current.phoneSeen)
        val recoveryStandby = recoveryHotspotExpiresAt > SystemClock.elapsedRealtime() &&
            (autoRetryPending || (current != null && current.recoveryAttempt > 0 &&
                !current.tearingDown && !current.directGroup && current.carHotspot == null)) &&
            wirelessPrefs.recoverInterruptedProjection && !phoneOnCable()
        val wanted = (normalStandby || recoveryStandby) &&
            !wirelessPrefs.wiredOnly && !wiredActive() && !otherProtocolActive()
        if (wanted == hotspotStandby) return
        hotspotStandby = wanted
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
        LocalHotspotOwner.get(app).also { owner ->
            owner.preferredBand = RootOptions.projectionWifiBand(app)
        }.keepWarm { Log.i(TAG, "热点：$it") }
    }

    private companion object {
        /** 选了车机自带热点却没填名称密码。 */
        const val CAR_HOTSPOT_MISSING = "无线方式选了「车机自带热点」，但还没在设置里填热点名和密码"

        /** 收到手机经典蓝牙连上广播后先等待链路稳定这么久再发起 RFCOMM，避开解锁瞬间车机 HFP/A2DP 建链冲突。 */
        const val BLUETOOTH_SETTLE_MS = 2_500L

        /** ACL_CONNECTED 广播 goAsync() 句柄的最长持有上限（严守系统 10 秒 BroadcastReceiver ANR 边界）。 */
        const val BROADCAST_HOLD_LIMIT_MS = BluetoothBroadcastHold.LIMIT_MS
        private const val PENDING_AFTER_WIRED_TTL_MS = 15_000L

        /** 异步收尾看门狗上限：协议线程超时未退出时强制释放平台资源并收尾 attempt，避免久占前台服务与锁。 */
        const val TEARDOWN_WATCHDOG_MS = 8_000L

        /** 蓝牙静默冷启动等待系统绑定无障碍服务的轮询步长与最大次数（16 × 500ms = 8 秒）。 */
        const val SILENT_A11Y_WAIT_POLL_MS = 500L
        const val SILENT_A11Y_WAIT_MAX_STEPS = 16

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
        const val TRUST_DIR = "trust"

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
