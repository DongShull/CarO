package io.github.dongshull.caro.startup

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.adb.AdbAuthState
import io.github.dongshull.caro.device.DeviceCapabilities
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.update.AppUpdater
import io.github.dongshull.caro.wireless.WirelessPermissions

internal enum class AuthItemId {
    WIRELESS,
    MICROPHONE,
    LOCATION,
    NOTIFICATION,
    OVERLAY,
    UNKNOWN_APPS,
    ACCESSIBILITY,
    ADB_PAIRING,
    WRITE_SECURE_SETTINGS,
    PRIVATE_SPACE,
}

internal enum class AuthItemState {
    GRANTED,
    MISSING,
    NEEDS_REBIND,
    /** 0.3.52 改进 3：本设备固件不支持该通道（与「未授权」清晰区分，避免误导车主）。 */
    UNSUPPORTED,
}

internal data class HeadUnitAuthItem(
    val id: AuthItemId,
    val title: String,
    val summary: String,
    val state: AuthItemState,
    val runtimePermissions: List<String> = emptyList(),
    val optional: Boolean = false,
    val copyCommand: String? = null,
    /** 为 true 时表示需先跳系统定位总开关页（Android 8～12 两步引导第 1 步）。 */
    val needsLocationSwitch: Boolean = false,
    /** Android 13+ 侧载受限设置提示：无障碍被拦截时提供「应用详情→允许受限设置」快捷跳转。 */
    val needsRestrictedSettingsHint: Boolean = false,
) {
    val isGranted: Boolean get() = state == AuthItemState.GRANTED
    val isUnsupported: Boolean get() = state == AuthItemState.UNSUPPORTED
    val isResolved: Boolean get() = state == AuthItemState.GRANTED || state == AuthItemState.UNSUPPORTED
}

internal data class HeadUnitAuthReport(
    val items: List<HeadUnitAuthItem>,
) {
    val totalCount: Int get() = items.size
    val grantedCount: Int get() = items.count { it.isGranted }
    val unsupportedCount: Int get() = items.count { it.isUnsupported }
    val missingCount: Int get() = items.count { !it.isResolved }
    val allGranted: Boolean get() = missingCount == 0

    val requiredCount: Int get() = items.count { !it.optional && !it.isUnsupported }
    val requiredGrantedCount: Int get() = items.count { !it.optional && it.isGranted }
    val requiredMissingCount: Int get() = items.count { !it.optional && !it.isResolved }
    val allRequiredGranted: Boolean get() = requiredMissingCount == 0

    /** 所有未授权的常规运行时权限合集（去重，用于弹窗底部「一键授权全部常规权限」）。 */
    val allMissingRuntimePermissions: List<String>
        get() = items.filter { !it.isResolved }.flatMap { it.runtimePermissions }.distinct()
}

/**
 * 车机完整体验功能授权检测器（0.3.52 改进 2 & 3 升级）：
 * - 按 Android 8～16 权限矩阵分支检查：Android 8～12 强制「系统定位总开关 + 精确定位权限」双条件，
 *   Android 13+ 由 `NEARBY_WIFI_DEVICES (neverForLocation)` 接管热点/直连并附侧载「受限设置」两步引导，
 *   Android 15+ 检测私人空间隐藏风险；
 * - 接入 [DeviceCapabilities] 设备能力探测，对无障碍页不可解析、无本机 ADB 端口的精简固件标注 [AuthItemState.UNSUPPORTED]。
 */
internal object HeadUnitAuthChecker {

    /**
     * 判断启动时是否应自动弹出「车机功能授权向导」：
     * - 首次安装（[completedVersion] == 0）：始终展示一次；
     * - 已完成当前或更新版本（[completedVersion] >= [currentVersion]）：不再打扰；
     * - 从旧版升级（1 <= [completedVersion] < [currentVersion]）：仅当新增人工通道尚未授权且非已知关闭时引导一次。
     */
    fun shouldShowWizardOnLaunch(
        completedVersion: Int,
        currentVersion: Int,
        adbState: AdbAuthState,
    ): Boolean {
        if (completedVersion <= 0) return true
        if (completedVersion >= currentVersion) return false
        return adbState != AdbAuthState.APPROVED && adbState != AdbAuthState.ADB_OFF
    }

    /** 非 Composable 入口：评估启动时是否弹窗；若老用户已满足新版要求则顺手静默升级已读版本号。 */
    fun shouldShowOnLaunch(
        context: Context,
        settings: io.github.dongshull.caro.settings.AppSettings,
    ): Boolean {
        val adbState = (context.applicationContext as? CaroApp)
            ?.localAdbManagerIfCreated
            ?.authSnapshot
            ?.value
            ?.state
            ?: AdbAuthState.UNKNOWN
        val completed = settings.authGuideCompletedVersion
        val shouldShow = shouldShowWizardOnLaunch(
            completedVersion = completed,
            currentVersion = io.github.dongshull.caro.settings.AppSettings.AUTH_GUIDE_CURRENT_VERSION,
            adbState = adbState,
        )
        if (!shouldShow && completed < io.github.dongshull.caro.settings.AppSettings.AUTH_GUIDE_CURRENT_VERSION) {
            settings.authGuideCompletedVersion = io.github.dongshull.caro.settings.AppSettings.AUTH_GUIDE_CURRENT_VERSION
        }
        return shouldShow
    }

    @SuppressLint("InlinedApi")
    fun inspect(
        context: Context,
        adbStateOverride: AdbAuthState? = null,
    ): HeadUnitAuthReport {
        val app = context.applicationContext
        val sdkInt = Build.VERSION.SDK_INT
        val hasPerm: (String) -> Boolean = { perm ->
            ContextCompat.checkSelfPermission(app, perm) == PackageManager.PERMISSION_GRANTED
        }
        val adbState = adbStateOverride
            ?: (app as? CaroApp)?.localAdbManager?.authSnapshot?.value?.state
            ?: AdbAuthState.UNKNOWN
        val caps = DeviceCapabilities.probe(app)
        val isByd = AppUpdater.isBydHeadUnit(app) ||
            io.github.dongshull.caro.byd.BydCallPopupController.isDeviceCandidate(app)
        val wireless = io.github.dongshull.caro.settings.WirelessPreferences(app)
        val keys = io.github.dongshull.caro.settings.MediaKeyPreferences(app)
        val audio = io.github.dongshull.caro.settings.AudioPreferences(app)
        return evaluate(
            sdkInt = sdkInt,
            hasPermission = hasPerm,
            canDrawOverlays = BootStart.canDrawOverlays(app),
            accessibilityState = CaroWheelKeyService.queryBindState(app),
            adbState = adbState,
            writeSecureSettingsGranted = hasPerm(Manifest.permission.WRITE_SECURE_SETTINGS),
            packageName = app.packageName,
            unknownInstallStatus = AppUpdater.unknownInstallStatus(app),
            locationServiceEnabled = caps.locationServiceEnabled,
            accessibilitySettingsAvailable = caps.hasAccessibilitySettingsPage || isByd,
            retryableAdbOff = isByd,
            wirelessRequired = !wireless.wiredOnly,
            microphoneRequired = audio.micEnabled,
            accessibilityRequired = keys.voiceKeysEnabled || keys.callKeysEnabled ||
                keys.blockCarVoiceDuringProjection || (wireless.bluetoothSilentMode && !wireless.wiredOnly),
            overlayNeeded = BootStart.isEnabled(app) ||
                (!wireless.wiredOnly && (wireless.connectOnBluetooth || wireless.bluetoothSilentMode)),
            inPrivateSpace = caps.inPrivateSpace,
            includeOptionalOverlayOnPreQ = caps.hasOverlaySettingsPage,
        )
    }

    /** 纯 JVM 可测评估逻辑，覆盖 Android 8～16 权限矩阵、定位总开关、受限设置、私人空间与非 BYD 降级。 */
    @SuppressLint("InlinedApi")
    fun evaluate(
        sdkInt: Int,
        hasPermission: (String) -> Boolean,
        canDrawOverlays: Boolean,
        accessibilityState: CaroWheelKeyService.BindState,
        adbState: AdbAuthState? = null,
        writeSecureSettingsGranted: Boolean? = null,
        packageName: String = "io.github.dongshull.caro",
        unknownInstallStatus: AppUpdater.UnknownInstallStatus? = null,
        locationServiceEnabled: Boolean = true,
        accessibilitySettingsAvailable: Boolean = true,
        inPrivateSpace: Boolean = false,
        includeOptionalOverlayOnPreQ: Boolean = false,
        retryableAdbOff: Boolean = false,
        wirelessRequired: Boolean = true,
        microphoneRequired: Boolean = true,
        accessibilityRequired: Boolean = true,
        overlayNeeded: Boolean = true,
    ): HeadUnitAuthReport {
        val items = mutableListOf<HeadUnitAuthItem>()

        // 1. 无线连接（Android 13+ 为蓝牙 + 附近的 Wi-Fi 设备；Android 8～12 为蓝牙/热点基础权限）
        val missingWireless = WirelessPermissions.missing(sdkInt, hasPermission)
        val wirelessTitle = if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            "蓝牙与附近 Wi-Fi 设备"
        } else {
            "蓝牙与附近无线设备"
        }
        val wirelessSummary = when {
            sdkInt >= Build.VERSION_CODES.TIRAMISU ->
                "已声明「附近的 Wi-Fi 设备（不用于定位）」，无线建热点/直连不再强制依赖定位开关；支持 5 GHz/6 GHz 频段协商"
            sdkInt >= Build.VERSION_CODES.R ->
                "无线 HiCar / CarPlay 自动握手、多手机蓝牙识别与 5 GHz 热点建链必需"
            else ->
                "无线 HiCar / CarPlay 自动握手与建热点必需（Android 8～10 需配合下方定位权限与定位总开关）"
        }
        items += HeadUnitAuthItem(
            id = AuthItemId.WIRELESS,
            title = wirelessTitle,
            summary = wirelessSummary,
            state = if (missingWireless.isEmpty()) AuthItemState.GRANTED else AuthItemState.MISSING,
            runtimePermissions = missingWireless,
            optional = !wirelessRequired,
        )

        // 2. 车机麦克风录音
        val micGranted = hasPermission(Manifest.permission.RECORD_AUDIO)
        items += HeadUnitAuthItem(
            id = AuthItemId.MICROPHONE,
            title = "车机麦克风录音",
            summary = "投屏期间使用车机麦克风接打电话、唤醒小艺或 Siri 语音助手",
            state = if (micGranted) AuthItemState.GRANTED else AuthItemState.MISSING,
            optional = !microphoneRequired,
            runtimePermissions = if (micGranted) emptyList() else listOf(Manifest.permission.RECORD_AUDIO),
        )

        // 3. 精确定位权限 + 系统定位总开关（0.3.52 改进 2：Android 8～12 双条件强校验，Android 13+ 仅用于 GPS 转发/自动昼夜）
        val fineGranted = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        val locationPerms = if (fineGranted) {
            emptyList()
        } else if (sdkInt >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val locationRequiredForHotspot = sdkInt in Build.VERSION_CODES.O until Build.VERSION_CODES.TIRAMISU
        val locationReady = fineGranted && (!locationRequiredForHotspot || locationServiceEnabled)
        val needsLocSwitch = locationRequiredForHotspot && !locationServiceEnabled
        val locationTitle = if (locationRequiredForHotspot) "精确定位与系统定位开关" else "精确定位权限"
        val locationSummary = when {
            needsLocSwitch && !fineGranted ->
                "系统定位总开关未打开！Android 8～12 建热点/直连必须先开定位开关（第 1 步），再授精确定位权限（第 2 步）"
            needsLocSwitch ->
                "精确定位已授予，但系统定位总开关关闭——Android 8～12 建热点会被系统直接拒绝，请点右侧开启定位开关"
            !fineGranted && locationRequiredForHotspot ->
                "系统定位开关已开；还需授予精确定位权限，用于 Android 8～12 开本地热点/P2P 与车机 GPS 转发"
            sdkInt >= Build.VERSION_CODES.TIRAMISU ->
                "Android 13+ 无线建热点不再需要定位；此处仅用于 CarPlay 车机高精度 GPS 转发与本地日出日落自动主题"
            else ->
                "系统定位开关与精确定位均已就绪（支持开本地热点、GPS 转发与日出日落自动主题）"
        }
        items += HeadUnitAuthItem(
            id = AuthItemId.LOCATION,
            title = locationTitle,
            summary = locationSummary,
            state = if (locationReady) AuthItemState.GRANTED else AuthItemState.MISSING,
            runtimePermissions = locationPerms,
            needsLocationSwitch = needsLocSwitch,
            optional = !locationRequiredForHotspot || !wirelessRequired,
        )

        // 4. 通知权限（仅 Android 13+ 需要）
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            val notifGranted = hasPermission(Manifest.permission.POST_NOTIFICATIONS)
            items += HeadUnitAuthItem(
                id = AuthItemId.NOTIFICATION,
                title = "系统通知权限",
                summary = "展示投屏前台保活通知栏，便于后台一键返回或断开连接",
                state = if (notifGranted) AuthItemState.GRANTED else AuthItemState.MISSING,
                runtimePermissions = if (notifGranted) emptyList() else listOf(Manifest.permission.POST_NOTIFICATIONS),
            )
        }

        // 5. 悬浮窗权限（Android 10+ 必需；Android 8～9 若未授予且设备支持设置页，则作为可选建议项展示，覆盖 XGIMI 等固件）
        val overlayRequired = BootStartPolicy.overlayRequired(sdkInt)
        if (overlayRequired || (includeOptionalOverlayOnPreQ && !canDrawOverlays)) {
            items += HeadUnitAuthItem(
                id = AuthItemId.OVERLAY,
                title = "悬浮窗（后台弹出界面）",
                summary = if (overlayRequired) {
                    "手机蓝牙连上车机时从后台自动弹出投屏画面，及开机自动启动 CarO 必需"
                } else {
                    "部分安卓 8～9 车机/投影仪固件后台弹起画面需此权限（可选建议开启）"
                },
                state = if (canDrawOverlays) AuthItemState.GRANTED else AuthItemState.MISSING,
                optional = !overlayRequired || !overlayNeeded,
            )
        }

        // 5.5 安装未知应用权限
        if (unknownInstallStatus != null && unknownInstallStatus != AppUpdater.UnknownInstallStatus.NOT_REQUIRED_OS) {
            val (itemState, itemSummary) = when (unknownInstallStatus) {
                AppUpdater.UnknownInstallStatus.HANDLED_BY_BYD_SYSTEM ->
                    AuthItemState.GRANTED to "由车机系统安装器处理，无需授权"
                AppUpdater.UnknownInstallStatus.GRANTED ->
                    AuthItemState.GRANTED to "已允许应用内一键下载并覆盖安装 CarO 新版本"
                AppUpdater.UnknownInstallStatus.MISSING ->
                    AuthItemState.MISSING to "用于设置页应用内检查更新后一键覆盖安装新版本"
                AppUpdater.UnknownInstallStatus.NOT_REQUIRED_OS ->
                    AuthItemState.GRANTED to ""
            }
            items += HeadUnitAuthItem(
                id = AuthItemId.UNKNOWN_APPS,
                title = "安装未知应用权限",
                summary = itemSummary,
                state = itemState,
            )
        }

        // 6. 方向盘物理按键无障碍服务（含精简固件不可解析降级 + Android 13+ 侧载受限设置引导）
        val a11yUnsupported = accessibilityState == CaroWheelKeyService.BindState.DISABLED && !accessibilitySettingsAvailable
        val a11yState = when {
            accessibilityState == CaroWheelKeyService.BindState.BOUND -> AuthItemState.GRANTED
            accessibilityState == CaroWheelKeyService.BindState.ENABLED_NOT_BOUND -> AuthItemState.NEEDS_REBIND
            a11yUnsupported -> AuthItemState.UNSUPPORTED
            else -> AuthItemState.MISSING
        }
        val restrictedHint = sdkInt >= Build.VERSION_CODES.TIRAMISU &&
            (a11yState == AuthItemState.MISSING || a11yState == AuthItemState.NEEDS_REBIND)
        val a11ySummary = when {
            a11yUnsupported ->
                "本设备固件未开放无障碍设置入口（不支持方向盘无障碍捕获），不影响正常无线/有线投屏"
            a11yState == AuthItemState.NEEDS_REBIND ->
                "系统开关虽显示开启但未真正绑定，请在无障碍设置中关闭「CarO 方向盘按键」后重新开启" +
                    if (restrictedHint) "；若 Android 13+ 提示受限设置，请先点「应用详情→右上角→允许受限设置」" else ""
            restrictedHint ->
                "支持方向盘切歌、语音、挂断与蓝牙静默；Android 13+ 侧载安装若开关灰显被拦，请先点「应用详情」→ 右上角菜单 →「允许受限设置」放行一次"
            else ->
                "支持方向盘切歌、唤起语音、接挂电话、屏蔽原车语音及蓝牙静默运行"
        }
        items += HeadUnitAuthItem(
            id = AuthItemId.ACCESSIBILITY,
            title = "方向盘按键无障碍服务",
            summary = a11ySummary,
            state = a11yState,
            optional = a11yUnsupported || !accessibilityRequired,
            needsRestrictedSettingsHint = restrictedHint,
        )

        // 7. 本机无线 ADB 一次配对（未开放 5555 端口时清晰标为「本设备不支持」，与「未授权」区分）
        if (adbState != null) {
            val itemState = when (adbState) {
                AdbAuthState.APPROVED -> AuthItemState.GRANTED
                AdbAuthState.KEY_STALE -> AuthItemState.NEEDS_REBIND
                AdbAuthState.ADB_OFF -> if (retryableAdbOff) AuthItemState.MISSING else AuthItemState.UNSUPPORTED
                AdbAuthState.WAITING_APPROVAL,
                AdbAuthState.NOT_APPROVED,
                AdbAuthState.UNKNOWN,
                -> AuthItemState.MISSING
            }
            val adbSummary = when (adbState) {
                AdbAuthState.APPROVED ->
                    "本机 ADB 已授权。各项比亚迪功能会单独检测车机接口与执行结果"
                AdbAuthState.WAITING_APPROVAL ->
                    "正在等待车机系统确认：请在弹出的调试授权框中勾选「一律允许」并点确定"
                AdbAuthState.KEY_STALE ->
                    "应用重装或更新后旧 ADB 钥匙已失效，点右侧重新配对并在车机框勾选「一律允许」"
                AdbAuthState.ADB_OFF ->
                    "本设备未开放 127.0.0.1:5555 网络 ADB 端口（不影响核心投屏；支持网络调试的车机开启后可用）"
                AdbAuthState.NOT_APPROVED, AdbAuthState.UNKNOWN ->
                    "在车机调试授权框勾选「一律允许」。配对后可逐项检查比亚迪功能"
            }
            items += HeadUnitAuthItem(
                id = AuthItemId.ADB_PAIRING,
                title = "本机网络 ADB 一次配对（可选增强）",
                summary = adbSummary,
                state = itemState,
                optional = true,
            )
        }

        // 8. WRITE_SECURE_SETTINGS 一次性命令行授权（若无障碍本身本设备不支持则同步标注不支持）
        if (writeSecureSettingsGranted != null) {
            val cmd = "pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"
            val secureState = when {
                writeSecureSettingsGranted -> AuthItemState.GRANTED
                a11yUnsupported -> AuthItemState.UNSUPPORTED
                else -> AuthItemState.MISSING
            }
            items += HeadUnitAuthItem(
                id = AuthItemId.WRITE_SECURE_SETTINGS,
                title = "系统安全设置写入（看门狗自愈）",
                summary = when (secureState) {
                    AuthItemState.GRANTED ->
                        "已授予 WRITE_SECURE_SETTINGS：看门狗可静默写回无障碍列表，车机复核清理后自动恢复"
                    AuthItemState.UNSUPPORTED ->
                        "本设备未开放无障碍入口，无需配置无障碍自愈写入权限"
                    else ->
                        "一次性经 ADB 执行下方 pm grant 命令授予后，看门狗可自动恢复被系统清理的无障碍权限"
                },
                state = secureState,
                optional = true,
                copyCommand = if (secureState == AuthItemState.MISSING) cmd else null,
            )
        }

        // 9. Android 15+ 私人空间风险提示
        if (sdkInt >= 35 && inPrivateSpace) {
            items += HeadUnitAuthItem(
                id = AuthItemId.PRIVATE_SPACE,
                title = "检测到运行在 Android 15 私人空间",
                summary = "私人空间会隔离并暂停开机广播与后台蓝牙自动连接，建议将 CarO 安装在主空间以获得完整自动连接体验",
                state = AuthItemState.MISSING,
                optional = true,
            )
        }

        return HeadUnitAuthReport(items)
    }
}
