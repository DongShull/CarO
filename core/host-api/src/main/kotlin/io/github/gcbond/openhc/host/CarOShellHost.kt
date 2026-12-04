package io.github.gcbond.openhc.host

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import io.github.gcbond.openhc.UiVisibility
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.Notice
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.projection.api.ProjectionBackend
import io.github.gcbond.openhc.projection.api.ProjectionBackendState
import io.github.gcbond.openhc.projection.api.ProjectionCoordinator
import io.github.gcbond.openhc.projection.api.ProjectionLogProfile
import io.github.gcbond.openhc.projection.api.ProjectionModeOption
import io.github.gcbond.openhc.projection.api.ProjectionProtocol
import io.github.gcbond.openhc.projection.api.ProjectionTransport
import io.github.gcbond.openhc.projection.api.ProjectionInput
import io.github.gcbond.openhc.wifi.CarHotspotAuto
import io.github.gcbond.openhc.wifi.ScanPause
import io.github.gcbond.openhc.wireless.LePairingStatus
import io.github.gcbond.openhc.wireless.WirelessNotice
import io.github.gcbond.openhc.wireless.WirelessUiState
import kotlinx.coroutines.flow.StateFlow

/** 供 UI 与宿主共享的扩展协议只读快照（与具体扩展实现零耦合）。 */
data class ExtensionUiSnapshot(
    val protocol: ProjectionProtocol,
    val enabled: Boolean,
    val credentialsReady: Boolean,
    val credentialsSummary: String?,
    val selectedModeId: String?,
    val state: ProjectionBackendState,
    val modes: List<ProjectionModeOption> = emptyList(),
) {
    val selectedMode: ProjectionModeOption?
        get() = modes.firstOrNull { it.id == selectedModeId } ?: modes.firstOrNull()

    val isWiredMode: Boolean
        get() = selectedMode?.transport == ProjectionTransport.WIRED ||
            (selectedMode == null && protocol.transports == setOf(ProjectionTransport.WIRED))
}

/** 启动自检报告（跨壳与 UI 热更补丁共享）。 */
data class HotPatchSelfCheckReport(
    val checkedAtMillis: Long,
    val androidLabel: String,
    val abiLabel: String,
    val vehicleLabel: String,
    val boardId: String,
    val privateDirWritable: Boolean,
    val privateDirNote: String,
    val freeSpaceBytes: Long,
    val inMemoryDexSupported: Boolean,
    val wirelessMissingPerms: List<String>,
    val trustedKeyCount: Int,
    val canRunHotPatch: Boolean,
)

/** 热更模块状态卡片模型（供设置页、首页与兜底引导页共用）。 */
data class HotPatchModuleUi(
    val module: String,
    val activeSlotLabel: String,
    val activeVersion: Int,
    val backupVersion: Int?,
    val pendingVersion: Int?,
    val remoteVersion: Int?,
    val remoteSummary: String,
    val statusText: String,
    val canUpdate: Boolean,
    val canRollback: Boolean,
    val disabledByRemote: Boolean,
    val requiresShellUpgrade: Boolean,
    val loaded: Boolean = false,
)

/** 热更中心聚合 UI 状态。 */
data class HotPatchUiState(
    val selfCheck: HotPatchSelfCheckReport? = null,
    val modules: List<HotPatchModuleUi> = emptyList(),
    val checking: Boolean = false,
    val downloadingModule: String? = null,
    val downloadPercent: Int = 0,
    val lastSource: String? = null,
    val notice: String? = null,
    val noticeWarn: Boolean = false,
    val pendingColdRestart: Boolean = false,
    val watchdogNote: String? = null,
) {
    val updatableModules: List<HotPatchModuleUi> get() = modules.filter { it.canUpdate }
    val updatableCount: Int get() = modules.count { it.canUpdate }
    val anyRequiresShellUpgrade: Boolean get() = modules.any { it.requiresShellUpgrade }
    val latestRemoteVersion: Int? get() = updatableModules.maxOfOrNull { it.remoteVersion ?: 0 }?.takeIf { it > 0 }
    val latestRemoteSummary: String? get() = updatableModules.firstOrNull { it.remoteSummary.isNotBlank() }?.remoteSummary
}

/** 宿主热更总管暴露给界面补丁的稳定调用契约。 */
interface HotPatchHostBridge {
    val state: StateFlow<HotPatchUiState>
    val trustedKeyCount: Int
    fun checkForPatches(silent: Boolean = false)
    fun maybeAutoCheckOnStartup()
    fun installAllUpdatable()
    fun installOrUpdate(moduleId: String, allowDowngrade: Boolean = false)
    fun installModules(moduleIds: List<String>, allowDowngrade: Boolean = false)
    fun rollbackModule(moduleId: String)
    fun emergencyResetAll()
    fun refreshSelfCheck(force: Boolean = true)
    fun restartAppNow(context: Context): Boolean
    fun moduleConfigJson(module: String, fileName: String): String?
    fun isModuleLoaded(module: String): Boolean
}

/** 宿主多协议注册中心暴露给界面补丁与诊断导出的稳定契约。 */
interface ProjectionHostBridge {
    val coordinator: ProjectionCoordinator
    val extensions: StateFlow<List<ExtensionUiSnapshot>>
    val hasExtensions: Boolean
    fun protocols(): List<ProjectionProtocol>
    fun extensionProtocols(): List<ProjectionProtocol>
    fun logProfiles(): List<ProjectionLogProfile>
    fun translateProtocolLog(channelId: String, tag: String, message: String): String?
    fun backend(protocolId: String): ProjectionBackend?
    fun activateExtension(protocolId: String): ProjectionCoordinator.ActivateResult
    fun stopExtension(protocolId: String)
    fun stopAllExtensions()
    fun setExtensionEnabled(protocolId: String, enabled: Boolean)
    fun selectExtensionMode(protocolId: String, modeId: String)
    fun onHiCarChanged()
}

/**
 * 超轻主壳（`:app` 的 `OpenHcApp`）暴露给所有热更补丁（`ui` / `hicar` / `carplay` / 未来 `carlink`）的唯一稳定宿主接口。
 */
interface CarOShellHost {
    val appContext: Context
    val versionName: String
    val versionCode: Int
    val buildType: String
    val buildFeatures: String
    val includeUpdater: Boolean
    val includeCredits: Boolean
    val betaCoexist: Boolean
    val updateRepo: String
    val updateProxyOrigin: String
    val giteeMirrorOwner: String
    val giteeMirrorRepo: String
    val feedbackFormUrl: String
    val feedbackFormLabel: String
    val enabledExtensions: String
    val carplayMfiBundled: Boolean
    val hotpatchPubkeys: String
    val hotpatchAesSecret: String

    val mainActivityClass: Class<out Activity>
    val connectionServiceClass: Class<out Service>
    val wirelessServiceClass: Class<out Service>
    val bootStartReceiverClass: Class<out BroadcastReceiver>
    val bluetoothReceiverClass: Class<out BroadcastReceiver>

    val uiVisibility: UiVisibility
    val scanPause: ScanPause
    val scanPauseIfCreated: ScanPause?
    val carHotspotAuto: CarHotspotAuto
    val carHotspotAutoIfCreated: CarHotspotAuto?
    fun recoverAdbSwitchesIfNeeded(why: String)

    val hotPatch: HotPatchHostBridge
    val projection: ProjectionHostBridge
    val projectionIfCreated: ProjectionHostBridge?

    /** 当前已加载的华为 HiCar 独立热更运行时；用户未下载 `hicar` 补丁包时为 null。 */
    val hiCarRuntime: HiCarRuntime?

    /** 由 `hicar` 补丁内的有线/无线调度回调，用于通知多协议协调器与开机静默唤起。 */
    fun notifyHiCarHostChanged()
}

/** 从任意 Android Context 拿到进程内唯一的 [CarOShellHost]。 */
object CarOHostLocator {
    fun hostOrNull(context: Context): CarOShellHost? =
        context.applicationContext as? CarOShellHost

    fun host(context: Context): CarOShellHost =
        checkNotNull(hostOrNull(context)) { "当前 Application 未实现 CarOShellHost" }
}

/** 将单调整型补丁版本号（如 337）格式化为可读语义版本号（如 v0.3.37）。 */
fun formatPatchVersion(versionCode: Int): String {
    if (versionCode <= 0) return "未安装"
    if (versionCode < 100) return "v$versionCode"
    val major = versionCode / 10000
    val minor = (versionCode / 100) % 100
    val patch = versionCode % 100
    return "v$major.$minor.$patch"
}

/** `hicar-v*.hcp` 内部有线调度的宿主桥接接口。 */
interface HiCarWiredBridge {
    fun interface HostListener {
        fun onChanged()
    }

    val state: StateFlow<ConnectionUiState>
    val decoder: StateFlow<VideoDecoder?>
    val touchResets: StateFlow<Int>
    val wantsForeground: Boolean
    var serviceInForeground: Boolean

    fun addHostListener(listener: HostListener)
    fun removeHostListener(listener: HostListener)
    fun start()
    fun stop()
    fun retryNow()
    fun onUsbAttached()
    fun startIfPlugged(onPlugged: () -> Unit)
    fun checkPlug(onResult: (Boolean) -> Unit)
    fun phonePlugged(): Boolean
    fun reportBlocked(notice: Notice)
    fun resetTrustStoreAndStart()
    fun sendInput(input: ProjectionInput)
    fun onServiceStartFailed(reason: String)
    fun onServiceDestroyed()
}

/** `hicar-v*.hcp` 内部无线调度的宿主桥接接口。 */
interface HiCarWirelessBridge {
    fun interface HostListener {
        fun onChanged()
    }

    val state: StateFlow<WirelessUiState>
    val decoder: StateFlow<VideoDecoder?>
    val touchResets: StateFlow<Int>
    val wantsForeground: Boolean
    var serviceInForeground: Boolean
    val autoRetryPending: Boolean
    val phoneOnWireless: Boolean
    val blocksWired: Boolean
    val wifiRestoreNeedsUser: StateFlow<Boolean>

    fun addHostListener(listener: HostListener)
    fun removeHostListener(listener: HostListener)
    fun start()
    fun stop()
    fun onAppForeground()
    fun onSettingsClosed()
    fun onSilentBoot()
    fun onPhoneBluetooth(connected: Boolean, address: String)
    fun yieldToWired(plugged: Boolean = false)
    fun onWiredChanged()
    fun onWiredOnlyChanged()
    fun onConnectOnBluetoothChanged()
    fun dismissWifiRestore()
    fun reportBlocked(notice: WirelessNotice)
    fun resetTrustStoreAndStart()
    fun sendInput(input: ProjectionInput)
    fun reconnectPhone(address: String, source: String)
    fun onServiceStartFailed(reason: String)
    fun onServiceDestroyed()
}

/** 补全手机蓝牙配对会话句柄（在 `hicar-v*.hcp` 内部实现）。 */
interface LePairingHandle {
    fun start()
    fun stop()
}

/** `hicar-v*.hcp` 独立热更运行时总入口实例。 */
interface HiCarRuntime {
    val wired: HiCarWiredBridge
    val wireless: HiCarWirelessBridge
    val backend: ProjectionBackend
    val wiredCreated: Boolean
    val wirelessCreated: Boolean

    fun onWindowKeyEvent(event: KeyEvent): Boolean
    fun onBroadcastKey(keyCode: Int, source: String): Boolean
    fun syncMediaKeysPreferences()
    fun createLePairingSession(onStatus: (LePairingStatus) -> Unit): LePairingHandle
    fun warmUp()
}

/**
 * `hicar-v*.hcp` 的无参反射入口契约（通过 `HotPatchManifest.entryProviders` 加载）。
 */
interface HiCarRuntimeProvider {
    fun createRuntime(host: CarOShellHost): HiCarRuntime
}

/**
 * `MainActivity` 暴露给 `ui-v*.hcp` 的权限/授权启动器桥接（所有 `ActivityResultLauncher` 都在主壳 Activity 构造期注册）。
 */
interface MainActivityUiBridge {
    fun requestStartWired()
    fun requestStartWireless()
    fun openWirelessAppSettings()
    fun requestEnableBluetooth()
    fun requestStartExtension(protocolId: String)
    fun syncThemeFromSettings()
    fun onSettingsOpened()
    fun onSettingsClosed()
    fun startActivitySafe(intent: Intent): Boolean
}

/**
 * `ui-v*.hcp`（核心界面热更包）的无参反射入口契约。
 * 宿主 `MainActivity` 仅通过此稳定接口挂载整个 Jetpack Compose 界面树，实现 100% 界面热更新。
 */
interface CarOUiProvider {
    fun attachMainUi(
        activity: ComponentActivity,
        host: CarOShellHost,
        bridge: MainActivityUiBridge,
    )

    fun syncTheme(themeMode: Int, dark: Boolean)
    fun isDarkTheme(): Boolean
}
