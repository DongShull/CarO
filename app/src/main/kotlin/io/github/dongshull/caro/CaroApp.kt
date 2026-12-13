package io.github.dongshull.caro

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.adb.LocalAdbManager
import io.github.dongshull.caro.byd.BydAppYieldController
import io.github.dongshull.caro.byd.BydCallPopupController
import io.github.dongshull.caro.byd.BydClusterSongController
import io.github.dongshull.caro.connection.ConnectionController
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.diagnostics.LogRecorder
import io.github.dongshull.caro.input.MediaKeys
import io.github.dongshull.caro.multidevice.MultiDeviceCoordinator
import io.github.dongshull.caro.platform.bluetooth.CarBluetoothMusicDrop
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.media.MediaKeyForwarder
import io.github.dongshull.caro.projection.ProjectionRegistry
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.AudioPreferences
import io.github.dongshull.caro.settings.WirelessPreferences
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.startup.ProjectionSurfacer
import io.github.dongshull.caro.wireless.LePairingNames
import io.github.dongshull.caro.wireless.WirelessPermissions
import io.github.dongshull.caro.wifi.CarHotspotAuto
import io.github.dongshull.caro.wifi.ScanPause
import io.github.dongshull.caro.wifi.createCarHotspotAuto
import io.github.dongshull.caro.wifi.createScanPause
import io.github.dongshull.caro.wireless.WirelessController

class CaroApp : Application() {

    private val connectionLazy = lazy {
        ConnectionController(this).also { controller ->
            // 有线开始时无线让出等回连，有线结束后无线再回到等待。
            controller.addHostListener {
                wirelessIfCreated?.onWiredChanged()
                projectionRegistryIfCreated?.onHiCarChanged()
                if (BootStart.SILENT_AVAILABLE || wirelessPrefs.bluetoothSilentMode) surfacer.onStateChanged()
                io.github.dongshull.caro.widget.CaroWidgetUpdater.updateAll(this)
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
            stopWiredWaiting = { connectionIfCreated?.stop(userInitiated = false) },
            // 仅在确实插着数据线且没有其他协议（如 CarPlay）运行时才恢复有线，防止抢占当前投屏或误弹插线卡。
            resumeWiredWaiting = {
                if (BootStart.phonePlugged(this) && projectionRegistryIfCreated?.hasActiveExtension() != true) {
                    connection.start(userInitiated = false)
                }
            },
            phoneOnCable = { BootStart.phonePlugged(this) },
            otherProtocolActive = { projectionRegistryIfCreated?.hasActiveExtension() == true },
        ).also { controller ->
            controller.addHostListener {
                projectionRegistryIfCreated?.onHiCarChanged()
                if (BootStart.SILENT_AVAILABLE || wirelessPrefs.bluetoothSilentMode) surfacer.onStateChanged()
                io.github.dongshull.caro.widget.CaroWidgetUpdater.updateAll(this)
            }
        }
    }

    /** 无线投屏的总调度，进程内唯一；和有线互斥（有线在进行时不开始）。 */
    val wireless: WirelessController by wirelessLazy

    /** 无线调度已经建了才返回它：只想看一眼状态时不为此去建。 */
    internal val wirelessIfCreated: WirelessController? get() = if (wirelessLazy.isInitialized()) wireless else null

    private val projectionRegistryLazy = lazy { ProjectionRegistry(this) }
    private val multiDeviceLazy = lazy { MultiDeviceCoordinator(this) }

    /** 多协议投屏注册中心（核心 HiCar + 按需编入的可选扩展协议）。 */
    internal val projectionRegistry: ProjectionRegistry by projectionRegistryLazy

    internal val projectionRegistryIfCreated: ProjectionRegistry?
        get() = if (projectionRegistryLazy.isInitialized()) projectionRegistry else null

    /** App 层面多手机优先级连接与自动降级协调器（单车机支持多台华为/苹果手机按优先级自动衔接）。 */
    internal val multiDevice: MultiDeviceCoordinator by multiDeviceLazy

    internal val multiDeviceIfCreated: MultiDeviceCoordinator?
        get() = if (multiDeviceLazy.isInitialized()) multiDevice else null

    private val scanPauseLazy = lazy { createScanPause(this) }
    private val carHotspotAutoLazy = lazy { createCarHotspotAuto(this) }
    private val bydCallPopupLazy = lazy { BydCallPopupController(this) }
    private val bydClusterSongLazy = lazy { BydClusterSongController(this) }
    private val bydAppYieldLazy = lazy { BydAppYieldController(this) }
    private val localAdbManagerLazy = lazy { LocalAdbManager(this) }
    private val permissionWatchdogLazy = lazy { io.github.dongshull.caro.startup.PermissionWatchdog(this) }

    /** 进程级本机网络 ADB 统一管理中心（授权状态机、钥匙重配、7 天保活心跳、蓝牙唤醒哨兵）。 */
    internal val localAdbManager: LocalAdbManager by localAdbManagerLazy
    internal val localAdbManagerIfCreated: LocalAdbManager?
        get() = if (localAdbManagerLazy.isInitialized()) localAdbManager else null

    /** 进程级全权限授权看门狗（0.3.51 改进 1 & 2：每 5 分钟及关键时机自检自愈）。 */
    internal val permissionWatchdog: io.github.dongshull.caro.startup.PermissionWatchdog by permissionWatchdogLazy
    internal val permissionWatchdogIfCreated: io.github.dongshull.caro.startup.PermissionWatchdog?
        get() = if (permissionWatchdogLazy.isInitialized()) permissionWatchdog else null

    /** 「连接时暂停车机 WiFi 扫描」（可选，默认关）。 */
    internal val scanPause: ScanPause by scanPauseLazy
    internal val scanPauseIfCreated: ScanPause? get() = if (scanPauseLazy.isInitialized()) scanPause else null

    /** 「自动打开车机热点」（可选，默认关）。 */
    internal val carHotspotAuto: CarHotspotAuto by carHotspotAutoLazy
    internal val carHotspotAutoIfCreated: CarHotspotAuto? get() = if (carHotspotAutoLazy.isInitialized()) carHotspotAuto else null

    /** 「屏蔽比亚迪原生来电浮窗」（HiCar + CarPlay 通用，可选网络 ADB，默认关）。 */
    internal val bydCallPopup: BydCallPopupController by bydCallPopupLazy
    internal val bydCallPopupIfCreated: BydCallPopupController?
        get() = if (bydCallPopupLazy.isInitialized()) bydCallPopup else null

    /** 「比亚迪仪表盘显示当前歌名」（HiCar + CarPlay 通用，可选网络 ADB，默认关）。 */
    internal val bydClusterSong: BydClusterSongController by bydClusterSongLazy
    internal val bydClusterSongIfCreated: BydClusterSongController?
        get() = if (bydClusterSongLazy.isInitialized()) bydClusterSong else null

    /** 「投屏认证期间停用车机高德与全退出路径强还原」（HiCar + CarPlay 双协议通用）。 */
    internal val bydAppYield: BydAppYieldController by bydAppYieldLazy
    internal val bydAppYieldIfCreated: BydAppYieldController?
        get() = if (bydAppYieldLazy.isInitialized()) bydAppYield else null

    /** 当前是否仍有任意投屏协议（有线 HiCar / 无线 HiCar / CarPlay 等扩展协议）处于投屏中。 */
    internal fun hasAnyProjectionActive(): Boolean {
        val wiredProjecting = connectionIfCreated?.state?.value?.phase == Phase.PROJECTING
        val wirelessProjecting = wirelessIfCreated?.state?.value?.phase == io.github.dongshull.caro.wireless.WirelessPhase.PROJECTING
        val extProjecting = projectionRegistryIfCreated?.coordinator?.projectingBackend()?.protocol?.builtIn == false
        return wiredProjecting || wirelessProjecting || extProjecting
    }

    /** 应用关闭、从最近任务划掉或投屏服务销毁时的车机高德强还原兜底。 */
    internal fun restoreBydYieldOnExit(reason: String, forceIgnoreActive: Boolean = false) {
        if (bydAppYieldLazy.isInitialized() || BydAppYieldController.hasPendingRestore(this)) {
            bydAppYield.onAppOrServiceExit(reason) { if (forceIgnoreActive) false else hasAnyProjectionActive() }
        }
    }

    /** 无线偏好常驻实例，供连接监听与静默弹出逻辑复用，避免状态变化时反复新建对象。 */
    internal val wirelessPrefs: WirelessPreferences by lazy { WirelessPreferences(this) }

    /** 本应用有没有界面在前台。 */
    internal val uiVisibility = UiVisibility()

    /** 开机静默连接：手机连上时把界面带到前台（静默关着时什么都不做）。 */
    private val surfacer by lazy { ProjectionSurfacer(this) }

    /** 只有确实已创建或磁盘上留有待恢复记号时才触发恢复，避免无谓创建两条 ADB 后台线程。 */
    internal fun recoverAdbSwitchesIfNeeded(why: String) {
        runCatching {
            if (scanPauseLazy.isInitialized() || io.github.dongshull.caro.wifi.ScanPausePreferences(this).pending) {
                scanPause.recover(why)
            }
        }.onFailure { Log.w(TAG, "Wi-Fi 扫描状态恢复失败：${it.message}") }
        runCatching {
            if (carHotspotAutoLazy.isInitialized() || io.github.dongshull.caro.wifi.CarHotspotAutoPreferences(this).pending) {
                carHotspotAuto.recover(why)
            }
        }.onFailure { Log.w(TAG, "热点状态恢复失败：${it.message}") }
        runCatching {
            if (bydAppYieldLazy.isInitialized() || BydAppYieldController.hasPendingRestore(this)) {
                bydAppYield.recoverOnStartup(why)
            }
        }.onFailure { Log.w(TAG, "车机应用状态恢复失败：${it.message}") }
        // 同时触发可拔插扩展协议（如 CarPlay）的启动恢复（如上次崩溃残留的 Wi-Fi 扫描暂停租约）。
        runCatching { projectionRegistry.recoverExtensionsOnStartup() }
            .onFailure { Log.w(TAG, "扩展协议启动恢复失败：${it.message}") }
    }

    override fun onCreate() {
        super.onCreate()
        // 只有用户开过 Root 选项才在冷启动主动执行 su，避免“从没用过 Root”也被每次开机弹授权框。
        if (io.github.dongshull.caro.root.RootOptions.hasEnabledOption(this) ||
            io.github.dongshull.caro.root.RootBattery.hasPendingRestore(this) ||
            io.github.dongshull.caro.root.RootWifi.hasPendingRestore(this)
        ) {
            io.github.dongshull.caro.root.RootAccess.start {
                io.github.dongshull.caro.root.RootBattery.reconcile(this)
                io.github.dongshull.caro.root.RootWifi.reconcile(this)
                // Root 检测完成后同步桌面图标的绿环别名，不必等下一次 onStop/开机广播。
                io.github.dongshull.caro.ui.LauncherIconController.syncForTheme(
                    this,
                    io.github.dongshull.caro.ui.Palette.dark,
                )
            }
        }
        io.github.dongshull.caro.net.ProjectionWifiQuality.start(this)
        migrateLegacyOpenHcPrefsIfNeeded()
        // 一启动就开始记自己的日志（「设置 → 诊断 → 导出诊断日志」用），越早越能把启动过程记全。
        LogRecorder.start(this)
        Log.i(
            TAG,
            "应用冷启动：CarO ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}，${BuildConfig.BUILD_TYPE}），" +
                "系统 Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}），" +
                "机型 ${Build.MANUFACTURER} ${Build.MODEL}，构建：${BuildConfig.BUILD_FEATURES}",
        )
        registerActivityLifecycleCallbacks(uiVisibility)
        io.github.dongshull.caro.connection.ManualStopGuard.ensureLoaded(this)
        io.github.dongshull.caro.connection.ManualStopGuard.addListener {
            io.github.dongshull.caro.widget.CaroWidgetUpdater.updateAll(this)
        }
        io.github.dongshull.caro.widget.CaroWidgetUpdater.updateAll(this)
        // 进程级注册比亚迪方向盘挂断/复用键系统广播：即使 CarO 退到后台，HiCar 与 CarPlay 通话也能正常一键挂断。
        runCatching {
            ContextCompat.registerReceiver(
                this,
                bydHangupReceiver,
                IntentFilter(BYD_HANGUP_ACTION),
                ContextCompat.RECEIVER_EXPORTED,
            )
        }.onFailure { Log.w(TAG, "注册方向盘按键广播失败：${it.message}") }
        // 进程级监听屏幕亮起：车机熄屏唤醒后第一时间加急运行一次权限看门狗自愈（不新增独立进程）。
        runCatching {
            ContextCompat.registerReceiver(
                this,
                screenOnWatchdogReceiver,
                IntentFilter(Intent.ACTION_SCREEN_ON),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure { Log.w(TAG, "注册亮屏广播失败：${it.message}") }
        // 解码基准挪到冷启动 2 分钟后且避开投屏，避免和首帧/投屏解码抢硬解资源。
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (!io.github.dongshull.caro.device.DeviceProfile.telemetry.value.active) {
                io.github.dongshull.caro.device.DeviceProfile.ensureDecodeBenchmark(this)
            }
        }, 120_000L)
        fun startStartupTask(name: String, work: () -> Unit) {
            Thread({
                try {
                    work()
                } catch (e: Exception) {
                    Log.w(TAG, "启动任务 $name 失败：${e.javaClass.simpleName}：${e.message}")
                }
            }, "CarO-Startup-$name").apply { isDaemon = true }.start()
        }
        startStartupTask("Profile") { io.github.dongshull.caro.device.DeviceProfile.warmUpOnBackgroundThread(this) }
        startStartupTask("BluetoothName") { LePairingNames.restoreIfNeeded(this, "应用启动") }
        startStartupTask("BluetoothAudio") { CarBluetoothMusicDrop.restoreIfNeeded(this) }
        startStartupTask("Restore") { recoverAdbSwitchesIfNeeded("应用启动") }
        startStartupTask("Adb") { localAdbManager.startBackgroundTasks("应用启动") }
        startStartupTask("Watchdog") { permissionWatchdog.start("应用启动") }
        startStartupTask("Authenticator") { io.github.dongshull.caro.core.auth.KotlinAccessoryAuthenticator.warmUp() }
        startStartupTask("Snapshot") {
            logStartupSnapshot(IdentityLoader.load(this) is IdentityLoader.Result.Loaded, projectionRegistry)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        io.github.dongshull.caro.device.DeviceProfile.onTrimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        io.github.dongshull.caro.device.DeviceProfile.onTrimMemory(
            android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            lowMemory = true,
        )
    }

    private fun logStartupSnapshot(identityLoaded: Boolean, registry: ProjectionRegistry) {
        val sdk = Build.VERSION.SDK_INT
        val metrics = resources.displayMetrics
        val appSettings = AppSettings(this)
        val wirelessPrefs = WirelessPreferences(this)
        val audioPrefs = AudioPreferences(this)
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
                "默认协议=${appSettings.defaultProtocolId}，缩放=${appSettings.uiScalePercent}%，全屏=${appSettings.fullScreen}，" +
                "声音=${audioPrefs.enabled}，麦克风=${audioPrefs.micEnabled}，自动回连=${wirelessPrefs.connectOnBluetooth}，" +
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
            if (!editor.commit()) {
                Log.w(TAG, "旧版设置迁移写盘失败，下次启动重试：$oldName")
                return
            }
        }
        marker.edit().putBoolean("migrated_openhc_prefs_v1", true).commit()
    }

    /** 比亚迪 DiLink 方向盘挂断/复用键（314/309）在系统层吞掉 KeyEvent，松手后通过本系统广播通知（全进程共享）。 */
    private val bydHangupReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BYD_HANGUP_ACTION) return
            if (!hasAnyProjectionActive()) return
            val rawKey = intent.getIntExtra("keycode", MediaKeyForwarder.KEYCODE_BYD_HANG_UP)
            val keyCode = if (rawKey in BYD_BROADCAST_ALLOWED_KEYS) rawKey else MediaKeyForwarder.KEYCODE_BYD_HANG_UP
            MediaKeys.onBroadcastKey(keyCode, "BYD 挂断广播")
        }
    }

    /** 车机屏幕亮起时加急触发一次权限看门狗自检自愈。 */
    private val screenOnWatchdogReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON) {
                permissionWatchdogIfCreated?.triggerNow("屏幕亮起")
            }
        }
    }

    private companion object {
        const val TAG = "CarO-App"
        const val BYD_HANGUP_ACTION = "com.byd.btcall.action.CLOSE_BLUETOOTHSETTING"
        /** 仅放行挂断/接听/复用通话键码，避免导出广播被外部应用伪造注入任意媒体/语音键。 */
        val BYD_BROADCAST_ALLOWED_KEYS = setOf(
            MediaKeyForwarder.KEYCODE_BYD_HANG_UP,
            MediaKeyForwarder.KEYCODE_BYD_MULTIPLEXING,
            MediaKeyForwarder.KEYCODE_BYD_DIAL_ANSWER,
            MediaKeyForwarder.KEYCODE_CALL,
            MediaKeyForwarder.KEYCODE_ENDCALL,
            MediaKeyForwarder.KEYCODE_HEADSETHOOK,
        )
        /** 有线还没接上手机的阶段：准备中、等插线。 */
        val WIRED_WAITING_PHASES = setOf(Phase.PREPARING, Phase.WAITING_FOR_PHONE)
    }
}
