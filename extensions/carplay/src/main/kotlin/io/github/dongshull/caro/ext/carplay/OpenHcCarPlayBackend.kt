package io.github.dongshull.caro.ext.carplay

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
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
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.MediaAudioBuffer
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.projection.api.ProjectionBackend
import io.github.dongshull.caro.projection.api.ProjectionBackendState
import io.github.dongshull.caro.projection.api.ProjectionInput
import io.github.dongshull.caro.projection.api.ProjectionLogProfile
import io.github.dongshull.caro.projection.api.ProjectionModeOption
import io.github.dongshull.caro.projection.api.ProjectionPhase
import io.github.dongshull.caro.projection.api.ProjectionProtocol
import io.github.dongshull.caro.projection.api.ProjectionSessionOptions
import io.github.dongshull.caro.projection.api.ProjectionToggleOption
import io.github.dongshull.caro.projection.api.ProjectionTransport
import io.github.dongshull.caro.projection.api.ProjectionViewState
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * OpenHC 可拔插 CarPlay 后端：
 * - 完全封装 DiPlay / xcertplay 协议会话、音视频管线与生命周期；
 * - 所有公开入口均带异常隔离保护与运行时熔断开关，任何错误都不会波及华为 HiCar；
 * - 停止连接时在独立后台线程彻底释放蓝牙、热点、VPN 与音频焦点。
 */
internal class OpenHcCarPlayBackend(context: Context) : ProjectionBackend {
    private val appContext = context.applicationContext
    private val prefs = CarPlayPreferences(appContext)
    private val lock = Any()
    private val listeners = LinkedHashSet<(ProjectionBackendState) -> Unit>()
    private val teardownWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpenHC-CarPlay-Teardown").apply { isDaemon = true }
    }
    private val controlWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpenHC-CarPlay-Control").apply { isDaemon = true }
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
    private var activeSession: AirPlaySession? = null

    @Volatile
    private var attachedSurface: Surface? = null

    @Volatile
    private var controller: CarPlayController? = null

    @Volatile
    private var mediaSink: AndroidMediaSink? = null

    @Volatile
    private var mfiResult: Result<Unit> = CarPlayStorage.ensureOfflineMfiReady(appContext)

    @Volatile
    private var lastTouchMoveNs = 0L

    @Volatile
    private var lastTouchCount = 0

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
                description = "开启后复用 DiPlay 实车验证的低延迟解码器与 SurfaceView 自适应帧节拍送显，显著提升滚动列表与地图拖动流畅度；重新连接生效。",
                checked = prefs.smoothVideo,
            ),
        )
        if (BydOutputSettings.available(appContext)) {
            list += ProjectionToggleOption(
                id = TOGGLE_BYD_NAV_OUTPUT,
                title = "导航投射比亚迪 HUD 与仪表盘",
                summary = "同步 CarPlay 转向箭头、距离与路名（DiLink 4/5 免 ADB）",
                description = "开启后，使用苹果地图、高德等 CarPlay 导航时自动同步至比亚迪原车仪表与挡风玻璃 HUD，实时生效。",
                checked = BydOutputSettings.enabled(appContext),
                note = BydOutputSettings.receiverSummary(appContext),
                noteWarn = false,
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
        if (prefs.modeId != CarPlayPreferences.MODE_WIRED_USB) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                perms += Manifest.permission.BLUETOOTH_CONNECT
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms += Manifest.permission.NEARBY_WIFI_DEVICES
            } else {
                perms += Manifest.permission.ACCESS_FINE_LOCATION
            }
        }
        perms += Manifest.permission.RECORD_AUDIO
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

    override fun updateSessionOptions(options: ProjectionSessionOptions) {
        sessionOptions = options
        val micGranted = options.micEnabled && ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        appContext.getSharedPreferences(CARPLAY_AIRPLAY_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CAR_MUSIC_LINK_DROP, options.dropCarBluetoothMusic)
            .putBoolean(KEY_CAR_CALL_LINK_DROP, options.dropCarBluetoothCall && micGranted)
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
        val prev = attachedSurface
        if (next === prev) return
        attachedSurface = next
        val sink = mediaSink ?: return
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

        val gen = generation.incrementAndGet()
        teardownActiveLocked(nextPhase = ProjectionPhase.PREPARING, detail = "正在初始化 CarPlay…")

        // 在 teardownWorker 上与旧会话清理严格串行执行新会话启动，杜绝旧控制器异步 detach() 误杀新会话 VPN/AudioFocus/Surface。
        teardownWorker.execute {
            if (generation.get() != gen) return@execute
            startSerialized(gen)
        }
    }

    private fun startSerialized(gen: Long) {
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
            val opts = sessionOptions
            val (videoW, videoH) = negotiatedSize(opts)
            val safeDpi = opts.dpi.coerceIn(100, 480)
            val widthMm = (videoW * 25.4 / safeDpi).roundToInt().coerceIn(80, 600)
            val heightMm = (videoH * 25.4 / safeDpi).roundToInt().coerceIn(50, 400)
            val targetFps = opts.fps.takeIf { it in 24..60 } ?: 60

            val runtimeConfig = CarPlayRuntimeConfig(
                mfiTarget = MfiTarget.LOCAL,
                identification = Iap2IdentificationConfig(
                    name = "OpenHC CarPlay",
                    modelIdentifier = "OpenHC",
                    manufacturer = "OpenHC",
                    serialNumber = "OPENHC-$compactId",
                    firmwareVersion = "1.0.0",
                    hardwareVersion = "1.0",
                    carPlayUsbInterfaceNumber = 3,
                ),
                label = "OpenHC",
                hostName = "openhc-${compactId.lowercase()}",
                hostMac = hostMac,
                transport = if (wireless) CarPlayTransport.WIRELESS else CarPlayTransport.WIRED,
                wirelessHotspotMode = hotspotMode,
            )

            val micGranted = opts.micEnabled && ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED

            val airPlayConfig = AirPlayConfig(
                deviceName = "OpenHC CarPlay",
                deviceId = deviceId,
                btMac = deviceId,
                sourceVersion = "950.7.1",
                main = AirPlayDisplayConfig(
                    widthPixels = videoW,
                    heightPixels = videoH,
                    widthPhysicalMm = widthMm,
                    heightPhysicalMm = heightMm,
                    fps = targetFps,
                ),
                disableAudioOutput = !opts.audioOutputEnabled,
                microphone = micGranted,
                manufacturer = "OpenHC",
                model = "OpenHC",
                oemLabel = "OpenHC",
                mainBufferedAudio = wireless,
                mediaSeekKeys = opts.mediaKeysEnabled,
            ).forTransport(wireless)

            // 全面对齐 DiPlay 流畅渲染参数：高通/MTK 低延迟解码 + 独立高优输出线程 + KEY_OPERATING_RATE + SurfaceView 自适应帧节拍。
            val pacingDelayMs = if (prefs.smoothVideo) 40 + 3000 / targetFps else 0
            val sink = AndroidMediaSink(
                surface = attachedSurface,
                videoWidth = videoW,
                videoHeight = videoH,
                audioFocusEnabled = opts.audioOutputEnabled,
                audioFocusAutoYield = true,
                context = appContext,
                callBufferMillis = MediaAudioBuffer.callMillis(wireless),
                onAudioDiagnostic = { line -> Log.i(TAG, "[音频] $line") },
                onMediaAudioChanged = { active ->
                    if (generation.get() == gen) {
                        updateState { cur -> if (cur.mediaAudioActive == active) cur else cur.copy(mediaAudioActive = active) }
                    }
                },
                videoPacingDelayMillis = pacingDelayMs,
                mainVideoFrameRate = targetFps,
                vendorLowLatencyDecoder = true,
                mtkDecoderTuningEnabled = true,
            )
            val mediaEngine = CarPlayMediaEngine(
                sink = sink,
                microphoneEnabled = micGranted,
            )
            val pairings = CarPlayStorage.loadPairingStore(appContext)

            val sessionListener = object : AirPlaySessionListener {
                override val wantsTrace: Boolean = false

                override fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {
                    if (generation.get() != gen) return
                    updateState { it.copy(deviceName = info.name.takeIf { n -> n.isNotBlank() }) }
                }

                override fun onSessionActive(session: AirPlaySession) {
                    if (generation.get() != gen) return
                    activeSession = session
                    sessionActive = true
                    val initialNight = sessionOptions.nightMode
                    controlWorker.execute {
                        runCatching {
                            val sent = session.setNightMode(initialNight)
                            Log.i(TAG, "CarPlay 会话建立后同步昼夜模式：nightMode=$initialNight，下发=$sent")
                        }.onFailure {
                            Log.w(TAG, "初始化 CarPlay 昼夜模式失败：${it.message}")
                        }
                    }
                    Log.i(TAG, "CarPlay 会话已激活（${session.host}）")
                    updateState { cur ->
                        cur.copy(
                            phase = ProjectionPhase.PROJECTING,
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
                }

                override fun onVideoFrameRendered(session: AirPlaySession) {
                    if (generation.get() != gen) return
                    sessionActive = true
                    if (!currentState.view.firstFrame || currentState.phase != ProjectionPhase.PROJECTING) {
                        updateState { cur ->
                            cur.copy(
                                phase = ProjectionPhase.PROJECTING,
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
                }

                override fun onSessionEnded(session: AirPlaySession) {
                    if (generation.get() != gen) return
                    if (activeSession === session) activeSession = null
                    sessionActive = false
                    Log.i(TAG, "CarPlay 会话已结束")
                    updateState { cur ->
                        cur.copy(
                            phase = ProjectionPhase.WAITING,
                            statusDetail = "iPhone 已断开，等待重新连接",
                            view = cur.view.copy(firstFrame = false),
                        )
                    }
                }

                override fun onTransportError(message: String) {
                    if (generation.get() != gen) return
                    Log.w(TAG, "CarPlay 传输异常：$message")
                    updateState { it.copy(errorMessage = message) }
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
                reportStatus = { status -> onControllerStatus(gen, status, videoW, videoH) },
                loadPairRecord = { key -> CarPlayStorage.loadLockdownRecord(appContext, key) },
                loadNewestPairRecord = { CarPlayStorage.loadNewestLockdownRecord(appContext) },
                savePairRecord = { record -> CarPlayStorage.saveLockdownRecord(appContext, record) },
                clearPairRecord = { key -> CarPlayStorage.clearLockdownRecord(appContext, key) },
            )

            synchronized(lock) {
                if (generation.get() != gen) {
                    runCatching { nextController.close() }
                    runCatching { sink.close() }
                    return
                }
                mediaSink = sink
                controller = nextController
            }
            nextController.start()
            Log.i(TAG, "CarPlay 扩展已启动：模式=$mode，协商画面=${videoW}x${videoH}")
        } catch (t: Throwable) {
            Log.w(TAG, "启动 CarPlay 扩展失败，已安全隔离：${t.javaClass.simpleName}：${t.message}")
            teardownActiveLocked(
                nextPhase = ProjectionPhase.IDLE,
                detail = "启动失败",
                error = "CarPlay 启动异常（已隔离，不影响 HiCar）：${t.message ?: t.javaClass.simpleName}",
            )
        }
    }

    override fun stop() {
        generation.incrementAndGet()
        teardownActiveLocked(nextPhase = ProjectionPhase.IDLE, detail = "已停止")
    }

    override fun sendInput(input: ProjectionInput) {
        val active = controller ?: return
        runCatching {
            when (input) {
                is ProjectionInput.Touch -> {
                    val isMove = input.action == ProjectionInput.Touch.Action.MOVE
                    val count = input.points.size
                    val nowNs = System.nanoTime()
                    if (isMove && count == lastTouchCount && nowNs - lastTouchMoveNs < MIN_MOVE_INTERVAL_NS) {
                        return
                    }
                    lastTouchCount = if (input.action == ProjectionInput.Touch.Action.UP) 0 else count
                    lastTouchMoveNs = if (isMove) nowNs else 0L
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
                        // 比亚迪等车机常按自身状态误发 PLAY 或 PAUSE，统一走 PLAY_PAUSE 切换更可靠（与 DiPlay 一致）。
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_PLAY,
                        KeyEvent.KEYCODE_MEDIA_PAUSE,
                        -> if (isDown) active.sendMediaButton(CarPlayMediaButton.PLAY_PAUSE)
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
                        -> if (isDown) active.answerCall()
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

    private fun onControllerStatus(gen: Int, status: CarPlayStatus, videoW: Int, videoH: Int) {
        if (generation.get() != gen) return
        val isTerminal = status is CarPlayStatus.ControlEnded || status is CarPlayStatus.Failed
        if (isTerminal) {
            sessionActive = false
        } else if (sessionActive) {
            // AirPlay 会话已进入投屏后，无线 iAP2 隧道交接完成会延后上报 WirelessActive 等中间状态；
            // 绝不能把已投屏的 PROJECTING 降级回 CONNECTING（否则宿主会把投屏页退回首页造成画面闪退）。
            Log.d(TAG, "投屏进行中，忽略延后控制阶段状态：${status.javaClass.simpleName}")
            return
        }
        val (phase, detail, error) = translateStatus(status)
        val suggestWired = status is CarPlayStatus.Failed && prefs.modeId != CarPlayPreferences.MODE_WIRED_USB
        updateState { cur ->
            cur.copy(
                phase = phase,
                statusDetail = detail,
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
            Triple(ProjectionPhase.IDLE, "连接未成功", status.message)
    }

    private fun teardownActiveLocked(
        nextPhase: ProjectionPhase,
        detail: String,
        error: String? = null,
    ) {
        activeSession = null
        sessionActive = false
        val oldController: CarPlayController?
        val oldSink: AndroidMediaSink?
        synchronized(lock) {
            oldController = controller
            oldSink = mediaSink
            controller = null
            mediaSink = null
        }
        val nextAttempt = if (nextPhase == ProjectionPhase.PREPARING) currentState.attempt + 1 else currentState.attempt
        emitState(
            ProjectionBackendState(
                protocolId = PROTOCOL.id,
                phase = nextPhase,
                attempt = nextAttempt,
                statusDetail = detail,
                errorMessage = error,
            ),
        )
        if (oldController != null || oldSink != null) {
            teardownWorker.execute {
                runCatching { oldController?.close() }
                runCatching { oldController?.awaitClosed(2_000L) }
                runCatching { oldSink?.close() }
            }
        }
    }

    private fun negotiatedSize(opts: ProjectionSessionOptions): Pair<Int, Int> {
        val rawW = opts.widthPx.coerceIn(800, 2560)
        val rawH = opts.heightPx.coerceIn(480, 1600)
        // H.264/CarPlay 要求偶数宽高，按 16 像素对齐兼容绝大多数车机硬解。
        return (rawW and 0x7FFFFFF0) to (rawH and 0x7FFFFFF0)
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
        private const val TAG = "OpenHC-CarPlay"
        private const val CARPLAY_AIRPLAY_PREFS = "xcertplay_airplay"
        private const val KEY_CAR_MUSIC_LINK_DROP = "car_music_link_drop"
        private const val KEY_CAR_CALL_LINK_DROP = "car_call_link_drop"
        private const val TOGGLE_SMOOTH_VIDEO = "smooth_video"
        private const val TOGGLE_BYD_NAV_OUTPUT = "byd_nav_output"
        private const val TOGGLE_BYD_CLUSTER_SONG = "byd_cluster_song"
        private const val MIN_MOVE_INTERVAL_NS = 14_000_000L
        private const val MAIN_SCREEN_TYPE = 110
        private const val DEFAULT_WIDTH = 1280
        private const val DEFAULT_HEIGHT = 720

        val LOG_PROFILE = ProjectionLogProfile(
            channelId = "carplay",
            badge = "CarPlay",
            tagPrefixes = setOf(
                "OpenHC-CarPlay",
                "xcertplay",
                "DiPlay",
                "CarPlay",
                "AirPlay",
                "Iap2",
                "AndroidMediaSink",
                "Ch341UsbHost",
            ),
        )

        val PROTOCOL = ProjectionProtocol(
            id = "carplay",
            displayName = "苹果 CarPlay",
            summary = "可插拔扩展模块：支持 iPhone 无线（Wi-Fi 直连 / 热点）与有线 USB 原生 CarPlay，随时可熔断或切割",
            transports = setOf(ProjectionTransport.WIRELESS, ProjectionTransport.WIRED),
            builtIn = false,
            logProfile = LOG_PROFILE,
        )
    }
}
