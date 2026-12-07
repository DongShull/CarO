package io.github.dongshull.caro.startup

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.adb.AdbAuthState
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
}

internal enum class AuthItemState {
    GRANTED,
    MISSING,
    NEEDS_REBIND,
}

internal data class HeadUnitAuthItem(
    val id: AuthItemId,
    val title: String,
    val summary: String,
    val state: AuthItemState,
    val runtimePermissions: List<String> = emptyList(),
    val optional: Boolean = false,
    val copyCommand: String? = null,
) {
    val isGranted: Boolean get() = state == AuthItemState.GRANTED
}

internal data class HeadUnitAuthReport(
    val items: List<HeadUnitAuthItem>,
) {
    val totalCount: Int get() = items.size
    val grantedCount: Int get() = items.count { it.isGranted }
    val missingCount: Int get() = items.count { !it.isGranted }
    val allGranted: Boolean get() = missingCount == 0

    val requiredCount: Int get() = items.count { !it.optional }
    val requiredGrantedCount: Int get() = items.count { !it.optional && it.isGranted }
    val requiredMissingCount: Int get() = items.count { !it.optional && !it.isGranted }
    val allRequiredGranted: Boolean get() = requiredMissingCount == 0

    /** 所有未授权的常规运行时权限合集（去重，用于弹窗底部「一键授权全部常规权限」）。 */
    val allMissingRuntimePermissions: List<String>
        get() = items.filter { !it.isGranted }.flatMap { it.runtimePermissions }.distinct()
}

/**
 * 车机完整体验功能授权检测器（纯 JVM 评估逻辑 + Android 运行态采集）：
 * 检测无线蓝牙/Wi-Fi、麦克风录音、精确定位、通知（Android 13+）、悬浮窗（Android 10+）、
 * 方向盘无障碍服务（真实 Bound），以及 0.3.50 新增的本机无线 ADB 一次配对与可选 `WRITE_SECURE_SETTINGS`。
 */
internal object HeadUnitAuthChecker {

    /**
     * 判断启动时是否应自动弹出「车机功能授权向导」（0.3.50 第八章 8.2.2）：
     * - 首次安装（[completedVersion] == 0）：始终展示一次；
     * - 已完成当前或更新版本（[completedVersion] >= [currentVersion]）：不再打扰；
     * - 从旧版升级（1 <= [completedVersion] < [currentVersion]）：仅当新增的人工通道（本机 ADB）尚未授权且非已知关闭时引导一次，
     *   避免已配好 ADB 或纯无 ADB 车机的老用户每次升级被反复弹窗。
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
        return evaluate(
            sdkInt = sdkInt,
            hasPermission = hasPerm,
            canDrawOverlays = BootStart.canDrawOverlays(app),
            accessibilityState = CaroWheelKeyService.queryBindState(app),
            adbState = adbState,
            writeSecureSettingsGranted = hasPerm(Manifest.permission.WRITE_SECURE_SETTINGS),
            packageName = app.packageName,
            unknownInstallStatus = AppUpdater.unknownInstallStatus(app),
        )
    }

    /** 纯 JVM 可测评估逻辑，便于覆盖不同 Android 版本、无障碍异常绑定态、未知应用安装与 ADB/增强权限通道。 */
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
    ): HeadUnitAuthReport {
        val items = mutableListOf<HeadUnitAuthItem>()

        // 1. 无线连接（蓝牙 + 附近 Wi-Fi / 热点）
        val missingWireless = WirelessPermissions.missing(sdkInt, hasPermission)
        items += HeadUnitAuthItem(
            id = AuthItemId.WIRELESS,
            title = "蓝牙与附近无线设备",
            summary = "无线 HiCar / CarPlay 自动握手、多手机蓝牙优先级识别与自动降级必需",
            state = if (missingWireless.isEmpty()) AuthItemState.GRANTED else AuthItemState.MISSING,
            runtimePermissions = missingWireless,
        )

        // 2. 车机麦克风录音
        val micGranted = hasPermission(Manifest.permission.RECORD_AUDIO)
        items += HeadUnitAuthItem(
            id = AuthItemId.MICROPHONE,
            title = "车机麦克风录音",
            summary = "投屏期间使用车机麦克风接打电话、唤醒小艺或 Siri 语音助手",
            state = if (micGranted) AuthItemState.GRANTED else AuthItemState.MISSING,
            runtimePermissions = if (micGranted) emptyList() else listOf(Manifest.permission.RECORD_AUDIO),
        )

        // 3. 精确定位（车机 GPS 转发 + 日出日落自动深浅色）
        val fineGranted = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        val locationPerms = if (fineGranted) {
            emptyList()
        } else if (sdkInt >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        items += HeadUnitAuthItem(
            id = AuthItemId.LOCATION,
            title = "精确定位权限",
            summary = "CarPlay 车机高精度 GPS 转发、低版本车机建热点与本地日出日落自动主题",
            state = if (fineGranted) AuthItemState.GRANTED else AuthItemState.MISSING,
            runtimePermissions = locationPerms,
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

        // 5. 悬浮窗权限（Android 10+ 后台弹出投屏画面与开机自启必需）
        if (BootStartPolicy.overlayRequired(sdkInt)) {
            items += HeadUnitAuthItem(
                id = AuthItemId.OVERLAY,
                title = "悬浮窗（后台弹出界面）",
                summary = "手机蓝牙连上车机时从后台自动弹出投屏画面，及开机自动启动 CarO 必需",
                state = if (canDrawOverlays) AuthItemState.GRANTED else AuthItemState.MISSING,
            )
        }

        // 5.5 安装未知应用权限（0.3.51 改进 4：统一口径，比亚迪 DiLink 由系统安装器处理自动放行，标准 Android 8+ 检查开关）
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

        // 6. 方向盘物理按键无障碍服务
        val a11yState = when (accessibilityState) {
            CaroWheelKeyService.BindState.BOUND -> AuthItemState.GRANTED
            CaroWheelKeyService.BindState.ENABLED_NOT_BOUND -> AuthItemState.NEEDS_REBIND
            CaroWheelKeyService.BindState.DISABLED -> AuthItemState.MISSING
        }
        items += HeadUnitAuthItem(
            id = AuthItemId.ACCESSIBILITY,
            title = "方向盘按键无障碍服务",
            summary = if (a11yState == AuthItemState.NEEDS_REBIND) {
                "系统开关虽显示开启但未真正绑定，请在无障碍设置中关闭「CarO 方向盘按键」后重新开启"
            } else {
                "支持方向盘切歌、唤起语音、接挂电话、屏蔽原车小迪及蓝牙静默运行"
            },
            state = a11yState,
        )

        // 7. 本机无线 ADB 一次配对（0.3.50 第八章 8.2.1，可选增强通道）
        if (adbState != null) {
            val itemState = when (adbState) {
                AdbAuthState.APPROVED -> AuthItemState.GRANTED
                AdbAuthState.KEY_STALE -> AuthItemState.NEEDS_REBIND
                AdbAuthState.WAITING_APPROVAL,
                AdbAuthState.NOT_APPROVED,
                AdbAuthState.ADB_OFF,
                AdbAuthState.UNKNOWN,
                -> AuthItemState.MISSING
            }
            val adbSummary = when (adbState) {
                AdbAuthState.APPROVED ->
                    "已授权：车机增强能力（蓝牙唤醒哨兵、投屏高德让路、比亚迪仪表歌名与静默恢复）已全自动就绪"
                AdbAuthState.WAITING_APPROVAL ->
                    "正在等待车机系统确认：请在弹出的调试授权框中勾选「一律允许」并点确定"
                AdbAuthState.KEY_STALE ->
                    "应用重装或更新后旧 ADB 钥匙已失效，点右侧重新配对并在车机框勾选「一律允许」"
                AdbAuthState.ADB_OFF ->
                    "未检测到本机 127.0.0.1:5555 调试端口（比亚迪等车机开启网络 ADB 后可用；普通车机可忽略）"
                AdbAuthState.NOT_APPROVED, AdbAuthState.UNKNOWN ->
                    "一次勾选「一律允许」后，后续全部车机增强项（蓝牙唤醒、高德让路、仪表歌名）自动生效无需再确认"
            }
            items += HeadUnitAuthItem(
                id = AuthItemId.ADB_PAIRING,
                title = "本机网络 ADB 一次配对（可选增强）",
                summary = adbSummary,
                state = itemState,
                optional = true,
            )
        }

        // 8. WRITE_SECURE_SETTINGS 一次性命令行授权（0.3.51 改进 1：已在 Manifest 声明，支持 pm grant 授予与看门狗静默写回）
        if (writeSecureSettingsGranted != null) {
            val cmd = "pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"
            items += HeadUnitAuthItem(
                id = AuthItemId.WRITE_SECURE_SETTINGS,
                title = "系统安全设置写入（看门狗自愈）",
                summary = if (writeSecureSettingsGranted) {
                    "已授予 WRITE_SECURE_SETTINGS：看门狗可静默写回无障碍列表，车机复核清理后自动恢复"
                } else {
                    "一次性经 ADB 执行下方 pm grant 命令授予后，看门狗可自动恢复被系统清理的无障碍权限"
                },
                state = if (writeSecureSettingsGranted) AuthItemState.GRANTED else AuthItemState.MISSING,
                optional = true,
                copyCommand = cmd,
            )
        }

        return HeadUnitAuthReport(items)
    }
}
