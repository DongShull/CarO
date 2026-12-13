package io.github.dongshull.caro.connection

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.wireless.ForegroundLease
import io.github.dongshull.caro.AppIntents
import io.github.dongshull.caro.IdentityLoader
import io.github.dongshull.caro.audio.AudioOutput
import io.github.dongshull.caro.audio.MicInput
import io.github.dongshull.caro.audio.MicPermission
import io.github.dongshull.caro.byd.BydPanoramaMonitor
import io.github.dongshull.caro.connection.stack.UsbSocketRunner
import io.github.dongshull.caro.core.auth.AuthFailure
import io.github.dongshull.caro.core.common.identity.IdentityAssets
import io.github.dongshull.caro.core.hisight.AccessUnit
import io.github.dongshull.caro.core.hisight.AccessUnitSink
import io.github.dongshull.caro.core.hisight.HiSightInput
import io.github.dongshull.caro.core.nearby.NearbySession
import io.github.dongshull.caro.core.session.EndReason
import io.github.dongshull.caro.core.session.ReceiverConfig
import io.github.dongshull.caro.core.session.ReceiverSession
import io.github.dongshull.caro.core.session.DisplaySettings
import io.github.dongshull.caro.core.session.SessionEvent
import io.github.dongshull.caro.core.session.SessionOutput
import io.github.dongshull.caro.core.session.SocketRunner
import io.github.dongshull.caro.core.session.VideoParameters
import io.github.dongshull.caro.input.MediaKeys
import io.github.dongshull.caro.input.TouchInputCoalescer
import io.github.dongshull.caro.platform.bluetooth.CarBluetoothMusicDrop
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.media.CongestionBitrateController
import io.github.dongshull.caro.platform.media.ThreadBoost
import io.github.dongshull.caro.platform.media.VideoDecoder
import io.github.dongshull.caro.platform.media.VideoStats
import io.github.dongshull.caro.platform.net.NtbPort
import io.github.dongshull.caro.platform.net.VpnConsent
import io.github.dongshull.caro.platform.usb.PhoneUsbMode
import io.github.dongshull.caro.platform.usb.UsbDescriber
import io.github.dongshull.caro.platform.usb.UsbStage
import io.github.dongshull.caro.platform.usb.WiredNetwork
import io.github.dongshull.caro.platform.usb.WiredSession
import io.github.dongshull.caro.platform.usb.WiredEndReason
import io.github.dongshull.caro.platform.usb.WiredSessionConfig
import io.github.dongshull.caro.platform.usb.WiredState
import io.github.dongshull.caro.platform.usb.WiredTimeouts
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.AudioPreferences
import io.github.dongshull.caro.settings.MediaKeyPreferences
import io.github.dongshull.caro.settings.VideoPreferences
import io.github.dongshull.caro.settings.WiredNetworkPreferences
import io.github.dongshull.caro.settings.WiredRoute
import io.github.dongshull.caro.settings.WiredRoutePolicy
import io.github.dongshull.caro.trust.FileTrustStore
import io.github.dongshull.caro.trust.TrustStoreCorruptException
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
    private val worker = HandlerThread("CarO-Connection").also { it.start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val usbManager = app.getSystemService(Context.USB_SERVICE) as? UsbManager
    /** 信任库目录：不参与备份的应用私有目录。第一次取会建目录，所以留到调度线程上用到时再取。 */
    private val trustDir by lazy { File(app.noBackupFilesDir, TRUST_DIR) }

    private val mutableState = MutableStateFlow(ConnectionUiState())

    /** 界面看的连接状态。 */
    val state: StateFlow<ConnectionUiState> = mutableState.asStateFlow()

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（发送端报告状态对不上、或回控刚就绪时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    private val foregroundLease = ForegroundLease()

    /** 前台服务应该在前台：用户要求连接期间为 true。 */
    val wantsForeground: Boolean get() = foregroundLease.wantsForeground

    /** 前台服务实际已进入前台，由服务回报。 */
    var serviceInForeground: Boolean
        get() = foregroundLease.serviceInForeground
        internal set(value) {
            foregroundLease.serviceInForeground = value
        }

    private val hostListeners = CopyOnWriteArrayList<HostListener>()

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    /** 用户要求连接（从开始到停止，含等拔线重插）。 */
    private var connectionWanted = false
    private var usbPairingArmed = false

    /** 用户在手机插着时点了「停止」：界面回到前台时不再自动开始（见 [startIfPlugged]）。只在 [handler] 线程上读写。 */
    private var stoppedWhilePlugged = false
    @Volatile
    private var attempt: Attempt? = null
    private var attemptCounter = 0
    private val gate = ReplugGate(REPLUG_ABSENT_MS)
    private var gatePolling = false
    private var gateReceiverRegistered = false
    private val gateUsbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            post {
                if (!gate.isArmed) return@post
                handler.removeCallbacks(gatePoll)
                gatePolling = false
                gatePoll.run()
            }
        }
    }

    /** 发触摸用，主线程读。 */
    @Volatile
    private var inputTarget: Attempt? = null

    // ---------------------------------------------------------------- 对外操作（任意线程）

    /** 用户开始或后台恢复有线。后台恢复必须遵守手动停止状态。 */
    fun start(userInitiated: Boolean = true) = post {
        if (userInitiated) {
            ManualStopGuard.clearUserStopped(app, "手动发起有线连接")
        } else if (ManualStopGuard.isSuppressed(app)) {
            ManualStopGuard.logSuppressed(TAG, "后台恢复有线")
            return@post
        }
        stoppedWhilePlugged = false
        onStartRequest(StartTrigger.BUTTON, armPairing = userInitiated)
    }

    /** 应用被「设备接入」拉起（插线）。手机重新枚举也会走到这里，按 [StartPolicy] 忽略。 */
    fun onUsbAttached() = post {
        if (ManualStopGuard.isSuppressed(app)) {
            ManualStopGuard.logSuppressed(TAG, "USB 设备接入")
            return@post
        }
        // 闸门关着时的「接入」多半是手机切换模式的重新枚举（例如用户点了停止之后手机退回普通状态），不算重新插线。
        if (gateOpen()) stoppedWhilePlugged = false
        onStartRequest(StartTrigger.USB_ATTACH)
    }

    /**
     * 这次「设备接入」算不算真的插上了手机：没在连接，闸门开着（这次插入没用过，或手机拔下够久）。手机切换模式时的
     * 重新枚举闸门关着，不算。结果在主线程回调。
     */
    fun checkPlug(result: (Boolean) -> Unit) = post {
        val real = StartPolicy.canHandoffToWired(
            physicalInsert = true, gateOpen = attempt == null && !connectionWanted && gateOpen(),
            phonePresent = phonePresent(),
        )
        mainHandler.post { result(real) }
    }

    /**
     * 界面回到前台时：手机插着、没在连接、闸门开着、用户也没在这次插入上点过「停止」，就在主线程上调 [start]（当作刚插上）。
     */
    fun startIfPlugged(start: () -> Unit) = post {
        if (ManualStopGuard.isSuppressed(app)) {
            ManualStopGuard.logSuppressed(TAG, "界面回到前台检测插线")
            return@post
        }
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
        ManualStopGuard.clearUserStopped(app, "手动重试有线连接")
        if (attempt != null) return@post
        usbPairingArmed = true
        disarmGate()
        connectionWanted = true
        beginAttempt()
    }

    /** 首页「停止」：本次连接按顺序收尾。[userInitiated]=true 时置位持久化手动停止抑制。 */
    fun stop(userInitiated: Boolean = true) = post {
        usbPairingArmed = false
        connectionWanted = false
        // 手机还插着时用户点了停止：这次插入不再自动开始，拔下重插（或点开始）再说。
        stoppedWhilePlugged = phonePresent()
        if (userInitiated) {
            ManualStopGuard.markUserStopped(app, "手动停止有线连接")
        }
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current == null) {
            releaseForeground()
            return@post
        }
        Log.i(TAG, "用户停止第 ${current.id} 次连接（手动抑制=$userInitiated）")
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
        usbPairingArmed = true
        disarmGate()
        connectionWanted = true
        beginAttempt()
    }

    /** 向正在进行的 HiCar 有线会话实时同步车机昼夜模式（module 1 / type 501）。 */
    fun setNightMode(night: Boolean) {
        val current = inputTarget ?: return
        if (current.tearingDown || current.finished) return
        current.post {
            runCatching { current.session.sendDayNightMode(night) }
                        .getOrElse { error ->
                            Log.w(TAG, "[${current.id}] 下发投屏昼夜模式失败", error)
                            emptyList()
                        }
        }
        Log.i(TAG, "[${current.id}] 同步车机昼夜模式到 HiCar 有线会话：${if (night) "夜间" else "日间"}")
    }

    /**
     * 投屏视图换算好的触摸（主线程）。回控就绪前不发；高频同指 MOVE 经 [TouchInputCoalescer] 合并，
     * 通过 [Attempt.post] 投递到当前活跃执行器（TUN 或免 VPN 用户态协议栈）。
     */
    fun sendInput(input: HiSightInput) {
        val current = inputTarget ?: return
        if (!current.inputReady) return
        if (!current.touchCoalescer.offer(input)) return
        current.post {
            current.touchCoalescer.drainOutputs { item ->
                try {
                    current.session.sendInput(item)
                } catch (e: IllegalStateException) {
                    // 两边的按下状态对不上（例如回控就绪前的按下没发出去）：清本地状态，下一次按下重新开始。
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

    /** 前台服务起不来（例如安卓 14 起前台服务的前置条件不满足）。 */
    fun onServiceStartFailed(message: String) {
        val generation = foregroundLease.onServiceLost() ?: return
        post {
            if (!foregroundLease.isCurrent(generation)) return@post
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
    }

    /** 前台服务被系统销毁时，在同一租约代次内结束有线连接。 */
    fun onServiceDestroyed() {
        val generation = foregroundLease.onServiceLost() ?: return
        post {
            if (!foregroundLease.isCurrent(generation)) return@post
            Log.w(TAG, "前台服务被系统结束，停止连接")
            connectionWanted = false
            val current = attempt
            apply(ConnectionSignal.StopRequested)
            if (current != null) {
                current.causes.onUserStop()
                teardown(current)
            }
        }
    }

    // ---------------------------------------------------------------- 开始

    private fun onStartRequest(trigger: StartTrigger, armPairing: Boolean = false) {
        val decision = StartPolicy.decide(trigger, connectionWanted || attempt != null, gateOpen())
        Log.i(TAG, "开始请求（$trigger）：$decision")
        if (decision != StartDecision.IGNORE) usbPairingArmed = armPairing
        when (decision) {
            StartDecision.IGNORE -> Unit
            StartDecision.START -> {
                disarmGate()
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
        val armPairing = usbPairingArmed
        usbPairingArmed = false
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return block(Notice.IdentityMissing)
            is IdentityLoader.Result.Invalid -> return block(Notice.IdentityInvalid(loaded.reason))
        }
        (app as? io.github.dongshull.caro.CaroApp)?.localAdbManager?.checkAuthBeforeProjection("有线 HiCar")
        // 有线路由在此算一次并存进 Attempt.route：自动档无 VPN 授权或 TUN 不可用/曾失败时自动回退免 VPN 用户态协议栈（0.3.54 改进 4）。
        val wiredPrefs = WiredNetworkPreferences(app)
        val vpnConsentStatus = VpnConsent.check(app)
        val vpnGranted = vpnConsentStatus == VpnConsent.Status.Granted
        val tunUnavailableOrFailed = wiredPrefs.autoFallbackToUserStack || vpnConsentStatus is VpnConsent.Status.Unavailable
        val wiredRoute = WiredRoutePolicy.decide(wiredPrefs.mode, vpnGranted, tunUnavailableOrFailed)
        Log.i(TAG, "VPN 授权：${if (vpnGranted) "有" else "无"}；有线方式：${wiredRoute.reason}")
        if (!wiredRoute.userStack) {
            when (vpnConsentStatus) {
                VpnConsent.Status.Granted -> Unit
                is VpnConsent.Status.NeedsUserConsent -> return block(Notice.VpnConsentRequired)
                is VpnConsent.Status.Unavailable -> return block(Notice.VpnUnavailable(vpnConsentStatus.reason))
            }
        }
        val trustStore = try {
            FileTrustStore.openShared(trustDir)
        } catch (e: TrustStoreCorruptException) {
            return block(Notice.TrustStoreCorrupt(e.message ?: ""))
        } catch (e: IOException) {
            return block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
        }
        val bluetooth = BluetoothAddressPolicy.choose(DeviceInfo.systemBluetoothAddress(app), settings.manualBluetoothAddress)
        val fullScreen = settings.fullScreen
        io.github.dongshull.caro.device.DeviceProfile.ensureDecodeBenchmark(app)
        val rawDisplay: DisplaySettings
        val display = try {
            rawDisplay = DisplayPlan.resolve(DisplayArea.screenFor(app, fullScreen), ResolutionChoice.Auto, settings.fps, settings.uiScalePercent)
            DisplayPlan.capByTier(
                rawDisplay,
                io.github.dongshull.caro.platform.device.ActiveDeviceTier.hardwareTier,
                io.github.dongshull.caro.platform.device.ActiveDeviceTier.allow60Fps,
                manualFps = settings.fps.takeIf { it > 0 },
                benchmarkLimits = io.github.dongshull.caro.device.DeviceProfile.current.manualTierOverride == null,
            )
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("屏幕参数不对：${e.message}"))
        }
        DisplayArea.activeFullScreen = fullScreen
        val port = try {
            pickControlPort()
        } catch (e: IOException) {
            return block(Notice.StartFailed("找不到能用的端口：${e.message}"))
        }
        val audio = AudioPreferences(app).toSettings()
        val micGranted = MicPermission.granted(app)
        val mic = AudioPreferences(app).micSettings(micGranted)
        val config = try {
            ReceiverConfig(
                identity = identity,
                bluetoothAddress = bluetooth.address,
                localIp = CAR_IP,
                controlPort = port,
                display = display,
                authEnvelopeVersion = identity.authEnvelopeVersion,
                trustStore = trustStore,
                touchInput = true,
                mediaKeyInput = MediaKeyPreferences(app).anyEnabled,
                audio = audio,
                mic = mic,
                virtualModem = true,
                usbPairingArmed = armPairing,
            )
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("配置不合法：${e.message}"))
        }
        if (!requestForeground()) return block(Notice.StartFailed(FOREGROUND_FAILED))

        val grace = UsbAutoConnectPolicy.permissionGraceMs(UsbAutoConnect.isEnabled(app), settings.usbAttachAccepted)
        var current: Attempt? = null
        try {
            val created = Attempt(++attemptCounter, identity, config, grace, rawDisplay)
            current = created
            attempt = created
            inputTarget = created
            Log.i(
                TAG,
                "第 ${created.id} 次连接：蓝牙地址来源 ${bluetooth.source}，deviceId ${config.deviceId.take(4)}…，" +
                    "画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}（界面大小 ${settings.uiScalePercent}%）GOP ${display.gop}" +
                    "（全屏${if (DisplayArea.activeFullScreen) "开" else "关，让出底部导航栏 ${DisplayArea.navigationBarHeight(app)} 像素"}），控制端口 $port，" +
                    "已配对手机 ${trustStore.peerCount} 台，USB 授权宽限 ${grace}ms",
            )
            Log.i(TAG, "第 ${created.id} 次连接的声音设置：${audio ?: "关（不声明扬声器）"}")
            Log.i(
                TAG,
                "第 ${created.id} 次连接的车机麦克风：" +
                    (mic?.toString() ?: if (micGranted) "关（设置里关了，不声明麦克风）" else "不声明（没有录音权限）"),
            )
            apply(ConnectionSignal.AttemptStarted(created.id))
            created.route = wiredRoute
            created.userStackMode = wiredRoute.userStack
            if (created.userStackMode) {
                // 用户态协议栈模式没有内核监听，直接发 carInfo 推起有线流程，待 USB 网卡就绪后启动 UsbSocketRunner。
                startWired(created, port)
            } else {
                created.runner.start()
            }
        } catch (e: RuntimeException) {
            Log.e(TAG, "启动连接失败", e)
            if (current != null) {
                if (attempt === current) attempt = null
                if (inputTarget === current) inputTarget = null
                runCatching { current.runner.close() }
                runCatching { current.audio.close() }
                runCatching { current.mic.close() }
            }
            block(Notice.StartFailed("${e.javaClass.simpleName}：${e.message}"))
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
        rawDisplay: DisplaySettings,
    ) {
        val sink = ForwardingSink()

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到当前活跃执行器上发给手机；语音唤醒走 HiCar 专用指令。 */
        val keys = MediaKeys.Target(
            label = "有线 #$id",
            send = { key ->
                if (!tearingDown) post { MediaKeys.sendNow("有线 #$id", key, session::sendInput) }
            },
            wakeVoice = {
                if (!tearingDown) post { MediaKeys.sendVoiceWakeupNow("有线 #$id") { session.sendVoiceWakeup(true) } }
            },
        )

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。车机这边的焦点变化
         * 投到当前活跃执行器上发给手机；媒体焦点拿着与否报给 [MediaKeys]。
         */
        val audio: AudioOutput = AudioOutput(
            app, id,
            mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) },
            callActiveChanged = { active -> CarBluetoothMusicDrop.callStateChanged(this, active) },
            modemAudioReady = { CarBluetoothMusicDrop.callAudioReady(this) },
        ) { change ->
            post { session.sendAudioFocus(change) }
        }

        /** 车机麦克风入口：麦克风回调在协议线程上，采到的声音经当前活跃执行器投回协议线程送出。 */
        val mic: MicInput = MicInput(app, id) { audio.callActive }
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
        val videoBenchmarkPlan = VideoBenchmarkSessionPlan(rawDisplay, config.display)
        val performanceCalibrator = io.github.dongshull.caro.platform.device.VideoPerformanceCalibrator()
        val videoActivity = io.github.dongshull.caro.platform.media.VideoActivityDetector()

        /** 统一把任务投到当前真正在跑的协议执行器（TUN → runner，免 VPN → usbRunner）。 */
        fun post(
            droppable: Boolean = false,
            onDrop: (() -> Unit)? = null,
            task: (Long) -> List<SessionOutput>,
        ) {
            if (!userStackMode) {
                runner.submit(task)
                return
            }
            val u = usbRunner
            if (u == null) {
                onDrop?.invoke()
                return
            }
            u.submit(droppable = droppable, onDrop = onDrop, task = task)
        }

        init {
            mic.attach { bytes, done, isCurrent ->
                post(droppable = true, onDrop = done) { now ->
                    done()
                    if (isCurrent()) session.sendMicAudio(bytes, 0, bytes.size, now) else emptyList()
                }
            }
        }
        val causes = EndCauseTracker()
        var wired: WiredSession? = null
        var wiredEnded = false
        var replugRequired = false
        var wiredDrainStop: Runnable? = null
        var wiredStopTimeout: Runnable? = null

        /** 有线会话走到过「发 carInfo」或之后的状态：可能已经用掉了这次插入（有线会话没按时报结束时据此判断要不要拔线重插）。 */
        var carInfoMaybeSent = false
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
        val videoOptions: VideoDecoder.Options = VideoPreferences(app).decoderOptions()

        @Volatile
        var inputReady = false
        val touchCoalescer = TouchInputCoalescer()
    }

    /** 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。 */
    private class ForwardingSink : AccessUnitSink {
        @Volatile
        var target: AccessUnitSink? = null

        override fun onAccessUnit(unit: AccessUnit) {
            target?.onAccessUnit(unit)
        }
    }

    /** 会话事件，在协议线程上。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        if (event is SessionEvent.Diagnostic) Log.d(TAG_SESSION, "[${current.id}] $event") else Log.i(TAG_SESSION, "[${current.id}] $event")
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
        try {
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
        } catch (e: RuntimeException) {
            Log.e(TAG, "[${current.id}] 准备视频解码器失败", e)
            post {
                if (attempt === current && !current.tearingDown && !current.finished) {
                    apply(ConnectionSignal.DecoderProblem("准备视频解码器失败：${e.message ?: e.javaClass.simpleName}"))
                }
            }
        }
    }

    private val panoramaMonitor = BydPanoramaMonitor(app)

    private inner class DecoderListener(private val attemptId: Int) : VideoDecoder.Listener {
        override fun onVideoSizeChanged(width: Int, height: Int) {
            post { if (attempt?.id == attemptId) apply(ConnectionSignal.VideoSize(width, height)) }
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
            )
            io.github.dongshull.caro.device.DeviceProfile.updateProjectionTelemetry(
                fps = stats.decodedFps.toInt().takeIf { it > 0 } ?: stats.inputFps.toInt(),
                bitrateBps = current.bitrateController.currentBitrateBps,
                linkSummary = "有线 USB",
            )
            io.github.dongshull.caro.widget.CaroWidgetUpdater.updateTelemetryThrottled(app)
            val verdict = current.performanceCalibrator.onStats(
                stats = stats,
                targetFps = current.videoBenchmarkPlan.targetFormat?.fps ?: current.config.display.fps,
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
            current.post {
                runCatching { current.session.requestVideoBitrate(targetBitrate, fpsCap, reduceResolution, formatTarget) }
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
            current.post { now ->
                runCatching { current.session.requestVideoRecovery(now) }
                    .getOrElse { error ->
                        Log.w(TAG, "[${current.id}] 发送关键帧恢复请求失败", error)
                        emptyList()
                    }
            }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt?.id == attemptId) apply(ConnectionSignal.DecoderProblem(detail)) }
        }
    }

    private fun onSessionEvent(current: Attempt, event: SessionEvent) {
        if (current !== attempt || current.finished) return
        apply(ConnectionSignal.Session(event))
        when (event) {
            is SessionEvent.ControlListening -> startWired(current, event.port)
            is SessionEvent.VideoStarted -> {
                val audioPrefs = AudioPreferences(app)
                val dropCall = audioPrefs.dropCarBluetoothCall && audioPrefs.micEnabled && MicPermission.granted(app)
                CarBluetoothMusicDrop.start(
                    context = app,
                    owner = current,
                    enabled = audioPrefs.dropCarBluetoothMusic,
                    audioMutedToCar = !audioPrefs.enabled,
                    address = null,
                    stillActive = { attempt === current && !current.finished && !current.tearingDown },
                    dropCallLink = dropCall,
                    callActive = current.audio.callActive,
                    canDropCallLink = { current.audio.modemCallAudioReady },
                    allowSingleConnectedFallback = true,
                )
            }
            is SessionEvent.VideoNegotiated -> {
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                MediaKeys.negotiated(current.keys, current.config.mediaKeyInput, event.video.keyInput)
            }
            // PLAY 只在回控连上后才发：手机接受了 PLAY，回控就绪。
            SessionEvent.PlayAccepted -> {
                current.inputReady = current.touchNegotiated && !current.tearingDown
                if (current.keyNegotiated && !current.tearingDown) MediaKeys.ready(app, current.keys)
            }
            is SessionEvent.DeviceSessionReady -> {
                CarHome.onDeviceSessionReady()
                (app as? io.github.dongshull.caro.CaroApp)?.let {
                    it.bydAppYield.onProjectionAuthenticated("有线 HiCar #${current.id}")
                    it.localAdbManager.onProjectionAuthenticated("有线 HiCar #${current.id}")
                }
                val dark = io.github.dongshull.caro.ui.Palette.dark
                current.post {
                    runCatching { current.session.sendDayNightMode(dark) }
                        .getOrElse { error ->
                            Log.w(TAG, "[${current.id}] 下发投屏昼夜模式失败", error)
                            emptyList()
                        }
                }
                Log.i(TAG, "[${current.id}] HiCar 有线加密通道就绪，已同步昼夜模式：${if (dark) "夜间" else "日间"}")
            }
            is SessionEvent.MediaMetadataUpdated -> {
                val appInst = app as? io.github.dongshull.caro.CaroApp
                if (appInst != null && AppSettings(app).bydClusterSong) {
                    appInst.bydClusterSong.onMetadata(event.title, event.artist, event.playing)
                }
            }
            SessionEvent.ProjectionPaused -> {
                CarHome.onProjectionPaused("有线 #${current.id}")
                current.videoActivity.onPaused()?.let { active -> current.audio.onVideoActive(active) }
            }
            is SessionEvent.Ended -> if (current.tearingDown) maybeFinish(current) else teardown(current)
            else -> Unit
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
                synchronized(current.usbRunnerLock) {
                    if (current.tearingDown || current.finished) {
                        Log.i(TAG, "连接已在收尾，跳过启动用户态协议栈")
                        return
                    }
                    if (current.usbRunner != null) return
                    val usbRunner = UsbSocketRunner(
                        current.session,
                        { event -> onProtocolEvent(current, event) },
                        link,
                        network.carAddress.address,
                        UsbSocketRunner.Options(
                            threadName = "CarO-UsbStack-${current.id}",
                            log = { Log.i(TAG_SESSION, "[${current.id}] 用户态栈: $it") },
                            onThreadStart = { ThreadBoost.boostNetworkThread(it) },
                            onTerminated = { post { onRunnerTerminated(current) } },
                        ),
                        prefixLength = network.prefixLength,
                    )
                    current.usbRunner = usbRunner
                    try {
                        usbRunner.start()
                    } catch (e: OutOfMemoryError) {
                        throw IllegalStateException("用户态协议栈启动失败", e)
                    }
                }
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
        if (state is WiredState.Ended) {
            if (!current.route.userStack &&
                state.reason in TUN_FALLBACK_REASONS &&
                WiredNetworkPreferences(app).mode == io.github.dongshull.caro.settings.WiredNetworkMode.AUTO
            ) {
                WiredNetworkPreferences(app).deferTunAfterFailure()
                Log.w(TAG, "自动档 TUN 建链失败（${state.reason}），未来 60 秒回退至免 VPN 用户态协议栈")
            }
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

    /** 按顺序收尾，见类注释。可重复调用。 */
    private fun teardown(current: Attempt) {
        if (current.tearingDown) return
        val usbRunnerToClose = synchronized(current.usbRunnerLock) {
            current.tearingDown = true
            current.usbRunner
        }
        current.inputReady = false
        MediaKeys.gone(current.keys)
        // 0. 立即解绑并并行关闭视频解码器（不再干等协议执行器最多 3 秒超时后才释放解码器，缩短重连黑屏时间）。
        val decoder = synchronized(current.decoderLock) {
            current.sink.target = null
            mutableDecoder.value = null
            current.videoDecoder.also { current.videoDecoder = null }
        }
        val decoderCloseThread = decoder?.let { d ->
            Thread({ runCatching { d.close() } }, "CarO-DecoderClose-${current.id}").apply {
                isDaemon = true
                start()
            }
        }
        // 1. 协议层：链路还在时 TEARDOWN 才发得出去；会话已经结束时立即返回，否则最多阻塞几秒。
        usbRunnerToClose?.close()
        current.runner.close()
        // 声音：执行器已经停了，不会再有音频回调。
        current.audio.close()
        current.mic.close()
        // 兜底：若关闭超时期间协议线程刚建了新解码器，再收一次；并等待并行关闭线程收尾。
        val lateDecoder = synchronized(current.decoderLock) {
            current.sink.target = null
            mutableDecoder.value = null
            current.videoDecoder.also { current.videoDecoder = null }
        }
        lateDecoder?.close()
        decoderCloseThread?.let { runCatching { it.join(1_500L) } }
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
        maybeFinish(current)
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
        CarBluetoothMusicDrop.stop(app, owner = current)
        (app as? io.github.dongshull.caro.CaroApp)?.bydClusterSongIfCreated?.clear()
        current.wiredDrainStop?.let(handler::removeCallbacks)
        current.wiredStopTimeout?.let(handler::removeCallbacks)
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
        (app as? io.github.dongshull.caro.CaroApp)?.let { appInst ->
            if (appInst.bydAppYieldIfCreated != null || io.github.dongshull.caro.byd.BydAppYieldController.hasPendingRestore(app)) {
                appInst.bydAppYield.onProjectionEnded("有线 HiCar #${current.id}") { appInst.hasAnyProjectionActive() }
            }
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

    private fun disarmGate() {
        gate.disarm()
        handler.removeCallbacks(gatePoll)
        gatePolling = false
        unregisterGateReceiver()
    }

    private fun registerGateReceiver() {
        if (gateReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        }
        try {
            ContextCompat.registerReceiver(app, gateUsbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            gateReceiverRegistered = true
        } catch (e: RuntimeException) {
            Log.w(TAG, "注册 USB 拔插广播失败：${e.message}")
        }
    }

    private fun unregisterGateReceiver() {
        if (!gateReceiverRegistered) return
        gateReceiverRegistered = false
        try {
            app.unregisterReceiver(gateUsbReceiver)
        } catch (e: RuntimeException) {
            // 忽略。
        }
    }

    /** 闸门关着时靠 USB 拔插广播唤醒；仅在手机已拔下、等待满 [REPLUG_ABSENT_MS] 时短间隔确认。 */
    private fun ensureGatePolling() {
        if (!gate.isArmed) return
        registerGateReceiver()
        if (gatePolling) return
        gatePolling = true
        handler.post(gatePoll)
    }

    private val gatePoll = object : Runnable {
        override fun run() {
            gatePolling = false
            if (!gate.isArmed) {
                unregisterGateReceiver()
                return
            }
            val now = SystemClock.elapsedRealtime()
            val present = phonePresent()
            gate.onPresence(present, now)
            if (gate.isOpen(now)) {
                disarmGate()
                Log.i(TAG, "手机已拔下 ${REPLUG_ABSENT_MS / 1000} 秒以上，可以重新连接")
                if (connectionWanted && attempt == null) beginAttempt()
                return
            }
            if (connectionWanted && attempt == null) apply(ConnectionSignal.ReplugWaiting(unplugged = !present))
            // 手机仍插着且广播已注册时无需轮询，等 USB 拔线广播唤醒；仅拔下后倒计时确认拔下时长，或广播注册失败时兜底轮询。
            if (!present || !gateReceiverRegistered) {
                gatePolling = true
                handler.postDelayed(this, GATE_POLL_MS)
            }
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
        val generation = foregroundLease.acquire() ?: return true
        return try {
            ContextCompat.startForegroundService(app, Intent(app, ConnectionService::class.java))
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
        handler.post {
            try {
                block()
            } catch (e: RuntimeException) {
                Log.e(TAG, "调度线程执行异常", e)
            }
        }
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

    companion object {
        private const val TAG = "CarO-Connection"
        private val TUN_FALLBACK_REASONS = setOf(
            WiredEndReason.VPN_FAILED,
            WiredEndReason.VPN_UNAVAILABLE,
            WiredEndReason.VPN_REVOKED,
        )
        private const val TAG_SESSION = "CarO-Session"

        /** 车机在 USB 网卡上的地址：carInfo 里这个字段定长 14 个字符，取 192.168.66.x 里正好 14 个字符的一个。 */
        const val CAR_IP = "192.168.66.150"
        private val CAR_ADDRESS =
            InetAddress.getByAddress(CAR_IP.split('.').map { it.toInt().toByte() }.toByteArray()) as Inet4Address

        private const val VPN_SESSION_NAME = "CarO"
        private const val TRUST_DIR = "trust"

        /** 执行器收尾后再等这么久才停有线链路，让 TEARDOWN 等最后几个包经 USB 发出去。 */
        private const val LINK_DRAIN_MS = 200L

        /** 停有线会话后等它报结束的上限。 */
        private const val WIRED_STOP_TIMEOUT_MS = 15_000L

        /** 手机要连续拔下这么久，才自动开始下一次连接。 */
        private const val REPLUG_ABSENT_MS = 5_000L
        /** 结合插线系统广播即时响应，拔线闸门兜底轮询放宽至 2 秒以减少空闲 binder 唤醒。 */
        private const val GATE_POLL_MS = 2_000L

        private const val FOREGROUND_FAILED = "前台服务启动失败"

        private val PRESENT_MODES = setOf(PhoneUsbMode.NORMAL, PhoneUsbMode.USB_DEBUGGING, PhoneUsbMode.NCM)
    }
}
