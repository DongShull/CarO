package org.caro.receiver.byd

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.caro.receiver.input.CaroWheelKeyService
import org.caro.receiver.vehicle.api.AccessibilityBindState
import org.caro.receiver.vehicle.api.AccessibilityKeepAlive
import org.caro.receiver.vehicle.api.AccessibilityReport
import org.caro.receiver.vehicle.api.AppYieldOutput
import org.caro.receiver.vehicle.api.CallPopupShield
import org.caro.receiver.vehicle.api.ClusterSongOutput
import org.caro.receiver.vehicle.api.MediaCard
import org.caro.receiver.vehicle.api.MirrorFrameSpec
import org.caro.receiver.vehicle.api.NeutralKey
import org.caro.receiver.vehicle.api.OutputResult
import org.caro.receiver.vehicle.api.SystemEntry
import org.caro.receiver.vehicle.api.Vehicle
import org.caro.receiver.vehicle.api.VehicleDisplay
import org.caro.receiver.vehicle.api.VehicleFingerprint
import org.caro.receiver.vehicle.api.VehicleHost
import org.caro.receiver.vehicle.api.VehicleClassInfo
import org.caro.receiver.vehicle.api.VehicleIdentity
import org.caro.receiver.vehicle.api.VehicleIdentityProvider
import org.caro.receiver.vehicle.api.VehicleLifecycle
import org.caro.receiver.vehicle.api.VehicleNetwork
import org.caro.receiver.vehicle.api.VehicleOutputs
import org.caro.receiver.vehicle.api.VehicleProtocolOutputs
import org.caro.receiver.vehicle.api.VehicleProvider
import org.caro.receiver.vehicle.api.VehicleSetting
import org.caro.receiver.vehicle.api.VehicleSignals
import org.caro.receiver.vehicle.api.VehicleWheelKeys
import org.caro.receiver.vehicle.api.VendorKeyBroadcast
import org.caro.receiver.vehicle.api.VendorWheelKeys
import org.caro.receiver.wifi.AdbSwitchResult
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 比亚迪 DiLink 车型适配入口。指纹判定与既有的 isBydHeadUnit 同一套规则：
 * 厂商 / 品牌 / 型号 / 产品名里带 `byd` 或 `dilink`，或者本机能解析到比亚迪的「后台启动管理」入口。
 */
object BydVehicleProvider : VehicleProvider {
    /** 比亚迪「选择禁止后台启动项」对话框的动作（清单里的 queries 也要声明，安卓 11 起才查得到）。 */
    const val ACTION_BYD_APP_START_MANAGEMENT = "android.intent.action.BYD_APPSTARTMANAGEMENT"

    private const val KEYWORD_BYD = "byd"
    private const val KEYWORD_DILINK = "dilink"

    override val id: String = "byd"

    override val displayName: String = "比亚迪 DiLink"

    override val detectionEntryActions: Set<String> = setOf(ACTION_BYD_APP_START_MANAGEMENT)

    override fun matches(fingerprint: VehicleFingerprint): Boolean =
        fingerprint.containsKeyword(KEYWORD_BYD) ||
            fingerprint.containsKeyword(KEYWORD_DILINK) ||
            ACTION_BYD_APP_START_MANAGEMENT in fingerprint.resolvableEntryActions

    override fun create(host: VehicleHost): Vehicle = BydVehicle(host)
}

/** 比亚迪车型分类标签（上报目录 / 日志头用）：固定车型标识 + 通用安卓 Build 归类。 */
internal object BydVehicleIdentityProvider : VehicleIdentityProvider {
    override val vehicleId: String = "byd-dilink3"

    override fun classInfo(): VehicleClassInfo = VehicleClassInfo.of(
        board = runCatching { Build.BOARD }.getOrNull(),
        hardware = runCatching { Build.HARDWARE }.getOrNull(),
        model = runCatching { Build.MODEL }.getOrNull(),
    )
}

/** 比亚迪 DiLink 的车型适配实例：八组能力全部转发到既有的比亚迪实现，行为不变。 */
class BydVehicle(private val host: VehicleHost) : Vehicle {
    private val context: Context get() = host.applicationContext as Context

    override val identity: VehicleIdentity = object : VehicleIdentity {
        override val id: String = BydVehicleProvider.id
        override val displayName: String = BydVehicleProvider.displayName

        /** 只有指纹命中或被设置手动选中才会创建本车型，所以恒为 true。 */
        override val detected: Boolean = true

        override fun defaultOf(setting: VehicleSetting): Boolean? = BydVehicleDefaults.of(setting)
    }

    /** 车型层只提供分类标签（不提供身份原料，不参与身份码哈希）：比亚迪标识 + 主板/硬件/型号归类。 */
    override val identityProvider: VehicleIdentityProvider = BydVehicleIdentityProvider

    override val display: VehicleDisplay = BydVehicleDisplay

    override val wheelKeys: VehicleWheelKeys = BydVehicleWheelKeys

    override val accessibility: AccessibilityKeepAlive by lazy { BydAccessibilityKeepAlive(context) }

    private val signalsLazy = lazy { BydGearSignals(context) }

    override val signals: VehicleSignals get() = signalsLazy.value

    private val outputsLazy = lazy { BydVehicleOutputs(context, host) }

    override val outputs: VehicleOutputs get() = outputsLazy.value

    override val lifecycle: VehicleLifecycle by lazy { BydVehicleLifecycle(context) }

    override val network: VehicleNetwork = BydVehicleNetwork

    /** 车辆输出（输出对象还没建过时为 null）：给仍留在底座里的比亚迪设置页直接用。 */
    val outputsIfCreated: BydVehicleOutputs?
        get() = outputsLazy.takeIf { it.isInitialized() }?.value

    private val settings by lazy { BydSettings(context) }

    private val protocolOutputsLazy = lazy { BydProtocolOutputs(context, host) }

    /** 协议输出（HUD/仪表导航、媒体歌名、通话通道、扫描暂停等）由本车型适配提供。 */
    override val protocolOutputs: VehicleProtocolOutputs get() = protocolOutputsLazy.value

    override fun currentSetting(setting: VehicleSetting): Boolean = settings.current(setting)

    /** 手动切换离开比亚迪车型时释放已建出的输出控制器与档位探针，避免旧车型后台线程/租约继续运行。 */
    override fun teardown() {
        runCatching { outputsIfCreated?.teardown() }
        runCatching { if (protocolOutputsLazy.isInitialized()) protocolOutputsLazy.value.teardown() }
        runCatching { if (signalsLazy.isInitialized()) (signalsLazy.value as? BydGearSignals)?.teardown() }
    }
}

/**
 * 第 2 组：镜像小窗沿用比亚迪原厂几何默认值（左右 38dp / 上 32dp / 下 22dp，圆角 20dp / 内圆角 12dp，
 * 阴影 3dp，菜单 3 秒自动隐藏，无系统栏时按 946/1080 估算）；安全区与 DPI 没有比亚迪专属规则，走通用算法。
 */
internal object BydVehicleDisplay : VehicleDisplay {
    override val mirrorFrame: MirrorFrameSpec = MirrorFrameSpec(
        horizontalBorderDp = 38f,
        topBorderDp = 32f,
        bottomBorderDp = 22f,
        cornerRadiusDp = 20f,
        innerCornerRadiusDp = 12f,
        shadowElevationDp = 3f,
        menuAutoHideMillis = 3_000L,
        referenceHeightRatio = 946.0 / 1080.0,
        fallbackSquareRatio = 0.75,
    )
}

/**
 * 比亚迪 DiLink 3/4/5 方向盘私有键码（归一化成标准安卓键码这个中性值）：
 * - 294 = 全景 360 键（不是模式键），不映射播放 / 暂停、不消费，直接放行给原车全景；
 * - 289 = 模式键，默认不拦截，只在预设或车主自定义学习绑定后按需接管（所以不在归一化表里，只留日志键名）；
 * - 一次按键可能先后下发配对语音键码（327+304 / 328+312），1.5 秒内去重避免双击；
 * - 「语音键仅长按」时 304 / 327 短按放行原车「你好小迪」。
 */
internal object BydWheelKeys {
    const val BYD_VOICE = 304
    const val BYD_MULTIPLEXING = 309
    const val BYD_VOICE_LONG = 312
    const val BYD_DIAL_ANSWER = 313
    const val BYD_HANG_UP = 314
    const val BYD_CARPLAY_VOICE = 327
    const val BYD_CARPLAY_VOICE_LONG = 328
    const val BYD_PLAY_PAUSE_DILINK3 = 331
    const val BYD_PLAY_PAUSE = 353
    const val KEYCODE_AUTO_MODE = 289
    const val KEYCODE_AUTO_VIDEO = 294

    /** 契约里的键码表（纯数据），底座照表把私有键码翻译成中性键。 */
    val table: VendorWheelKeys = VendorWheelKeys(
        normalized = mapOf(
            BYD_VOICE to NeutralKey.VOICE_ASSISTANT,
            BYD_VOICE_LONG to NeutralKey.VOICE_ASSISTANT,
            BYD_CARPLAY_VOICE to NeutralKey.VOICE_ASSISTANT,
            BYD_CARPLAY_VOICE_LONG to NeutralKey.VOICE_ASSISTANT,
            BYD_DIAL_ANSWER to NeutralKey.ANSWER_CALL,
            BYD_HANG_UP to NeutralKey.END_CALL,
            BYD_MULTIPLEXING to NeutralKey.END_CALL,
            BYD_PLAY_PAUSE to NeutralKey.PLAY_PAUSE,
            BYD_PLAY_PAUSE_DILINK3 to NeutralKey.PLAY_PAUSE,
        ),
        pairedVoiceKeys = setOf(BYD_VOICE, BYD_VOICE_LONG, BYD_CARPLAY_VOICE, BYD_CARPLAY_VOICE_LONG),
        pairedVoiceDedupeMillis = 1_500L,
        shortPressVoiceKeys = setOf(BYD_VOICE, BYD_CARPLAY_VOICE),
        passThroughKeys = setOf(KEYCODE_AUTO_VIDEO),
        labels = mapOf(
            BYD_VOICE to "比亚迪语音键",
            BYD_VOICE_LONG to "比亚迪语音键",
            BYD_CARPLAY_VOICE to "比亚迪语音键",
            BYD_CARPLAY_VOICE_LONG to "比亚迪语音键",
            BYD_DIAL_ANSWER to "比亚迪接听键",
            BYD_HANG_UP to "比亚迪挂断键",
            BYD_MULTIPLEXING to "比亚迪挂断键",
            BYD_PLAY_PAUSE to "比亚迪播放键",
            BYD_PLAY_PAUSE_DILINK3 to "比亚迪播放键",
            KEYCODE_AUTO_MODE to "模式键",
            KEYCODE_AUTO_VIDEO to "全景360键",
        ),
        pairedVoiceDedupeNote = "比亚迪配对语音键去重，不重复转发",
        passThroughNote = "判定=全景放行、未消费、未发媒体键",
    )
}

/** 第 3 组：方控。键码表见 [BydWheelKeys]；挂断 / 复用键被系统层吞掉，松手后以系统广播通知。 */
internal object BydVehicleWheelKeys : VehicleWheelKeys {
    /** 比亚迪 DiLink 方向盘挂断 / 复用键（314/309）在系统层吞掉 KeyEvent，松手后通过本系统广播通知。 */
    const val ACTION_HANGUP_BROADCAST = "com.byd.btcall.action.CLOSE_BLUETOOTHSETTING"

    override val keys: VendorWheelKeys = BydWheelKeys.table

    override val broadcasts: List<VendorKeyBroadcast> = listOf(
        VendorKeyBroadcast(
            action = ACTION_HANGUP_BROADCAST,
            allowedRawKeys = setOf(BydWheelKeys.BYD_HANG_UP, BydWheelKeys.BYD_MULTIPLEXING),
            label = "BYD 挂断广播",
        ),
    )

    override fun onRawBroadcast(rawIntent: Any) {
        (rawIntent as? android.content.Intent)?.let { BydBroadcastProbe.trace(it) }
    }
}

/** 比亚迪自带的系统设置与无障碍开关页入口数据（从通用服务常量搬进车型适配）。 */
internal object BydAccessibilitySettings {
    const val ACTION = "android.intent.action.BYD_ACCESSIBILITY"
    const val SETTINGS_PACKAGE = "com.byd.systemsettings"
    const val ACCESSIBILITY_ACTIVITY = "com.byd.systemsettings.accessibility.AccessibilityMainActivity"
}

/** 第 4 组：无障碍保活转发到 [AccessibilitySelfHeal] 与 [CaroWheelKeyService]。 */
private class BydAccessibilityKeepAlive(private val context: Context) : AccessibilityKeepAlive {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val listeners = CopyOnWriteArraySet<(AccessibilityReport) -> Unit>()
    private var bridge: Job? = null

    override val settingsEntries: List<SystemEntry> = listOf(
        SystemEntry(action = BydAccessibilitySettings.ACTION),
        SystemEntry(
            componentPackage = BydAccessibilitySettings.SETTINGS_PACKAGE,
            componentClass = BydAccessibilitySettings.ACCESSIBILITY_ACTIVITY,
        ),
    )

    override fun bindState(): AccessibilityBindState = when (CaroWheelKeyService.queryBindState(context)) {
        CaroWheelKeyService.BindState.BOUND -> AccessibilityBindState.BOUND
        CaroWheelKeyService.BindState.ENABLED_NOT_BOUND -> AccessibilityBindState.ENABLED_NOT_BOUND
        CaroWheelKeyService.BindState.DISABLED -> AccessibilityBindState.DISABLED
    }

    override fun writePermissionGranted(): Boolean = AccessibilitySelfHeal.writePermissionGranted(context)

    override fun lastReport(): AccessibilityReport? = AccessibilitySelfHeal.lastReport.value?.let { it.toContract() }

    override fun reconcile(source: String, manual: Boolean) {
        if (manual) AccessibilitySelfHeal.reconcileManually(context) else AccessibilitySelfHeal.reconcile(context, source)
    }

    @Synchronized
    override fun addReportListener(listener: (AccessibilityReport) -> Unit): () -> Unit {
        listeners += listener
        if (bridge == null) {
            bridge = scope.launch {
                AccessibilitySelfHeal.lastReport.collect { report ->
                    val value = report?.toContract() ?: return@collect
                    for (target in listeners) target(value)
                }
            }
        }
        return { removeReportListener(listener) }
    }

    @Synchronized
    override fun removeReportListener(listener: (AccessibilityReport) -> Unit) {
        listeners -= listener
        if (listeners.isEmpty()) {
            bridge?.cancel()
            bridge = null
        }
    }

    private fun AccessibilitySelfHeal.Report.toContract() =
        AccessibilityReport(atMillis, source, manual, healed, message)
}

private const val CALL_POPUP_UNSUPPORTED_REASON = "车机没有原车电话应用，或系统低于 Android 10"

/**
 * 第 6 组：车辆输出。三个控制器由车型适配自己持有（底座不再直接持有比亚迪实例），
 * 仍是第一次用到才创建，不为一次收尾凭空建出后台线程。
 */
class BydVehicleOutputs(private val context: Context, host: VehicleHost) : VehicleOutputs {
    private val adb = host.adb

    /** 底座登记的「虚拟调制解调器通道通不通」查询；控制器建出来时交给它，没登记一律当不通。 */
    @Volatile
    private var callLinkModeQuery: () -> Boolean = { false }

    private val callPopupLazy = lazy { BydCallPopupController(context, adb).also { it.setCallLinkModeQuery { callLinkModeQuery() } } }
    private val clusterSongLazy = lazy { BydClusterSongController(context, adb, host) }
    private val appYieldLazy = lazy { BydAppYieldController(context, adb) }

    val callPopup: BydCallPopupController by callPopupLazy
    val clusterSongController: BydClusterSongController by clusterSongLazy
    val appYieldController: BydAppYieldController by appYieldLazy

    fun callPopupIfCreated(): BydCallPopupController? = callPopupLazy.takeIf { it.isInitialized() }?.value
    fun clusterSongIfCreated(): BydClusterSongController? = clusterSongLazy.takeIf { it.isInitialized() }?.value
    fun appYieldIfCreated(): BydAppYieldController? = appYieldLazy.takeIf { it.isInitialized() }?.value

    fun teardown() {
        runCatching { callPopupIfCreated()?.teardown() }
        runCatching { clusterSongIfCreated()?.teardown() }
        runCatching { appYieldIfCreated()?.teardown() }
    }

    /** 控制器已经建了、或磁盘上留着待恢复记号时才需要碰应用让位，避免无谓创建 ADB 后台线程。 */
    private fun appYieldCreatedOrPending(): Boolean =
        appYieldIfCreated() != null || BydAppYieldController.hasPendingRestore(context)

    override val clusterSong: ClusterSongOutput = object : ClusterSongOutput {
        override fun show(card: MediaCard): OutputResult {
            clusterSongController.onMetadata(card.title, card.artist, card.playing, card.positionSec, card.durationSec)
            return OutputResult.Accepted
        }

        override fun clear(): OutputResult {
            clusterSongIfCreated()?.clear()
            return OutputResult.Accepted
        }
    }

    override val callPopupShield: CallPopupShield = object : CallPopupShield {
        override val available: Boolean get() = BydCallPopupController.isDeviceCandidate(context)

        override fun setCallLinkModeQuery(query: () -> Boolean) {
            callLinkModeQuery = query
            callPopupIfCreated()?.setCallLinkModeQuery { callLinkModeQuery() }
        }

        override fun acquire(owner: Any, stillProjecting: () -> Boolean): OutputResult {
            // 车机没有原车电话应用或系统太低时如实报不支持（控制器在这种车机上本来也不动作）。
            if (!available) return OutputResult.Unsupported(CALL_POPUP_UNSUPPORTED_REASON)
            // 开关关着时不为一次前台投屏凭空创建控制器；若之前建过，按脱离前台释放（与原调用方口径一致）。
            if (!BydSettings(context).hideCallPopup) {
                callPopupIfCreated()?.update(owner, foregroundProjecting = false, stillProjecting = { false })
                return OutputResult.Accepted
            }
            callPopup.update(owner, foregroundProjecting = true, stillProjecting = stillProjecting)
            return OutputResult.Accepted
        }

        override fun release(owner: Any) {
            callPopupIfCreated()?.update(owner, foregroundProjecting = false, stillProjecting = { false })
        }

        override val leased: Boolean
            get() = callPopupIfCreated()?.status?.value?.phase == BydCallPopupController.Phase.HIDDEN

        override fun onCallLinkChanged(sessionOwner: Any, active: Boolean, phoneAddress: String?) {
            // 与原行为一致：开始通话要建控制器，收尾时只在控制器已建过才碰它，不为一次收尾凭空建后台线程。
            if (active) {
                callPopup.onCallLinkChanged(sessionOwner, active, phoneAddress)
            } else {
                callPopupIfCreated()?.onCallLinkChanged(sessionOwner, active, phoneAddress)
            }
        }

        override fun onCallLinkModeChanged(virtualModem: Boolean) {
            // 控制器还没建时不为一次规范页的插拔把它建出来。
            callPopupIfCreated()?.onCallLinkModeChanged(virtualModem)
        }

        override fun onCallStateChanged(active: Boolean, reason: String, urgent: Boolean) {
            if (active) {
                callPopup.onCallStateChanged(true, reason, urgent)
            } else {
                callPopupIfCreated()?.onCallStateChanged(false, reason, urgent)
            }
        }
    }

    override val appYield: AppYieldOutput = object : AppYieldOutput {
        override val hasPendingRestore: Boolean
            get() = BydAppYieldController.hasPendingRestore(context)

        override val isAnyTargetInstalled: Boolean
            get() = BydAppYieldController.isAnyTargetInstalled(context)

        override fun onProjectionAuthenticated(source: String, manual: Boolean) {
            appYieldController.onProjectionAuthenticated(source, manual)
        }

        override fun onProjectionEnded(source: String, anyProjectionActive: () -> Boolean) {
            if (!appYieldCreatedOrPending()) return
            appYieldController.onProjectionEnded(source, anyProjectionActive)
        }

        override fun onAppOrServiceExit(reason: String, anyProjectionActive: () -> Boolean) {
            if (!appYieldCreatedOrPending()) return
            appYieldController.onAppOrServiceExit(reason, anyProjectionActive)
        }

        override fun restoreNow(onComplete: (OutputResult) -> Unit) {
            appYieldController.restoreNow { access, detail -> onComplete(access.toOutputResult(detail)) }
        }

        override fun recoverOnStartup(reason: String) {
            if (!appYieldCreatedOrPending()) return
            appYieldController.recoverOnStartup(reason)
        }
    }
}

/** 本机 ADB 的结果翻译成车辆输出结果：车机没有这个接口报不支持，其余没做成的报失败，不伪造成功。 */
internal fun AdbSwitchResult.toOutputResult(detail: String): OutputResult = when (this) {
    AdbSwitchResult.DONE, AdbSwitchResult.READY, AdbSwitchResult.ALREADY_ON -> OutputResult.Accepted
    AdbSwitchResult.UNSUPPORTED, AdbSwitchResult.DENIED -> OutputResult.Unsupported(name)
    else -> OutputResult.Failed(if (detail.isBlank()) name else "$name：$detail")
}

/** 比亚迪「选择禁止后台启动项」入口探测（结果进程内缓存；从通用 BootStart 搬进车型适配）。 */
internal object BydAutostartGuide {
    @Volatile
    private var supported: Boolean? = null

    fun isSupported(context: Context): Boolean {
        supported?.let { return it }
        val intent = android.content.Intent(BydVehicleProvider.ACTION_BYD_APP_START_MANAGEMENT)
        val found = try {
            val pm = context.packageManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(intent, android.content.pm.PackageManager.ResolveInfoFlags.of(0)) != null
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(intent, 0) != null
            }
        } catch (_: RuntimeException) {
            false
        }
        supported = found
        return found
    }
}

/** 第 7 组：生命周期。比亚迪没有私有的开机广播动作，只有自启引导深链和开机后的无障碍对账。 */
private class BydVehicleLifecycle(private val context: Context) : VehicleLifecycle {
    override val autostartGuide: SystemEntry?
        get() = if (BydAutostartGuide.isSupported(context)) {
            SystemEntry(action = BydVehicleProvider.ACTION_BYD_APP_START_MANAGEMENT)
        } else {
            null
        }

    override fun onBootBroadcast(action: String) {
        AccessibilitySelfHeal.reconcile(context, "开机")
    }
}

/** 第 8 组：网络。热点复用与扫描暂停在比亚迪车机上没有专属规则，全部走底座的通用状态机。 */
private object BydVehicleNetwork : VehicleNetwork
