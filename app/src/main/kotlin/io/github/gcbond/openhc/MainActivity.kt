package io.github.gcbond.openhc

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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.connection.CarHome
import io.github.gcbond.openhc.connection.DisplayArea
import io.github.gcbond.openhc.connection.DisplayPlan
import io.github.gcbond.openhc.connection.Notice
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.connection.ResolutionChoice
import io.github.gcbond.openhc.host.CarOUiProvider
import io.github.gcbond.openhc.host.HiCarRuntime
import io.github.gcbond.openhc.host.MainActivityUiBridge
import io.github.gcbond.openhc.host.R
import io.github.gcbond.openhc.net.HostNetworkMonitor
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.media.MediaKeyForwarder
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import io.github.gcbond.openhc.platform.usb.UsbDescriber
import io.github.gcbond.openhc.projection.ProjectionRegistry
import io.github.gcbond.openhc.projection.api.ProjectionCoordinator
import io.github.gcbond.openhc.projection.api.ProjectionInput
import io.github.gcbond.openhc.projection.api.ProjectionSessionOptions
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.MediaKeyPreferences
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.BootStartPolicy
import io.github.gcbond.openhc.ui.LauncherIconController
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessStartFlow

/**
 * CarO 超轻主壳唯一入口 Activity（零 Compose 字节码、零静态 HiCar/CarPlay 逻辑）：
 * - 若本地已下载并通过看门狗加载 `ui-v*.hcp`（[CarOUiProvider]），直接将整个界面树委派给热更 UI 补丁；
 * - 若尚未下载 `ui` 补丁或被看门狗隔离救砖，则呈现零 Compose 的原生引导中心（[ShellBootstrapView]），
 *   让车主按需勾选下载 `ui` / `hicar` / `carplay` 后一键重启进入完整座舱界面。
 */
class MainActivity : ComponentActivity(), MainActivityUiBridge {

    private enum class StartKind { START, USB_ATTACHED, BOOT, PLUGGED }

    private lateinit var settings: AppSettings
    private var pendingStart: StartKind? = null
    private var pendingExtensionId: String? = null
    private var activeUiProvider: CarOUiProvider? = null
    private var currentDark: Boolean = false

    private val appHost: OpenHcApp get() = application as OpenHcApp
    private val hiCar: HiCarRuntime? get() = appHost.hiCarRuntime
    private val registry: ProjectionRegistry get() = appHost.projectionRegistry

    /** 无线连接开始前申请权限；结果回调必须在 onCreate 之前注册。 */
    private val wirelessStart = WirelessStartFlow(this) { hiCar?.wireless }

    private val extensionPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val id = pendingExtensionId ?: return@registerForActivityResult
            val denied = results.filterValues { !it }.keys
            if (denied.isNotEmpty()) {
                Log.w(TAG, "扩展协议 $id 权限申请有拒绝项：${denied.joinToString("、") { it.substringAfterLast('.') }}")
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
            if (result.resultCode == RESULT_OK) {
                Log.i(TAG, "扩展协议 $id 系统授权已通过，准备激活连接")
                activateExtensionNow(id)
            } else {
                Log.w(TAG, "用户拒绝了扩展协议 $id 的系统授权（resultCode=${result.resultCode}）")
                Toast.makeText(this, R.string.extensions_notice_vpn_denied, Toast.LENGTH_LONG).show()
            }
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { askNextPermission() }

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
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
        if (result.resultCode == RESULT_OK && VpnConsent.isGranted(this)) {
            dispatch(kind)
        } else {
            Log.i(TAG, "用户没有同意 VPN 授权")
            hiCar?.wired?.reportBlocked(Notice.VpnConsentRequired)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        currentDark = settings.resolveDark(this)
        HostNetworkMonitor.start(this)

        // 确保热更槽位初始化完成（与 Application 后台预热线程互斥且幂等，确保首帧即可直出热更 UI）。
        runCatching { appHost.hotPatchManager.initializeAtStartup() }
            .onFailure { Log.w(TAG, "主界面热更初始化异常：${it.message}") }

        val uiProvider = appHost.hotPatchManager.loadedUiProvider()
        Log.i(
            TAG,
            "主界面创建：启动来源=${intent?.action ?: "桌面图标"}，主题=${settings.themeMode}（深色=$currentDark），" +
                "UI热更=${if (uiProvider != null) "已接管" else "内置原生引导"}，" +
                "HiCar模块=${if (hiCar != null) "已加载" else "未安装"}",
        )

        var uiMounted = false
        if (uiProvider != null) {
            try {
                uiProvider.attachMainUi(this, appHost, this)
                activeUiProvider = uiProvider
                uiMounted = true
            } catch (t: Throwable) {
                Log.e(TAG, "挂载 UI 热更补丁失败，自动回退原生引导页（防变砖）", t)
                activeUiProvider = null
            }
        }
        if (!uiMounted) {
            setContentView(ShellBootstrapView(this, appHost.hotPatchManager))
        }
        if (savedInstanceState == null) handleLaunch(intent)
    }

    override fun onResume() {
        super.onResume()
        syncThemeFromSettings()
        HostNetworkMonitor.refresh(this, triggerUpdateIfOnline = true)
        CarHome.attach(this)
        measureNavigationBar()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        syncThemeFromSettings()
        measureNavigationBar()
    }

    override fun syncThemeFromSettings() {
        currentDark = settings.resolveDark(this)
        activeUiProvider?.syncTheme(settings.themeMode, currentDark)
    }

    override fun onSettingsOpened() = Unit

    override fun onSettingsClosed() {
        hiCar?.wireless?.onSettingsClosed()
    }

    override fun startActivitySafe(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (_: RuntimeException) {
        false
    }

    override fun requestStartWired() {
        if (hiCar == null) {
            Toast.makeText(this, "请先在「热更模块」中下载华为 HiCar 协议包", Toast.LENGTH_LONG).show()
            return
        }
        requestStart(StartKind.START)
    }

    override fun requestStartWireless() {
        if (hiCar == null) {
            Toast.makeText(this, "请先在「热更模块」中下载华为 HiCar 协议包", Toast.LENGTH_LONG).show()
            return
        }
        wirelessStart.start()
    }

    override fun openWirelessAppSettings() {
        wirelessStart.openAppSettings()
    }

    override fun requestEnableBluetooth() {
        wirelessStart.requestEnableBluetooth()
    }

    override fun requestStartExtension(protocolId: String) {
        val ext = registry.backend(protocolId) ?: return
        if (!ext.enabled) {
            Toast.makeText(this, getString(R.string.extensions_notice_disabled, ext.protocol.displayName), Toast.LENGTH_LONG).show()
            return
        }
        val hc = hiCar
        val hiCarProjecting = hc != null && (
            (hc.wiredCreated && hc.wired.state.value.phase == Phase.PROJECTING) ||
                (hc.wirelessCreated && hc.wireless.state.value.phase == WirelessPhase.PROJECTING)
            )
        if (hiCarProjecting) {
            Toast.makeText(this, getString(R.string.extensions_notice_hicar_busy, ext.protocol.displayName), Toast.LENGTH_LONG).show()
            return
        }
        pendingExtensionId = protocolId
        val missing = ext.requiredPermissions().filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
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
        DisplayArea.activeFullScreen = fullScreen
        val screenSpec = DisplayArea.screenFor(this, fullScreen)
        val display = try {
            DisplayPlan.resolve(screenSpec, ResolutionChoice.Auto, settings.fps, settings.uiScalePercent)
        } catch (_: IllegalArgumentException) {
            null
        }
        val audioPrefs = AudioPreferences(this)
        val keyPrefs = MediaKeyPreferences(this)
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

    private fun measureNavigationBar() {
        window.decorView.post {
            val insets = ViewCompat.getRootWindowInsets(window.decorView) ?: return@post
            val bar = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars()).bottom
            if (bar > 0) DisplayArea.measuredNavigationBarHeight = bar
        }
    }

    override fun onPause() {
        CarHome.detach(this)
        super.onPause()
    }

    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val action = event.action
        if (action == android.view.KeyEvent.ACTION_DOWN || action == android.view.KeyEvent.ACTION_UP) {
            val down = action == android.view.KeyEvent.ACTION_DOWN
            if (hiCar?.onWindowKeyEvent(event) == true) return true
            if (dispatchKeyToExtension(event, down = down)) return true
            if (down && event.repeatCount == 0 && !event.isPrintingKey && event.keyCode >= 80 &&
                MediaKeyForwarder.normalizeKeyCode(event.keyCode) !in MediaKeyForwarder.ALL_SUPPORTED_KEY_CODES &&
                isAnyProjectionActive()
            ) {
                Log.i(
                    "OpenHC-Keys",
                    "投屏前台收到未映射硬件键：keyCode=${event.keyCode} (${android.view.KeyEvent.keyCodeToString(event.keyCode)}) scanCode=${event.scanCode}",
                )
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isAnyProjectionActive(): Boolean {
        val hc = hiCar
        val hiCarActive = hc != null && (
            (hc.wiredCreated && hc.wired.state.value.phase == Phase.PROJECTING) ||
                (hc.wirelessCreated && hc.wireless.state.value.phase == WirelessPhase.PROJECTING)
            )
        return hiCarActive ||
            appHost.projectionIfCreated?.coordinator?.projectingBackend()?.protocol?.builtIn == false
    }

    private fun dispatchKeyToExtension(event: android.view.KeyEvent, down: Boolean): Boolean {
        val normalized = MediaKeyForwarder.normalizeKeyCode(event.keyCode)
        if (normalized !in MediaKeyForwarder.ALL_SUPPORTED_KEY_CODES) return false
        val keyPrefs = MediaKeyPreferences(this)
        val allowed = when (normalized) {
            in MediaKeyForwarder.KEY_CODES -> keyPrefs.enabled
            in MediaKeyForwarder.VOICE_KEY_CODES -> keyPrefs.voiceKeysEnabled
            in MediaKeyForwarder.CALL_KEY_CODES -> keyPrefs.callKeysEnabled
            else -> false
        }
        if (!allowed) return false
        val projecting = appHost.projectionIfCreated?.coordinator?.projectingBackend() ?: return false
        if (projecting.protocol.builtIn) return false
        if (event.repeatCount > 0) return true
        projecting.sendInput(
            ProjectionInput.Key(
                action = if (down) ProjectionInput.Key.Action.DOWN else ProjectionInput.Key.Action.UP,
                keyCode = normalized,
                metaState = event.metaState.toLong(),
            ),
        )
        return true
    }

    override fun onStart() {
        super.onStart()
        syncThemeFromSettings()
        ContextCompat.registerReceiver(this, usbAttached, IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED), ContextCompat.RECEIVER_NOT_EXPORTED)
        val timeFilter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(this, themeClockReceiver, timeFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        runCatching {
            ContextCompat.registerReceiver(
                this,
                bydHangupReceiver,
                IntentFilter(BYD_HANGUP_ACTION),
                ContextCompat.RECEIVER_EXPORTED,
            )
        }
        hiCar?.let { hc ->
            hc.wired.startIfPlugged { if (VpnConsent.isGranted(this)) requestStart(StartKind.PLUGGED) }
            hc.wireless.onAppForeground()
        }
    }

    override fun onStop() {
        runCatching { unregisterReceiver(bydHangupReceiver) }
        unregisterReceiver(themeClockReceiver)
        unregisterReceiver(usbAttached)
        if (!isAnyProjectionActive()) {
            val isDark = activeUiProvider?.isDarkTheme() ?: currentDark
            LauncherIconController.syncForTheme(this, isDark)
        }
        super.onStop()
    }

    private val bydHangupReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BYD_HANGUP_ACTION) return
            val rawKey = intent.getIntExtra("keycode", MediaKeyForwarder.KEYCODE_BYD_HANG_UP)
            val keyCode = if (rawKey > 0) rawKey else MediaKeyForwarder.KEYCODE_BYD_HANG_UP
            if (hiCar?.onBroadcastKey(keyCode, "BYD 挂断广播") == true) return
            if (!MediaKeyPreferences(this@MainActivity).callKeysEnabled) return
            val projecting = appHost.projectionIfCreated?.coordinator?.projectingBackend() ?: return
            if (projecting.protocol.builtIn) return
            val normalized = MediaKeyForwarder.normalizeKeyCode(keyCode)
            projecting.sendInput(ProjectionInput.Key(ProjectionInput.Key.Action.DOWN, normalized, 0L))
            projecting.sendInput(ProjectionInput.Key(ProjectionInput.Key.Action.UP, normalized, 0L))
        }
    }

    private val themeClockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (settings.themeMode == AppSettings.THEME_AUTO) {
                syncThemeFromSettings()
            }
        }
    }

    private val usbAttached = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val hc = hiCar ?: return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
            if (UsbDescriber.phoneMode(device) == PhoneUsbMode.NOT_A_PHONE) return
            hc.wired.checkPlug { real ->
                if (real) {
                    Log.i(TAG, "界面开着时插上了手机（${UsbDescriber.summary(device)}）")
                    requestStart(StartKind.PLUGGED)
                } else {
                    Log.i(TAG, "设备接入（${UsbDescriber.summary(device)}）：在连接中或手机没拔够时间，多半是切换模式，不算插线")
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent)
    }

    private fun handleLaunch(intent: Intent?) {
        if (BootStart.isBootLaunch(intent)) {
            if (BootStart.waitForCable(this) && hiCar != null) {
                Log.i(TAG, "开机自动打开：开始等插线")
                requestStart(StartKind.BOOT)
            } else {
                Log.i(TAG, "开机自动打开：不等插线（或尚未安装 HiCar 模块）")
            }
        } else if (intent?.action == BootStartPolicy.ACTION_SHOW_PROJECTION) {
            Log.i(TAG, "开机静默连接：手机连上了，界面带到前台")
        } else {
            handleUsbAttach(intent)
        }
    }

    private fun handleUsbAttach(intent: Intent?) {
        val hc = hiCar ?: return
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        settings.usbAttachAccepted = true
        Log.i(TAG, "插线拉起")
        hc.wired.checkPlug { real -> requestStart(if (real) StartKind.PLUGGED else StartKind.USB_ATTACHED) }
    }

    private fun requestStart(kind: StartKind) {
        val hc = hiCar ?: return
        if (kind == StartKind.PLUGGED) {
            if (hc.wireless.phoneOnWireless) {
                Log.i(TAG, "手机已经连着无线，插线不开始有线")
                return
            }
        } else if (hc.wireless.blocksWired) {
            Log.i(TAG, "无线连接正在进行，不开始有线连接（$kind）")
            if (kind == StartKind.START) hc.wired.reportBlocked(Notice.StartFailed(getString(R.string.wireless_notice_wireless_active)))
            return
        }
        pendingStart = kind
        askNextPermission()
    }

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
        val hc = hiCar ?: return
        when (val consent = VpnConsent.check(this)) {
            VpnConsent.Status.Granted -> {
                pendingStart = null
                dispatch(kind)
            }
            is VpnConsent.Status.NeedsUserConsent -> try {
                vpnConsent.launch(consent.intent)
            } catch (_: ActivityNotFoundException) {
                pendingStart = null
                hc.wired.reportBlocked(Notice.VpnUnavailable(getString(R.string.vpn_dialog_missing)))
            }
            is VpnConsent.Status.Unavailable -> {
                pendingStart = null
                hc.wired.reportBlocked(Notice.VpnUnavailable(consent.reason))
            }
        }
    }

    private fun dispatch(kind: StartKind) {
        val hc = hiCar ?: return
        hc.wireless.yieldToWired(plugged = kind == StartKind.PLUGGED)
        when (kind) {
            StartKind.START, StartKind.BOOT -> hc.wired.start()
            StartKind.USB_ATTACHED, StartKind.PLUGGED -> hc.wired.onUsbAttached()
        }
    }

    private companion object {
        const val TAG = "OpenHC-App"
        const val BYD_HANGUP_ACTION = "com.byd.btcall.action.CLOSE_BLUETOOTHSETTING"
    }
}
