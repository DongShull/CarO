package org.caro.receiver

import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.protocol.hicar.host.BuildConfig

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import org.caro.receiver.audio.MicPermission
import org.caro.receiver.connection.CarHome
import org.caro.receiver.connection.ConnectionController
import org.caro.receiver.connection.DeviceInfo
import org.caro.receiver.connection.DisplayPlan
import org.caro.receiver.connection.Notice
import org.caro.receiver.connection.Phase
import org.caro.receiver.connection.ResolutionChoice
import org.caro.receiver.diagnostics.DiagnosticDecisionLog
import org.caro.receiver.net.HostNetworkMonitor
import org.caro.receiver.platform.log.Log
import org.caro.receiver.platform.media.MediaKeyForwarder
import org.caro.receiver.platform.net.VpnConsent
import org.caro.receiver.platform.usb.PhoneUsbMode
import org.caro.receiver.platform.usb.UsbDescriber
import org.caro.receiver.projection.HiCarProjectionBackend
import org.caro.receiver.projection.ProjectionRegistry
import org.caro.receiver.projection.api.ProjectionCoordinator
import org.caro.receiver.projection.api.ProjectionInput
import org.caro.receiver.projection.api.ProjectionPhase
import org.caro.receiver.projection.api.ProjectionSessionOptions
import org.caro.receiver.projection.toHiSightInput
import org.caro.receiver.projection.toProjectionViewState
import org.caro.receiver.settings.AppSettings
import org.caro.receiver.settings.AudioPreferences
import org.caro.receiver.settings.MediaKeyPreferences
import org.caro.receiver.settings.PendingSetting
import org.caro.receiver.settings.ReconnectReminder
import org.caro.receiver.settings.WiredNetworkMode
import org.caro.receiver.settings.WiredNetworkPreferences
import org.caro.receiver.startup.LaunchTransition
import org.caro.receiver.startup.BootStart
import org.caro.receiver.startup.BootStartPolicy
import org.caro.receiver.ui.ExtensionHomeActions
import org.caro.receiver.ui.HeadUnitAuthDialog
import org.caro.receiver.ui.HomeActions
import org.caro.receiver.ui.currentHomeWarnings
import org.caro.receiver.ui.HomeScreen
import org.caro.receiver.ui.CaroTheme
import org.caro.receiver.ui.Palette
import org.caro.receiver.ui.MirrorPanel
import org.caro.receiver.ui.ProjectionScreen
import org.caro.receiver.ui.ReconnectReminderDialog
import org.caro.receiver.ui.SettingsScreen
import org.caro.receiver.ui.WirelessActions
import org.caro.receiver.ui.pendingSettingsSnapshot
import org.caro.receiver.wireless.WirelessController
import org.caro.receiver.wireless.WirelessPhase
import org.caro.receiver.wireless.WirelessStartFlow

/**
 * 唯一的界面：首页、设置、全屏投屏页。连接本身在 [ConnectionController] 和前台服务里，界面关掉不影响。
 *
 * 插线拉起：设置「插线时不再弹窗」打开后（见 UsbAutoConnect），清单里给华为、荣耀手机声明的 USB 设备过滤器才生效，
 * 插线时系统会问用不用本应用打开，勾了「默认」以后就直接拉起来（经 [onNewIntent] 或 [onCreate]）。
 * 会话中途手机重新枚举也会再拉一次，由调度按状态忽略。
 *
 * 开机自动打开：设置打开后，开机广播接收器打开本界面（见 [BootStart]），这里当作点了「开始」，进入等插线；
 * 要做无线自动回连、插线又能自己把有线带起来时不进入，让无线先等（见 BootStartPolicy.waitForCable）。
 * 「开机静默连接」开着时开机不打开本界面，等待在后台开始；手机连上时用 SHOW_PROJECTION 把本界面带到前台，
 * 这时不开始任何连接，投屏页、连接码由下面按连接状态自己切过去。
 *
 * 开始之前要的授权按顺序拿：通知权限（安卓 13 起，只问一次，拒绝了也照常连接）→ 录音权限（开着车机麦克风时，
 * 只自动问一次，拒绝了照常连接、不声明麦克风）→ VPN 授权（有线连接必需）。
 *
 * 首页只有一张「连接手机」卡片（[HomeScreen]）：点「开始连接」走无线扫码，插线走有线；无线开始前的运行时权限由
 * [WirelessStartFlow] 申请。两种连接同时只能有一种。插线优先：真插上了华为 / 荣耀手机（界面开着时的设备接入、或回到前台时
 * 手机插着，都要闸门开着——手机切换模式的重新枚举不算）就开始有线，无线还在等手机（扫码、等回连、车机在拨）时让出；
 * 手机已经连上无线时不管插线（多半是在充电）。用户在手机插着时点了「停止」，这次插入不再自动开始。
 * 界面回到前台时还看看要不要自动连接无线（[WirelessController.onAppForeground]）。
 */
class MainActivity : ComponentActivity() {

    /**
     * 开始有线的来由。START：点了按钮；BOOT：开机等插线；USB_ATTACHED：系统按「设备接入」拉起（闸门关着的重新枚举也会来）；
     * PLUGGED：确认真插上了手机（界面开着时的设备接入、或回到前台时手机插着），插线优先。
     */
    private enum class StartKind { START, USB_ATTACHED, BOOT, PLUGGED }

    private lateinit var settings: AppSettings
    private var pendingStart: StartKind? = null
    private var pendingExtensionId: String? = null

    private val controller: ConnectionController get() = (application as CaroApp).connection
    private val wireless: WirelessController get() = (application as CaroApp).wireless
    private val registry: ProjectionRegistry get() = (application as CaroApp).projectionRegistry

    /** 无线连接开始前申请权限；结果回调要在 onCreate 之前注册，所以在构造时创建。 */
    private val wirelessStart = WirelessStartFlow(this) { wireless }

    @android.annotation.SuppressLint("InlinedApi")
    private val extensionPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val id = pendingExtensionId ?: return@registerForActivityResult
            if (Manifest.permission.RECORD_AUDIO in results) {
                AudioPreferences(this).micPermissionAsked = true
            }
            val denied = results.filterValues { !it }.keys
            val ext = registry.backend(id)
            val wirelessMode = ext != null && ext.selectedModeId != "wired_usb"
            val fatalDenied = denied.filter { perm ->
                perm == Manifest.permission.BLUETOOTH_CONNECT ||
                    perm == Manifest.permission.NEARBY_WIFI_DEVICES ||
                    (perm == Manifest.permission.ACCESS_FINE_LOCATION && wirelessMode && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU)
            }
            if (fatalDenied.isNotEmpty()) {
                pendingExtensionId = null
                Log.w(TAG, "扩展协议 $id 必需权限被拒，终止启动：${fatalDenied.joinToString("、") { it.substringAfterLast('.') }}")
                Toast.makeText(this, R.string.extensions_notice_permission_denied, Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            if (denied.isNotEmpty()) {
                Log.w(TAG, "扩展协议 $id 非必需权限被拒，继续启动：${denied.joinToString("、") { it.substringAfterLast('.') }}")
            } else {
                Log.i(TAG, "扩展协议 $id 运行时权限已全部授予")
            }
            continueStartExtension(id)
        }

    private val extensionConsent =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val id = pendingExtensionId
            pendingExtensionId = null
            if (id == null) return@registerForActivityResult
            if (result.resultCode == RESULT_OK && VpnConsent.isGranted(this)) {
                Log.i(TAG, "扩展协议 $id 系统授权已通过，准备激活连接")
                activateExtensionNow(id)
            } else {
                Log.w(TAG, "用户拒绝了扩展协议 $id 的系统授权（resultCode=${result.resultCode}）")
                Toast.makeText(this, R.string.extensions_notice_vpn_denied, Toast.LENGTH_LONG).show()
            }
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            DiagnosticDecisionLog.decision("通知权限回调：granted=$granted")
            askNextPermission()
        }

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            DiagnosticDecisionLog.decision("麦克风录音权限回调：granted=$granted")
            if (!granted) {
                Log.i(TAG, "用户没有给录音权限：这次不声明车机麦克风")
                Toast.makeText(this, R.string.mic_permission_denied, Toast.LENGTH_LONG).show()
            }
            askNextPermission()
        }

    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val kind = pendingStart
        pendingStart = null
        if (kind == null) return@registerForActivityResult
        val granted = result.resultCode == RESULT_OK && VpnConsent.isGranted(this)
        DiagnosticDecisionLog.decision("VPN 授权回调：kind=$kind，resultCode=${result.resultCode}，granted=$granted")
        if (granted) {
            dispatch(kind)
        } else {
            Log.i(TAG, "用户没有同意 VPN 授权")
            controller.reportBlocked(Notice.VpnConsentRequired)
        }
    }

    private var lastCarUiModeNight: Boolean? = null
    private var carUiModeLive: Boolean? = null

    override fun onResume() {
        super.onResume()
        syncTheme()
        HostNetworkMonitor.refresh(this, triggerUpdateIfOnline = true)
        (application as? CaroApp)?.refreshPreProbeIfStale("界面恢复")
        CarHome.attach(this)
        measureNavigationBar()
        (application as? CaroApp)?.syncMirrorOverlay("主界面恢复前台")
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val nightNow = org.caro.receiver.ui.isSystemNight(newConfig.uiMode)
        if (lastCarUiModeNight != null && lastCarUiModeNight != nightNow) {
            carUiModeLive = nightNow
        }
        lastCarUiModeNight = nightNow
        syncTheme()
        measureNavigationBar()
        val spec = org.caro.receiver.connection.DisplayArea.screenFor(this, settings.fullScreen)
        DiagnosticDecisionLog.stateIfChanged(
            "display_config",
            "显示配置变更：画布可用=${spec.width}x${spec.height}@${spec.autoFps}fps/${spec.densityDpi}dpi，系统夜间=$nightNow，全屏=${settings.fullScreen}",
        )
        (application as CaroApp).projectionRegistryIfCreated?.onDisplayConfigurationChanged(spec.width, spec.height)
    }

    private fun syncTheme() {
        val currentUiNight = org.caro.receiver.ui.isSystemNight(resources.configuration.uiMode)
        if (lastCarUiModeNight == null) lastCarUiModeNight = currentUiNight
        Palette.themeMode = settings.themeMode
        val dark = settings.resolveDark(this, carSystemNight = carUiModeLive)
        DiagnosticDecisionLog.stateIfChanged(
            "theme_resolve",
            "主题解析：模式=${settings.themeMode}，系统夜间=$carUiModeLive，结果=${if (dark) "深色" else "浅色"}",
        )
        org.caro.receiver.ui.applyDark(dark, window)
        (application as CaroApp).projectionRegistryIfCreated?.setNightMode(dark)
    }

    private fun measureNavigationBar() {
        // 记下底部导航栏的实际高度（不管此刻显不显示），「全屏显示」关时按它让出画面、算声明尺寸。
        window.decorView.post {
            val insets = androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView) ?: return@post
            val bar = insets.getInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom
            if (bar > 0) org.caro.receiver.connection.DisplayArea.measuredNavigationBarHeight = bar
        }
    }

    override fun onPause() {
        CarHome.detach(this)
        super.onPause()
    }

    override fun onDestroy() {
        if (isFinishing) {
            (application as? CaroApp)?.restoreVehicleYieldOnExit("主界面关闭")
        }
        super.onDestroy()
    }

    private var projectionHome: (() -> Boolean)? = null

    /**
     * 在 Compose/DecorView 之前拦截方向盘和硬件媒体键：
     * HiCar 与 CarPlay 等全部扩展协议均统一接入 [org.caro.receiver.input.MediaKeys]（含自定义学习映射与比亚迪私有键码）。
     */
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val action = event.action
        if (action == android.view.KeyEvent.ACTION_DOWN || action == android.view.KeyEvent.ACTION_UP) {
            val down = action == android.view.KeyEvent.ACTION_DOWN
            if (org.caro.receiver.input.MediaKeys.onWindowKey(event)) return true
            if (event.keyCode == MediaKeyForwarder.KEYCODE_HOME && projectionHome != null) {
                if (down || event.isCanceled) return true
                if (projectionHome?.invoke() == true) return true
            }
            if (down && event.repeatCount == 0 && !event.isPrintingKey && event.keyCode >= 80 &&
                org.caro.receiver.input.MediaKeys.normalizeKeyCode(event.keyCode) !in MediaKeyForwarder.ALL_SUPPORTED_KEY_CODES &&
                isAnyProjectionActive()
            ) {
                Log.i(
                    "CarO-Keys",
                    "投屏前台收到未映射硬件键：keyCode=${event.keyCode} (${android.view.KeyEvent.keyCodeToString(event.keyCode)}) scanCode=${event.scanCode}",
                )
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isAnyProjectionActive(): Boolean =
        controller.state.value.phase == Phase.PROJECTING ||
            wireless.state.value.phase == WirelessPhase.PROJECTING ||
            (application as CaroApp).projectionRegistryIfCreated?.coordinator?.projectingBackend()?.protocol?.builtIn == false

    private fun requestStartExtension(protocolId: String) {
        val ext = registry.backend(protocolId) ?: return
        if (!ext.enabled) {
            Toast.makeText(this, getString(R.string.extensions_notice_disabled, ext.protocol.displayName), Toast.LENGTH_LONG).show()
            return
        }
        if (registry.hasActiveHiCar()) {
            Toast.makeText(this, getString(R.string.extensions_notice_hicar_busy, ext.protocol.displayName), Toast.LENGTH_LONG).show()
            return
        }
        pendingExtensionId = protocolId
        val audioPrefs = AudioPreferences(this)
        val missing = ext.requiredPermissions().filter { perm ->
            if (perm == Manifest.permission.RECORD_AUDIO && audioPrefs.micPermissionAsked) {
                false
            } else {
                ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
            }
        }
        if (missing.isNotEmpty()) {
            extensionPermissions.launch(missing.toTypedArray())
            return
        }
        continueStartExtension(protocolId)
    }

    private fun continueStartExtension(protocolId: String) {
        val ext = registry.backend(protocolId)
        if (ext == null) {
            pendingExtensionId = null
            return
        }
        val consent = ext.prepareConsentIntent(this) as? Intent
        if (consent != null) {
            try {
                extensionConsent.launch(consent)
            } catch (_: ActivityNotFoundException) {
                pendingExtensionId = null
                Toast.makeText(this, R.string.vpn_dialog_missing, Toast.LENGTH_LONG).show()
            }
            return
        }
        pendingExtensionId = null
        activateExtensionNow(protocolId)
    }

    private fun activateExtensionNow(protocolId: String) {
        val ext = registry.backend(protocolId) ?: return
        val fullScreen = settings.fullScreen
        org.caro.receiver.connection.DisplayArea.activeFullScreen = fullScreen
        val screenSpec = org.caro.receiver.connection.DisplayArea.screenFor(this, fullScreen)
        val display = try {
            DisplayPlan.resolve(screenSpec, ResolutionChoice.Auto, settings.fps, settings.uiScalePercent)
        } catch (_: IllegalArgumentException) {
            null
        }
        val audioPrefs = AudioPreferences(this)
        val keyPrefs = MediaKeyPreferences(this)
        val scanPausePrefs = org.caro.receiver.wifi.ScanPausePreferences(this)
        ext.updateSessionOptions(
            ProjectionSessionOptions(
                widthPx = display?.width ?: screenSpec.width,
                heightPx = display?.height ?: screenSpec.height,
                dpi = display?.dpi ?: screenSpec.densityDpi,
                fps = display?.fps ?: screenSpec.autoFps,
                fullScreen = fullScreen,
                audioOutputEnabled = audioPrefs.enabled,
                micEnabled = audioPrefs.micEnabled,
                mediaKeysEnabled = keyPrefs.anyEnabled,
                nightMode = Palette.dark,
                vehicleClusterSong = org.caro.receiver.vehicle.VehicleBridge.setting(this, org.caro.receiver.vehicle.api.VehicleSetting.CLUSTER_SONG) ?: false,
                wifiScanPauseEnabled = org.caro.receiver.vehicle.VehicleBridge.scanPauseWanted(this, scanPausePrefs.enabled),
                audioMediaStream = audioPrefs.mediaStream,
                audioNavigationStream = audioPrefs.navigationStream,
                audioNavigationGainDb = audioPrefs.navigationGainDb,
                audioDelayMillis = audioPrefs.delayMillis,
            ),
        )
        Log.i(
            TAG,
            "发起扩展协议启动：${ext.protocol.displayName}（id=$protocolId），" +
                "尺寸=${display?.width ?: screenSpec.width}x${display?.height ?: screenSpec.height}@${display?.fps ?: screenSpec.autoFps}fps，" +
                "全屏=$fullScreen，声音=${audioPrefs.enabled}，麦克风=${audioPrefs.micEnabled}",
        )
        when (val result = registry.activateExtension(protocolId)) {
            ProjectionCoordinator.ActivateResult.Started -> Unit
            is ProjectionCoordinator.ActivateResult.Busy -> {
                Log.w(TAG, "无法启动 ${ext.protocol.displayName}：另一投屏会话正在进行")
                Toast.makeText(
                    this,
                    getString(R.string.extensions_notice_hicar_busy, ext.protocol.displayName),
                    Toast.LENGTH_LONG,
                ).show()
            }
            is ProjectionCoordinator.ActivateResult.Disabled -> {
                Log.w(TAG, "无法启动 ${result.protocol.displayName}：协议开关未开启")
                Toast.makeText(
                    this,
                    getString(R.string.extensions_notice_disabled, result.protocol.displayName),
                    Toast.LENGTH_LONG,
                ).show()
            }
            is ProjectionCoordinator.ActivateResult.NotFound -> Unit
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG) TestIsolation.start(application as CaroApp)
        settings = AppSettings(this)
        syncTheme()
        HostNetworkMonitor.start(this)
        val identity = IdentityLoader.load(this)
        Log.i(
            TAG,
            "主界面创建：启动来源=${intent?.action ?: "桌面图标"}，主题=${settings.themeMode}（深色=${Palette.dark}），" +
                "默认协议=${settings.defaultProtocolId}，身份参数=${if (identity is IdentityLoader.Result.Loaded) "已加载" else "缺失"}",
        )
        val actions = HomeActions(
            onStart = { requestStart(StartKind.START) },
            onStop = { controller.stop() },
            onRetryNow = { controller.retryNow() },
            onGrantVpn = { requestStart(StartKind.START) },
            onResetTrustStore = { controller.resetTrustStoreAndStart() },
            phonePlugged = { controller.phonePlugged() },
        )
        val animateLaunch = savedInstanceState == null && (intent?.action == Intent.ACTION_MAIN || intent?.action == null)
        setContent {
            CaroTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = Palette.Background) {
                    LaunchTransition(animateLaunch) { markModifier, launching ->
                        AppRoot(
                            setProjectionHome = { projectionHome = it },
                            controller = controller,
                            settings = settings,
                            identity = identity,
                            actions = actions,
                            wireless = wireless,
                            wirelessStart = wirelessStart,
                            registry = registry,
                            onStartExtension = ::requestStartExtension,
                            activityForeground = activityForeground,
                            isAnyProjectionActive = ::isAnyProjectionActive,
                            homeMarkModifier = markModifier,
                            launching = launching,
                        )
                    }
                }
            }
        }
        if (savedInstanceState == null) handleLaunch(intent)
        // 首帧排入绘制队列后再异步并行触发 MAC + 热点预探测，绝不抢占冷启动首帧与启动动画。
        window.decorView.post {
            (application as? CaroApp)?.ensureStartupPreProbe("首帧就绪")
        }
    }

    private var activityForeground by mutableStateOf(false)

    override fun onStart() {
        super.onStart()
        activityForeground = true
        syncTheme()
        ContextCompat.registerReceiver(this, usbAttached, IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED), ContextCompat.RECEIVER_NOT_EXPORTED)
        val timeFilter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(this, themeClockReceiver, timeFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        // 回到前台时手机插着：若当前已有扩展协议（如 CarPlay）运行，绝不自动抢占；否则按原逻辑启动有线。
        if (!registry.hasActiveExtension()) {
            controller.startIfPlugged {
                if (WiredNetworkPreferences(this).mode != WiredNetworkMode.TUN || VpnConsent.isGranted(this)) {
                    requestStart(StartKind.PLUGGED)
                }
            }
        }
        wireless.onAppForeground()
    }

    override fun onStop() {
        activityForeground = false
        org.caro.receiver.vehicle.VehicleBridge.releaseCallPopupShield(application, this)
        org.caro.receiver.diagnostics.LogRecorder.syncArchiveNowAsync()
        unregisterReceiver(themeClockReceiver)
        unregisterReceiver(usbAttached)
        super.onStop()
    }

    /** 自动主题下随分钟时钟、系统校时和跨时区变化实时切换日夜配色。 */
    private val themeClockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (settings.themeMode == AppSettings.THEME_AUTO) {
                syncTheme()
            }
        }
    }

    /**
     * 界面开着时插上华为 / 荣耀手机：确认是真插线（不是手机切换模式的重新枚举）就开始有线（「插线时不再弹窗」关着时
     * 系统不拉起本应用，靠这里）。
     */
    private val usbAttached = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
            if (device.vendorId == APPLE_USB_VENDOR_ID) {
                tryAutoStartAppleWiredUsb("界面开着时插入 iPhone USB")
                return
            }
            if (UsbDescriber.phoneMode(device) == PhoneUsbMode.NOT_A_PHONE) return
            controller.checkPlug { real ->
                if (real) {
                    Log.i(TAG, "界面开着时插上了手机（${UsbDescriber.summary(device)}）")
                    requestStart(StartKind.PLUGGED)
                } else {
                    Log.i(TAG, "设备接入（${UsbDescriber.summary(device)}）：在连接中或手机没拔够时间，多半是切换模式，不算插线")
                }
            }
        }
    }

    private fun tryAutoStartAppleWiredUsb(reason: String) {
        val ext = registry.backend(PROTOCOL_CARPLAY) ?: return
        if (!ext.enabled || !ext.credentialsReady) return
        if (registry.hasActiveHiCar()) {
            Log.i(TAG, "$reason：华为 HiCar 正在运行，严格互斥不打断")
            return
        }
        if (ext.state.isActive) return
        Log.i(TAG, "$reason：自动切至有线 USB 并启动 ${ext.protocol.displayName}")
        registry.selectExtensionMode(ext.protocol.id, "wired_usb")
        requestStartExtension(ext.protocol.id)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent)
    }

    private fun handleLaunch(intent: Intent?) {
        if (BootStart.isBootLaunch(intent)) {
            val defaultProto = settings.defaultProtocolId
            if (defaultProto != AppSettings.DEFAULT_PROTOCOL_HICAR) {
                val ext = registry.backend(defaultProto)
                if (ext != null && ext.enabled && ext.credentialsReady) {
                    Log.i(TAG, "开机自动打开：默认协议为 ${ext.protocol.displayName}，自动开始连接")
                    requestStartExtension(ext.protocol.id)
                    return
                }
            }
            if (BootStart.waitForCable(this)) {
                Log.i(TAG, "开机自动打开：开始等插线")
                requestStart(StartKind.BOOT)
            } else {
                Log.i(TAG, "开机自动打开：不等插线（插线时由系统拉起本应用再开始有线），无线自动连手机")
            }
        } else if (intent?.action == BootStartPolicy.ACTION_SHOW_PROJECTION) {
            val source = intent.getStringExtra(org.caro.receiver.startup.BluetoothSilentPolicy.EXTRA_SILENT_SOURCE)
            if (source == org.caro.receiver.startup.BluetoothSilentPolicy.SOURCE_BLUETOOTH_SILENT) {
                val autoFullscreen = intent.getBooleanExtra(
                    org.caro.receiver.startup.BluetoothSilentPolicy.EXTRA_SILENT_AUTO_FULLSCREEN,
                    true,
                )
                if (autoFullscreen) {
                    org.caro.receiver.connection.DisplayArea.activeFullScreen = true
                }
                Log.i(TAG, "蓝牙触发静默运行：投屏已就绪，自动弹出前台画面（自动全屏=$autoFullscreen）")
            } else {
                Log.i(TAG, "开机静默连接：手机连上了，界面带到前台")
            }
        } else {
            if (intent?.action == Intent.ACTION_MAIN && org.caro.receiver.settings.WirelessPreferences(this).bluetoothSilentMode) {
                Log.i(TAG, "用户手动打开 CarO，前台模式将接管后续自动连接")
                wireless.onManualForegroundOpen()
            }
            handleUsbAttach(intent)
        }
    }

    private fun handleUsbAttach(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        // 任务最初是插线拉起的话，从「最近任务」重开时系统会把那次的 Intent 再给一遍，那不是插线。
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        @Suppress("DEPRECATION")
        val usbDev = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
        if (usbDev?.vendorId == APPLE_USB_VENDOR_ID) {
            tryAutoStartAppleWiredUsb("插线拉起 iPhone USB")
            return
        }
        // 被「设备接入」拉起，说明用户在系统框里同意过用本应用打开手机：之后有线会话先等系统自动授权。
        settings.usbAttachAccepted = true
        Log.i(TAG, "插线拉起")
        // 真插线（闸门开着）按插线优先办；重新枚举照旧交给调度忽略。
        controller.checkPlug { real -> requestStart(if (real) StartKind.PLUGGED else StartKind.USB_ATTACHED) }
    }

    private fun requestStart(kind: StartKind) {
        val activeExt = registry.activeExtensionProtocol()
        if (activeExt != null) {
            Log.i(TAG, "${activeExt.displayName} 正在运行，拒绝启动华为 HiCar 有线（$kind）")
            if (kind == StartKind.START) {
                Toast.makeText(this, getString(R.string.extensions_notice_other_busy, activeExt.displayName), Toast.LENGTH_LONG).show()
            }
            return
        }
        if (kind == StartKind.PLUGGED) {
            // 插线优先，但手机已经连着无线（正在连、投屏中）时不管插线：多半是在充电。
            if (wireless.phoneOnWireless) {
                Log.i(TAG, "手机已经连着无线，插线不开始有线")
                return
            }
        } else if (wireless.blocksWired) {
            // 两种连接同时只能有一种：用户点开始时给出原因。
            Log.i(TAG, "无线连接正在进行，不开始有线连接（$kind）")
            if (kind == StartKind.START) controller.reportBlocked(Notice.StartFailed(getString(R.string.wireless_notice_wireless_active)))
            return
        }
        pendingStart = kind
        askNextPermission()
    }

    /** 开始前的运行时权限按顺序问，每样只自动问一次；问完（同意与否）接着 [continueStart]。 */
    private fun askNextPermission() {
        if (pendingStart == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !settings.notificationPermissionAsked &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            settings.notificationPermissionAsked = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val audio = AudioPreferences(this)
        if (audio.micEnabled && !audio.micPermissionAsked && !MicPermission.granted(this)) {
            audio.micPermissionAsked = true
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        continueStart()
    }

    private fun continueStart() {
        val kind = pendingStart ?: return
        // 仅「总是 TUN」必须检查并拉起 VPN 授权；自动档无授权时自动降级免 VPN 用户态协议栈，用户态档完全不碰 VPN。
        if (WiredNetworkPreferences(this).mode != WiredNetworkMode.TUN) {
            pendingStart = null
            dispatch(kind)
            return
        }
        when (val consent = VpnConsent.check(this)) {
            VpnConsent.Status.Granted -> {
                pendingStart = null
                dispatch(kind)
            }
            is VpnConsent.Status.NeedsUserConsent -> try {
                vpnConsent.launch(consent.intent)
            } catch (e: ActivityNotFoundException) {
                pendingStart = null
                controller.reportBlocked(Notice.VpnUnavailable(getString(R.string.vpn_dialog_missing)))
            }
            is VpnConsent.Status.Unavailable -> {
                pendingStart = null
                controller.reportBlocked(Notice.VpnUnavailable(consent.reason))
            }
        }
    }

    private fun dispatch(kind: StartKind) {
        // 无线还在等手机的话先让出：真插线时扫码等待、车机在拨也让；点开始、开机等插线时只让自动进入的等回连。
        wireless.yieldToWired(plugged = kind == StartKind.PLUGGED)
        when (kind) {
            StartKind.START, StartKind.BOOT -> controller.start()
            StartKind.USB_ATTACHED, StartKind.PLUGGED -> controller.onUsbAttached()
        }
    }

    private companion object {
        const val TAG = "CarO-App"
        const val PROTOCOL_CARPLAY = "carplay"
        const val APPLE_USB_VENDOR_ID = 1452
    }
}

private enum class Screen { HOME, SETTINGS, FUSION_HOME, PROJECTION }

@Composable
private fun AppRoot(
    setProjectionHome: ((() -> Boolean)?) -> Unit,
    controller: ConnectionController,
    settings: AppSettings,
    identity: IdentityLoader.Result,
    actions: HomeActions,
    wireless: WirelessController,
    wirelessStart: WirelessStartFlow,
    registry: ProjectionRegistry,
    onStartExtension: (String) -> Unit,
    activityForeground: Boolean,
    isAnyProjectionActive: () -> Boolean,
    homeMarkModifier: Modifier,
    launching: Boolean,
) {
    val state by controller.state.collectAsState()
    val wState by wireless.state.collectAsState()
    val allExtensions by registry.extensions.collectAsState()
    val enabledExtensions = remember(allExtensions) { allExtensions.filter { it.enabled } }
    val wirelessProjecting = wState.phase == WirelessPhase.PROJECTING
    var route by rememberSaveable { mutableStateOf(Screen.HOME) }
    // 首页当前选中的协议（按设置里「打开应用默认进入」初始化；若该扩展被熔断关闭或切割，自动回退到华为 HiCar）。
    var selectedProtocolId by rememberSaveable {
        val preferred = settings.defaultProtocolId
        val initial = if (allExtensions.any { it.enabled && it.protocol.id == preferred }) {
            preferred
        } else {
            HiCarProjectionBackend.PROTOCOL.id
        }
        mutableStateOf(initial)
    }
    // 投屏页显示的是哪个协议（"hicar" 或扩展协议 id）以及 HiCar 是否为无线。
    var projectionProtocolId by rememberSaveable { mutableStateOf(HiCarProjectionBackend.PROTOCOL.id) }
    var projectionWireless by rememberSaveable { mutableStateOf(false) }
    val wiredFusion by controller.fusionWindow.collectAsState()
    val wirelessFusion by wireless.fusionWindow.collectAsState()
    val isHiCar = projectionProtocolId == HiCarProjectionBackend.PROTOCOL.id
    val activeWirelessFusion = (wirelessFusion ?: wireless.fusionWindow.value)?.takeIf {
        it.attempt == wState.attempt && (wirelessProjecting || wState.phase == WirelessPhase.CONNECTING)
    }
    val activeWiredFusion = (wiredFusion ?: controller.fusionWindow.value)?.takeIf {
        it.attempt == state.attempt && (state.phase == Phase.PROJECTING || state.phase == Phase.CONNECTING)
    }
    val fusion = when {
        !isHiCar -> null
        projectionWireless -> activeWirelessFusion
        else -> activeWiredFusion
    }
    val videoReady = if (projectionWireless) wirelessProjecting else state.phase == Phase.PROJECTING
    val streamStarted = if (projectionWireless) wState.projection.firstFrame else state.firstFrame
    // 协商后先挂载 Surface，等流启动才允许显示。融合断开时同步回首页，避免误走经典黑底页。
    val screen = when {
        route == Screen.FUSION_HOME && fusion == null -> Screen.HOME
        fusion != null && (route == Screen.FUSION_HOME || route == Screen.PROJECTION) ->
            if (fusion.projectionSource != null && videoReady && streamStarted) Screen.PROJECTION else Screen.FUSION_HOME
        else -> route
    }
    fun homeFromFusion(reason: String) {
        fusion?.let {
            Log.i("CarO-App", "$screen → HOME，$reason，保持连接")
            if (projectionWireless) wireless.fusionShowOverlay(it.attempt) else controller.fusionShowOverlay(it.attempt)
        }
        route = Screen.HOME
    }
    // 已经自动切到投屏页的那次连接：用户按返回回到首页后，同一次连接不再强拉回去。
    var autoShownAttempt by remember { mutableIntStateOf(0) }
    var autoShownWireless by remember { mutableIntStateOf(0) }
    var autoShownExtKey by remember { mutableStateOf("") }
    val context = LocalContext.current
    // 进设置页时「下次连接才生效」各项的值；回首页时对比，正在进行的连接用不上的改动弹框提醒。
    var settingsOnEntry by remember { mutableStateOf<Map<PendingSetting, String>?>(null) }
    var reconnectReminder by remember { mutableStateOf<List<PendingSetting>>(emptyList()) }
    var reminderWhileProjecting by remember { mutableStateOf(false) }
    var showFirstLaunchAuthGuide by remember { mutableStateOf(!settings.authGuideShown) }
    val openSettings = remember(context, settings) {
        {
            settingsOnEntry = pendingSettingsSnapshot(context, settings)
            route = Screen.SETTINGS
        }
    }

    val projectingExt = enabledExtensions.firstOrNull { it.state.phase == ProjectionPhase.PROJECTING }
    val anyProjecting = state.phase == Phase.PROJECTING || wirelessProjecting || projectingExt != null
    // 手动/自动切换车机深浅色主题时，实时同步昼夜模式到 CarPlay 等扩展会话。
    LaunchedEffect(Palette.dark) {
        registry.setNightMode(Palette.dark)
    }
    // 前台投屏或融合桌面期间按设置临时屏蔽比亚迪原生来电浮窗（HiCar + CarPlay 通用；比亚迪默认开启），
    // 退出 CarO 前台、进入设置页或断开连接时自动恢复。
    val anyConnected = anyProjecting || fusion != null
    LaunchedEffect(activityForeground, anyConnected, screen) {
        val app = context.applicationContext as CaroApp
        val wantHide = activityForeground && anyConnected && screen != Screen.SETTINGS
        if (wantHide) {
            org.caro.receiver.vehicle.VehicleBridge.acquireCallPopupShield(app, context) {
                activityForeground && (
                    isAnyProjectionActive() ||
                        controller.fusionWindow.value != null ||
                        wireless.fusionWindow.value != null
                    )
            }
        } else {
            org.caro.receiver.vehicle.VehicleBridge.releaseCallPopupShield(app, context)
        }
    }
    var previousScreen by remember { mutableStateOf(screen) }
    LaunchedEffect(screen) {
        val screenName = when (screen) {
            Screen.HOME -> "首页"
            Screen.SETTINGS -> "设置页"
            Screen.FUSION_HOME -> "融合桌面"
            Screen.PROJECTION -> "投屏画面（协议=$projectionProtocolId）"
        }
        Log.i("CarO-App", "界面切换：$previousScreen → $screenName 来源=${fusion?.projectionSource} 投屏可见=${screen == Screen.PROJECTION}")
        previousScreen = screen
    }
    LaunchedEffect(enabledExtensions) {
        if (selectedProtocolId != HiCarProjectionBackend.PROTOCOL.id &&
            enabledExtensions.none { it.protocol.id == selectedProtocolId }
        ) {
            selectedProtocolId = HiCarProjectionBackend.PROTOCOL.id
        }
    }

    LaunchedEffect(
        state.phase,
        state.attempt,
        wState.phase,
        wState.attempt,
        activeWirelessFusion?.attempt,
        activeWiredFusion?.attempt,
        projectingExt?.protocol?.id,
        projectingExt?.state?.attempt,
    ) {
        val extKey = projectingExt?.let { "${it.protocol.id}:${it.state.attempt}" }.orEmpty()
        when {
            (wirelessProjecting || activeWirelessFusion != null) && autoShownWireless != wState.attempt -> {
                autoShownWireless = wState.attempt
                selectedProtocolId = HiCarProjectionBackend.PROTOCOL.id
                projectionProtocolId = HiCarProjectionBackend.PROTOCOL.id
                projectionWireless = true
                route = if (activeWirelessFusion != null) Screen.FUSION_HOME else Screen.PROJECTION
            }
            (state.phase == Phase.PROJECTING || activeWiredFusion != null) && autoShownAttempt != state.attempt -> {
                autoShownAttempt = state.attempt
                selectedProtocolId = HiCarProjectionBackend.PROTOCOL.id
                projectionProtocolId = HiCarProjectionBackend.PROTOCOL.id
                projectionWireless = false
                route = if (activeWiredFusion != null) Screen.FUSION_HOME else Screen.PROJECTION
            }
            projectingExt != null && autoShownExtKey != extKey -> {
                autoShownExtKey = extKey
                selectedProtocolId = projectingExt.protocol.id
                projectionProtocolId = projectingExt.protocol.id
                route = Screen.PROJECTION
            }
            // 投屏结束回首页（首页各自写着结束原因）。
            route == Screen.FUSION_HOME && fusion == null -> route = Screen.HOME
            route == Screen.PROJECTION && projectionProtocolId != HiCarProjectionBackend.PROTOCOL.id &&
                projectingExt?.protocol?.id != projectionProtocolId -> route = Screen.HOME
            route == Screen.PROJECTION && projectionProtocolId == HiCarProjectionBackend.PROTOCOL.id &&
                projectionWireless && !wirelessProjecting && activeWirelessFusion == null -> route = Screen.HOME
            route == Screen.PROJECTION && projectionProtocolId == HiCarProjectionBackend.PROTOCOL.id &&
                !projectionWireless && state.phase != Phase.PROJECTING && activeWiredFusion == null -> route = Screen.HOME
            // 要输连接码时回首页，免得用户停在设置页看不到。
            state.phase == Phase.PAIRING && screen == Screen.SETTINGS -> route = Screen.HOME
        }
    }
    // 设置可能改了：空闲时照回到前台一样看要不要自动连接；正在进行的连接（含还在等手机的）不重开，改动要重新连接才生效，提醒一下。
    val closeSettings = {
        val before = settingsOnEntry
        settingsOnEntry = null
        if (before != null) {
            val activeExt = enabledExtensions.firstOrNull { it.state.isActive }
            reconnectReminder = ReconnectReminder.changed(
                before,
                pendingSettingsSnapshot(context, settings),
                wiredActive = ReconnectReminder.wiredUsesOldSettings(state.phase) || (activeExt != null && activeExt.isWiredMode),
                wirelessActive = ReconnectReminder.wirelessUsesOldSettings(wState.phase) || (activeExt != null && !activeExt.isWiredMode),
            )
            reminderWhileProjecting = state.phase == Phase.PROJECTING || wirelessProjecting || projectingExt != null
        }
        selectedProtocolId = enabledExtensions.firstOrNull { it.state.isActive }?.protocol?.id
            ?: settings.defaultProtocolId.takeIf { preferred -> enabledExtensions.any { it.protocol.id == preferred } }
            ?: HiCarProjectionBackend.PROTOCOL.id
        wireless.onSettingsClosed()
        route = Screen.HOME
    }
    // 仅投屏画面前台接管方向盘导航键（返回 / 主页 / 多任务 / 快捷设置 / 焦点确认），融合桌面、设置页及后台均交还车机；
    // 应用直达快捷键（509 地图 / 音乐 / 电话）在 CarO 非设置页前台可用，切到设置页或原车应用自动交还车机。
    val phoneKeys = screen == Screen.PROJECTION && videoReady &&
        projectionProtocolId == HiCarProjectionBackend.PROTOCOL.id
    val navKeysActive = activityForeground && screen == Screen.PROJECTION && (
        phoneKeys ||
            (projectionProtocolId != HiCarProjectionBackend.PROTOCOL.id && projectingExt != null)
        )
    val shortcutKeysActive = activityForeground && screen != Screen.SETTINGS
    fun sendNavigationKey(code: Int) =
        if (projectionWireless) wireless.sendNavigationKey(code) else controller.sendNavigationKey(code)

    androidx.compose.runtime.DisposableEffect(navKeysActive) {
        org.caro.receiver.input.MediaKeys.setNavigationActive(navKeysActive)
        onDispose { org.caro.receiver.input.MediaKeys.setNavigationActive(false) }
    }
    androidx.compose.runtime.DisposableEffect(shortcutKeysActive) {
        org.caro.receiver.input.MediaKeys.setShortcutActive(shortcutKeysActive)
        onDispose { org.caro.receiver.input.MediaKeys.setShortcutActive(false) }
    }
    androidx.compose.runtime.DisposableEffect(phoneKeys, fusion, projectionWireless, controller, wireless) {
        if (phoneKeys && fusion != null) setProjectionHome { sendNavigationKey(MediaKeyForwarder.KEYCODE_HOME) }
        onDispose { setProjectionHome(null) }
    }
    // 车机系统返回键保持原生语义：经典投屏回 CarO 首页、融合投屏回融合桌面、设置页回首页（均保持连接），
    // 不劫持车机底栏返回键进 HiCar；HiCar 550 返回/主页由方向盘自定义学习按键触发。
    BackHandler(enabled = screen != Screen.HOME) {
        Log.i("CarO-App", "系统返回 $screen 来源=${fusion?.projectionSource ?: projectionProtocolId} → HOME，保持连接")
        if (screen == Screen.SETTINGS) closeSettings() else homeFromFusion("系统返回")
    }

    val wirelessActions = remember(wirelessStart, wireless, registry, openSettings, wirelessProjecting, activeWirelessFusion?.attempt, context) {
        WirelessActions(
            onStart = {
                val activeExt = registry.activeExtensionProtocol()
                if (activeExt != null) {
                    Toast.makeText(
                        context,
                        context.getString(R.string.extensions_notice_other_busy, activeExt.displayName),
                        Toast.LENGTH_LONG,
                    ).show()
                } else {
                    wirelessStart.start()
                }
            },
            onStop = wireless::stop,
            onShowProjection = {
                if (wirelessProjecting) {
                    projectionProtocolId = HiCarProjectionBackend.PROTOCOL.id
                    projectionWireless = true
                    route = if (activeWirelessFusion != null) Screen.FUSION_HOME else Screen.PROJECTION
                }
            },
            onOpenSettings = openSettings,
            onOpenAppSettings = wirelessStart::openAppSettings,
            onEnableBluetooth = wirelessStart::requestEnableBluetooth,
            onResetTrustStore = wireless::resetTrustStoreAndStart,
        )
    }

    val extensionActions = remember(registry, onStartExtension, enabledExtensions) {
        ExtensionHomeActions(
            onSelectMode = { id, modeId ->
                Log.i("CarO-App", "切换扩展连接方式：$id -> $modeId")
                registry.selectExtensionMode(id, modeId)
            },
            onStart = onStartExtension,
            onStop = { id ->
                Log.i("CarO-App", "手动停止扩展协议：$id")
                registry.stopExtension(id)
            },
            onShowProjection = { id ->
                if (enabledExtensions.any { it.protocol.id == id && it.state.isProjecting }) {
                    projectionProtocolId = id
                    route = Screen.PROJECTION
                }
            },
        )
    }

    val mirror by (if (projectionWireless) wireless.mirrorWindow else controller.mirrorWindow).collectAsState()
    val caroApp = context.applicationContext as? CaroApp
    val mirrorOverlayActive by (caroApp?.mirrorOverlay?.overlayActive
        ?: remember { kotlinx.coroutines.flow.MutableStateFlow(false) }).collectAsState()
    val mirrorOverlayMissingPerm by (caroApp?.mirrorOverlay?.permissionMissing
        ?: remember { kotlinx.coroutines.flow.MutableStateFlow(false) }).collectAsState()
    LaunchedEffect(mirror, screen) {
        caroApp?.syncMirrorOverlay("主界面状态同步(screen=$screen)")
    }
    val openOverlaySettings = remember(context) {
        {
            runCatching {
                context.startActivity(org.caro.receiver.startup.BootStart.overlaySettingsIntent(context))
            }.onFailure {
                runCatching { context.startActivity(org.caro.receiver.startup.BootStart.appDetailsIntent(context)) }
            }
            Unit
        }
    }
    val hiCarContent: @Composable () -> Unit = {
        val decoder by (if (projectionWireless) wireless.decoder else controller.decoder).collectAsState()
        val resets by (if (projectionWireless) wireless.touchResets else controller.touchResets).collectAsState()
        val fullScreen = org.caro.receiver.connection.DisplayArea.activeFullScreen
        ProjectionScreen(
            state = if (projectionWireless) wState.projection.toProjectionViewState(fullScreen) else state.toProjectionViewState(fullScreen),
            decoder = decoder,
            touchResets = resets,
            immersive = screen == Screen.PROJECTION || screen == Screen.FUSION_HOME,
            mirrorSmallWindow = mirror?.fullscreen == false,
            onInput = { input ->
                if (projectionWireless) wireless.sendInput(input) else controller.sendInput(input)
            },
        )
    }
    if (fusion != null && videoReady) {
        // SurfaceView 依赖可见窗口。保持同一组合位置，用不透明页面挡住画面与触摸，回首页也无需解绑。
        hiCarContent()
        if (screen != Screen.PROJECTION) {
            Box(Modifier.fillMaxSize().background(Palette.Background).pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent().changes.forEach { it.consume() }
                }
            })
        }
    }
    val floating = screen == Screen.PROJECTION && projectionProtocolId == HiCarProjectionBackend.PROTOCOL.id &&
        mirror?.fullscreen == false
    if (screen == Screen.HOME || floating) {
        HomeScreen(
            wired = state,
            wireless = wState,
            identity = identity,
            actions = actions,
            wirelessActions = wirelessActions,
            onShowProjection = {
                if (state.phase == Phase.PROJECTING) {
                    projectionProtocolId = HiCarProjectionBackend.PROTOCOL.id
                    projectionWireless = false
                    route = if (activeWiredFusion != null) Screen.FUSION_HOME else Screen.PROJECTION
                }
            },
            onOpenSettings = openSettings,
            enabledExtensions = enabledExtensions,
            selectedProtocolId = selectedProtocolId,
            extensionActions = extensionActions,
            markModifier = homeMarkModifier,
        )
    }
    when (screen) {
        Screen.HOME -> Unit
        Screen.SETTINGS -> {
            val configuration = androidx.compose.ui.platform.LocalConfiguration.current
            val screenSpec = remember(configuration, settings.fullScreen) {
                org.caro.receiver.connection.DisplayArea.screenFor(context, settings.fullScreen)
            }
            val systemBluetooth by produceState<String?>(null, context) {
                value = withContext(Dispatchers.IO) { DeviceInfo.systemBluetoothAddress(context) }
            }
            SettingsScreen(
                settings, screenSpec, systemBluetooth,
                onBack = closeSettings,
                warningSource = { wiredOnly, bootEnabled ->
                    currentHomeWarnings(
                        identity, state, wState,
                        enabledExtensions.firstOrNull { it.protocol.id == selectedProtocolId },
                        wiredOnly, bootEnabled, wirelessActions,
                    )
                },
            )
        }
        Screen.FUSION_HOME -> Unit
        Screen.PROJECTION -> if (projectionProtocolId != HiCarProjectionBackend.PROTOCOL.id) {
            val extSnapshot = enabledExtensions.firstOrNull { it.protocol.id == projectionProtocolId }
            val extBackend = registry.backend(projectionProtocolId)
            if (extSnapshot != null && extBackend != null) {
                ProjectionScreen(
                    state = extSnapshot.state.view.copy(
                        fullScreen = org.caro.receiver.connection.DisplayArea.activeFullScreen,
                    ),
                    decoder = null,
                    touchResets = 0,
                    onInput = extBackend::sendInput,
                    onSurfaceChanged = extBackend::attachSurface,
                )
            }
        } else if (fusion == null) {
            // 系统悬浮窗接管小窗时，主界面不再重复挂载页内 MirrorPanel 与 VideoDecoder，避免双 Surface 抢占；退回车机桌面悬浮窗继续保留。
            if (!mirrorOverlayActive) {
                if (projectionWireless) {
                    MirrorPanel(
                        state = mirror,
                        action = wireless::mirrorAction,
                        overlayPermissionMissing = mirrorOverlayMissingPerm,
                        onRequestOverlayPermission = openOverlaySettings,
                        content = hiCarContent,
                    )
                } else {
                    MirrorPanel(
                        state = mirror,
                        action = controller::mirrorAction,
                        overlayPermissionMissing = mirrorOverlayMissingPerm,
                        onRequestOverlayPermission = openOverlaySettings,
                        content = hiCarContent,
                    )
                }
            }
        }
    }
    if (fusion != null && (screen == Screen.FUSION_HOME || screen == Screen.PROJECTION)) {
        // 保持融合网格组合态，避免从投屏返回时重建 LazyVerticalGrid 产生 160~380ms 延迟而露出底层经典壁纸，同时保留滚动位置。
        val showFusion = screen == Screen.FUSION_HOME
        Layout(
            content = {
                org.caro.receiver.ui.FusionHomeScreen(
                    state = fusion,
                    columns = settings.fusionGridColumns,
                    iconDp = settings.fusionIconSizeDp,
                    onSaveOrder = { packages ->
                        if (projectionWireless) wireless.fusionSaveOrder(fusion.attempt, packages)
                        else controller.fusionSaveOrder(fusion.attempt, packages)
                    },
                    onLaunchApp = { pkg ->
                        if (projectionWireless) wireless.fusionLaunchApp(fusion.attempt, pkg)
                        else controller.fusionLaunchApp(fusion.attempt, pkg)
                    },
                    onRefreshApps = {
                        if (projectionWireless) wireless.fusionRefreshApps(fusion.attempt)
                        else controller.fusionRefreshApps(fusion.attempt)
                    },
                    onSwitchToProjection = {
                        if (projectionWireless) wireless.fusionShowProjection(fusion.attempt)
                        else controller.fusionShowProjection(fusion.attempt)
                    },
                    onBackHome = { homeFromFusion("点击回首页 来源=左上角房子按钮") },
                    onReply531Message = { message, btnIndex, btnLabel ->
                        if (projectionWireless) wireless.fusionReply531Message(fusion.attempt, message, btnIndex, btnLabel)
                        else controller.fusionReply531Message(fusion.attempt, message, btnIndex, btnLabel)
                    },
                    onNavigateRelay = { relay ->
                        val query = android.net.Uri.encode(relay.title)
                        val geoUri = if (relay.hasValidCoords) {
                            "geo:${relay.latitude},${relay.longitude}?q=${relay.latitude},${relay.longitude}($query)"
                        } else {
                            "geo:0,0?q=$query"
                        }
                        Log.i("CarO-App", "[点击] 542 导航接力跳转地图 uri=$geoUri title=${relay.title}")
                        runCatching {
                            val navIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(geoUri))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            context.startActivity(navIntent)
                        }.onFailure { err ->
                            Log.w("CarO-App", "542 跳转本地地图失败(${err.javaClass.simpleName}: ${err.message})")
                        }
                        if (projectionWireless) wireless.fusionDismissNavRelay(fusion.attempt)
                        else controller.fusionDismissNavRelay(fusion.attempt)
                    },
                    onDismissNavRelay = {
                        if (projectionWireless) wireless.fusionDismissNavRelay(fusion.attempt)
                        else controller.fusionDismissNavRelay(fusion.attempt)
                    },
                )
            },
            modifier = Modifier.fillMaxSize(),
        ) { measurables, constraints ->
            val placeables = if (showFusion) measurables.map { it.measure(constraints) } else emptyList()
            layout(constraints.maxWidth, constraints.maxHeight) {
                if (showFusion) placeables.forEach { it.place(0, 0) }
            }
        }
    }
    if (!launching && showFirstLaunchAuthGuide && screen == Screen.HOME && !anyProjecting) {
        HeadUnitAuthDialog(
            onDismiss = {
                settings.authGuideShown = true
                showFirstLaunchAuthGuide = false
            },
        )
    }
    if (reconnectReminder.isNotEmpty() && screen == Screen.HOME) {
        ReconnectReminderDialog(reconnectReminder, reminderWhileProjecting) { reconnectReminder = emptyList() }
    }
}
