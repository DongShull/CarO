package io.github.dongshull.caro.ext.carplay

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.Surface
import androidx.core.content.ContextCompat
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayContact
import com.shilapi.xcertplay.airplay.AirPlayDeviceInfo
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayKnobState
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.CarPlayMediaButton
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.forTransport
import com.shilapi.xcertplay.hud.BydNavigationOutputs
import com.shilapi.xcertplay.hud.BydOutputSettings
import com.shilapi.xcertplay.location.AndroidCarPlayLocationProvider
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.AudioChannelMapper
import com.shilapi.xcertplay.media.MediaAudioBuffer
import com.shilapi.xcertplay.network.WifiP2pChannels
import com.shilapi.xcertplay.network.WifiScanPause
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import io.github.dongshull.caro.platform.device.ActiveDeviceTier
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.telecom.PhoneAudioRoute
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.wifi.WifiBand
import io.github.dongshull.caro.platform.wifi.WifiFiveGhzProbe
import io.github.dongshull.caro.projection.api.ProjectionBackend
import io.github.dongshull.caro.projection.api.ProjectionBackendState
import io.github.dongshull.caro.projection.api.ProjectionInput
import io.github.dongshull.caro.projection.api.ProjectionLogProfile
import io.github.dongshull.caro.projection.api.ProjectionModeOption
import io.github.dongshull.caro.projection.api.ProjectionConnectionStage
import io.github.dongshull.caro.projection.api.ProjectionPhase
import io.github.dongshull.caro.projection.api.ProjectionProtocol
import io.github.dongshull.caro.projection.api.ProjectionSessionOptions
import io.github.dongshull.caro.projection.api.ProjectionToggleOption
import io.github.dongshull.caro.projection.api.ProjectionTransport
import io.github.dongshull.caro.projection.api.ProjectionViewState
import io.github.dongshull.caro.projection.api.ProjectionWifiBand
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * CarO 可拔插 CarPlay 后端：
 * - 完整封装 DiPlay / xcertplay 协议会话、音视频管线、通话路由、GPS 转发与生命周期；
 * - 严格串行化启停清理：`stop()` 先切 `STOPPING`，待底层控制器与热点/VPN/音频彻底释放后再发出 `IDLE`，杜绝切回 HiCar 撞资源；
 * - 无线断线自动指数退避重连（按代际原子递增屏蔽旧控制器迟到回调，并服从多手机降级调度关闭内部重试）；
 * - 全部公开入口带异常隔离与运行时熔断开关，随时可一键关闭或物理切割且零影响核心 HiCar。
 */
internal class CaroCarPlayBackend(context: Context) : ProjectionBackend {
    private val appContext = context.applicationContext
    private val prefs = CarPlayPreferences(appContext)

    override val forwardsVehicleLocation: Boolean get() = prefs.gpsForwarding
    private val lock = Any()
    private val listeners = LinkedHashSet<(ProjectionBackendState) -> Unit>()
    private val teardownWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CarO-CarPlay-Teardown").apply { isDaemon = true }
    }
    private val controlWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CarO-CarPlay-Control").apply { isDaemon = true }
    }
    private val retryScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "CarO-CarPlay-Retry").apply { isDaemon = true }
    }
    private val generation = AtomicInteger(0)

    @Volatile
    private var currentState = ProjectionBackendState(protocolId = PROTOCOL.id)

    @Volatile
    private var sessionOptions = ProjectionSessionOptions(
        widthPx = DEFAULT_WIDTH,
        heightPx = DEFAULT_HEIGHT,
    )

    @Volatile
    private var sessionActive = false

    @Volatile
    private var sessionStartedElapsedMs = 0L

    @Volatile
    private var activeSession: AirPlaySession? = null

    private var attachedSurface: Surface? = null
    private var controller: CarPlayController? = null
    private var mediaSink: AndroidMediaSink? = null
    private var retryTask: ScheduledFuture<*>? = null
    private var presencePollTask: ScheduledFuture<*>? = null
    private var presenceReceiver: BroadcastReceiver? = null
    private var consecutiveRetries = 0

    @Volatile
    private var mfiResult: Result<Unit> = CarPlayStorage.ensureOfflineMfiReady(appContext)

    @Volatile
    private var activeSeekButton = 0

    override val protocol: ProjectionProtocol = PROTOCOL

    override val state: ProjectionBackendState get() = currentState

    override val enabled: Boolean get() = prefs.enabled

    override fun setEnabled(enabled: Boolean) {
        if (prefs.enabled == enabled) return
        prefs.enabled = enabled
        if (!enabled) {
            Log.i(TAG, "CarPlay 扩展已通过运行时开关熔断关闭，立即释放现有会话")
            stop()
        }
        emitState(currentState)
    }

    override val credentialsReady: Boolean
        get() {
            if (mfiResult.isFailure) mfiResult = CarPlayStorage.ensureOfflineMfiReady(appContext)
            return mfiResult.isSuccess
        }

    override val credentialsSummary: String?
        get() = if (credentialsReady) {
            null
        } else {
            "CarPlay 扩展组件未就绪，请检查构建配置后重新打包"
        }

    override fun availableModes(): List<ProjectionModeOption> = CarPlayPreferences.MODES

    override val selectedModeId: String get() = prefs.modeId

    override fun selectMode(modeId: String) {
        if (prefs.modeId == modeId) return
        prefs.modeId = modeId
        emitState(currentState)
    }

    override fun featureToggles(): List<ProjectionToggleOption> {
        val list = mutableListOf(
            ProjectionToggleOption(
                id = TOGGLE_SMOOTH_VIDEO,
                title = "平滑渲染节拍（推荐）",
                summary = "按 iPhone 帧时间戳配合硬件低延迟解码均匀上屏，消除滑动掉帧卡顿",
                description = "开启后使用低延迟解码器与 SurfaceView 自适应帧节拍送显，显著提升滚动列表与地图拖动流畅度；重新连接生效。",
                checked = prefs.smoothVideo,
                group = ProjectionToggleOption.GROUP_GENERAL,
            ),
            ProjectionToggleOption(
                id = TOGGLE_AUTO_RECONNECT,
                title = "无线断线自动重连",
                summary = "无线 CarPlay 意外断开或干扰掉线时自动退避重连",
                description = "开启后在短时干扰掉线时自动按 2s → 30s 退避重连，避免一直停在假等待界面；若已开启多手机降级则优先服从多手机调度。",
                checked = prefs.autoReconnect,
                group = ProjectionToggleOption.GROUP_GENERAL,
            ),
            ProjectionToggleOption(
                id = TOGGLE_HEVC,
                title = "HEVC (H.265) 画面编码",
                summary = "同等画质下无线带宽更省、地图文字更锐利（老车机不支持可关闭）",
                description = "开启后向 iPhone 声明支持 H.265 硬件解码，适合中新款车机；若出现黑屏或花屏请关闭后重连。",
                checked = prefs.hevcEnabled,
                group = ProjectionToggleOption.GROUP_GENERAL,
            ),
            ProjectionToggleOption(
                id = TOGGLE_NAV_AUDIO_FOCUS,
                title = "导航播报压低原车音频",
                summary = "听原车收音机或音乐时，CarPlay 导航语音自动压低背景音量",
                description = "开启后导航提示音会向车机申请短时可压低音频焦点（AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK）；重新连接生效。",
                checked = prefs.navAudioFocus,
                group = ProjectionToggleOption.GROUP_GENERAL,
            ),
            ProjectionToggleOption(
                id = TOGGLE_GPS_FORWARDING,
                title = "车机高精度 GPS 定位转发",
                summary = "将车机外置天线 GPS 位置实时转发给 iPhone 导航（需精确定位权限）",
                description = "贴有金属隔热膜或隧道高架桥场景下显著改善 iPhone 导航漂移；开启后重新连接生效。",
                checked = prefs.gpsForwarding,
                group = ProjectionToggleOption.GROUP_GENERAL,
            ),
            ProjectionToggleOption(
                id = TOGGLE_PHONE_AUDIO_ROUTE,
                title = "车机原厂通话通道（减回声）",
                summary = "来电时通过系统 Telecom 通话态走车机自带硬件回声消除（Android 8+）",
                description = "部分车机 CarPlay 通话对方听到回声时开启此项，将通话音频交给车机原厂通话通道处理；若车机不支持会自动安全回退。",
                checked = BydOutputSettings.phoneAudioRoute(appContext),
                group = ProjectionToggleOption.GROUP_GENERAL,
            ),
            ProjectionToggleOption(
                id = TOGGLE_AUTO_APPEARANCE,
                title = "声明自动深浅色外观",
                summary = "向 iPhone 声明支持自动日夜模式切换（部分元 Plus / 哈曼车机不跟随时可关闭）",
                description = "默认开启以兼容绝大多数车机；若发现切换车机日夜主题时 CarPlay 界面不跟随变化，关闭此项后重连即可。",
                checked = prefs.autoAppearance,
                group = ProjectionToggleOption.GROUP_GENERAL,
            ),
        )
        if (BydOutputSettings.available(appContext)) {
            list += ProjectionToggleOption(
                id = TOGGLE_BYD_NAV_OUTPUT,
                title = "导航投射比亚迪 HUD 与仪表盘",
                summary = "同步 CarPlay 转向箭头图标、距离与路名（DiLink 4/5 免 ADB）",
                description = "开启后，使用苹果地图、高德等 CarPlay 导航时自动同步至比亚迪原车仪表与挡风玻璃 HUD（含完整转向图标），实时生效。",
                checked = BydOutputSettings.enabled(appContext),
                note = BydOutputSettings.receiverSummary(appContext),
                noteWarn = false,
                group = ProjectionToggleOption.GROUP_BYD,
            )
        }
        return list
    }

    override fun setFeatureToggle(toggleId: String, enabled: Boolean) {
        when (toggleId) {
            TOGGLE_SMOOTH_VIDEO -> {
                prefs.smoothVideo = enabled
                Log.i(TAG, "CarPlay 平滑渲染节拍设为：${if (enabled) "开" else "关"}")
            }
            TOGGLE_AUTO_RECONNECT -> {
                prefs.autoReconnect = enabled
                if (!enabled) synchronized(lock) { cancelRetryLocked() }
                Log.i(TAG, "CarPlay 无线断线自动重连设为：${if (enabled) "开" else "关"}")
            }
            TOGGLE_HEVC -> {
                prefs.hevcEnabled = enabled
                Log.i(TAG, "CarPlay HEVC 编码设为：${if (enabled) "开" else "关"}")
            }
            TOGGLE_NAV_AUDIO_FOCUS -> {
                prefs.navAudioFocus = enabled
                Log.i(TAG, "CarPlay 导航播报压低原车音频设为：${if (enabled) "开" else "关"}")
            }
            TOGGLE_GPS_FORWARDING -> {
                prefs.gpsForwarding = enabled
                Log.i(TAG, "CarPlay 车机高精度 GPS 转发设为：${if (enabled) "开" else "关"}")
            }
            TOGGLE_PHONE_AUDIO_ROUTE -> {
                BydOutputSettings.setPhoneAudioRoute(appContext, enabled)
                Log.i(TAG, "CarPlay 车机原厂通话通道设为：${if (enabled) "开" else "关"}")
            }
            TOGGLE_AUTO_APPEARANCE -> {
                prefs.autoAppearance = enabled
                Log.i(TAG, "CarPlay 自动深浅色外观声明设为：${if (enabled) "开" else "关"}")
            }
            TOGGLE_BYD_NAV_OUTPUT -> {
                BydOutputSettings.setEnabled(appContext, enabled)
                BydNavigationOutputs.navigationOutputChanged(enabled)
                Log.i(TAG, "CarPlay 比亚迪 HUD/仪表导航输出设为：${if (enabled) "开" else "关"}")
            }
            TOGGLE_BYD_CLUSTER_SONG -> {
                BydOutputSettings.setClusterSong(appContext, enabled)
                BydNavigationOutputs.clusterSongChanged(enabled)
                Log.i(TAG, "CarPlay 比亚迪仪表歌名输出设为：${if (enabled) "开" else "关"}")
            }
        }
        emitState(currentState)
    }

    override fun requiredPermissions(): List<String> {
        val perms = mutableListOf<String>()
        val wireless = prefs.modeId != CarPlayPreferences.MODE_WIRED_USB
        if (wireless) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                perms += Manifest.permission.BLUETOOTH_CONNECT
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms += Manifest.permission.NEARBY_WIFI_DEVICES
            } else {
                // Android 12/12L 强制要求 ACCESS_FINE_LOCATION 与 ACCESS_COARSE_LOCATION 同框申请，否则静默拒绝。
                perms += Manifest.permission.ACCESS_FINE_LOCATION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    perms += Manifest.permission.ACCESS_COARSE_LOCATION
                }
            }
        }
        if (prefs.gpsForwarding && Manifest.permission.ACCESS_FINE_LOCATION !in perms) {
            perms += Manifest.permission.ACCESS_FINE_LOCATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && Manifest.permission.ACCESS_COARSE_LOCATION !in perms) {
                perms += Manifest.permission.ACCESS_COARSE_LOCATION
            }
        }
        if (sessionOptions.micEnabled) {
            perms += Manifest.permission.RECORD_AUDIO
        }
        return perms
    }

    override fun prepareConsentIntent(hostContext: Any): Any? {
        if (prefs.modeId != CarPlayPreferences.MODE_WIRED_USB) return null
        val ctx = hostContext as? Context ?: appContext
        return runCatching { VpnService.prepare(ctx) }.getOrNull()
    }

    override fun updateDisplaySize(widthPx: Int, heightPx: Int) {
        if (widthPx > 0 && heightPx > 0) {
            sessionOptions = sessionOptions.copy(widthPx = widthPx, heightPx = heightPx)
        }
    }

    override fun onDisplayConfigurationChanged(widthPx: Int, heightPx: Int) {
        if (widthPx <= 0 || heightPx <= 0) return
        val prev = sessionOptions
        val prevPortrait = prev.heightPx > prev.widthPx
        val nextPortrait = heightPx > widthPx
        sessionOptions = prev.copy(widthPx = widthPx, heightPx = heightPx)
        if (prevPortrait != nextPortrait && sessionActive) {
            Log.i(TAG, "检测到车机横竖屏切换（${prev.widthPx}x${prev.heightPx} -> ${widthPx}x${heightPx}），下次重连将按新比例协商画布")
        }
    }

    override fun updateSessionOptions(options: ProjectionSessionOptions) {
        sessionOptions = options
        val micGranted = options.micEnabled && ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        appContext.getSharedPreferences(CARPLAY_AIRPLAY_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CAR_MUSIC_LINK_DROP, options.dropCarBluetoothMusic)
            .putBoolean(KEY_CAR_CALL_LINK_DROP, options.dropCarBluetoothMusic && options.dropCarBluetoothCall && micGranted)
            // 严格与宿主「暂停车机 Wi-Fi 扫描」开关对齐，不再私自通过 ADB 修改车机扫描策略。
            .putBoolean(KEY_WIFI_DIRECT_SCAN_PAUSE, options.wifiScanPauseEnabled)
            .apply()
        BydOutputSettings.setClusterSong(appContext, options.bydClusterSong)
        BydNavigationOutputs.clusterSongChanged(options.bydClusterSong)
    }

    override fun setNightMode(night: Boolean) {
        val prev = sessionOptions.nightMode
        sessionOptions = sessionOptions.copy(nightMode = night)
        val session = activeSession ?: return
        if (prev == night && sessionActive) return
        controlWorker.execute {
            runCatching {
                val sent = session.setNightMode(night)
                Log.i(TAG, "实时同步 CarPlay 昼夜模式：nightMode=$night，下发=$sent")
            }.onFailure {
                Log.w(TAG, "同步 CarPlay 昼夜模式失败：${it.message}")
            }
        }
    }

    override fun attachSurface(surface: Any?) {
        val next = surface as? Surface
        val prev: Surface?
        val sink: AndroidMediaSink?
        synchronized(lock) {
            prev = attachedSurface
            if (next === prev) return
            attachedSurface = next
            sink = mediaSink
        }
        if (sink == null) return
        runCatching {
            if (next != null) {
                sink.setSurface(MAIN_SCREEN_TYPE, next)
                sink.refreshPicture(MAIN_SCREEN_TYPE)
            } else if (prev != null) {
                // 必须等待解码器线程完成 detach 并切回离屏占位 Surface 后再返回 SurfaceDestroyed，
                // 否则 MediaCodec 仍挂在已销毁的 nativeWindow 上会报 err -19 或 The surface has been released。
                sink.beginSurfaceDetach(prev, parkMain = true).await()
            }
        }.onFailure {
            Log.w(TAG, "切换 CarPlay 渲染 Surface 失败：${it.message}")
        }
    }

    override fun recoverOnAppStart() {
        runCatching { WifiScanPause.restoreIfNeeded(appContext) }
            .onFailure { Log.w(TAG, "CarPlay 启动恢复 Wi-Fi 扫描暂停状态异常：${it.message}") }
    }

    override fun onTaskRemoved() {
        runCatching { BydNavigationOutputs.endNow() }
        runCatching { PhoneAudioRoute.carPlayCall(false) }
    }

    override fun addStateListener(listener: (ProjectionBackendState) -> Unit) {
        synchronized(lock) { listeners += listener }
    }

    override fun removeStateListener(listener: (ProjectionBackendState) -> Unit) {
        synchronized(lock) { listeners -= listener }
    }

    override fun start() {
        if (!prefs.enabled) {
            emitState(
                currentState.copy(
                    phase = ProjectionPhase.IDLE,
                    statusDetail = "CarPlay 扩展已熔断关闭，请在「设置 → 扩展协议」中开启",
                    errorMessage = null,
                ),
            )
            return
        }
        mfiResult = CarPlayStorage.ensureOfflineMfiReady(appContext)
        if (mfiResult.isFailure) {
            val msg = "CarPlay 服务组件未就绪，无法启动"
            Log.w(TAG, "$msg：${mfiResult.exceptionOrNull()?.message ?: "组件缺失"}")
            emitState(
                ProjectionBackendState(
                    protocolId = PROTOCOL.id,
                    phase = ProjectionPhase.IDLE,
                    attempt = currentState.attempt,
                    statusDetail = "服务未就绪",
                    errorMessage = msg,
                ),
            )
            return
        }

        val startGen = synchronized(lock) {
            cancelRetryLocked()
            cancelPresenceGateLocked()
            consecutiveRetries = 0
            generation.incrementAndGet()
        }
        val mode = prefs.modeId
        if (mode == CarPlayPreferences.MODE_WIRED_USB) {
            launchNewGeneration(detail = "正在初始化 CarPlay…", expectedGen = startGen)
            return
        }
        // 在等待蓝牙结果时也要让宿主能停止本轮启动或切换协议。
        updateStateIfGen(startGen) { cur ->
            if (cur.isActive) cur else cur.copy(
                phase = ProjectionPhase.PREPARING,
                statusDetail = "正在检查 iPhone 蓝牙连接…",
                errorMessage = null,
            )
        }
        // ServiceListener 由主线程回调，等待 profile 代理必须在后台执行。
        controlWorker.execute {
            if (generation.get() != startGen || !prefs.enabled) return@execute
            when (val decision = evaluateWirelessPresenceGate()) {
                is WirelessPresenceGatePolicy.Decision.WaitForIphone -> {
                    enterWirelessPresenceWait(decision.statusDetail, expectedGen = startGen)
                }
                is WirelessPresenceGatePolicy.Decision.ProceedImmediately -> {
                    Log.i(TAG, "无线 CarPlay 触发门控放行：${decision.reason}")
                    launchNewGeneration(detail = "正在初始化 CarPlay…", expectedGen = startGen)
                }
            }
        }
    }

    private fun enterWirelessPresenceWait(detail: String, expectedGen: Int) {
        val waitGen = synchronized(lock) {
            if (generation.get() != expectedGen || !prefs.enabled) return
            cancelRetryLocked()
            cancelPresenceGateLocked()
            generation.incrementAndGet()
        }
        teardownControllerOnly(waitGen)
        Log.i(TAG, "无线 CarPlay 进入 iPhone 蓝牙在场门控等待（不空跑热点、不消耗退避次数）：$detail")
        updateStateIfGen(waitGen) { cur ->
            cur.copy(
                phase = ProjectionPhase.WAITING,
                statusDetail = detail,
                errorMessage = null,
                mediaAudioActive = false,
                suggestWiredFallback = false,
                view = cur.view.copy(firstFrame = false),
            )
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
                controlWorker.execute { checkWirelessPresenceWhileWaiting(waitGen) }
            }
        }
        synchronized(lock) {
            if (generation.get() != waitGen) return
            runCatching {
                ContextCompat.registerReceiver(
                    appContext,
                    receiver,
                    IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED),
                    ContextCompat.RECEIVER_EXPORTED,
                )
                presenceReceiver = receiver
            }
            presencePollTask = retryScheduler.scheduleWithFixedDelay(
                { checkWirelessPresenceWhileWaiting(waitGen) },
                PRESENCE_POLL_MS,
                PRESENCE_POLL_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun checkWirelessPresenceWhileWaiting(waitGen: Int) {
        if (generation.get() != waitGen || !prefs.enabled) return
        val decision = evaluateWirelessPresenceGate()
        if (decision is WirelessPresenceGatePolicy.Decision.ProceedImmediately) {
            synchronized(lock) {
                if (generation.get() != waitGen || !prefs.enabled) return
                cancelPresenceGateLocked()
                consecutiveRetries = 0
            }
            Log.i(TAG, "检测到 iPhone 蓝牙就绪，立即放行连接：${decision.reason}")
            launchNewGeneration(detail = "检测到 iPhone 蓝牙已连接，正在发起 CarPlay…", expectedGen = waitGen)
        }
    }

    @SuppressLint("MissingPermission")
    private fun evaluateWirelessPresenceGate(): WirelessPresenceGatePolicy.Decision {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return WirelessPresenceGatePolicy.evaluate(
                WirelessPresenceGatePolicy.Snapshot(
                    bluetoothEnabled = true,
                    bondedIphoneCount = 0,
                    connectedIphoneCount = 0,
                    explicitTargetAddress = sessionOptions.preferredBluetoothAddress,
                    explicitTargetConnected = false,
                    permissionMissing = true,
                ),
            )
        }
        val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            return WirelessPresenceGatePolicy.evaluate(
                WirelessPresenceGatePolicy.Snapshot(
                    bluetoothEnabled = false,
                    bondedIphoneCount = 0,
                    connectedIphoneCount = 0,
                    explicitTargetAddress = sessionOptions.preferredBluetoothAddress,
                    explicitTargetConnected = false,
                ),
            )
        }
        val targetAddr = sessionOptions.preferredBluetoothAddress?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.US)
        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        // 先尝试通过反射 isConnected() 判定在线设备；若车机 ROM 屏蔽反射返回全 false，则通过实际已连接的 A2DP_SINK/HFP_CLIENT 代理精确获取在线 MAC 集合。
        val connectedMacs = HashSet<String>()
        for (dev in bonded) {
            val addr = runCatching { dev.address }.getOrNull()?.uppercase(Locale.US) ?: continue
            if (isBluetoothDeviceConnectedFast(dev)) connectedMacs += addr
        }
        if (connectedMacs.isEmpty() && bonded.isNotEmpty()) {
            connectedMacs.addAll(queryConnectedSinkMacsFast(adapter))
        }
        var bondedIphoneCount = 0
        var connectedIphoneCount = 0
        var targetConnected = false
        var anyUnknownConnectedDevice = false
        for (dev in bonded) {
            val addr = runCatching { dev.address }.getOrNull()?.uppercase(Locale.US)
            val name = runCatching { dev.name }.getOrNull().orEmpty()
            val uuids = runCatching { dev.uuids }.getOrNull()
            val hasIap2Uuid = uuids?.any { it.uuid.toString().equals(IAP2_IPHONE_UUID, ignoreCase = true) } == true
            val isIphone = hasIap2Uuid || name.contains("iphone", ignoreCase = true) || name.contains("apple", ignoreCase = true)
            val isLikelyAndroidHuawei = name.contains("huawei", ignoreCase = true) ||
                name.contains("honor", ignoreCase = true) ||
                name.contains("华为", ignoreCase = true) ||
                name.contains("荣耀", ignoreCase = true)
            val connected = addr != null && addr in connectedMacs
            if (isIphone) {
                bondedIphoneCount++
                if (connected) connectedIphoneCount++
            } else if (connected && uuids == null && !isLikelyAndroidHuawei) {
                // 兼容被车主改成自定义中文名且开机初期 UUID 尚未缓存的 iPhone，避免误卡门控。
                anyUnknownConnectedDevice = true
            }
            if (targetAddr != null && addr == targetAddr && connected) {
                targetConnected = true
            }
        }
        if (connectedIphoneCount == 0 && targetAddr == null && anyUnknownConnectedDevice) {
            connectedIphoneCount = 1
        }
        return WirelessPresenceGatePolicy.evaluate(
            WirelessPresenceGatePolicy.Snapshot(
                bluetoothEnabled = true,
                bondedIphoneCount = bondedIphoneCount,
                connectedIphoneCount = connectedIphoneCount,
                explicitTargetAddress = targetAddr,
                explicitTargetConnected = targetConnected,
            ),
        )
    }

    // The framework's state annotation is also applied to the hidden sink profile argument by lint.
    @SuppressLint("MissingPermission", "WrongConstant")
    private fun queryConnectedSinkMacsFast(adapter: BluetoothAdapter): Set<String> {
        val result = HashSet<String>()
        for (profile in intArrayOf(PROFILE_A2DP_SINK, PROFILE_HEADSET_CLIENT)) {
            val stateConnected = runCatching {
                adapter.getProfileConnectionState(profile) == BluetoothProfile.STATE_CONNECTED
            }.getOrDefault(false)
            if (!stateConnected) continue
            val latch = CountDownLatch(1)
            val profileMacs = AtomicReference<List<String>>(emptyList())
            val listener = object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profileId: Int, proxy: BluetoothProfile) {
                    try {
                        profileMacs.set(proxy.connectedDevices.orEmpty().mapNotNull { device ->
                            runCatching { device.address }.getOrNull()?.uppercase(Locale.US)
                        })
                    } catch (_: Throwable) {
                    } finally {
                        runCatching { adapter.closeProfileProxy(profileId, proxy) }
                        latch.countDown()
                    }
                }

                override fun onServiceDisconnected(profileId: Int) {
                    latch.countDown()
                }
            }
            if (runCatching { adapter.getProfileProxy(appContext, listener, profile) }.getOrDefault(false)) {
                try {
                    if (latch.await(800L, TimeUnit.MILLISECONDS)) result.addAll(profileMacs.get())
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        return result
    }

    private fun isBluetoothDeviceConnectedFast(device: BluetoothDevice): Boolean = try {
        val method = BluetoothDevice::class.java.getMethod("isConnected")
        method.invoke(device) as? Boolean == true
    } catch (_: Throwable) {
        false
    }

    private fun cancelPresenceGateLocked() {
        presencePollTask?.cancel(false)
        presencePollTask = null
        val r = presenceReceiver
        presenceReceiver = null
        if (r != null) {
            runCatching { appContext.unregisterReceiver(r) }
        }
    }

    private fun launchNewGeneration(detail: String, expectedGen: Int) {
        val gen = synchronized(lock) {
            if (generation.get() != expectedGen || !prefs.enabled) return
            generation.incrementAndGet()
        }
        teardownAndTransition(
            nextPhase = ProjectionPhase.PREPARING,
            detail = detail,
            awaitIdleAfterTeardown = false,
            expectedGen = gen,
        )
        // 在 teardownWorker 上与旧会话清理严格串行执行新会话启动，杜绝旧控制器异步 detach() 误杀新会话 VPN/AudioFocus/Surface。
        teardownWorker.execute {
            if (generation.get() != gen) return@execute
            startSerialized(gen)
        }
    }

    private fun startSerialized(gen: Int) {
        try {
            val mode = prefs.modeId
            val wireless = mode != CarPlayPreferences.MODE_WIRED_USB
            val hotspotMode = when (mode) {
                CarPlayPreferences.MODE_WIRELESS_LOH -> WirelessHotspotMode.LOCAL_ONLY_HOTSPOT
                else -> WirelessHotspotMode.WIFI_P2P
            }
            val identity = CarPlayStorage.loadOrCreateIdentity(appContext)
            val deviceId = CarPlayStorage.deviceId(identity)
            val compactId = deviceId.replace(":", "")
            val hostMac = deviceId.split(":").map { it.toInt(16).toByte() }.toByteArray()
            val realBtMac = readLocalBluetoothMac(appContext) ?: deviceId
            val opts = sessionOptions
            var (videoW, videoH) = CarPlayBackendHelpers.negotiatedSize(opts)
            val weakWifi = runCatching {
                (appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                    ?.connectionInfo?.rssi?.takeIf { it in -126..-1 }?.let { it <= -80 }
            }.getOrNull() == true
            if (weakWifi && maxOf(videoW, videoH) > 1280) {
                // 弱信号时把分辨率压到 720p 级别，和 HiCar 的弱信号降档保持同一策略。
                val scale = 1280f / maxOf(videoW, videoH)
                videoW = (videoW * scale).toInt().coerceAtLeast(640)
                videoH = (videoH * scale).toInt().coerceAtLeast(360)
            }
            val (widthMm, heightMm) = CarPlayBackendHelpers.physicalMm(videoW, videoH, opts.dpi)
            // 接入手车硬件/实测档位：LOW 或未允许 60fps 时封顶 30fps；弱 Wi-Fi 再压到 30fps。
            val tierMaxFps = ActiveDeviceTier.effectiveMaxFpsFor()
            val targetFps = minOf(opts.fps.takeIf { it in 24..60 } ?: 60, tierMaxFps, if (weakWifi) 30 else 60)
            Log.i(
                TAG,
                "CarPlay 画质预算：tier=${ActiveDeviceTier.effectiveTier.label}，allow60=${ActiveDeviceTier.allow60Fps}，" +
                    "weakWifi=$weakWifi，分辨率=${videoW}x$videoH，fps=$targetFps",
            )

            val gpsPermGranted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
            val enableGps = forwardsVehicleLocation && gpsPermGranted
            val locationProvider = if (enableGps) {
                runCatching { AndroidCarPlayLocationProvider(appContext) }.getOrNull()
            } else {
                null
            }
            val actualGpsEnabled = enableGps && locationProvider != null

            val targetBtAddr = opts.preferredBluetoothAddress
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.uppercase(Locale.US)

            val bandResolution = if (wireless) {
                WifiFiveGhzProbe.resolveBand(appContext, opts.wifiBandPreference)
            } else {
                null
            }
            val p2pChannel = if (!wireless || bandResolution == null) {
                WifiP2pChannels.AUTO
            } else {
                when (ProjectionWifiBand.sanitize(opts.wifiBandPreference)) {
                    ProjectionWifiBand.BAND_2_4_GHZ -> WifiP2pChannels.AUTO_2_4_GHZ
                    ProjectionWifiBand.BAND_5_GHZ ->
                        if (bandResolution.band == WifiBand.GHZ_5) WifiP2pChannels.AUTO_5_GHZ else WifiP2pChannels.AUTO_2_4_GHZ
                    else ->
                        if (bandResolution.band == WifiBand.GHZ_5) WifiP2pChannels.AUTO else WifiP2pChannels.AUTO_2_4_GHZ
                }
            }
            if (wireless) {
                Log.i(
                    TAG,
                    "CarPlay 无线频段配置：统一偏好=${opts.wifiBandPreference}，解析频段=${bandResolution?.band?.label}，P2P信道策略=$p2pChannel",
                )
            }

            val runtimeConfig = CarPlayRuntimeConfig(
                mfiTarget = MfiTarget.LOCAL,
                identification = Iap2IdentificationConfig(
                    name = "CarO CarPlay",
                    modelIdentifier = "CarO",
                    manufacturer = "CarO",
                    serialNumber = "CARO-$compactId",
                    firmwareVersion = "1.0.0",
                    hardwareVersion = "1.0",
                    carPlayUsbInterfaceNumber = 3,
                    locationInformationEnabled = actualGpsEnabled,
                ),
                label = "CarO",
                hostName = "caro-${compactId.lowercase()}",
                hostMac = hostMac,
                transport = if (wireless) CarPlayTransport.WIRELESS else CarPlayTransport.WIRED,
                wirelessHotspotMode = hotspotMode,
                wirelessBluetoothDeviceAddress = targetBtAddr,
                wifiP2pPreferredChannel = p2pChannel,
                locationReportingEnabled = actualGpsEnabled,
            )

            val micGranted = opts.micEnabled && ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED

            val airPlayConfig = AirPlayConfig(
                deviceName = "CarO CarPlay",
                deviceId = deviceId,
                btMac = realBtMac,
                sourceVersion = "950.7.1",
                main = AirPlayDisplayConfig(
                    widthPixels = videoW,
                    heightPixels = videoH,
                    widthPhysicalMm = widthMm,
                    heightPhysicalMm = heightMm,
                    fps = targetFps,
                ),
                hevc = prefs.hevcEnabled,
                disableAudioOutput = !opts.audioOutputEnabled,
                microphone = micGranted,
                manufacturer = "CarO",
                model = "CarO",
                oemLabel = "CarO",
                mainBufferedAudio = wireless,
                mediaSeekKeys = opts.mediaKeysEnabled,
                declareAutomaticAppearance = prefs.autoAppearance,
            ).forTransport(wireless)

            // 同步宿主共享音频参数（导航流类型、缓冲延迟、导航压低原车音频焦点）与流畅解码参数。
            val pacingDelayMs = if (prefs.smoothVideo) 40 + 3000 / targetFps else 0
            val navStreamType = opts.audioNavigationStream.takeIf { it >= 0 }
                ?: AudioChannelMapper.DEFAULT_NAVIGATION_STREAM_TYPE
            val mediaBufMs = if (opts.audioDelayMillis > 0) {
                opts.audioDelayMillis.coerceIn(20, 400)
            } else {
                MediaAudioBuffer.DEFAULT_MILLIS
            }
            val initialSurface = synchronized(lock) { attachedSurface }
            val sink = AndroidMediaSink(
                surface = initialSurface,
                videoWidth = videoW,
                videoHeight = videoH,
                audioFocusEnabled = opts.audioOutputEnabled,
                audioFocusAutoYield = true,
                context = appContext,
                navigationStreamType = navStreamType,
                mediaBufferMillis = mediaBufMs,
                callBufferMillis = MediaAudioBuffer.callMillis(wireless),
                onAudioDiagnostic = { line -> Log.i(TAG, "[音频] $line") },
                onMediaAudioChanged = { active ->
                    updateStateIfGen(gen) { cur -> if (cur.mediaAudioActive == active) cur else cur.copy(mediaAudioActive = active) }
                },
                videoPacingDelayMillis = pacingDelayMs,
                mainVideoFrameRate = targetFps,
                vendorLowLatencyDecoder = true,
                mtkDecoderTuningEnabled = true,
                navigationPromptAudioFocus = prefs.navAudioFocus && opts.audioOutputEnabled,
            )
            val mediaEngine = CarPlayMediaEngine(
                sink = sink,
                microphoneEnabled = micGranted,
            )
            val pairings = CarPlayStorage.loadPairingStore(appContext)

            val sessionListener = object : AirPlaySessionListener {
                override val wantsTrace: Boolean = false

                override fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {
                    val peerBt = currentConnectedBt(targetBtAddr)
                    updateStateIfGen(gen) { cur ->
                        cur.copy(
                            deviceName = info.name.takeIf { n -> n.isNotBlank() } ?: cur.deviceName,
                            bluetoothAddress = peerBt ?: cur.bluetoothAddress,
                        )
                    }
                }

                override fun onSessionActive(session: AirPlaySession) {
                    val peerBt = currentConnectedBt(targetBtAddr)
                    val initialNight = sessionOptions.nightMode
                    val accepted = updateStateIfGen(gen, onMatchLocked = {
                        activeSession = session
                        sessionActive = true
                        if (sessionStartedElapsedMs == 0L) {
                            sessionStartedElapsedMs = SystemClock.elapsedRealtime()
                        }
                        cancelRetryLocked()
                    }) { cur ->
                        val nextAttempt = if (cur.phase != ProjectionPhase.PROJECTING) cur.attempt + 1 else cur.attempt
                        cur.copy(
                            phase = ProjectionPhase.PROJECTING,
                            attempt = nextAttempt,
                            bluetoothAddress = peerBt ?: cur.bluetoothAddress,
                            statusDetail = "CarPlay 投屏中",
                            errorMessage = null,
                            view = ProjectionViewState(
                                videoWidth = videoW,
                                videoHeight = videoH,
                                firstFrame = cur.view.firstFrame,
                                fullScreen = opts.fullScreen,
                            ),
                        )
                    }
                    if (!accepted) return
                    controlWorker.execute {
                        runCatching {
                            val sent = session.setNightMode(initialNight)
                            Log.i(TAG, "CarPlay 会话建立后同步昼夜模式：nightMode=$initialNight，下发=$sent")
                        }.onFailure {
                            Log.w(TAG, "初始化 CarPlay 昼夜模式失败：${it.message}")
                        }
                    }
                    Log.i(TAG, "CarPlay 会话已激活（${session.host}）")
                }

                override fun onVideoFrameRendered(session: AirPlaySession) {
                    val peerBt = currentConnectedBt(targetBtAddr)
                    updateStateIfGen(gen, onMatchLocked = {
                        sessionActive = true
                        if (sessionStartedElapsedMs == 0L) {
                            sessionStartedElapsedMs = SystemClock.elapsedRealtime()
                        }
                    }) { cur ->
                        if (cur.view.firstFrame && cur.phase == ProjectionPhase.PROJECTING) return@updateStateIfGen cur
                        val nextAttempt = if (cur.phase != ProjectionPhase.PROJECTING) cur.attempt + 1 else cur.attempt
                        cur.copy(
                            phase = ProjectionPhase.PROJECTING,
                            attempt = nextAttempt,
                            bluetoothAddress = peerBt ?: cur.bluetoothAddress,
                            statusDetail = "CarPlay 投屏中",
                            view = cur.view.copy(
                                videoWidth = videoW,
                                videoHeight = videoH,
                                firstFrame = true,
                                fullScreen = opts.fullScreen,
                            ),
                        )
                    }
                }

                override fun onSessionEnded(session: AirPlaySession) {
                    val lastedMs: Long
                    synchronized(lock) {
                        if (generation.get() != gen) return
                        if (activeSession != null && activeSession !== session) return
                        activeSession = null
                        lastedMs = if (sessionStartedElapsedMs > 0L) {
                            SystemClock.elapsedRealtime() - sessionStartedElapsedMs
                        } else {
                            0L
                        }
                        sessionStartedElapsedMs = 0L
                        sessionActive = false
                        activeSeekButton = 0
                    }
                    Log.i(TAG, "CarPlay 会话已结束（持续 ${lastedMs / 1000}s，无线=$wireless）")
                    if (wireless) {
                        if (lastedMs >= CarPlayBackendHelpers.STABLE_SESSION_RESET_MS) {
                            synchronized(lock) { consecutiveRetries = 0 }
                        }
                        val allowAutoRetry = prefs.autoReconnect && !sessionOptions.disableInternalAutoReconnect
                        if (allowAutoRetry && scheduleWirelessRetry(gen, "iPhone 连接已断开")) {
                            return
                        }
                        // 不重连时必须彻底释放热点与互斥锁，绝不永久滞留在假 WAITING 状态锁死 HiCar。
                        teardownAndTransition(
                            nextPhase = ProjectionPhase.IDLE,
                            detail = "iPhone 已断开连接",
                            awaitIdleAfterTeardown = true,
                            expectedGen = gen,
                        )
                    } else {
                        updateStateIfGen(gen) { cur ->
                            cur.copy(
                                phase = ProjectionPhase.WAITING,
                                statusDetail = "iPhone 已断开，请重新插拔数据线连接",
                                view = cur.view.copy(firstFrame = false),
                            )
                        }
                    }
                }

                override fun onTransportError(message: String) {
                    val localized = CarPlayBackendHelpers.localizeError(message)
                    Log.w(TAG, "CarPlay 传输异常：$message -> $localized")
                    val isVpnRevoked = "虚拟网卡" in localized || "vpn" in message.lowercase()
                    if (isVpnRevoked) {
                        teardownAndTransition(
                            nextPhase = ProjectionPhase.IDLE,
                            detail = "虚拟网卡授权已撤销",
                            error = localized,
                            awaitIdleAfterTeardown = true,
                            expectedGen = gen,
                        )
                    } else {
                        updateStateIfGen(gen) { it.copy(errorMessage = localized) }
                    }
                }

                override fun onDebugLog(message: String) {
                    Log.i(TAG, message)
                }
            }

            val nextController = CarPlayController(
                context = appContext,
                config = runtimeConfig,
                airPlayConfig = airPlayConfig,
                identity = identity,
                pairings = pairings,
                listener = sessionListener,
                media = mediaEngine,
                reportStatus = { status ->
                    if (wireless && status is CarPlayStatus.Failed) {
                        controlWorker.execute { onControllerStatus(gen, status, videoW, videoH, wireless) }
                    } else {
                        onControllerStatus(gen, status, videoW, videoH, wireless)
                    }
                },
                loadPairRecord = { key -> CarPlayStorage.loadLockdownRecord(appContext, key) },
                loadNewestPairRecord = { CarPlayStorage.loadNewestLockdownRecord(appContext) },
                savePairRecord = { record -> CarPlayStorage.saveLockdownRecord(appContext, record) },
                clearPairRecord = { key -> CarPlayStorage.clearLockdownRecord(appContext, key) },
                locationProvider = locationProvider,
            )

            val startupSurfaceDetach: AndroidMediaSink.SurfaceDetach?
            synchronized(lock) {
                if (generation.get() != gen) {
                    runCatching { nextController.close() }
                    runCatching { sink.close() }
                    return
                }
                val latestSurface = attachedSurface
                // 在发布 sink 前对账，避免随后的 attachSurface 被启动时的快照覆盖。
                startupSurfaceDetach = reconcileStartupSurface(sink, initialSurface, latestSurface)
                mediaSink = sink
                controller = nextController
            }
            startupSurfaceDetach?.await()
            nextController.start()
            Log.i(
                TAG,
                "CarPlay 扩展已启动：模式=$mode，协商画面=${videoW}x${videoH}，HEVC=${prefs.hevcEnabled}，GPS=$actualGpsEnabled，目标蓝牙=${targetBtAddr ?: "自动"}",
            )
        } catch (t: Throwable) {
            Log.w(TAG, "启动 CarPlay 扩展失败，已安全隔离：${t.javaClass.simpleName}：${t.message}")
            teardownAndTransition(
                nextPhase = ProjectionPhase.IDLE,
                detail = "启动失败",
                error = CarPlayBackendHelpers.localizeError(t.message ?: t.javaClass.simpleName),
                awaitIdleAfterTeardown = true,
                expectedGen = gen,
            )
        }
    }

    override fun stop() {
        val gen = synchronized(lock) {
            cancelRetryLocked()
            cancelPresenceGateLocked()
            consecutiveRetries = 0
            generation.incrementAndGet()
        }
        activeSeekButton = 0
        teardownAndTransition(
            nextPhase = ProjectionPhase.IDLE,
            detail = "已停止",
            awaitIdleAfterTeardown = true,
            expectedGen = gen,
        )
    }

    override fun sendInput(input: ProjectionInput) {
        val active = synchronized(lock) { controller } ?: return
        runCatching {
            when (input) {
                is ProjectionInput.Touch -> {
                    // ProjectionSurface 已关闭 CarPlay 非缓冲触摸（Android VSync 已合帧），CarPlayController 内部也有 PendingMove 合并，
                    // 不再做硬丢点节流，彻底消除 60Hz 拖动掉帧与松手前丢末点问题。
                    val w = input.width.coerceAtLeast(1).toDouble()
                    val h = input.height.coerceAtLeast(1).toDouble()
                    val down = input.action != ProjectionInput.Touch.Action.UP
                    val contacts = input.points.map { pt ->
                        AirPlayContact(
                            id = pt.id,
                            x = (pt.x / w).coerceIn(0.0, 1.0),
                            y = (pt.y / h).coerceIn(0.0, 1.0),
                            down = down,
                        )
                    }
                    active.sendTouch(contacts)
                }
                is ProjectionInput.Key -> {
                    val isDown = input.action == ProjectionInput.Key.Action.DOWN
                    when (input.keyCode) {
                        // 比亚迪等车机常按自身状态误发 PLAY 或 PAUSE，统一走 PLAY_PAUSE 切换更可靠。
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_PLAY,
                        KeyEvent.KEYCODE_MEDIA_PAUSE,
                        -> if (isDown) active.sendMediaButton(CarPlayMediaButton.PLAY_PAUSE)
                        KeyEvent.KEYCODE_MEDIA_STOP -> if (isDown) active.sendMediaButton(CarPlayMediaButton.PAUSE)
                        KeyEvent.KEYCODE_MEDIA_NEXT -> if (isDown) active.sendMediaButton(CarPlayMediaButton.NEXT)
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> if (isDown) active.sendMediaButton(CarPlayMediaButton.PREVIOUS)
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                            if (isDown) {
                                activeSeekButton = CarPlayMediaButton.FAST_FORWARD
                                active.holdMediaButton(CarPlayMediaButton.FAST_FORWARD)
                            } else if (activeSeekButton == CarPlayMediaButton.FAST_FORWARD) {
                                activeSeekButton = 0
                                active.releaseMediaButton()
                            }
                        }
                        KeyEvent.KEYCODE_MEDIA_REWIND -> {
                            if (isDown) {
                                activeSeekButton = CarPlayMediaButton.REWIND
                                active.holdMediaButton(CarPlayMediaButton.REWIND)
                            } else if (activeSeekButton == CarPlayMediaButton.REWIND) {
                                activeSeekButton = 0
                                active.releaseMediaButton()
                            }
                        }
                        KeyEvent.KEYCODE_VOICE_ASSIST,
                        KeyEvent.KEYCODE_ASSIST,
                        -> if (isDown) active.requestSiri()
                        KeyEvent.KEYCODE_CALL,
                        KeyEvent.KEYCODE_HEADSETHOOK,
                        -> if (isDown) {
                            // 结合 iAP2 实时通话状态：来电振铃时接听，通话中/拨号中则一键挂断。
                            when (BydNavigationOutputs.currentCallPhase()) {
                                BydNavigationOutputs.CallPhase.ACTIVE,
                                BydNavigationOutputs.CallPhase.DIALING,
                                -> active.endCall()
                                else -> active.answerCall()
                            }
                        }
                        KeyEvent.KEYCODE_ENDCALL -> if (isDown) active.endCall()
                        KeyEvent.KEYCODE_DPAD_UP,
                        KeyEvent.KEYCODE_DPAD_LEFT,
                        -> if (isDown) active.sendKnob(AirPlayKnobState(wheel = -1), momentary = true)
                        KeyEvent.KEYCODE_DPAD_DOWN,
                        KeyEvent.KEYCODE_DPAD_RIGHT,
                        -> if (isDown) active.sendKnob(AirPlayKnobState(wheel = 1), momentary = true)
                        KeyEvent.KEYCODE_DPAD_CENTER,
                        KeyEvent.KEYCODE_ENTER,
                        -> active.sendKnob(AirPlayKnobState(select = isDown), momentary = false)
                        KeyEvent.KEYCODE_BACK -> active.sendKnob(AirPlayKnobState(back = isDown), momentary = false)
                    }
                }
                is ProjectionInput.Text -> Unit
            }
        }.onFailure {
            Log.w(TAG, "转发 CarPlay 输入失败：${it.message}")
        }
    }

    private fun onControllerStatus(
        gen: Int,
        status: CarPlayStatus,
        videoW: Int,
        videoH: Int,
        wireless: Boolean,
    ) {
        val isTerminal = status is CarPlayStatus.ControlEnded || status is CarPlayStatus.Failed
        synchronized(lock) {
            if (generation.get() != gen) return
            if (isTerminal) {
                sessionActive = false
                sessionStartedElapsedMs = 0L
                activeSeekButton = 0
            } else if (sessionActive) {
                // AirPlay 会话已进入投屏后，无线 iAP2 隧道交接完成会延后上报 WirelessActive 等中间状态；
                // 绝不能把已投屏的 PROJECTING 降级回 CONNECTING（否则宿主会把投屏页退回首页造成画面闪退）。
                Log.d(TAG, "投屏进行中，忽略延后控制阶段状态：${status.javaClass.simpleName}")
                return
            }
        }
        val allowAutoRetry = prefs.autoReconnect && !sessionOptions.disableInternalAutoReconnect
        if (status is CarPlayStatus.Failed && wireless) {
            val lowerMsg = status.message.lowercase(Locale.US)
            if (("5 ghz" in lowerMsg || "channel" in lowerMsg || "p2p" in lowerMsg) &&
                ProjectionWifiBand.sanitize(sessionOptions.wifiBandPreference) != ProjectionWifiBand.BAND_2_4_GHZ
            ) {
                WifiFiveGhzProbe.noteFiveGhzFailedOrDegraded("CarPlay 无线建链失败：${status.message}")
            }
            // 若失败时 iPhone 已不在场，退回在场门控等待而不消耗退避次数（携带 expectedGen 防止与 stop() 竞态复活）。
            if (allowAutoRetry) {
                val gate = evaluateWirelessPresenceGate()
                if (gate is WirelessPresenceGatePolicy.Decision.WaitForIphone) {
                    enterWirelessPresenceWait(gate.statusDetail, expectedGen = gen)
                    return
                }
            }
            if (allowAutoRetry &&
                CarPlayBackendHelpers.isRecoverableFailure(status.message) &&
                scheduleWirelessRetry(gen, CarPlayBackendHelpers.localizeError(status.message))
            ) {
                return
            }
        }
        val (phase, detail, error) = translateStatus(status)
        val suggestWired = status is CarPlayStatus.Failed && prefs.modeId != CarPlayPreferences.MODE_WIRED_USB
        if (isTerminal) {
            teardownAndTransition(
                nextPhase = ProjectionPhase.IDLE,
                detail = detail,
                error = error,
                suggestWired = suggestWired,
                awaitIdleAfterTeardown = true,
                expectedGen = gen,
            )
            return
        }
        updateStateIfGen(gen) { cur ->
            cur.copy(
                phase = phase,
                statusDetail = detail,
                connectionStage = when (status) {
                    CarPlayStatus.ConnectingBluetooth -> ProjectionConnectionStage.AUTHENTICATION
                    CarPlayStatus.RunningWireless,
                    CarPlayStatus.WaitingForReenumeration,
                    CarPlayStatus.SelectingConfiguration,
                    CarPlayStatus.OpeningDataPaths -> ProjectionConnectionStage.NETWORK
                    CarPlayStatus.ConnectingControl,
                    CarPlayStatus.AttachingNetwork,
                    CarPlayStatus.RunningControl -> ProjectionConnectionStage.NEGOTIATION
                    CarPlayStatus.WirelessActive,
                    CarPlayStatus.WirelessActiveFallback -> ProjectionConnectionStage.FIRST_FRAME
                    else -> null
                },
                errorMessage = error,
                mediaAudioActive = if (phase == ProjectionPhase.PROJECTING) cur.mediaAudioActive else false,
                suggestWiredFallback = suggestWired,
                view = if (phase == ProjectionPhase.PROJECTING) {
                    cur.view.copy(videoWidth = videoW, videoHeight = videoH)
                } else {
                    cur.view.copy(firstFrame = false)
                },
            )
        }
    }

    /**
     * 安排无线 CarPlay 指数退避自动重连：
     * - 在锁内原子递增代际为 [retryGen]，立刻屏蔽旧控制器后续迟到的 ControlEnded/Failed 回调，
     *   杜绝状态误落 IDLE 却残留孤儿定时器突破多协议互斥；
     * - 超出最大重试次数返回 false，由调用方彻底落回 IDLE。
     */
    private fun scheduleWirelessRetry(expectedGen: Int, reason: String): Boolean {
        val retryIndex: Int
        val delayMs: Long
        val retryGen: Int
        synchronized(lock) {
            if (generation.get() != expectedGen || !prefs.enabled) return false
            retryIndex = consecutiveRetries
            delayMs = CarPlayBackendHelpers.retryDelayMillis(retryIndex) ?: return false
            consecutiveRetries = retryIndex + 1
            retryGen = generation.incrementAndGet()
            cancelRetryLocked()
            val sec = (delayMs / 1000L).coerceAtLeast(1L)
            Log.i(TAG, "安排无线 CarPlay 第 ${retryIndex + 1} 次自动重连（${sec}s 后）：$reason")
            retryTask = retryScheduler.schedule({
                if (generation.get() != retryGen || !prefs.enabled) return@schedule
                launchNewGeneration("正在自动重连 CarPlay（第 ${retryIndex + 1} 次）…", expectedGen = retryGen)
            }, delayMs, TimeUnit.MILLISECONDS)
        }
        val sec = (delayMs / 1000L).coerceAtLeast(1L)
        teardownControllerOnly(retryGen)
        updateStateIfGen(retryGen) { cur ->
            cur.copy(
                phase = ProjectionPhase.WAITING,
                statusDetail = "$reason，${sec} 秒后自动重连（第 ${retryIndex + 1}/${CarPlayBackendHelpers.MAX_AUTO_RETRIES} 次）",
                errorMessage = null,
                mediaAudioActive = false,
                view = cur.view.copy(firstFrame = false),
            )
        }
        return true
    }

    private fun cancelRetryLocked() {
        retryTask?.cancel(false)
        retryTask = null
    }

    private fun teardownControllerOnly(expectedGen: Int) {
        val oldController: CarPlayController?
        val oldSink: AndroidMediaSink?
        synchronized(lock) {
            if (generation.get() != expectedGen) return
            activeSession = null
            sessionActive = false
            sessionStartedElapsedMs = 0L
            oldController = controller
            oldSink = mediaSink
            controller = null
            mediaSink = null
        }
        if (oldController != null || oldSink != null) {
            teardownWorker.execute {
                runCatching { oldController?.close() }
                runCatching { oldController?.awaitClosed(2_000L) }
                runCatching { oldSink?.close() }
            }
        }
    }

    private fun translateStatus(status: CarPlayStatus): Triple<ProjectionPhase, String, String?> = when (status) {
        CarPlayStatus.DiscoveringMfi,
        CarPlayStatus.WaitingForMfi,
        CarPlayStatus.RequestingMfiPermission,
        -> Triple(ProjectionPhase.PREPARING, "正在初始化连接环境…", null)
        CarPlayStatus.MfiReady -> Triple(ProjectionPhase.PREPARING, "连接环境就绪，正在准备网络…", null)
        CarPlayStatus.StartingHotspot -> Triple(ProjectionPhase.PREPARING, "正在建立无线投屏热点…", null)
        is CarPlayStatus.HotspotReady ->
            Triple(ProjectionPhase.WAITING, "热点已就绪（${status.ssid} · ${status.band}），请在 iPhone 蓝牙连接本车机", null)
        CarPlayStatus.WaitingForPairedIphone ->
            Triple(ProjectionPhase.WAITING, "等待已配对的 iPhone 连接车机蓝牙…", null)
        CarPlayStatus.ConnectingBluetooth ->
            Triple(ProjectionPhase.CONNECTING, "正在与 iPhone 建立蓝牙控制通道…", null)
        CarPlayStatus.RunningWireless ->
            Triple(ProjectionPhase.CONNECTING, "已握手蓝牙，正在拉起无线 CarPlay…", null)
        CarPlayStatus.WirelessActive,
        CarPlayStatus.WirelessActiveFallback,
        -> Triple(ProjectionPhase.CONNECTING, "无线 CarPlay 通道已建立，等待画面…", null)
        CarPlayStatus.DiscoveringIphone,
        CarPlayStatus.WaitingForIphone,
        is CarPlayStatus.IphoneNotListed,
        -> Triple(ProjectionPhase.WAITING, "请用数据线插入 iPhone…", null)
        CarPlayStatus.RequestingIphonePermission ->
            Triple(ProjectionPhase.WAITING, "请在车机弹窗中允许访问 iPhone USB 设备", null)
        CarPlayStatus.WaitingForReenumeration,
        CarPlayStatus.SelectingConfiguration,
        CarPlayStatus.OpeningDataPaths,
        -> Triple(ProjectionPhase.CONNECTING, "正在切换 iPhone USB CarPlay 模式…", null)
        CarPlayStatus.Pairing ->
            Triple(ProjectionPhase.PAIRING, "请在 iPhone 上点「信任此电脑」并输入锁屏密码", null)
        CarPlayStatus.ConnectingControl,
        CarPlayStatus.AttachingNetwork,
        CarPlayStatus.RunningControl,
        -> Triple(ProjectionPhase.CONNECTING, "正在协商 CarPlay 投屏会话…", null)
        CarPlayStatus.ControlEnded ->
            Triple(ProjectionPhase.IDLE, "CarPlay 连接已结束", null)
        is CarPlayStatus.Failed ->
            Triple(ProjectionPhase.IDLE, "连接未成功", CarPlayBackendHelpers.localizeError(status.message))
    }

    /**
     * 释放当前活跃控制器与音视频槽位：
     * - 当 [awaitIdleAfterTeardown] 为 true 且存在需要释放的旧控制器时，先发 `STOPPING`，
     *   待 `teardownWorker` 完成 `close()` + `awaitClosed(2s)` 后再在锁内校验代际并原子发出最终 `IDLE`。
     */
    private fun teardownAndTransition(
        nextPhase: ProjectionPhase,
        detail: String,
        error: String? = null,
        suggestWired: Boolean = false,
        awaitIdleAfterTeardown: Boolean,
        expectedGen: Int,
    ) {
        val oldController: CarPlayController?
        val oldSink: AndroidMediaSink?
        val nextAttempt: Int
        synchronized(lock) {
            if (generation.get() != expectedGen) return
            if (nextPhase == ProjectionPhase.IDLE) {
                cancelRetryLocked()
                cancelPresenceGateLocked()
            }
            activeSession = null
            sessionActive = false
            sessionStartedElapsedMs = 0L
            oldController = controller
            oldSink = mediaSink
            controller = null
            mediaSink = null
            nextAttempt = if (nextPhase == ProjectionPhase.PREPARING) currentState.attempt + 1 else currentState.attempt
        }
        val hasResources = oldController != null || oldSink != null
        if (awaitIdleAfterTeardown && nextPhase == ProjectionPhase.IDLE && hasResources) {
            updateStateIfGen(expectedGen) {
                ProjectionBackendState(
                    protocolId = PROTOCOL.id,
                    phase = ProjectionPhase.STOPPING,
                    attempt = nextAttempt,
                    statusDetail = "正在安全释放 CarPlay 通道…",
                    errorMessage = error,
                    suggestWiredFallback = suggestWired,
                )
            }
            teardownWorker.execute {
                runCatching { oldController?.close() }
                runCatching { oldController?.awaitClosed(2_000L) }
                runCatching { oldSink?.close() }
                updateStateIfGen(expectedGen) {
                    ProjectionBackendState(
                        protocolId = PROTOCOL.id,
                        phase = ProjectionPhase.IDLE,
                        attempt = nextAttempt,
                        statusDetail = detail,
                        errorMessage = error,
                        suggestWiredFallback = suggestWired,
                    )
                }
            }
            return
        }
        updateStateIfGen(expectedGen) {
            ProjectionBackendState(
                protocolId = PROTOCOL.id,
                phase = nextPhase,
                attempt = nextAttempt,
                statusDetail = detail,
                errorMessage = error,
                suggestWiredFallback = suggestWired,
            )
        }
        if (hasResources) {
            teardownWorker.execute {
                runCatching { oldController?.close() }
                runCatching { oldController?.awaitClosed(2_000L) }
                runCatching { oldSink?.close() }
            }
        }
    }

    private fun currentConnectedBt(fallbackTarget: String?): String? {
        val live = synchronized(lock) { controller?.connectedWirelessBluetoothAddress() }
        return live?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.US) ?: fallbackTarget
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun readLocalBluetoothMac(context: Context): String? {
        val fromSettings = runCatching {
            Settings.Secure.getString(context.contentResolver, "bluetooth_address")
        }.getOrNull()?.trim()?.uppercase(Locale.US)
        if (isValidMac(fromSettings)) return fromSettings
        val adapter = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter
        }.getOrNull() ?: return null
        val fromAdapter = runCatching {
            @Suppress("DEPRECATION")
            adapter.address
        }.getOrNull()?.trim()?.uppercase(Locale.US)
        return fromAdapter?.takeIf { isValidMac(it) }
    }

    private fun isValidMac(mac: String?): Boolean {
        if (mac.isNullOrBlank()) return false
        if (mac == "02:00:00:00:00:00" || mac == "00:00:00:00:00:00") return false
        return MAC_REGEX.matches(mac)
    }

    /** 锁内原子校验代际并更新状态，彻底消除旧代际回调在并发 stop/start 后倒写脏状态的竞态。 */
    private fun updateStateIfGen(
        expectedGen: Int,
        onMatchLocked: (() -> Unit)? = null,
        transform: (ProjectionBackendState) -> ProjectionBackendState,
    ): Boolean {
        val next: ProjectionBackendState
        val snapshot: List<(ProjectionBackendState) -> Unit>
        synchronized(lock) {
            if (generation.get() != expectedGen) return false
            onMatchLocked?.invoke()
            next = transform(currentState)
            currentState = next
            snapshot = listeners.toList()
        }
        for (listener in snapshot) {
            runCatching { listener(next) }
        }
        return true
    }

    private fun updateState(transform: (ProjectionBackendState) -> ProjectionBackendState) {
        val next: ProjectionBackendState
        val snapshot: List<(ProjectionBackendState) -> Unit>
        synchronized(lock) {
            next = transform(currentState)
            currentState = next
            snapshot = listeners.toList()
        }
        for (listener in snapshot) {
            runCatching { listener(next) }
        }
    }

    private fun emitState(next: ProjectionBackendState) {
        updateState { next }
    }

    companion object {
        private const val TAG = "CarO-CarPlay"
        private const val CARPLAY_AIRPLAY_PREFS = "xcertplay_airplay"
        private const val KEY_CAR_MUSIC_LINK_DROP = "car_music_link_drop"
        private const val KEY_CAR_CALL_LINK_DROP = "car_call_link_drop"
        private const val KEY_WIFI_DIRECT_SCAN_PAUSE = "wifi_direct_scan_pause"
        private const val TOGGLE_SMOOTH_VIDEO = "smooth_video"
        private const val TOGGLE_AUTO_RECONNECT = "auto_reconnect"
        private const val TOGGLE_HEVC = "hevc"
        private const val TOGGLE_NAV_AUDIO_FOCUS = "nav_audio_focus"
        private const val TOGGLE_GPS_FORWARDING = "gps_forwarding"
        private const val TOGGLE_PHONE_AUDIO_ROUTE = "phone_audio_route"
        private const val TOGGLE_AUTO_APPEARANCE = "auto_appearance"
        private const val TOGGLE_BYD_NAV_OUTPUT = "byd_nav_output"
        private const val TOGGLE_BYD_CLUSTER_SONG = "byd_cluster_song"
        private const val DEFAULT_WIDTH = 1280
        private const val DEFAULT_HEIGHT = 720
        private const val PRESENCE_POLL_MS = 3_000L
        private const val IAP2_IPHONE_UUID = "00000000-deca-fade-deca-deafdecacafe"
        private const val PROFILE_A2DP_SINK = 11
        private const val PROFILE_HEADSET_CLIENT = 16
        private val MAC_REGEX = Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")

        val LOG_PROFILE = ProjectionLogProfile(
            channelId = "carplay",
            badge = "CarPlay",
            tagPrefixes = setOf(
                "CarO-CarPlay",
                "xcertplay",
                "DiPlay",
                "DiPlayTrace",
                "DiPlayWifiScan",
                "CarPlay",
                "CarPlayLocation",
                "AirPlay",
                "Iap2",
                "AndroidMediaSink",
                "Ch341UsbHost",
            ),
        )

        val PROTOCOL = ProjectionProtocol(
            id = "carplay",
            displayName = "苹果 CarPlay",
            summary = "可插拔扩展模块：支持 iPhone 无线（Wi-Fi 直连 / 本地热点）与有线 USB 原生 CarPlay，随时可熔断或切割",
            transports = setOf(ProjectionTransport.WIRELESS, ProjectionTransport.WIRED),
            builtIn = false,
            logProfile = LOG_PROFILE,
        )
    }
}

internal const val MAIN_SCREEN_TYPE = 110

internal fun reconcileStartupSurface(
    sink: AndroidMediaSink,
    initialSurface: Surface?,
    attachedSurface: Surface?,
): AndroidMediaSink.SurfaceDetach? {
    if (attachedSurface === initialSurface) return null
    if (attachedSurface != null) {
        sink.setSurface(MAIN_SCREEN_TYPE, attachedSurface)
        return null
    }
    return initialSurface?.let { sink.beginSurfaceDetach(it, parkMain = true) }
}
