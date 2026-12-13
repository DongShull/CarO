package io.github.dongshull.caro.startup

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.diagnostics.DiagnosticDecisionLog
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.wireless.WirelessPermissions

internal enum class AuthItemId {
    WIRELESS,
    MICROPHONE,
    LOCATION,
    NOTIFICATION,
    OVERLAY,
    ACCESSIBILITY,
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

    /** 所有未授权的常规运行时权限合集（去重，用于弹窗底部「一键授权全部常规权限」）。 */
    val allMissingRuntimePermissions: List<String>
        get() = items.filter { !it.isGranted }.flatMap { it.runtimePermissions }.distinct()
}

/**
 * 车机完整体验功能授权检测器（纯 JVM 评估逻辑 + Android 运行态采集）：
 * 检测无线蓝牙/Wi-Fi、麦克风录音、精确定位、通知（Android 13+）、悬浮窗（Android 10+）与方向盘无障碍服务（真实 Bound）。
 */
internal object HeadUnitAuthChecker {

    @SuppressLint("InlinedApi")
    fun inspect(context: Context): HeadUnitAuthReport {
        val app = context.applicationContext
        val sdkInt = Build.VERSION.SDK_INT
        val hasPerm: (String) -> Boolean = { perm ->
            ContextCompat.checkSelfPermission(app, perm) == PackageManager.PERMISSION_GRANTED
        }
        return evaluate(
            sdkInt = sdkInt,
            hasPermission = hasPerm,
            canDrawOverlays = BootStart.canDrawOverlays(app),
            accessibilityState = CaroWheelKeyService.queryBindState(app),
        ).also { report ->
            val missingSummary = report.items.filterNot { it.isGranted }
                .joinToString("、") { "${it.id.name}(${it.state.name})" }
                .ifEmpty { "无" }
            DiagnosticDecisionLog.stateIfChanged(
                "auth_inspect",
                "权限体检：已就绪 ${report.grantedCount}/${report.totalCount}，待处理=$missingSummary，SDK=$sdkInt",
            )
        }
    }

    /** 纯 JVM 可测评估逻辑，便于覆盖不同 Android 版本与无障碍异常绑定态。 */
    @SuppressLint("InlinedApi")
    fun evaluate(
        sdkInt: Int,
        hasPermission: (String) -> Boolean,
        canDrawOverlays: Boolean,
        accessibilityState: CaroWheelKeyService.BindState,
    ): HeadUnitAuthReport {
        val items = mutableListOf<HeadUnitAuthItem>()

        // 1. 无线连接（蓝牙 + 附近 Wi-Fi / 热点）
        val missingWireless = WirelessPermissions.missing(sdkInt, hasPermission)
        items += HeadUnitAuthItem(
            id = AuthItemId.WIRELESS,
            title = "蓝牙与附近无线设备",
            summary = "无线 HiCar / CarPlay 自动握手所需",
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

        return HeadUnitAuthReport(items)
    }
}
