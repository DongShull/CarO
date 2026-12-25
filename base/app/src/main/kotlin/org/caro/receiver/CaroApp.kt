package org.caro.receiver

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import org.caro.receiver.protocolhost.MirrorOverlayWindow
import org.caro.receiver.connection.ConnectionController
import org.caro.receiver.connection.DeviceInfo
import org.caro.receiver.connection.HostBluetoothAddress
import org.caro.receiver.connection.Phase
import org.caro.receiver.diagnostics.DiagnosticDecisionLog
import org.caro.receiver.diagnostics.LogRecorder
import org.caro.receiver.input.MediaKeys
import org.caro.receiver.platform.log.Log
import org.caro.receiver.projection.ProjectionRegistry
import org.caro.receiver.settings.AppSettings
import org.caro.receiver.settings.AudioPreferences
import org.caro.receiver.settings.ClarityPreferences
import org.caro.receiver.settings.WiredNetworkPreferences
import org.caro.receiver.settings.WirelessPreferences
import org.caro.receiver.startup.BootStart
import org.caro.receiver.startup.ProjectionSurfacer
import org.caro.receiver.startup.RootLogoStatus
import org.caro.receiver.startup.StartupPreProbeCoordinator
import org.caro.receiver.wireless.LePairingNames
import org.caro.receiver.wireless.WirelessPermissions
import org.caro.receiver.wifi.CarHotspotAuto
import org.caro.receiver.wifi.CarHotspotAutoPreferences
import org.caro.receiver.wifi.HostHotspotPolicy
import org.caro.receiver.wifi.HostHotspotProvisioner
import org.caro.receiver.wifi.ScanPause
import org.caro.receiver.wifi.createCarHotspotAuto
import org.caro.receiver.wifi.createScanPause
import org.caro.receiver.wifi.hotspotOpenFailure
import org.caro.receiver.wireless.WirelessController

class CaroApp : Application() {

    private val connectionLazy = lazy {
        ConnectionController(this).also { controller ->
            // 有线开始时无线让出等回连，有线结束后无线再回到等待。
            controller.addHostListener {
                wirelessIfCreated?.onWiredChanged()
                projectionRegistryIfCreated?.onHiCarChanged()
                if (BootStart.SILENT_AVAILABLE || wirelessPrefs.bluetoothSilentMode) surfacer.onStateChanged()
            }
        }
    }

    /** 有线投屏的总调度，进程内唯一。 */
    val connection: ConnectionController by connectionLazy

    internal val connectionIfCreated: ConnectionController? get() = if (connectionLazy.isInitialized()) connection else null

    private val wirelessLazy = lazy {
        WirelessController(
            this,
            wiredActive = { connectionIfCreated?.state?.value?.active == true },
            // 有线在准备或等插线、车机上又没插着手机：只是在等插线，认识的手机蓝牙连上时让给无线。
            wiredWaitingForPhone = {
                connectionIfCreated?.state?.value?.phase in WIRED_WAITING_PHASES && !BootStart.phonePlugged(this)
            },
            stopWiredWaiting = { connectionIfCreated?.stop() },
            // 仅在确实插着数据线且没有其他协议（如 CarPlay）运行时才恢复有线，防止抢占当前投屏或误弹插线卡。
            resumeWiredWaiting = {
                if (BootStart.phonePlugged(this) && projectionRegistryIfCreated?.hasActiveExtension() != true) {
                    connection.start()
                }
            },
            phoneOnCable = { BootStart.phonePlugged(this) },
            otherProtocolActive = { projectionRegistryIfCreated?.hasActiveExtension() == true },
        ).also { controller ->
            controller.addHostListener {
                projectionRegistryIfCreated?.onHiCarChanged()
                if (BootStart.SILENT_AVAILABLE || wirelessPrefs.bluetoothSilentMode) surfacer.onStateChanged()
            }
        }
    }

    /** 无线投屏的总调度，进程内唯一；和有线互斥（有线在进行时不开始）。 */
    val wireless: WirelessController by wirelessLazy

    /** 无线调度已经建了才返回它：只想看一眼状态时不为此去建。 */
    internal val wirelessIfCreated: WirelessController? get() = if (wirelessLazy.isInitialized()) wireless else null

    /** 批D真拆分适配器：先包住现有 HiCar 宿主实现，后续批次逐步翻引用。 */
    internal val host: org.caro.receiver.contract.host.HostSessionController by lazy {
        org.caro.receiver.hostadapter.HiCarHostAdapter(this)
    }

    private val projectionRegistryLazy = lazy { ProjectionRegistry(this) }

    /** 多协议投屏注册中心（核心 HiCar + 按需编入的可选扩展协议）。 */
    internal val projectionRegistry: ProjectionRegistry by projectionRegistryLazy

    internal val projectionRegistryIfCreated: ProjectionRegistry?
        get() = if (projectionRegistryLazy.isInitialized()) projectionRegistry else null

    private val scanPauseLazy = lazy { createScanPause(this) }
    private val carHotspotAutoLazy = lazy { createCarHotspotAuto(this) }
    private val hostHotspotProvisionerLazy = lazy { HostHotspotProvisioner(this) }
    private val mirrorOverlayLazy = lazy {
        MirrorOverlayWindow(
            app = this,
            frameSpecProvider = { org.caro.receiver.vehicle.VehicleBridge.mirrorFrame(this) },
            videoHostFactory = { ctx -> org.caro.receiver.projection.ProjectionView(ctx) },
            openMainApp = { ctx ->
                ctx.startActivity(Intent(ctx, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                    )
                })
            },
        )
    }

    /** 「连接时暂停车机 WiFi 扫描」（可选，默认关）。 */
    internal val scanPause: ScanPause by scanPauseLazy
    internal val scanPauseIfCreated: ScanPause? get() = if (scanPauseLazy.isInitialized()) scanPause else null

    /** 「自动打开车机热点」（可选，默认关）。 */
    internal val carHotspotAuto: CarHotspotAuto by carHotspotAutoLazy
    internal val carHotspotAutoIfCreated: CarHotspotAuto? get() = if (carHotspotAutoLazy.isInitialized()) carHotspotAuto else null

    /** 宿主机系统热点七路探测与缓存器（进程级共享，供冷启动预探测与无线连接直接复用）。 */
    internal val hostHotspotProvisioner: HostHotspotProvisioner by hostHotspotProvisionerLazy
    internal val hostHotspotProvisionerIfCreated: HostHotspotProvisioner?
        get() = if (hostHotspotProvisionerLazy.isInitialized()) hostHotspotProvisioner else null

    /** 启动后首帧异步并行预探测协调器（MAC + 热点并行，单路 300ms / 总 2s，接入等待未完成探测最多 2s）。 */
    internal val startupPreProbe: StartupPreProbeCoordinator = StartupPreProbeCoordinator(
        totalTimeoutMillis = StartupPreProbeCoordinator.DEFAULT_TOTAL_TIMEOUT_MS,
        nowMillis = SystemClock::elapsedRealtime,
        log = { DiagnosticDecisionLog.decision(it) },
    )

    /** 镜像模式系统悬浮窗承载器（退回车机桌面仍保持悬浮与触摸；经典/融合档从不建窗）。 */
    internal val mirrorOverlay: MirrorOverlayWindow by mirrorOverlayLazy
    internal val mirrorOverlayIfCreated: MirrorOverlayWindow?
        get() = if (mirrorOverlayLazy.isInitialized()) mirrorOverlay else null

    /** 根据当前无线/有线镜像状态同步系统悬浮窗；无镜像或切至非镜像档时立即收窗。 */
    internal fun syncMirrorOverlay(reason: String) {
        val w = wirelessIfCreated
        val wMirror = w?.mirrorWindow?.value
        if (w != null && wMirror != null) {
            val proj = w.state.value.projection
            mirrorOverlay.sync(
                MirrorOverlayWindow.Binding(
                    wireless = true,
                    presentation = wMirror,
                    decoder = w.decoder.value,
                    videoWidth = proj.videoWidth,
                    videoHeight = proj.videoHeight,
                    touchResets = w.touchResets.value,
                    onInput = w::sendInput,
                    onRequestFullscreen = { id -> w.mirrorAction(id, null) },
                    onRequestClose = { w.stop() },
                ),
                reason = reason,
            )
            return
        }
        val c = connectionIfCreated
        val cMirror = c?.mirrorWindow?.value
        if (c != null && cMirror != null) {
            val st = c.state.value
            mirrorOverlay.sync(
                MirrorOverlayWindow.Binding(
                    wireless = false,
                    presentation = cMirror,
                    decoder = c.decoder.value,
                    videoWidth = st.videoWidth,
                    videoHeight = st.videoHeight,
                    touchResets = c.touchResets.value,
                    onInput = c::sendInput,
                    onRequestFullscreen = { id -> c.mirrorAction(id, null) },
                    onRequestClose = { c.stop() },
                ),
                reason = reason,
            )
            return
        }
        mirrorOverlayIfCreated?.dismiss(reason)
    }

    /** 当前是否仍有任意投屏协议（有线 HiCar / 无线 HiCar / CarPlay 等扩展协议）处于投屏中。 */
    internal fun hasAnyProjectionActive(): Boolean {
        val wiredProjecting = connectionIfCreated?.state?.value?.phase == Phase.PROJECTING
        val wirelessProjecting = wirelessIfCreated?.state?.value?.phase == org.caro.receiver.wireless.WirelessPhase.PROJECTING
        val extProjecting = projectionRegistryIfCreated?.coordinator?.projectingBackend()?.protocol?.builtIn == false
        return wiredProjecting || wirelessProjecting || extProjecting
    }

    /** 应用关闭、从最近任务划掉或投屏服务销毁时的车机高德强还原兜底。 */
    internal fun restoreVehicleYieldOnExit(reason: String, forceIgnoreActive: Boolean = false) {
        if (forceIgnoreActive || !hasAnyProjectionActive()) {
            mirrorOverlayIfCreated?.dismiss("退出兜底:$reason")
        }
        if (BuildConfig.DEBUG && !uiVisibility.visible && (forceIgnoreActive || !hasAnyProjectionActive())) TestIsolation.stop(this)
        org.caro.receiver.vehicle.VehicleBridge.appYieldExit(this, reason) { if (forceIgnoreActive) false else hasAnyProjectionActive() }
    }

    /** 无线偏好常驻实例，供连接监听与静默弹出逻辑复用，避免状态变化时反复新建对象。 */
    internal val wirelessPrefs: WirelessPreferences by lazy { WirelessPreferences(this) }

    /** 本应用有没有界面在前台。 */
    internal val uiVisibility = UiVisibility()

    /** 开机静默连接：手机连上时把界面带到前台（静默关着时什么都不做）。 */
    private val surfacer by lazy { ProjectionSurfacer(this) }

    /** 只有确实已创建或磁盘上留有待恢复记号时才触发恢复，避免无谓创建两条 ADB 后台线程。 */
    internal fun recoverAdbSwitchesIfNeeded(why: String) {
        if (scanPauseLazy.isInitialized() || org.caro.receiver.wifi.ScanPausePreferences(this).pending) {
            scanPause.recover(why)
        }
        if (carHotspotAutoLazy.isInitialized() || org.caro.receiver.wifi.CarHotspotAutoPreferences(this).pending) {
            carHotspotAuto.recover(why)
        }
        org.caro.receiver.vehicle.VehicleBridge.appYieldRecover(this, why)
        // 同时触发可拔插扩展协议（如 CarPlay）的启动恢复（如上次崩溃残留的 Wi-Fi 扫描暂停租约）。
        runCatching { projectionRegistry.recoverExtensionsOnStartup() }
    }

    override fun onCreate() {
        super.onCreate()
        org.caro.receiver.platform.host.HostRuntimeCallbacks.onVehicleSwitched = { onVehicleSwitched() }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.onBluetoothSilentModeChanged = {
            wirelessIfCreated?.onBluetoothSilentModeChanged()
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.isAnyProjectionActive = { hasAnyProjectionActive() }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.onCallStateChanged = { active, source ->
            org.caro.receiver.vehicle.VehicleBridge.callStateChanged(this, active, source)
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.addCapabilityPlugListener = {
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.addPlugListener(it)
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.removeCapabilityPlugListener = {
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.removePlugListener(it)
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.isCapabilityPlugged = {
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.isPlugged(it)
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.isVirtualModemProbe = {
            org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.modemProbe == org.caro.receiver.core.dmsdp.ModemProbe.VIRTUAL
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.syncMirrorOverlay = { reason -> syncMirrorOverlay(reason) }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.awaitBluetoothPreProbe = { awaitBluetoothPreProbe() }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.awaitHotspotPreProbe = { awaitHotspotPreProbe() }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.recoverAdbSwitchesIfNeeded = { why -> recoverAdbSwitchesIfNeeded(why) }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.uiVisible = { uiVisibility.visible }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.scanPause = { scanPause }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.scanPauseIfCreated = { scanPauseIfCreated }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.carHotspotAuto = { carHotspotAuto }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.hostHotspotProvisioner = { hostHotspotProvisioner }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.startConnectionService = { ctx ->
            try {
                androidx.core.content.ContextCompat.startForegroundService(
                    ctx, android.content.Intent(ctx, org.caro.receiver.connection.ConnectionService::class.java),
                )
                true
            } catch (e: RuntimeException) {
                Log.e("CarO-Connection", "起不了前台服务", e)
                false
            }
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.startWirelessService = { ctx ->
            try {
                androidx.core.content.ContextCompat.startForegroundService(
                    ctx, android.content.Intent(ctx, org.caro.receiver.wireless.WirelessService::class.java),
                )
                true
            } catch (e: RuntimeException) {
                Log.e("CarO-Wireless", "起不了前台服务", e)
                false
            }
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.syncBluetoothReceiver = { ctx, enabled ->
            org.caro.receiver.wireless.BluetoothConnectionReceiver.sync(ctx, enabled)
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.wheelKeyConnected = {
            org.caro.receiver.input.CaroWheelKeyService.isConnected
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.wheelKeyBindState = { ctx ->
            org.caro.receiver.input.CaroWheelKeyService.queryBindState(ctx).name
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.bootStartSurfaceIntent = { ctx ->
            org.caro.receiver.startup.BootStart.surfaceIntent(ctx)
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.bootStartCanDrawOverlays = { ctx ->
            org.caro.receiver.startup.BootStart.canDrawOverlays(ctx)
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.bootStartEnabled = { ctx ->
            org.caro.receiver.startup.BootStart.isEnabled(ctx)
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.accessibilityIntents = { ctx ->
            org.caro.receiver.vehicle.AccessibilitySettingsLauncher.intents(ctx)
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.wakeStartupPreProbe = { reason -> ensureStartupPreProbe(reason) }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.prewarmKnownPhone = { address, source ->
            wirelessIfCreated?.prewarmForKnownPhone(address, source)
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.onPhoneBluetooth = { connected, address ->
            wirelessIfCreated?.onPhoneBluetooth(connected, address, pendingResult = null)
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.currentVehicle = { ctx ->
            org.caro.receiver.vehicle.VehicleRuntime.current(ctx)
        }
        org.caro.receiver.platform.host.HostRuntimeCallbacks.updateCapability = { type, state, evidence, missingSignal, impact, stepRaw, stepTranslated, stepSend, stepAck ->
            runCatching {
                org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.update(
                    type = type,
                    state = org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.Availability.valueOf(state),
                    evidence = evidence,
                    missingSignal = missingSignal,
                    impact = impact,
                    stepRaw = stepRaw,
                    stepTranslated = stepTranslated,
                    stepSend = stepSend,
                    stepAck = stepAck,
                )
            }
        }
        val onCreateStart = SystemClock.elapsedRealtime()
        org.caro.receiver.update.AppUpdater.restoreChannel(this)
        org.caro.receiver.protocolhost.ProtocolCapabilityRegistry.init(this)
        org.caro.receiver.settings.BrandProfileStore.init(this)
        if (BuildConfig.DEBUG) TestIsolation.start(this)
        migrateLegacyOpenHcPrefsIfNeeded()
        // 一启动就开始记自己的日志（「设置 → 诊断 → 导出诊断日志」用），越早越能把启动过程记全。
        LogRecorder.start(this)
        // 协议 → 车型的中性输出桥：协议手指只调契约，底座按当前车型转发到车型输出。
        org.caro.receiver.projection.api.ProjectionVehicleBridge.register(
            org.caro.receiver.vehicle.VehicleProtocolRelay(this),
        )
        // 底座中转：协议侧的 523 插拔/通话探针状态接到当前车型的通话浮窗屏蔽（车型侧不认识协议）。
        org.caro.receiver.vehicle.VehicleBridge.attach(this)
        refreshVehicleWheelBindings()
        Log.i(
            TAG,
            "应用冷启动：CarO ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}，${BuildConfig.BUILD_TYPE}），" +
                "系统 Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}），" +
                "机型 ${Build.MANUFACTURER} ${Build.MODEL}，构建：${BuildConfig.BUILD_FEATURES}",
        )
        registerActivityLifecycleCallbacks(uiVisibility)
        // 监听蓝牙与 WiFi/热点状态变化：触发异步后台复核/刷新预探测缓存（T2 差异绝不推翻既有 T0 蓝牙缓存）。
        runCatching {
            val radioFilter = IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
                addAction(WIFI_AP_STATE_CHANGED_ACTION)
            }
            ContextCompat.registerReceiver(this, radioStateReceiver, radioFilter, ContextCompat.RECEIVER_EXPORTED)
        }
        val onCreateMs = (SystemClock.elapsedRealtime() - onCreateStart).coerceAtLeast(0L)
        Log.i(TAG, "启动分级预热 onCreate 同步项完成：耗时=${onCreateMs}ms")

        // L1 预热（连接必需，立即可用，不睡眠）：身份配置、蓝牙 MAC 探测（仅在车机自带热点模式才并跑热点探测）、加密曲线预热。
        Thread({
            val l1Start = SystemClock.elapsedRealtime()
            try {
                ensureStartupPreProbe("启动L1")
                val identity = IdentityLoader.load(this)
                val identityLoaded = identity is IdentityLoader.Result.Loaded
                org.caro.receiver.core.auth.KotlinAccessoryAuthenticator.warmUp()
                val l1Ms = (SystemClock.elapsedRealtime() - l1Start).coerceAtLeast(0L)
                Log.i(TAG, "启动分级预热 L1 完成：耗时=${l1Ms}ms（身份=${if (identityLoaded) "已加载" else "缺失"}，车机热点预探=${wirelessPrefs.carHotspot}）")
                startDeferredL2WarmUp(identityLoaded)
            } catch (t: Throwable) {
                Log.w(TAG, "启动 L1 预热异常：${t.javaClass.simpleName}：${t.message}")
            }
        }, "CarO-WarmUp-L1").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY
        }.start()
    }

    /** L2 非关键预热：不与冷启动首连争抢 CPU/ADB，在低优先级后台线程异步完成。 */
    private fun startDeferredL2WarmUp(identityLoaded: Boolean) {
        Thread({
            val l2Start = SystemClock.elapsedRealtime()
            try {
                val migration = getSharedPreferences("caro_migration", MODE_PRIVATE)
                if (!migration.getBoolean("removed_multi_device", false)) {
                    val removed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        deleteSharedPreferences("caro_multi_device")
                    } else {
                        getSharedPreferences("caro_multi_device", MODE_PRIVATE).edit().clear().commit()
                    }
                    if (removed) migration.edit().putBoolean("removed_multi_device", true).apply()
                }
                org.caro.receiver.audio.VolumeChangeLogger.start(this)
                // 「补全手机蓝牙配对」上次没改回去的车机蓝牙名称（进程中途没了）：现在改回去，蓝牙关着就等它打开。
                LePairingNames.restoreIfNeeded(this, "应用启动")
                recoverAdbSwitchesIfNeeded("应用启动")
                val reg = projectionRegistry
                logStartupSnapshot(identityLoaded, reg)
                // 车型判定日志锚点（三层重构前后对照用）：选了谁、依据是指纹还是设置，只此一行，不记任何身份信息。
                org.caro.receiver.vehicle.VehicleRuntime.logChoice(this)
                // 当前车型自己的启动后预热（广播/设备探针等）：由车型 UI 插件提供，底座不点名车型。
                runCatching { org.caro.receiver.vehicle.VehicleUi.plugin(this)?.onAppStart(this) }
                // 车机身份码：启动记原料层级（不记值）、长短 ID 与车型类；不依赖车型层即可算出，放 L2 不拖首连。
                runCatching { org.caro.receiver.identity.DeviceIdentity.logStartup(this) }
                // 无障碍假绑定自愈（WRITE_SECURE_SETTINGS 通道）：启动 5 秒后对账一次，等系统绑定窗口。
                Handler(Looper.getMainLooper()).postDelayed({
                    org.caro.receiver.vehicle.VehicleBridge.accessibility(this)?.reconcile("启动")
                }, 5_000L)
                // 自动全量日志上报：启动 12 秒后把上次会话的日志增量（含无网络期间积攒的）补报上去，
                // 之后断开会话、网络恢复时也会自动续报。独立于「一键上报」，互不影响。
                Handler(Looper.getMainLooper()).postDelayed({
                    org.caro.receiver.diagnostics.AutoLogUploader.start(this)
                }, 12_000L)
                RootLogoStatus.check()
                MediaKeys.probeLongPress()
                val l2Ms = (SystemClock.elapsedRealtime() - l2Start).coerceAtLeast(0L)
                Log.i(TAG, "启动分级预热 L2 完成：耗时=${l2Ms}ms")
            } catch (t: Throwable) {
                Log.w(TAG, "启动 L2 预热异常：${t.javaClass.simpleName}：${t.message}")
            }
        }, "CarO-WarmUp-L2").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }.start()
    }

    /** 幂等触发异步并行预探测（蓝牙 MAC 必跑；宿主机热点七路仅在使用车机自带热点时跑，避免直连模式白耗 1.3s）。 */
    internal fun ensureStartupPreProbe(trigger: String = "首帧就绪") {
        val needHotspotProbe = wirelessPrefs.carHotspot
        startupPreProbe.ensureStarted(
            trigger = trigger,
            probeBluetooth = { runBluetoothPreProbe(refresh = false, reason = trigger) },
            probeHotspot = if (needHotspotProbe) ({ runHotspotPreProbe() }) else null,
        )
    }

    /** 手动切换热点设置或需要主动后台刷新时异步触发预探测。 */
    internal fun launchStartupPreProbe(trigger: String = "设置变更") {
        startupPreProbe.refreshAsync(
            trigger = trigger,
            probeBluetooth = null,
            probeHotspot = { runHotspotPreProbe() },
        )
    }

    /** 仅等待蓝牙 MAC 预探测完成（不被热点七路 ADB 探测阻塞；蓝牙已有可信缓存时立即返回 0ms）。 */
    internal fun awaitBluetoothPreProbe(maxWaitMillis: Long = StartupPreProbeCoordinator.DEFAULT_TOTAL_TIMEOUT_MS) {
        if (HostBluetoothAddress.snapshot().address != null) return
        if (startupPreProbe.isBluetoothInFlight) {
            val t0 = SystemClock.elapsedRealtime()
            val finished = startupPreProbe.awaitBluetoothInFlight(maxWaitMillis)
            val waited = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
            DiagnosticDecisionLog.decision("接入等待蓝牙MAC预探测完成：finished=$finished，等待 ${waited}ms")
        }
    }

    /** 仅在使用车机自带热点时等待在途热点预探测完成。 */
    internal fun awaitHotspotPreProbe(maxWaitMillis: Long = StartupPreProbeCoordinator.DEFAULT_TOTAL_TIMEOUT_MS) {
        if (startupPreProbe.isHotspotInFlight) {
            val t0 = SystemClock.elapsedRealtime()
            val finished = startupPreProbe.awaitHotspotInFlight(maxWaitMillis)
            val waited = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
            DiagnosticDecisionLog.decision("接入等待热点预探测完成：finished=$finished，等待 ${waited}ms")
        }
    }

    /** 手机接入或读取 MAC/热点前等待在途预探测完成（最多 2 秒），避免拿旧空值决策。 */
    internal fun awaitStartupPreProbe(maxWaitMillis: Long = StartupPreProbeCoordinator.DEFAULT_TOTAL_TIMEOUT_MS) {
        if (startupPreProbe.isInFlight) {
            val t0 = SystemClock.elapsedRealtime()
            val finished = startupPreProbe.awaitInFlight(maxWaitMillis)
            val waited = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
            DiagnosticDecisionLog.decision("接入等待预探测完成：finished=$finished，等待 ${waited}ms")
        }
    }

    /** 缓存超 5 分钟或蓝牙 MAC 处于冲突待复测态时，后台静默刷新。 */
    internal fun refreshPreProbeIfStale(trigger: String) {
        if (HostBluetoothAddress.needsBackgroundRefresh()) {
            startupPreProbe.refreshAsync(
                trigger = trigger,
                probeBluetooth = { runBluetoothPreProbe(refresh = true, reason = trigger) },
                probeHotspot = null,
            )
        }
    }

    private fun runBluetoothPreProbe(refresh: Boolean, reason: String): String {
        val snap = if (refresh) {
            HostBluetoothAddress.refresh(this, reason)
        } else {
            DeviceInfo.systemBluetoothAddress(this)
            HostBluetoothAddress.snapshot()
        }
        return snap.formatPreProbeSummary()
    }

    private fun runHotspotPreProbe(): String {
        val allowAutoOpen = wirelessPrefs.carHotspot && CarHotspotAutoPreferences(this).enabled
        val result = hostHotspotProvisioner.preProbe(
            preferredBand = wirelessPrefs.carHotspotBand,
            canOpen = { carHotspotAuto.canOpenQuietly().hotspotOpenFailure() },
            allowAutoOpen = allowAutoOpen,
            manualFallback = wirelessPrefs.carHotspotSettings(),
        )
        return HostHotspotPolicy.formatPreparationSummary(result)
    }

    private fun logStartupSnapshot(identityLoaded: Boolean, registry: ProjectionRegistry) {
        val sdk = Build.VERSION.SDK_INT
        val metrics = resources.displayMetrics
        val appSettings = AppSettings(this)
        val wirelessPrefs = WirelessPreferences(this)
        val audioPrefs = AudioPreferences(this)
        val clarity = ClarityPreferences(this).clarity
        val wiredMode = WiredNetworkPreferences(this).mode
        val carHotspotAutoEnabled = org.caro.receiver.wifi.CarHotspotAutoPreferences(this).enabled
        val wirelessModeLabel = when {
            wirelessPrefs.carHotspot -> "车机自带热点(${wirelessPrefs.carHotspotBand.label},自动打开=$carHotspotAutoEnabled)"
            wirelessPrefs.usesWifiDirect -> "WiFi直连"
            else -> "本地热点"
        }
        val missingPerms = WirelessPermissions.missing(sdk) {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
        val canInstallUnknown = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }
        val extSummary = registry.extensions.value.joinToString("、") {
            "${it.protocol.displayName}(${if (it.enabled) "开" else "关"},凭据=${if (it.credentialsReady) "就绪" else "缺失"})"
        }.ifEmpty { "无" }
        Log.i(
            TAG,
            "启动配置快照：屏幕=${metrics.widthPixels}x${metrics.heightPixels}@${metrics.densityDpi}dpi，" +
                "默认协议=${appSettings.defaultProtocolId}，清晰度=${clarity.key}，帧率=${if (appSettings.fps == 0) "自动" else "${appSettings.fps}fps"}，" +
                "缩放=${appSettings.uiScalePercent}%，全屏=${appSettings.fullScreen}，有线方式=$wiredMode，无线方式=$wirelessModeLabel，" +
                "声音=${audioPrefs.enabled}，麦克风=${audioPrefs.micEnabled}，自动回连=${wirelessPrefs.connectOnBluetooth}，" +
                "蓝牙静默=${wirelessPrefs.bluetoothSilentMode}，仅有线=${wirelessPrefs.wiredOnly}，" +
                "日志脱敏=${appSettings.redactLogs}，身份参数=${if (identityLoaded) "已加载" else "缺失"}",
        )
        Log.i(
            TAG,
            "启动权限与扩展：开机自启=${BootStart.isEnabled(this)}，悬浮窗=${BootStart.canDrawOverlays(this)}，" +
                "未知来源安装=$canInstallUnknown，扩展协议=$extSummary，" +
                "无线缺权限=${if (missingPerms.isEmpty()) "无" else missingPerms.joinToString("、") { it.substringAfterLast('.') }}",
        )
    }

    /**
     * 覆盖升级无损迁移：从旧版 `openhc-*`/`openhc_*` SharedPreferences 一次性搬迁至新 `caro-*`/`caro_*`，
     * 保留用户既有设置、CarPlay 身份与配对、自定义方向盘键映射及异常退出残留的 ADB/蓝牙恢复记录。
     */
    private fun migrateLegacyOpenHcPrefsIfNeeded() {
        val marker = getSharedPreferences("caro_migration", MODE_PRIVATE)
        if (marker.getBoolean("migrated_openhc_prefs_v1", false)) return
        val prefsDir = java.io.File(applicationInfo.dataDir, "shared_prefs")
        val legacyFiles = prefsDir.listFiles { _, name ->
            (name.startsWith("openhc-") || name.startsWith("openhc_")) && name.endsWith(".xml")
        }.orEmpty()
        for (file in legacyFiles) {
            val oldName = file.name.removeSuffix(".xml")
            if (oldName == "openhc_multi_device") continue
            val newName = "caro" + oldName.removePrefix("openhc")
            val oldPrefs = getSharedPreferences(oldName, MODE_PRIVATE)
            val newPrefs = getSharedPreferences(newName, MODE_PRIVATE)
            val oldAll = oldPrefs.all
            if (oldAll.isEmpty() || newPrefs.all.isNotEmpty()) continue
            val editor = newPrefs.edit()
            for ((k, v) in oldAll) {
                when (v) {
                    is Boolean -> editor.putBoolean(k, v)
                    is Int -> editor.putInt(k, v)
                    is Long -> editor.putLong(k, v)
                    is Float -> editor.putFloat(k, v)
                    is String -> editor.putString(k, v)
                    is Set<*> -> editor.putStringSet(k, v.filterIsInstance<String>().toSet())
                }
            }
            editor.commit()
        }
        marker.edit().putBoolean("migrated_openhc_prefs_v1", true).commit()
    }

    /** 车型声明的方控系统广播接收器强引用（系统注册后也留一份，避免被回收）。 */
    private val vehicleBroadcastReceivers = mutableListOf<BroadcastReceiver>()

    /** 手动切换车型后即时刷新：身份码车型分类、方控键码/广播、协议中转监听都切到新车型。 */
    internal fun onVehicleSwitched() {
        runCatching { org.caro.receiver.identity.DeviceIdentity.onVehicleChanged(this) }
            .onFailure { Log.w(TAG, "身份码车型分类刷新失败：${it.javaClass.simpleName}") }
        refreshVehicleWheelBindings()
        org.caro.receiver.vehicle.VehicleBridge.attach(this)
        runCatching { projectionRegistryIfCreated?.refreshForVehicleChange() }
    }

    private fun refreshVehicleWheelBindings() {
        if (vehicleBroadcastReceivers.isNotEmpty()) {
            for (receiver in vehicleBroadcastReceivers) runCatching { unregisterReceiver(receiver) }
            vehicleBroadcastReceivers.clear()
        }
        MediaKeys.installVehicleKeys(org.caro.receiver.vehicle.VehicleBridge.wheelKeys(this)?.keys)
        registerVehicleWheelBroadcasts()
    }

    /** 进程级注册当前车型声明的方控系统广播（例如比亚迪方向盘挂断/复用键）：按键数据与动作全由车型契约提供。 */
    private fun registerVehicleWheelBroadcasts() {
        val wheelBroadcasts = org.caro.receiver.vehicle.VehicleBridge.wheelKeys(this)?.broadcasts.orEmpty()
        for (broadcast in wheelBroadcasts) {
            val action = broadcast.action
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != action) return
                    org.caro.receiver.vehicle.VehicleBridge.wheelKeys(context)?.onRawBroadcast(intent)
                    val rawKey = broadcast.keycodeExtra?.let { extra ->
                        runCatching { intent.getIntExtra(extra, -1) }.getOrNull() ?: -1
                    } ?: -1
                    if (rawKey <= 0) {
                        val fixed = broadcast.fixedKey
                        if (fixed != null) {
                            MediaKeys.onBroadcastKey(fixed.androidKeyCode, broadcast.label)
                            return
                        }
                        val allowed = broadcast.allowedRawKeys.sorted().joinToString("、")
                        Log.i(TAG, "挂断广播键码缺失或非 $allowed，仅记录")
                        return
                    }
                    if (rawKey !in broadcast.allowedRawKeys) {
                        val allowed = broadcast.allowedRawKeys.sorted().joinToString("、")
                        Log.i(TAG, "挂断广播键码缺失或非 $allowed，仅记录")
                        return
                    }
                    MediaKeys.onBroadcastKey(rawKey, broadcast.label)
                }
            }
            vehicleBroadcastReceivers += receiver
            runCatching {
                ContextCompat.registerReceiver(this, receiver, IntentFilter(action), ContextCompat.RECEIVER_EXPORTED)
            }.onSuccess { Log.i(TAG, "挂断广播已注册 $action") }
                .onFailure { Log.w(TAG, "挂断广播注册失败 ${it.javaClass.name}") }
        }
    }

    /** 监听蓝牙与 WiFi/热点开关变化：异步复核蓝牙 MAC / 刷新热点缓存。 */
    private val radioStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (state == BluetoothAdapter.STATE_ON || state == BluetoothAdapter.STATE_OFF) {
                        startupPreProbe.refreshAsync(
                            trigger = "蓝牙状态变化($state)",
                            probeBluetooth = { runBluetoothPreProbe(refresh = true, reason = "蓝牙状态变化($state)") },
                        )
                    }
                }
                WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                    if (state == WifiManager.WIFI_STATE_ENABLED || state == WifiManager.WIFI_STATE_DISABLED) {
                        hostHotspotProvisionerIfCreated?.invalidate("WiFi状态变化($state)")
                        startupPreProbe.refreshAsync(
                            trigger = "WiFi状态变化($state)",
                            probeHotspot = { runHotspotPreProbe() },
                        )
                    }
                }
                WIFI_AP_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra("wifi_state", -1)
                    if (state == 11 || state == 13) {
                        hostHotspotProvisionerIfCreated?.invalidate("热点开关状态变化($state)")
                        startupPreProbe.refreshAsync(
                            trigger = "热点开关状态变化($state)",
                            probeHotspot = { runHotspotPreProbe() },
                        )
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "CarO-App"
        const val WIFI_AP_STATE_CHANGED_ACTION = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        /** 有线还没接上手机的阶段：准备中、等插线。 */
        val WIRED_WAITING_PHASES = setOf(Phase.PREPARING, Phase.WAITING_FOR_PHONE)
    }
}
