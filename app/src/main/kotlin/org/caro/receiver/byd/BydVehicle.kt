package org.caro.receiver.byd

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.caro.receiver.CaroApp
import org.caro.receiver.input.CaroWheelKeyService
import org.caro.receiver.startup.BootStart
import org.caro.receiver.vehicle.api.AccessibilityBindState
import org.caro.receiver.vehicle.api.AccessibilityKeepAlive
import org.caro.receiver.vehicle.api.AccessibilityReport
import org.caro.receiver.vehicle.api.AppYieldOutput
import org.caro.receiver.wifi.AdbSwitchResult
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
import org.caro.receiver.vehicle.api.VehicleIdentity
import org.caro.receiver.vehicle.api.VehicleLifecycle
import org.caro.receiver.vehicle.api.VehicleNetwork
import org.caro.receiver.vehicle.api.VehicleOutputs
import org.caro.receiver.vehicle.api.VehicleProvider
import org.caro.receiver.vehicle.api.VehicleSetting
import org.caro.receiver.vehicle.api.VehicleSignals
import org.caro.receiver.vehicle.api.VehicleSignalsSnapshot
import org.caro.receiver.vehicle.api.VehicleWheelKeys
import org.caro.receiver.vehicle.api.VendorKeyBroadcast
import org.caro.receiver.vehicle.api.VendorWheelKeys
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 比亚迪 DiLink 车型适配入口。指纹判定与 [org.caro.receiver.update.AppUpdater.isBydHeadUnit] 同一套规则：
 * 厂商 / 品牌 / 型号 / 产品名里带 `byd` 或 `dilink`，或者本机能解析到比亚迪的「后台启动管理」入口。
 */
internal object BydVehicleProvider : VehicleProvider {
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

/** 比亚迪 DiLink 的车型适配实例：八组能力全部转发到既有的比亚迪实现，行为不变。 */
internal class BydVehicle(private val host: VehicleHost) : Vehicle {
    private val context: Context get() = host.applicationContext as Context
    private val app: CaroApp get() = context.applicationContext as CaroApp

    override val identity: VehicleIdentity = object : VehicleIdentity {
        override val id: String = BydVehicleProvider.id
        override val displayName: String = BydVehicleProvider.displayName

        /** 只有指纹命中或被设置手动选中才会创建本车型，所以恒为 true。 */
        override val detected: Boolean = true

        /** 来电浮窗屏蔽与仪表歌名在比亚迪车机上默认开（与既有默认值一致）；其余两项沿用偏好默认。 */
        override fun defaultOf(setting: VehicleSetting): Boolean? = when (setting) {
            VehicleSetting.HIDE_CALL_POPUP -> true
            VehicleSetting.CLUSTER_SONG -> true
            VehicleSetting.YIELD_NAV_APP_DURING_PROJECTION -> null
            VehicleSetting.RESTORE_NAV_APP_ON_PROJECTION_END -> null
        }
    }

    override val display: VehicleDisplay = BydVehicleDisplay

    override val wheelKeys: VehicleWheelKeys = BydVehicleWheelKeys

    override val accessibility: AccessibilityKeepAlive by lazy { BydAccessibilityKeepAlive(context) }

    override val signals: VehicleSignals = BydVehicleSignals

    override val outputs: VehicleOutputs by lazy { BydVehicleOutputs(context) }

    override val lifecycle: VehicleLifecycle by lazy { BydVehicleLifecycle(context) }

    override val network: VehicleNetwork = BydVehicleNetwork
}

/** 第 2 组：镜像小窗沿用原厂几何常量；安全区与 DPI 没有比亚迪专属规则，走通用算法。 */
private object BydVehicleDisplay : VehicleDisplay {
    override val mirrorFrame: MirrorFrameSpec = MirrorFrameSpec(
        horizontalBorderDp = MirrorOemFrame.HORIZONTAL_BORDER_DP,
        topBorderDp = MirrorOemFrame.TOP_BORDER_DP,
        bottomBorderDp = MirrorOemFrame.BOTTOM_BORDER_DP,
        cornerRadiusDp = MirrorOemFrame.CORNER_RADIUS_DP,
        innerCornerRadiusDp = MirrorOemFrame.INNER_CORNER_RADIUS_DP,
        shadowElevationDp = MirrorOemFrame.SHADOW_ELEVATION_DP,
        menuAutoHideMillis = MirrorOemFrame.MENU_AUTO_HIDE_MS,
        referenceHeightRatio = MirrorOemFrame.REF_HEIGHT_RATIO,
        fallbackSquareRatio = MirrorOemFrame.FALLBACK_SQUARE_RATIO,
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
        ),
    )
}

/** 第 4 组：无障碍保活转发到 [AccessibilitySelfHeal] 与 [CaroWheelKeyService]。 */
private class BydAccessibilityKeepAlive(private val context: Context) : AccessibilityKeepAlive {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val listeners = CopyOnWriteArraySet<(AccessibilityReport) -> Unit>()
    private var bridge: Job? = null

    override val settingsEntries: List<SystemEntry> = listOf(
        SystemEntry(action = CaroWheelKeyService.ACTION_BYD_ACCESSIBILITY),
        SystemEntry(
            componentPackage = "com.byd.systemsettings",
            componentClass = "com.byd.systemsettings.accessibility.AccessibilityMainActivity",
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

/**
 * 第 5 组：车辆信号。比亚迪的档位探针目前还和 HiCar 506 上报同在一个类里，
 * 抽出之前这里如实报「读不到」：档位未知、其余信号未知，不编造。
 */
private object BydVehicleSignals : VehicleSignals {
    override val available: Boolean = false

    override fun snapshot(): VehicleSignalsSnapshot = VehicleSignalsSnapshot()

    override fun subscribe(listener: (VehicleSignalsSnapshot) -> Unit): () -> Unit {
        listener(VehicleSignalsSnapshot())
        return {}
    }
}

private const val CALL_POPUP_UNSUPPORTED_REASON = "车机没有原车电话应用，或系统低于 Android 10"

/** 第 6 组：车辆输出，转发到既有的三个控制器。 */
private class BydVehicleOutputs(private val context: Context) : VehicleOutputs {
    private val app: CaroApp get() = context.applicationContext as CaroApp

    override val clusterSong: ClusterSongOutput = object : ClusterSongOutput {
        override fun show(card: MediaCard?): OutputResult {
            if (card == null) {
                // 清空只在控制器已经建了时才做，不为一次收尾凭空建出后台线程。
                app.bydClusterSongIfCreated?.clear()
            } else {
                app.bydClusterSong.onMetadata(card.title, card.artist, card.playing, card.positionSec, card.durationSec)
            }
            return OutputResult.Accepted
        }
    }

    override val callPopupShield: CallPopupShield = object : CallPopupShield {
        override fun acquire(owner: Any, stillProjecting: () -> Boolean): OutputResult {
            val controller = app.bydCallPopup
            // 车机没有原车电话应用或系统太低时如实报不支持（下面的 update 在这种车机上本来也不动作）。
            if (!controller.isDeviceCandidate()) return OutputResult.Unsupported(CALL_POPUP_UNSUPPORTED_REASON)
            controller.update(owner, foregroundProjecting = true, stillProjecting = stillProjecting)
            return OutputResult.Accepted
        }

        override fun release(owner: Any) {
            app.bydCallPopupIfCreated?.update(owner, foregroundProjecting = false, stillProjecting = { false })
        }

        override val leased: Boolean
            get() = app.bydCallPopupIfCreated?.status?.value?.phase == BydCallPopupController.Phase.HIDDEN
    }

    override val appYield: AppYieldOutput = object : AppYieldOutput {
        private val app: CaroApp get() = context.applicationContext as CaroApp

        override val hasPendingRestore: Boolean
            get() = BydAppYieldController.hasPendingRestore(context)

        /** 控制器已经建了、或磁盘上留着待恢复记号时才需要碰它，避免无谓创建 ADB 后台线程。 */
        private fun createdOrPending(): Boolean =
            app.bydAppYieldIfCreated != null || BydAppYieldController.hasPendingRestore(context)

        override fun onProjectionAuthenticated(source: String, manual: Boolean) {
            app.bydAppYield.onProjectionAuthenticated(source, manual)
        }

        override fun onProjectionEnded(source: String, anyProjectionActive: () -> Boolean) {
            if (!createdOrPending()) return
            app.bydAppYield.onProjectionEnded(source, anyProjectionActive)
        }

        override fun onAppOrServiceExit(reason: String, anyProjectionActive: () -> Boolean) {
            if (!createdOrPending()) return
            app.bydAppYield.onAppOrServiceExit(reason, anyProjectionActive)
        }

        override fun restoreNow(onComplete: (OutputResult) -> Unit) {
            app.bydAppYield.restoreNow { access, detail -> onComplete(access.toOutputResult(detail)) }
        }

        override fun recoverOnStartup(reason: String) {
            if (!createdOrPending()) return
            app.bydAppYield.recoverOnStartup(reason)
        }
    }
}

/** 本机 ADB 的结果翻译成车辆输出结果：车机没有这个接口报不支持，其余没做成的报失败，不伪造成功。 */
internal fun AdbSwitchResult.toOutputResult(detail: String): OutputResult = when (this) {
    AdbSwitchResult.DONE, AdbSwitchResult.READY, AdbSwitchResult.ALREADY_ON -> OutputResult.Accepted
    AdbSwitchResult.UNSUPPORTED, AdbSwitchResult.DENIED -> OutputResult.Unsupported(name)
    else -> OutputResult.Failed(if (detail.isBlank()) name else "$name：$detail")
}

/** 第 7 组：生命周期。比亚迪没有私有的开机广播动作，只有自启引导深链和开机后的无障碍对账。 */
private class BydVehicleLifecycle(private val context: Context) : VehicleLifecycle {
    override val autostartGuide: SystemEntry?
        get() = if (BootStart.bydAutostartIntent(context) != null) {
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
