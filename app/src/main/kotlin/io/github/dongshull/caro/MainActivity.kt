package io.github.dongshull.caro

import io.github.dongshull.caro.root.RootOptions
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import io.github.dongshull.caro.startup.LaunchAnimation
import io.github.dongshull.caro.audio.AudioOutput
import io.github.dongshull.caro.audio.MicPermission
import io.github.dongshull.caro.core.dmsdp.audio.AudioRoute
import io.github.dongshull.caro.connection.CarHome
import io.github.dongshull.caro.connection.ConnectionController
import io.github.dongshull.caro.connection.DeviceInfo
import io.github.dongshull.caro.connection.DisplayPlan
import io.github.dongshull.caro.connection.Notice
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.connection.ResolutionChoice
import io.github.dongshull.caro.device.DeviceProfile
import io.github.dongshull.caro.device.LocalDeviceProfile
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.net.HostNetworkMonitor
import io.github.dongshull.caro.platform.device.ActiveDeviceTier
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.media.MediaKeyForwarder
import io.github.dongshull.caro.platform.net.VpnConsent
import io.github.dongshull.caro.platform.usb.PhoneUsbMode
import io.github.dongshull.caro.platform.usb.UsbDescriber
import io.github.dongshull.caro.projection.HiCarProjectionBackend
import io.github.dongshull.caro.projection.ProjectionRegistry
import io.github.dongshull.caro.projection.ProtocolSwitchPolicy
import io.github.dongshull.caro.projection.api.ProjectionCoordinator
import io.github.dongshull.caro.projection.api.ProjectionInput
import io.github.dongshull.caro.projection.api.ProjectionPhase
import io.github.dongshull.caro.projection.api.ProjectionSessionOptions
import io.github.dongshull.caro.projection.toHiSightInput
import io.github.dongshull.caro.projection.toProjectionViewState
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.AudioPreferences
import io.github.dongshull.caro.settings.MediaKeyPreferences
import io.github.dongshull.caro.settings.PendingSetting
import io.github.dongshull.caro.settings.ReconnectReminder
import io.github.dongshull.caro.settings.WiredNetworkMode
import io.github.dongshull.caro.settings.WiredNetworkPreferences
import io.github.dongshull.caro.connection.ManualStopGuard
import io.github.dongshull.caro.connection.ManualStopPolicy
import io.github.dongshull.caro.startup.ConnectionLaunchToken
import io.github.dongshull.caro.widget.CaroWidgetUpdater
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.startup.BootStartPolicy
import io.github.dongshull.caro.startup.HeadUnitAuthChecker
import io.github.dongshull.caro.wireless.permissionPromptReady
import io.github.dongshull.caro.ui.ExtensionHomeActions
import io.github.dongshull.caro.ui.DialogCard
import io.github.dongshull.caro.ui.ActionButton
import io.github.dongshull.caro.ui.ActionKind
import io.github.dongshull.caro.ui.HeadUnitAuthDialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import io.github.dongshull.caro.ui.HomeActions
import io.github.dongshull.caro.ui.HomeScreen
import io.github.dongshull.caro.ui.LauncherIconController
import io.github.dongshull.caro.ui.CaroTheme
import io.github.dongshull.caro.ui.LocalUpdateState
import io.github.dongshull.caro.ui.currentUpdateState
import io.github.dongshull.caro.ui.Palette
import io.github.dongshull.caro.ui.ProjectionScreen
import io.github.dongshull.caro.ui.ReconnectReminderDialog
import io.github.dongshull.caro.ui.SettingsScreen
import io.github.dongshull.caro.ui.WirelessActions
import io.github.dongshull.caro.ui.pendingSettingsSnapshot
import io.github.dongshull.caro.wireless.WirelessController
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessRecoveryStatus
import io.github.dongshull.caro.wireless.WirelessStartFlow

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
    private enum class StartKind { START, USB_ATTACHED, BOOT, PLUGGED, PRESENT }
    private var pluggedDevice: UsbDevice? = null
    private var wiredHandoffPending = false

    private lateinit var settings: AppSettings
    private var pendingStart: StartKind? = null
    private var pendingExtensionId: String? = null
    private var automaticBootWirelessPending = false
    private val authorizationHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var authorizationTimeout: Runnable? = null

    private fun armAuthorizationTimeout() {
        clearAuthorizationTimeout()
        val timeout = Runnable {
            authorizationTimeout = null
            pendingStart = null
            pendingExtensionId = null
            Log.w(TAG, "等待系统授权回调超时，连接请求已取消")
            Toast.makeText(this, "等待系统授权超时，请重新开始连接", Toast.LENGTH_LONG).show()
        }
        authorizationTimeout = timeout
        authorizationHandler.postDelayed(timeout, 120_000L)
    }

    private fun clearAuthorizationTimeout() {
        authorizationTimeout?.let { authorizationHandler.removeCallbacks(it) }
        authorizationTimeout = null
    }

    private val controller: ConnectionController get() = (application as CaroApp).connection
    private val wireless: WirelessController get() = (application as CaroApp).wireless
    private val registry: ProjectionRegistry get() = (application as CaroApp).projectionRegistry

    /** 无线连接开始前申请权限；结果回调要在 onCreate 之前注册，所以在构造时创建。 */
    private val wirelessStart = WirelessStartFlow(this) { wireless }

    @android.annotation.SuppressLint("InlinedApi")
    private val extensionPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val id = pendingExtensionId ?: return@registerForActivityResult
            clearAuthorizationTimeout()
            if (Manifest.permission.RECORD_AUDIO in results) {
                AudioPreferences(this).micPermissionAskedAt = System.currentTimeMillis()
            }
            if (results.isEmpty()) {
                pendingExtensionId = null
                Log.w(TAG, "扩展协议 $id 权限申请已取消")
                Toast.makeText(this, R.string.extensions_notice_permission_denied, Toast.LENGTH_LONG).show()
                return@registerForActivityResult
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
            clearAuthorizationTimeout()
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
            if (pendingStart == null) return@registerForActivityResult
            clearAuthorizationTimeout()
            settings.notificationPermissionAskedAt = System.currentTimeMillis()
            if (!granted) {
                Log.w(TAG, "通知授权未完成，继续连接")
                Toast.makeText(this, "未获通知权限，可在系统应用详情中开启", Toast.LENGTH_LONG).show()
            }
            askNextPermission()
        }

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (pendingStart == null) return@registerForActivityResult
            clearAuthorizationTimeout()
            AudioPreferences(this).micPermissionAskedAt = System.currentTimeMillis()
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
        clearAuthorizationTimeout()
        if (result.resultCode == RESULT_OK && VpnConsent.isGranted(this)) {
            dispatch(kind)
        } else {
            Log.i(TAG, "用户没有同意 VPN 授权")
            controller.reportBlocked(Notice.VpnConsentRequired)
        }
    }

    private var lastCarUiModeNight: Boolean? = null
    internal var liveCarNightMode: Boolean? = null
        private set
    private val handledCallVolumeKeys = mutableSetOf<Int>()
    private var lastVolumeHintToastAtMs: Long = 0L

    override fun onResume() {
        super.onResume()
        syncTheme()
        HostNetworkMonitor.refresh(this, triggerUpdateIfOnline = true)
        DeviceProfile.checkMemoryRecoveryAsync(this)
        CarHome.attach(this)
        measureNavigationBar()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val nightNow = io.github.dongshull.caro.ui.isSystemNight(newConfig.uiMode)
        if (lastCarUiModeNight != null && lastCarUiModeNight != nightNow) {
            liveCarNightMode = nightNow
        }
        lastCarUiModeNight = nightNow
        syncTheme()
        measureNavigationBar()
        val spec = io.github.dongshull.caro.connection.DisplayArea.screenFor(this, settings.fullScreen)
        (application as CaroApp).projectionRegistryIfCreated?.onDisplayConfigurationChanged(spec.width, spec.height)
    }

    private fun syncTheme() {
        val currentUiNight = io.github.dongshull.caro.ui.isSystemNight(resources.configuration.uiMode)
        if (lastCarUiModeNight == null) lastCarUiModeNight = currentUiNight
        Palette.themeMode = settings.themeMode
        val dark = settings.resolveDark(this, carSystemNight = liveCarNightMode)
        io.github.dongshull.caro.ui.applyDark(dark, window)
        (application as CaroApp).projectionRegistryIfCreated?.setNightMode(dark)
    }

    private fun measureNavigationBar() {
        // 记下底部导航栏的实际高度（不管此刻显不显示），「全屏显示」关时按它让出画面、算声明尺寸。
        window.decorView.post {
            val insets = androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView) ?: return@post
            val bar = insets.getInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom
            if (bar > 0) io.github.dongshull.caro.connection.DisplayArea.measuredNavigationBarHeight = bar
        }
    }

    override fun onPause() {
        handledCallVolumeKeys.clear()
        CarHome.detach(this)
        super.onPause()
    }

    override fun onDestroy() {
        clearAuthorizationTimeout()
        if (isFinishing) {
            (application as? CaroApp)?.restoreBydYieldOnExit("主界面关闭")
        }
        super.onDestroy()
    }

    /**
     * 在 Compose/DecorView 之前拦截方向盘和硬件媒体键：
     * HiCar 与 CarPlay 等全部扩展协议均统一接入 [io.github.dongshull.caro.input.MediaKeys]（含自定义学习映射与比亚迪私有键码）。
     */
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val action = event.action
        if (action == android.view.KeyEvent.ACTION_DOWN || action == android.view.KeyEvent.ACTION_UP) {
            val down = action == android.view.KeyEvent.ACTION_DOWN
            val volumeDirection = when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_VOLUME_UP -> AudioManager.ADJUST_RAISE
                android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> AudioManager.ADJUST_LOWER
                else -> null
            }
            if (!down && handledCallVolumeKeys.remove(event.keyCode)) return true
            if (down && volumeDirection != null && isAnyProjectionActive()) {
                val route = AudioOutput.activeSoundingRoute
                AudioOutput.notifyUserVolumeKey(route)
                val callActive = AudioOutput.isCallActiveForVolumeKey()
                if (route == AudioRoute.CALL || route == AudioRoute.RINGTONE || callActive) {
                    // 铃声态调到 STREAM_RING；已接通/通话音频调到 STREAM_VOICE_CALL。
                    val stream = if (route == AudioRoute.RINGTONE && !callActive) {
                        AudioManager.STREAM_RING
                    } else {
                        AudioManager.STREAM_VOICE_CALL
                    }
                    val audio = getSystemService(AudioManager::class.java)
                    if (audio != null && runCatching {
                            audio.adjustStreamVolume(stream, volumeDirection, AudioManager.FLAG_SHOW_UI)
                        }.isSuccess
                    ) {
                        handledCallVolumeKeys += event.keyCode
                        return true
                    }
                }
                val now = android.os.SystemClock.elapsedRealtime()
                if (route == AudioRoute.NAVIGATION && now - lastVolumeHintToastAtMs >= 1_800L) {
                    lastVolumeHintToastAtMs = now
                    Toast.makeText(this, R.string.audio_volume_key_toast_nav, Toast.LENGTH_SHORT).show()
                }
            }
            if (io.github.dongshull.caro.input.MediaKeys.onWindowKey(event)) return true
            if (down && event.repeatCount == 0 && !event.isPrintingKey && event.keyCode >= 80 &&
                MediaKeyForwarder.normalizeKeyCode(event.keyCode) !in MediaKeyForwarder.ALL_SUPPORTED_KEY_CODES &&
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

    private fun requestStartExtension(protocolId: String, userInitiated: Boolean = true) {
        if (pendingStart != null || pendingExtensionId != null) return
        if (userInitiated) {
            io.github.dongshull.caro.connection.ManualStopGuard.clearUserStopped(this, "手动启动扩展协议 $protocolId")
        }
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
            if (perm == Manifest.permission.RECORD_AUDIO &&
                (!audioPrefs.micEnabled || !permissionPromptReady(audioPrefs.micPermissionAskedAt))
            ) {
                false
            } else {
                ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
            }
        }
        if (missing.isNotEmpty()) {
            try {
                extensionPermissions.launch(missing.toTypedArray())
                armAuthorizationTimeout()
            } catch (e: RuntimeException) {
                pendingExtensionId = null
                Log.w(TAG, "扩展协议权限申请失败：${e.message}")
                Toast.makeText(this, R.string.extensions_notice_permission_denied, Toast.LENGTH_LONG).show()
            }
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
                armAuthorizationTimeout()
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
        io.github.dongshull.caro.connection.DisplayArea.activeFullScreen = fullScreen
        val screenSpec = io.github.dongshull.caro.connection.DisplayArea.screenFor(this, fullScreen)
        io.github.dongshull.caro.device.DeviceProfile.ensureDecodeBenchmark(this)
        val display = try {
            DisplayPlan.capByTier(
                DisplayPlan.resolve(screenSpec, ResolutionChoice.Auto, settings.fps, settings.uiScalePercent),
                ActiveDeviceTier.hardwareTier,
                ActiveDeviceTier.allow60Fps,
                manualFps = settings.fps.takeIf { it > 0 },
                benchmarkLimits = io.github.dongshull.caro.device.DeviceProfile.current.manualTierOverride == null,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
        val audioPrefs = AudioPreferences(this)
        val keyPrefs = MediaKeyPreferences(this)
        val scanPausePrefs = io.github.dongshull.caro.wifi.ScanPausePreferences(this)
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
                dropCarBluetoothMusic = audioPrefs.dropCarBluetoothMusic,
                dropCarBluetoothCall = audioPrefs.dropCarBluetoothCall,
                bydClusterSong = settings.bydClusterSong,
                wifiScanPauseEnabled = scanPausePrefs.enabled,
                audioMediaStream = audioPrefs.mediaStream,
                audioNavigationStream = audioPrefs.navigationStream,
                audioNavigationGainDb = audioPrefs.navigationGainDb,
                audioDelayMillis = audioPrefs.delayMillis,
                wifiBandPreference = RootOptions.projectionWifiBand(this, settings),
            ),
        )
        (application as? CaroApp)?.localAdbManager?.checkAuthBeforeProjection(ext.protocol.displayName)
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
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        val savedStart = savedInstanceState?.getString(STATE_PENDING_START)
        pendingStart = StartKind.entries.firstOrNull { it.name == savedStart }
        pendingExtensionId = savedInstanceState?.getString(STATE_PENDING_EXTENSION)
        settings = AppSettings(this)
        if (pendingStart != null || pendingExtensionId != null) armAuthorizationTimeout()
        val launchSource = authorizeLaunch(intent)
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
        setContent {
            val deviceProfile by DeviceProfile.snapshot.collectAsStateWithLifecycle()
            val updateState = currentUpdateState()
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
                val rootCompact = maxHeight < io.github.dongshull.caro.ui.Dimens.CompactHeight
                CompositionLocalProvider(
                    LocalDeviceProfile provides deviceProfile,
                    LocalUpdateState provides updateState,
                    io.github.dongshull.caro.ui.LocalCompact provides rootCompact,
                ) {
                    CaroTheme {
                        Surface(modifier = Modifier.fillMaxSize(), color = Palette.Background) {
                            AppRoot(
                                controller = controller,
                                settings = settings,
                                identity = identity,
                                actions = actions,
                                wireless = wireless,
                                wirelessStart = wirelessStart,
                                registry = registry,
                                onStartExtension = { id -> requestStartExtension(id, userInitiated = true) },
                                activityForeground = activityForeground,
                                isAnyProjectionActive = ::isAnyProjectionActive,
                            )
                        }
                    }
                }
            }
        }
        splash.setOnExitAnimationListener { provider ->
            if (savedInstanceState == null && intent?.action == Intent.ACTION_MAIN) {
                val content = findViewById<android.view.ViewGroup>(android.R.id.content)
                content.addView(
                    LaunchAnimation(this, Palette.dark),
                    android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
            provider.remove()
        }
        if (savedInstanceState == null) handleLaunch(intent, launchSource)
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
                    requestStart(StartKind.PRESENT)
                }
            }
        }
        if (!automaticBootWirelessPending) wireless.onAppForeground()
        automaticBootWirelessPending = false
    }

    override fun onStop() {
        activityForeground = false
        (application as CaroApp).bydCallPopupIfCreated?.update(this, foregroundProjecting = false) { false }
        io.github.dongshull.caro.diagnostics.LogRecorder.syncArchiveNowAsync()
        unregisterReceiver(themeClockReceiver)
        unregisterReceiver(usbAttached)
        // 退回桌面且非投屏态时按当前日夜主题同步桌面图标（避免前台切换别名触发部分车机 ROM 强制回收页面）。
        if (!isAnyProjectionActive()) {
            LauncherIconController.syncForTheme(this, Palette.dark)
        }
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
            if (!isStillAttached(device)) return
            controller.checkPlug { real ->
                if (real) {
                    Log.i(TAG, "界面开着时插上了手机（${UsbDescriber.summary(device)}）")
                    requestStart(StartKind.PLUGGED, device)
                } else {
                    Log.i(TAG, "设备接入（${UsbDescriber.summary(device)}）：在连接中或手机没拔够时间，多半是切换模式，不算插线")
                }
            }
        }
    }

    private fun tryAutoStartAppleWiredUsb(reason: String): Boolean {
        if (io.github.dongshull.caro.connection.ManualStopGuard.isSuppressed(this)) {
            io.github.dongshull.caro.connection.ManualStopGuard.logSuppressed(TAG, reason)
            return false
        }
        val ext = registry.backend(io.github.dongshull.caro.multidevice.MultiDeviceLogic.PROTOCOL_CARPLAY) ?: return false
        if (!ext.enabled || !ext.credentialsReady) return false
        if (registry.hasActiveHiCar()) {
            Log.i(TAG, "$reason：华为 HiCar 正在运行，严格互斥不打断")
            return false
        }
        if (ext.state.isActive) return false
        Log.i(TAG, "$reason：自动切至有线 USB 并启动 ${ext.protocol.displayName}")
        registry.selectExtensionMode(ext.protocol.id, "wired_usb")
        requestStartExtension(ext.protocol.id, userInitiated = false)
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent, authorizeLaunch(intent))
    }

    private fun authorizeLaunch(intent: Intent?): String? {
        val source = when {
            intent == null -> null
            intent.hasExtra(ManualStopPolicy.EXTRA_WIDGET_CONNECT) -> ManualStopPolicy.EXTRA_WIDGET_CONNECT
            intent.action == BootStartPolicy.ACTION_BOOT_LAUNCH -> BootStartPolicy.ACTION_BOOT_LAUNCH
            intent.action == BootStartPolicy.ACTION_SHOW_PROJECTION -> BootStartPolicy.ACTION_SHOW_PROJECTION
            else -> null
        }
        if (source != null && !ConnectionLaunchToken.consume(this, checkNotNull(intent), source)) {
            Log.w(TAG, "忽略无有效令牌的内部启动动作：$source")
            return null
        }
        if (source == ManualStopPolicy.EXTRA_WIDGET_CONNECT) {
            ManualStopGuard.clearUserStopped(this, "桌面小组件点击连接")
            CaroWidgetUpdater.updateAll(this)
        } else {
            ManualStopGuard.onMainActivityLaunched(this, intent, bootLaunch = source != null)
        }
        return source
    }

    private fun handleLaunch(intent: Intent?, launchSource: String?) {
        val caroApp = application as CaroApp
        if (launchSource == ManualStopPolicy.EXTRA_WIDGET_CONNECT) {
            handleWidgetConnectLaunch()
            return
        }
        if (launchSource == BootStartPolicy.ACTION_BOOT_LAUNCH) {
            if (io.github.dongshull.caro.connection.ManualStopGuard.isSuppressed(this)) {
                io.github.dongshull.caro.connection.ManualStopGuard.logSuppressed(TAG, "开机自动打开")
                return
            }
            val md = caroApp.multiDevice.state.value
            if (md.enabled && md.enabledProfiles.isNotEmpty()) {
                Log.i(TAG, "开机自动打开：已开启多手机优先级（${md.enabledProfiles.size} 台设备），按优先级自动连接")
                caroApp.multiDevice.startPrioritySequence("开机自动打开")
                return
            }
            val automatic = settings.protocolMode == AppSettings.PROTOCOL_MODE_AUTO
            val defaultProto = settings.protocolMode
            if (automatic) {
                val usb = getSystemService(UsbManager::class.java)
                if (usb?.deviceList?.values?.any { it.vendorId == APPLE_USB_VENDOR_ID } == true &&
                    tryAutoStartAppleWiredUsb("开机识别到 iPhone USB")
                ) return
                if (BootStart.wirelessWanted(this) && !BootStart.phonePlugged(this)) {
                    automaticBootWirelessPending = !activityForeground
                    caroApp.multiDevice.startAutomaticBootWireless()
                    return
                }
            } else if (defaultProto != io.github.dongshull.caro.multidevice.MultiDeviceLogic.PROTOCOL_HICAR) {
                val ext = registry.backend(defaultProto)
                if (ext != null && ext.enabled && ext.credentialsReady) {
                    Log.i(TAG, "开机自动打开：默认协议为 ${ext.protocol.displayName}，自动开始连接")
                    requestStartExtension(ext.protocol.id, userInitiated = false)
                    return
                }
            }
            if (BootStart.waitForCable(this)) {
                Log.i(TAG, "开机自动打开：开始等插线")
                requestStart(StartKind.BOOT)
            } else {
                Log.i(TAG, "开机自动打开：不等插线（插线时由系统拉起本应用再开始有线），无线自动连手机")
            }
        } else if (launchSource == BootStartPolicy.ACTION_SHOW_PROJECTION) {
            val trustedIntent = checkNotNull(intent)
            val source = trustedIntent.getStringExtra(io.github.dongshull.caro.startup.BluetoothSilentPolicy.EXTRA_SILENT_SOURCE)
            if (source == io.github.dongshull.caro.startup.BluetoothSilentPolicy.SOURCE_BLUETOOTH_SILENT) {
                val autoFullscreen = trustedIntent.getBooleanExtra(
                    io.github.dongshull.caro.startup.BluetoothSilentPolicy.EXTRA_SILENT_AUTO_FULLSCREEN,
                    true,
                )
                if (autoFullscreen) {
                    io.github.dongshull.caro.connection.DisplayArea.activeFullScreen = true
                }
                Log.i(TAG, "蓝牙触发静默运行：投屏已就绪，自动弹出前台画面（自动全屏=$autoFullscreen）")
            } else {
                Log.i(TAG, "开机静默连接：手机连上了，界面带到前台")
            }
        } else {
            if (intent?.action == Intent.ACTION_MAIN && io.github.dongshull.caro.settings.WirelessPreferences(this).bluetoothSilentMode) {
                Log.i(TAG, "用户手动打开 CarO，前台模式将接管后续自动连接")
                wireless.onManualForegroundOpen()
            }
            handleUsbAttach(intent)
        }
    }

    private fun handleWidgetConnectLaunch() {
        val defaultProto = settings.defaultProtocolId
        if (settings.protocolMode == AppSettings.PROTOCOL_MODE_CARPLAY ||
            (settings.protocolMode != AppSettings.PROTOCOL_MODE_AUTO && defaultProto != io.github.dongshull.caro.multidevice.MultiDeviceLogic.PROTOCOL_HICAR)
        ) {
            val targetId = if (settings.protocolMode == AppSettings.PROTOCOL_MODE_CARPLAY) {
                io.github.dongshull.caro.multidevice.MultiDeviceLogic.PROTOCOL_CARPLAY
            } else {
                defaultProto
            }
            val ext = registry.backend(targetId)
            if (ext != null && ext.enabled && ext.credentialsReady) {
                requestStartExtension(ext.protocol.id, userInitiated = true)
                return
            }
        }
        val wp = io.github.dongshull.caro.settings.WirelessPreferences(this)
        if (wp.wiredOnly || controller.phonePlugged()) {
            requestStart(StartKind.START)
        } else {
            wirelessStart.start()
        }
    }

    private fun handleUsbAttach(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        // 任务最初是插线拉起的话，从「最近任务」重开时系统会把那次的 Intent 再给一遍，那不是插线。
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        @Suppress("DEPRECATION")
        val claimedDevice = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
        val usb = getSystemService(UsbManager::class.java) ?: return
        val usbDev = usb.deviceList[claimedDevice.deviceName]?.takeIf {
            it.vendorId == claimedDevice.vendorId && it.productId == claimedDevice.productId && usb.hasPermission(it)
        }
        if (usbDev == null) {
            Log.w(TAG, "忽略未核实设备及系统授权的 USB 启动动作")
            return
        }
        if (usbDev.vendorId == APPLE_USB_VENDOR_ID) {
            tryAutoStartAppleWiredUsb("插线拉起 iPhone USB")
            return
        }
        if (UsbDescriber.phoneMode(usbDev) == PhoneUsbMode.NOT_A_PHONE) return
        // 系统已授予当前 USB 设备访问权限，说明用户在系统框里同意过用本应用打开手机：之后有线会话先等系统自动授权。
        settings.usbAttachAccepted = true
        Log.i(TAG, "插线拉起")
        // 真插线（闸门开着）按插线优先办；重新枚举照旧交给调度忽略。
        controller.checkPlug { real ->
            if (real) requestStart(StartKind.PLUGGED, usbDev) else requestStart(StartKind.USB_ATTACHED)
        }
    }

    private fun isStillAttached(device: UsbDevice): Boolean =
        getSystemService(UsbManager::class.java)?.deviceList?.get(device.deviceName)?.let {
            it.vendorId == device.vendorId && it.productId == device.productId
        } == true

    private fun requestStart(kind: StartKind, device: UsbDevice? = null) {
        if (pendingStart != null || pendingExtensionId != null || wiredHandoffPending) return
        if (kind == StartKind.PLUGGED && (device == null || !isStillAttached(device))) return
        val activeExt = registry.activeExtensionProtocol()
        if (activeExt != null) {
            Log.i(TAG, "${activeExt.displayName} 正在运行，拒绝启动华为 HiCar 有线（$kind）")
            if (kind == StartKind.START) {
                Toast.makeText(this, getString(R.string.extensions_notice_other_busy, activeExt.displayName), Toast.LENGTH_LONG).show()
            }
            return
        }
        if (kind == StartKind.PRESENT && wireless.phoneOnWireless) return
        if (kind != StartKind.PLUGGED && kind != StartKind.PRESENT && wireless.blocksWired) {
            // 两种连接同时只能有一种：用户点开始时给出原因。
            Log.i(TAG, "无线连接正在进行，不开始有线连接（$kind）")
            if (kind == StartKind.START) controller.reportBlocked(Notice.StartFailed(getString(R.string.wireless_notice_wireless_active)))
            return
        }
        pluggedDevice = device
        pendingStart = kind
        askNextPermission()
    }

    /** 开始前按顺序申请权限，系统返回后才记录退避时间。 */
    private fun askNextPermission() {
        if (pendingStart == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && permissionPromptReady(settings.notificationPermissionAskedAt) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            try {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                armAuthorizationTimeout()
                return
            } catch (e: RuntimeException) {
                Log.w(TAG, "通知权限申请失败：${e.message}")
                Toast.makeText(this, "无法打开通知授权页面，可在系统应用详情中开启", Toast.LENGTH_LONG).show()
            }
        }
        val audio = AudioPreferences(this)
        if (audio.micEnabled && permissionPromptReady(audio.micPermissionAskedAt) && !MicPermission.granted(this)) {
            try {
                micPermission.launch(Manifest.permission.RECORD_AUDIO)
                armAuthorizationTimeout()
                return
            } catch (e: RuntimeException) {
                Log.w(TAG, "录音权限申请失败：${e.message}")
                Toast.makeText(this, R.string.mic_permission_denied, Toast.LENGTH_LONG).show()
            }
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
                armAuthorizationTimeout()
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
        if (kind == StartKind.PLUGGED) {
            val device = pluggedDevice
            pluggedDevice = null
            if (device == null || !isStillAttached(device)) {
                Log.i(TAG, "取消转有线：USB 手机已拔出")
                return
            }
            io.github.dongshull.caro.connection.ManualStopGuard.clearUserStopped(this, "车主重新插入手机数据线")
            wiredHandoffPending = true
            wireless.handoffToWired {
                wiredHandoffPending = false
                if (isDestroyed || !isStillAttached(device) || registry.hasActiveExtension()) {
                    Log.i(TAG, "取消无线转有线：USB 手机或连接条件已变化")
                } else {
                    Log.i(TAG, "无线资源已释放，启动插线有线连接")
                    controller.onUsbAttached()
                }
            }
            return
        }
        wireless.yieldToWired(plugged = kind == StartKind.PRESENT)
        when (kind) {
            StartKind.START, StartKind.BOOT -> controller.start(userInitiated = kind == StartKind.START)
            StartKind.USB_ATTACHED, StartKind.PRESENT -> controller.onUsbAttached()
            StartKind.PLUGGED -> Unit
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_START, pendingStart?.name)
        outState.putString(STATE_PENDING_EXTENSION, pendingExtensionId)
    }

    private companion object {
        const val STATE_PENDING_START = "pendingStart"
        const val STATE_PENDING_EXTENSION = "pendingExtension"
        const val TAG = "CarO-App"
        const val BYD_HANGUP_ACTION = "com.byd.btcall.action.CLOSE_BLUETOOTHSETTING"
        const val APPLE_USB_VENDOR_ID = 1452
    }
}

private enum class Screen { HOME, SETTINGS, PROJECTION }

@Composable
private fun AppRoot(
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
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val wState by wireless.state.collectAsStateWithLifecycle()
    val allExtensions by registry.extensions.collectAsStateWithLifecycle()
    val enabledExtensions = remember(allExtensions) { allExtensions.filter { it.enabled } }
    val wirelessProjecting = wState.phase == WirelessPhase.PROJECTING
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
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
    // 已经自动切到投屏页的那次连接：用户按返回回到首页后，同一次连接不再强拉回去。
    var autoShownAttempt by remember { mutableIntStateOf(0) }
    var autoShownWireless by remember { mutableIntStateOf(0) }
    var autoShownExtKey by remember { mutableStateOf("") }
    val context = LocalContext.current
    // 进设置页时「下次连接才生效」各项的值；回首页时对比，正在进行的连接用不上的改动弹框提醒。
    var settingsOnEntry by remember { mutableStateOf<Map<PendingSetting, String>?>(null) }
    var reconnectReminder by remember { mutableStateOf<List<PendingSetting>>(emptyList()) }
    var reminderWhileProjecting by remember { mutableStateOf(false) }
    var showFirstLaunchAuthGuide by remember {
        mutableStateOf(HeadUnitAuthChecker.shouldShowOnLaunch(context, settings))
    }
    var settingsRevision by remember(settings) { mutableIntStateOf(0) }
    androidx.compose.runtime.DisposableEffect(settings) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> settingsRevision++ }
        settings.preferenceStore.registerOnSharedPreferenceChangeListener(listener)
        settingsRevision++
        onDispose { settings.preferenceStore.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val protocolMode = remember(settings, settingsRevision) { settings.protocolMode }
    var switchingProtocolMessage by remember { mutableStateOf<String?>(null) }
    var pendingSwitchTargetId by remember { mutableStateOf<String?>(null) }
    var pendingTrustResetAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val switchScope = androidx.compose.runtime.rememberCoroutineScope()
    var activeSwitchJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    val executeProtocolSwitch: (String) -> Unit = { targetId ->
        activeSwitchJob?.cancel()
        val previousId = selectedProtocolId
        val previousMode = protocolMode
        val previousDefault = settings.defaultProtocolId
        val targetLabel = if (targetId == HiCarProjectionBackend.PROTOCOL.id) {
            "华为 HiCar"
        } else {
            enabledExtensions.firstOrNull { it.protocol.id == targetId }?.protocol?.displayName ?: targetId
        }
        val wasWaitingOrActive = state.phase != Phase.IDLE ||
            wState.phase != WirelessPhase.IDLE ||
            enabledExtensions.any { it.state.isActive }
        selectedProtocolId = targetId
        settings.protocolMode = targetId
        settings.defaultProtocolId = targetId
        if (wasWaitingOrActive) {
            switchingProtocolMessage = context.getString(R.string.protocol_switching_msg, targetLabel)
            activeSwitchJob = switchScope.launch {
                try {
                    // 1. 停止当前正在运行或等待中的全部协议会话（协议切换内部让出，不置位手动停止抑制）
                    controller.stop(userInitiated = false)
                    wireless.stop(userInitiated = false)
                    for (ext in enabledExtensions) {
                        if (ext.state.isActive) {
                            registry.stopExtension(ext.protocol.id)
                        }
                    }
                    // 2. 最多等 5 秒待全部协议完全释放资源（含可能处于 STOPPING 的目标协议）
                    var ready = false
                    val deadline = android.os.SystemClock.elapsedRealtime() + 5_000L
                    while (android.os.SystemClock.elapsedRealtime() < deadline) {
                        val busy = registry.hasActiveHiCar() || registry.activeExtensionProtocol() != null
                        if (!busy) {
                            ready = true
                            break
                        }
                        delay(150L)
                    }
                    switchingProtocolMessage = null
                    if (!ready) {
                        Log.w("CarO-App", "一键切换到 $targetLabel 超时，回退至原协议 $previousId")
                        selectedProtocolId = previousId
                        settings.protocolMode = previousMode
                        settings.defaultProtocolId = previousDefault
                        Toast.makeText(context, context.getString(R.string.protocol_switch_failed_toast, targetLabel), Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    // 3. 启动目标协议等待态
                    Log.i("CarO-App", "一键切换协议完成：$previousId -> $targetId，启动目标等待态")
                    if (targetId == HiCarProjectionBackend.PROTOCOL.id) {
                        if (!io.github.dongshull.caro.settings.WirelessPreferences(context).wiredOnly) {
                            wirelessStart.start()
                        } else {
                            actions.onStart()
                        }
                    } else {
                        onStartExtension(targetId)
                    }
                } finally {
                    if (switchingProtocolMessage == context.getString(R.string.protocol_switching_msg, targetLabel)) {
                        switchingProtocolMessage = null
                    }
                }
            }
        }
    }
    val openSettings = remember(context, settings) {
        {
            pendingSwitchTargetId = null
            settingsOnEntry = pendingSettingsSnapshot(context, settings)
            screen = Screen.SETTINGS
        }
    }

    val projectingExt = enabledExtensions.firstOrNull { it.state.phase == ProjectionPhase.PROJECTING }
    val anyProjecting = state.phase == Phase.PROJECTING || wirelessProjecting || projectingExt != null
    LaunchedEffect(anyProjecting) {
        if (!anyProjecting) {
            DeviceProfile.clearProjectionTelemetry()
        }
    }
    // 手动/自动切换车机深浅色主题时，实时同步昼夜模式到 CarPlay 等扩展会话。
    LaunchedEffect(Palette.dark) {
        registry.setNightMode(Palette.dark)
    }
    // 前台投屏期间按设置临时屏蔽比亚迪原生来电浮窗（HiCar + CarPlay 通用），退出前台或断开时自动恢复。
    LaunchedEffect(activityForeground, anyProjecting, screen) {
        val app = context.applicationContext as CaroApp
        val wantHide = activityForeground && anyProjecting && screen == Screen.PROJECTION
        if (wantHide && settings.hideBydCallPopup) {
            app.bydCallPopup.update(context, foregroundProjecting = true) { isAnyProjectionActive() }
        } else {
            app.bydCallPopupIfCreated?.update(context, foregroundProjecting = false) { false }
        }
    }
    LaunchedEffect(screen) {
        val screenName = when (screen) {
            Screen.HOME -> "首页"
            Screen.SETTINGS -> "设置页"
            Screen.PROJECTION -> "投屏画面（协议=$projectionProtocolId）"
        }
        Log.i("CarO-App", "界面切换：$screenName")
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
        wState.recoveryStatus,
        projectingExt?.protocol?.id,
        projectingExt?.state?.attempt,
    ) {
        val extKey = projectingExt?.let { "${it.protocol.id}:${it.state.attempt}" }.orEmpty()
        when {
            wirelessProjecting && autoShownWireless != wState.attempt -> {
                autoShownWireless = wState.attempt
                selectedProtocolId = HiCarProjectionBackend.PROTOCOL.id
                projectionProtocolId = HiCarProjectionBackend.PROTOCOL.id
                projectionWireless = true
                if (wState.recoveryStatus != WirelessRecoveryStatus.RECOVERED && screen != Screen.SETTINGS) {
                    screen = Screen.PROJECTION
                }
            }
            state.phase == Phase.PROJECTING && autoShownAttempt != state.attempt -> {
                autoShownAttempt = state.attempt
                selectedProtocolId = HiCarProjectionBackend.PROTOCOL.id
                projectionProtocolId = HiCarProjectionBackend.PROTOCOL.id
                projectionWireless = false
                screen = Screen.PROJECTION
            }
            projectingExt != null && autoShownExtKey != extKey -> {
                autoShownExtKey = extKey
                selectedProtocolId = projectingExt.protocol.id
                projectionProtocolId = projectingExt.protocol.id
                screen = Screen.PROJECTION
            }
            // 投屏结束回首页（首页各自写着结束原因）。
            screen == Screen.PROJECTION && projectionProtocolId != HiCarProjectionBackend.PROTOCOL.id &&
                projectingExt?.protocol?.id != projectionProtocolId -> screen = Screen.HOME
            screen == Screen.PROJECTION && projectionProtocolId == HiCarProjectionBackend.PROTOCOL.id &&
                projectionWireless && !wirelessProjecting && wState.phase != WirelessPhase.STOPPING &&
                wState.recoveryStatus == WirelessRecoveryStatus.IDLE -> screen = Screen.HOME
            screen == Screen.PROJECTION && projectionProtocolId == HiCarProjectionBackend.PROTOCOL.id &&
                !projectionWireless && state.phase != Phase.PROJECTING -> screen = Screen.HOME
            // 要输连接码时回首页，免得用户停在设置页看不到。
            state.phase == Phase.PAIRING && screen == Screen.SETTINGS -> screen = Screen.HOME
        }
    }
    // 设置可能改了：空闲时照回到前台一样看要不要自动连接；正在进行的连接（含还在等手机的）不重开，改动要重新连接才生效，提醒一下。
    val closeSettings = {
        pendingSwitchTargetId = null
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
        wireless.onSettingsClosed()
        screen = Screen.HOME
    }
    // 返回键：设置页、投屏页都回首页；投屏时连接保持，可以再回到投屏画面。
    BackHandler(enabled = screen != Screen.HOME) {
        if (screen == Screen.SETTINGS) closeSettings() else screen = Screen.HOME
    }

    val wirelessActions = remember(wirelessStart, wireless, registry, openSettings, wirelessProjecting, context) {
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
            onStop = { wireless.stop(userInitiated = true) },
            onShowProjection = {
                if (wirelessProjecting) {
                    projectionProtocolId = HiCarProjectionBackend.PROTOCOL.id
                    projectionWireless = true
                    screen = Screen.PROJECTION
                }
            },
            onOpenSettings = openSettings,
            onOpenAppSettings = wirelessStart::openAppSettings,
            onEnableBluetooth = wirelessStart::requestEnableBluetooth,
            onResetTrustStore = { pendingTrustResetAction = wireless::resetTrustStoreAndStart },
        )
    }
    val safeHomeActions = remember(actions) {
        HomeActions(
            onStart = actions.onStart,
            onStop = actions.onStop,
            onRetryNow = actions.onRetryNow,
            onGrantVpn = actions.onGrantVpn,
            onResetTrustStore = { pendingTrustResetAction = actions.onResetTrustStore },
            phonePlugged = actions.phonePlugged,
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
                io.github.dongshull.caro.connection.ManualStopGuard.markUserStopped(context, "手动停止扩展协议 $id")
                registry.stopExtension(id)
            },
            onShowProjection = { id ->
                if (enabledExtensions.any { it.protocol.id == id && it.state.isProjecting }) {
                    projectionProtocolId = id
                    screen = Screen.PROJECTION
                }
            },
        )
    }

    when (screen) {
        Screen.HOME -> HomeScreen(
            wired = state,
            wireless = wState,
            identity = identity,
            actions = safeHomeActions,
            wirelessActions = wirelessActions,
            onShowProjection = {
                if (state.phase == Phase.PROJECTING) {
                    projectionProtocolId = HiCarProjectionBackend.PROTOCOL.id
                    projectionWireless = false
                    screen = Screen.PROJECTION
                }
            },
            onOpenSettings = openSettings,
            enabledExtensions = enabledExtensions,
            selectedProtocolId = selectedProtocolId,
            protocolMode = protocolMode,
            switchingProtocolMessage = switchingProtocolMessage,
            extensionActions = extensionActions,
        )
        Screen.SETTINGS -> {
            val configuration = androidx.compose.ui.platform.LocalConfiguration.current
            val screenSpec = remember(configuration, settings.fullScreen) {
                io.github.dongshull.caro.connection.DisplayArea.screenFor(context, settings.fullScreen)
            }
            val liveBluetooth by DeviceInfo.bluetoothAddressFlow.collectAsStateWithLifecycle()
            val systemBluetooth = liveBluetooth ?: remember(context) { DeviceInfo.systemBluetoothAddress(context) }
            SettingsScreen(
                settings,
                screenSpec,
                systemBluetooth,
                onBack = closeSettings,
                protocolMode = protocolMode,
                protocolSwitchMessage = switchingProtocolMessage,
                onProtocolModeChange = { next ->
                    if (next == AppSettings.PROTOCOL_MODE_AUTO) {
                        settings.protocolMode = next
                    } else {
                        val hiCarActive = state.phase != Phase.IDLE || wState.phase != WirelessPhase.IDLE
                        val activeExtension = enabledExtensions.firstOrNull { it.state.isActive }
                        val actualProtocol = activeExtension?.protocol?.id
                            ?: if (hiCarActive) HiCarProjectionBackend.PROTOCOL.id else selectedProtocolId
                        when (ProtocolSwitchPolicy.decideSwitch(
                            currentProtocolId = actualProtocol,
                            targetProtocolId = next,
                            outgoingProjecting = anyProjecting,
                            outgoingWaitingOrConnecting = hiCarActive || activeExtension != null,
                        )) {
                            ProtocolSwitchPolicy.SwitchAction.NO_OP -> {
                                selectedProtocolId = next
                                settings.protocolMode = next
                                settings.defaultProtocolId = next
                            }
                            ProtocolSwitchPolicy.SwitchAction.IMMEDIATE_SWITCH -> executeProtocolSwitch(next)
                            ProtocolSwitchPolicy.SwitchAction.CONFIRM_ACTIVE_SESSION -> pendingSwitchTargetId = next
                        }
                    }
                },
            )
        }
        Screen.PROJECTION -> if (projectionProtocolId != HiCarProjectionBackend.PROTOCOL.id) {
            val extSnapshot = enabledExtensions.firstOrNull { it.protocol.id == projectionProtocolId }
            val extBackend = registry.backend(projectionProtocolId)
            if (extSnapshot != null && extBackend != null) {
                ProjectionScreen(
                    state = extSnapshot.state.view.copy(
                        fullScreen = io.github.dongshull.caro.connection.DisplayArea.activeFullScreen,
                    ),
                    decoder = null,
                    touchResets = 0,
                    onInput = extBackend::sendInput,
                    onSurfaceChanged = extBackend::attachSurface,
                    onBackHome = { screen = Screen.HOME },
                    onStopProjection = {
                        io.github.dongshull.caro.connection.ManualStopGuard.markUserStopped(
                            context,
                            "投屏页手动停止扩展协议 $projectionProtocolId",
                        )
                        registry.stopExtension(projectionProtocolId)
                    },
                )
            }
        } else if (projectionWireless) {
            val wDecoder by wireless.decoder.collectAsStateWithLifecycle()
            val wTouchResets by wireless.touchResets.collectAsStateWithLifecycle()
            ProjectionScreen(
                state = wState.projection.toProjectionViewState(io.github.dongshull.caro.connection.DisplayArea.activeFullScreen),
                decoder = wDecoder,
                touchResets = wTouchResets,
                onInput = { wireless.sendInput(it.toHiSightInput()) },
                onBackHome = { screen = Screen.HOME },
                onStopProjection = {
                    wireless.stop(userInitiated = true)
                    screen = Screen.HOME
                },
                recovering = wState.recoveryStatus == WirelessRecoveryStatus.RECOVERING,
                ending = wState.phase == WirelessPhase.STOPPING,
                onRetryProjection = if (wState.recoveryStatus == WirelessRecoveryStatus.FAILED) {
                    {
                        screen = Screen.HOME
                        wirelessActions.onStart()
                    }
                } else null,
            )
        } else {
            val decoder by controller.decoder.collectAsStateWithLifecycle()
            val touchResets by controller.touchResets.collectAsStateWithLifecycle()
            ProjectionScreen(
                state = state.toProjectionViewState(io.github.dongshull.caro.connection.DisplayArea.activeFullScreen),
                decoder = decoder,
                touchResets = touchResets,
                onInput = { controller.sendInput(it.toHiSightInput()) },
                onBackHome = { screen = Screen.HOME },
                onStopProjection = { controller.stop(userInitiated = true) },
            )
        }
    }
    if (showFirstLaunchAuthGuide && screen == Screen.HOME && !anyProjecting) {
        HeadUnitAuthDialog(
            firstLaunch = true,
            onDismiss = {
                settings.authGuideCompletedVersion = AppSettings.AUTH_GUIDE_CURRENT_VERSION
                showFirstLaunchAuthGuide = false
            },
        )
    }
    val switchTarget = pendingSwitchTargetId
    if (switchTarget != null && screen == Screen.SETTINGS) {
        val targetName = if (switchTarget == HiCarProjectionBackend.PROTOCOL.id) {
            "华为 HiCar"
        } else {
            enabledExtensions.firstOrNull { it.protocol.id == switchTarget }?.protocol?.displayName ?: switchTarget
        }
        DialogCard(
            title = androidx.compose.ui.res.stringResource(R.string.protocol_switch_title, targetName),
            onDismiss = { pendingSwitchTargetId = null },
            buttons = {
                ActionButton(
                    text = androidx.compose.ui.res.stringResource(R.string.multidevice_home_cancel),
                    kind = ActionKind.NORMAL,
                    onClick = { pendingSwitchTargetId = null },
                )
                ActionButton(
                    text = androidx.compose.ui.res.stringResource(R.string.protocol_switch_confirm),
                    kind = ActionKind.PRIMARY,
                    onClick = {
                        pendingSwitchTargetId = null
                        executeProtocolSwitch(switchTarget)
                    },
                )
            },
        ) {
            io.github.dongshull.caro.ui.DialogText(
                text = androidx.compose.ui.res.stringResource(R.string.protocol_switch_body, targetName),
                color = io.github.dongshull.caro.ui.Palette.Text2,
            )
        }
    }
    val trustReset = pendingTrustResetAction
    if (trustReset != null && screen == Screen.HOME) {
        DialogCard(
            title = androidx.compose.ui.res.stringResource(R.string.trust_reset_confirm_title),
            onDismiss = { pendingTrustResetAction = null },
            buttons = {
                ActionButton(
                    text = androidx.compose.ui.res.stringResource(R.string.multidevice_home_cancel),
                    kind = ActionKind.NORMAL,
                    onClick = { pendingTrustResetAction = null },
                )
                ActionButton(
                    text = androidx.compose.ui.res.stringResource(R.string.trust_reset_confirm_ok),
                    kind = ActionKind.DANGER,
                    onClick = {
                        pendingTrustResetAction = null
                        trustReset()
                    },
                )
            },
        ) {
            io.github.dongshull.caro.ui.DialogText(
                text = androidx.compose.ui.res.stringResource(R.string.trust_reset_confirm_body),
                color = io.github.dongshull.caro.ui.Palette.Text2,
            )
        }
    }
    if (reconnectReminder.isNotEmpty() && screen == Screen.HOME) {
        ReconnectReminderDialog(reconnectReminder, reminderWhileProjecting) { reconnectReminder = emptyList() }
    }
}
