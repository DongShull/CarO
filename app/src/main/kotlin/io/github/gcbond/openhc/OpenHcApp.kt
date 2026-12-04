package io.github.gcbond.openhc

import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.gcbond.openhc.connection.ConnectionService
import io.github.gcbond.openhc.diagnostics.LogRecorder
import io.github.gcbond.openhc.host.CarOShellHost
import io.github.gcbond.openhc.host.HiCarRuntime
import io.github.gcbond.openhc.host.HotPatchHostBridge
import io.github.gcbond.openhc.host.ProjectionHostBridge
import io.github.gcbond.openhc.hotpatch.HotPatchManager
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.projection.ProjectionRegistry
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.BootStartReceiver
import io.github.gcbond.openhc.startup.ProjectionSurfacer
import io.github.gcbond.openhc.wifi.CarHotspotAuto
import io.github.gcbond.openhc.wifi.CarHotspotAutoPreferences
import io.github.gcbond.openhc.wifi.ScanPause
import io.github.gcbond.openhc.wifi.ScanPausePreferences
import io.github.gcbond.openhc.wifi.createCarHotspotAuto
import io.github.gcbond.openhc.wifi.createScanPause
import io.github.gcbond.openhc.wireless.BluetoothConnectionReceiver
import io.github.gcbond.openhc.wireless.LePairingNames
import io.github.gcbond.openhc.wireless.WirelessPermissions
import io.github.gcbond.openhc.wireless.WirelessService

/**
 * CarO 超轻主壳 Application（实现 [CarOShellHost]）：
 * 零静态 HiCar / CarPlay / Compose UI 依赖，所有界面与协议模块统一由 [HotPatchManager] 按需加载。
 */
class OpenHcApp : Application(), CarOShellHost {

    override val appContext: Context get() = this
    override val versionName: String get() = BuildConfig.VERSION_NAME
    override val versionCode: Int get() = BuildConfig.VERSION_CODE
    override val buildType: String get() = BuildConfig.BUILD_TYPE
    override val buildFeatures: String get() = BuildConfig.BUILD_FEATURES
    override val includeUpdater: Boolean get() = BuildConfig.INCLUDE_UPDATER
    override val includeCredits: Boolean get() = BuildConfig.INCLUDE_CREDITS
    override val betaCoexist: Boolean get() = BuildConfig.BETA_COEXIST
    override val updateRepo: String get() = BuildConfig.UPDATE_REPO
    override val updateProxyOrigin: String get() = BuildConfig.UPDATE_PROXY_ORIGIN
    override val giteeMirrorOwner: String get() = BuildConfig.GITEE_MIRROR_OWNER
    override val giteeMirrorRepo: String get() = BuildConfig.GITEE_MIRROR_REPO
    override val feedbackFormUrl: String get() = BuildConfig.FEEDBACK_FORM_URL
    override val feedbackFormLabel: String get() = BuildConfig.FEEDBACK_FORM_LABEL
    override val enabledExtensions: String get() = BuildConfig.ENABLED_EXTENSIONS
    override val carplayMfiBundled: Boolean get() = BuildConfig.CARPLAY_MFI_BUNDLED
    override val hotpatchPubkeys: String get() = BuildConfig.HOTPATCH_PUBKEYS
    override val hotpatchAesSecret: String get() = BuildConfig.HOTPATCH_AES_SECRET

    override val mainActivityClass: Class<out Activity> get() = MainActivity::class.java
    override val connectionServiceClass: Class<out Service> get() = ConnectionService::class.java
    override val wirelessServiceClass: Class<out Service> get() = WirelessService::class.java
    override val bootStartReceiverClass: Class<out BroadcastReceiver> get() = BootStartReceiver::class.java
    override val bluetoothReceiverClass: Class<out BroadcastReceiver> get() = BluetoothConnectionReceiver::class.java

    private val hotPatchManagerLazy = lazy { HotPatchManager(this) }
    internal val hotPatchManager: HotPatchManager by hotPatchManagerLazy
    override val hotPatch: HotPatchHostBridge get() = hotPatchManager

    private val hiCarRuntimeLock = Any()

    @Volatile
    private var hiCarRuntimeResolved = false

    @Volatile
    private var hiCarRuntimeInstance: HiCarRuntime? = null

    /** 按需延迟实例化已加载的 `hicar` 独立热更运行时；用户未安装 `hicar` 模块时为 null。 */
    override val hiCarRuntime: HiCarRuntime?
        get() {
            if (hiCarRuntimeResolved) return hiCarRuntimeInstance
            synchronized(hiCarRuntimeLock) {
                if (hiCarRuntimeResolved) return hiCarRuntimeInstance
                hotPatchManager.initializeAtStartup()
                val provider = hotPatchManager.loadedHiCarRuntimeProvider()
                hiCarRuntimeInstance = if (provider != null) {
                    runCatching { provider.createRuntime(this) }
                        .onFailure { e ->
                            Log.w(TAG, "初始化华为 HiCar 独立热更运行时失败（已隔离）：${e.javaClass.simpleName}：${e.message}")
                        }
                        .getOrNull()
                } else {
                    null
                }
                hiCarRuntimeResolved = true
                return hiCarRuntimeInstance
            }
        }

    private val projectionRegistryLazy = lazy { ProjectionRegistry(this) }
    internal val projectionRegistry: ProjectionRegistry by projectionRegistryLazy
    override val projection: ProjectionHostBridge get() = projectionRegistry
    override val projectionIfCreated: ProjectionHostBridge?
        get() = if (projectionRegistryLazy.isInitialized()) projectionRegistry else null

    private val scanPauseLazy = lazy { createScanPause(this) }
    private val carHotspotAutoLazy = lazy { createCarHotspotAuto(this) }

    override val scanPause: ScanPause by scanPauseLazy
    override val scanPauseIfCreated: ScanPause? get() = if (scanPauseLazy.isInitialized()) scanPause else null
    override val carHotspotAuto: CarHotspotAuto by carHotspotAutoLazy
    override val carHotspotAutoIfCreated: CarHotspotAuto? get() = if (carHotspotAutoLazy.isInitialized()) carHotspotAuto else null

    override val uiVisibility = UiVisibility()

    private val surfacer by lazy { ProjectionSurfacer(this) }

    override fun notifyHiCarHostChanged() {
        projectionIfCreated?.onHiCarChanged()
        if (BootStart.SILENT_AVAILABLE) surfacer.onStateChanged()
    }

    override fun recoverAdbSwitchesIfNeeded(why: String) {
        if (scanPauseLazy.isInitialized() || ScanPausePreferences(this).pending) {
            scanPause.recover(why)
        }
        if (carHotspotAutoLazy.isInitialized() || CarHotspotAutoPreferences(this).pending) {
            carHotspotAuto.recover(why)
        }
    }

    override fun onCreate() {
        super.onCreate()
        LogRecorder.start(this)
        Log.i(
            TAG,
            "应用冷启动：CarO ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}，${BuildConfig.BUILD_TYPE}），" +
                "系统 Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}），" +
                "机型 ${Build.MANUFACTURER} ${Build.MODEL}，构建：${BuildConfig.BUILD_FEATURES}",
        )
        registerActivityLifecycleCallbacks(uiVisibility)
        Thread({
            try {
                LePairingNames.restoreIfNeeded(this, "应用启动")
                recoverAdbSwitchesIfNeeded("应用启动")
                val identity = IdentityLoader.load(this)
                hotPatchManager.initializeAtStartup()
                val reg = projectionRegistry
                runCatching { hiCarRuntime?.warmUp() }
                logStartupSnapshot(identity is IdentityLoader.Result.Loaded, reg)
                hotPatchManager.maybeAutoCheckOnStartup()
            } catch (t: Throwable) {
                Log.w(TAG, "启动预热或状态恢复异常：${t.javaClass.simpleName}：${t.message}")
            }
        }, "CarO-StartupWarmUp").apply { isDaemon = true }.start()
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
        val uiLoaded = hotPatchManager.loadedUiProvider() != null
        val hiCarLoaded = hiCarRuntime != null
        val extSummary = registry.extensions.value.joinToString("、") {
            "${it.protocol.displayName}(${if (it.enabled) "开" else "关"},凭据=${if (it.credentialsReady) "就绪" else "缺失"})"
        }.ifEmpty { "无" }
        Log.i(
            TAG,
            "启动配置快照：屏幕=${metrics.widthPixels}x${metrics.heightPixels}@${metrics.densityDpi}dpi，" +
                "模块状态=[UI=${if (uiLoaded) "已热更加载" else "待下载"}, HiCar=${if (hiCarLoaded) "已热更加载" else "待下载"}]，" +
                "默认协议=${appSettings.defaultProtocolId}，缩放=${appSettings.uiScalePercent}%，全屏=${appSettings.fullScreen}，" +
                "声音=${audioPrefs.enabled}，麦克风=${audioPrefs.micEnabled}，自动回连=${wirelessPrefs.connectOnBluetooth}，" +
                "日志脱敏=${appSettings.redactLogs}，身份参数=${if (identityLoaded) "已加载" else "缺失"}",
        )
        Log.i(
            TAG,
            "启动权限与扩展：开机自启=${BootStart.isEnabled(this)}，悬浮窗=${BootStart.canDrawOverlays(this)}，" +
                "扩展协议=$extSummary，" +
                "无线缺权限=${if (missingPerms.isEmpty()) "无" else missingPerms.joinToString("、") { it.substringAfterLast('.') }}",
        )
    }

    private companion object {
        const val TAG = "OpenHC-App"
    }
}
