package org.caro.receiver.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.caro.receiver.CaroApp
import org.caro.receiver.R
import org.caro.receiver.byd.BydCallPopupController
import org.caro.receiver.byd.BydClusterSongController
import org.caro.receiver.byd.BydVehicle
import org.caro.receiver.byd.BydVehicleOutputs
import org.caro.receiver.settings.AppSettings
import org.caro.receiver.vehicle.VehicleRuntime
import org.caro.receiver.update.AppUpdater
import org.caro.receiver.wifi.AdbSwitchResult

/** 当前车型的比亚迪车辆输出（仍留在这批界面里的比亚迪设置页用）；非比亚迪车型返回 null。 */
private fun bydOutputs(context: android.content.Context): BydVehicleOutputs? =
    ((VehicleRuntime.current(context) as? BydVehicle)?.outputs as? BydVehicleOutputs)

/**
 * 比亚迪车机原生来电浮窗屏蔽开关（HiCar + CarPlay 通用；比亚迪车机默认开启）。
 * 仅在检测到比亚迪车机或安装了 com.byd.bluetoothcall 时显示，避免干扰非比亚迪车型。
 */
@Composable
internal fun BydCallPopupSetting(settings: AppSettings) {
    val context = LocalContext.current
    val app = context.applicationContext as? CaroApp ?: return
    val outputs = remember(context) { bydOutputs(context) } ?: return
    val visible = remember(context) {
        AppUpdater.isBydHeadUnit(context) || outputs.callPopup.isDeviceCandidate()
    }
    if (!visible) return

    var enabled by remember(settings) { mutableStateOf(settings.hideBydCallPopup) }
    var confirming by remember { mutableStateOf(false) }
    val status by outputs.callPopup.status.collectAsState()
    val note = when (status.phase) {
        BydCallPopupController.Phase.CHECKING -> R.string.settings_adb_checking
        BydCallPopupController.Phase.HIDDEN -> R.string.settings_byd_call_popup_hidden
        BydCallPopupController.Phase.IDLE -> if (!enabled) null else when (status.last) {
            null -> null
            AdbSwitchResult.DONE, AdbSwitchResult.READY, AdbSwitchResult.ALREADY_ON -> R.string.settings_byd_call_popup_ready
            AdbSwitchResult.ADB_OFF -> R.string.settings_adb_adb_off
            AdbSwitchResult.NOT_APPROVED -> R.string.settings_adb_not_approved
            AdbSwitchResult.TLS_ONLY -> R.string.settings_adb_tls_only
            AdbSwitchResult.UNSUPPORTED -> R.string.settings_byd_call_popup_unsupported
            AdbSwitchResult.DENIED -> R.string.settings_scan_pause_denied
            AdbSwitchResult.FAILED -> R.string.settings_adb_failed
        }
    }
    val warn = status.phase == BydCallPopupController.Phase.CHECKING ||
        (status.phase == BydCallPopupController.Phase.IDLE && status.last != AdbSwitchResult.DONE && status.last != AdbSwitchResult.READY && status.last != AdbSwitchResult.ALREADY_ON)

    SwitchRow(
        title = stringResource(R.string.settings_byd_call_popup_title),
        summary = stringResource(R.string.settings_byd_call_popup_summary),
        checked = enabled,
        description = stringResource(R.string.settings_byd_call_popup_hint),
        note = note?.let { stringResource(it) },
        noteWarn = warn,
    ) { checked ->
        if (checked) {
            confirming = true
        } else {
            enabled = false
            settings.hideBydCallPopup = false
            outputs.callPopup.onSettingChanged(false)
        }
    }

    if (confirming) {
        AdbConfirmDialog(
            title = stringResource(R.string.settings_byd_call_popup_title),
            text = stringResource(R.string.settings_byd_call_popup_confirm_text),
            onCancel = { confirming = false },
            onConfirm = {
                confirming = false
                enabled = true
                settings.hideBydCallPopup = true
                outputs.callPopup.onSettingChanged(true)
                outputs.callPopup.check()
            },
        )
    }
}

/**
 * 比亚迪原车仪表盘显示当前播放歌名（HiCar + CarPlay 双协议通用，可选网络 ADB，默认关）。
 * 仅在检测到比亚迪车机时显示；与来电浮窗屏蔽共用同一把 RSA ADB 钥匙。
 */
@Composable
internal fun BydClusterSongSetting(
    settings: AppSettings,
    showManualMusicCard: Boolean = true,
) {
    val context = LocalContext.current
    val app = context.applicationContext as? CaroApp ?: return
    val outputs = remember(context) { bydOutputs(context) } ?: return
    val visible = remember(context) {
        AppUpdater.isBydHeadUnit(context) || outputs.callPopup.isDeviceCandidate()
    }
    if (!visible) return

    var enabled by remember(settings) { mutableStateOf(settings.bydClusterSong) }
    var confirming by remember { mutableStateOf(false) }
    val status by outputs.clusterSongController.status.collectAsState()
    val note = when (status.phase) {
        BydClusterSongController.Phase.CHECKING -> R.string.settings_adb_checking
        BydClusterSongController.Phase.IDLE -> if (!enabled) null else when (status.last) {
            null -> null
            AdbSwitchResult.DONE, AdbSwitchResult.READY, AdbSwitchResult.ALREADY_ON -> R.string.settings_byd_song_ready
            AdbSwitchResult.ADB_OFF -> R.string.settings_adb_adb_off
            AdbSwitchResult.NOT_APPROVED -> R.string.settings_adb_not_approved
            AdbSwitchResult.TLS_ONLY -> R.string.settings_adb_tls_only
            AdbSwitchResult.UNSUPPORTED -> R.string.settings_byd_song_unsupported
            AdbSwitchResult.DENIED -> R.string.settings_scan_pause_denied
            AdbSwitchResult.FAILED -> R.string.settings_adb_failed
        }
    }
    val warn = status.phase == BydClusterSongController.Phase.CHECKING ||
        (status.phase == BydClusterSongController.Phase.IDLE && status.last != AdbSwitchResult.DONE && status.last != AdbSwitchResult.READY && status.last != AdbSwitchResult.ALREADY_ON)

    SwitchRow(
        title = stringResource(R.string.settings_byd_song_title),
        summary = stringResource(R.string.settings_byd_song_summary),
        checked = enabled,
        description = stringResource(R.string.settings_byd_song_hint),
        note = note?.let { stringResource(it) },
        noteWarn = warn,
    ) { checked ->
        if (checked) {
            confirming = true
        } else {
            enabled = false
            settings.bydClusterSong = false
            outputs.clusterSongController.onSettingChanged(false)
        }
    }

    if (enabled && showManualMusicCard) BydMusicCard()

    if (confirming) {
        AdbConfirmDialog(
            title = stringResource(R.string.settings_byd_song_title),
            text = stringResource(R.string.settings_byd_song_confirm_text),
            onCancel = { confirming = false },
            onConfirm = {
                confirming = false
                enabled = true
                settings.bydClusterSong = true
                outputs.clusterSongController.onSettingChanged(true)
                outputs.clusterSongController.check()
            },
        )
    }
}

/**
 * 投屏时自动停用车机高德的两个核心开关（放在「车机联动」首屏）：
 * - 总开关「投屏时停用车机高德」（默认开）；
 * - 仅在开启（或当前存在已停用项）时显示子开关「投屏结束时恢复高德」。
 */
@Composable
internal fun BydAmapYieldSwitches(settings: AppSettings) {
    val context = LocalContext.current
    val app = context.applicationContext as? CaroApp ?: return
    val outputs = remember(context) { bydOutputs(context) } ?: return
    val visible = remember(context) {
        AppUpdater.isBydHeadUnit(context) ||
            outputs.callPopup.isDeviceCandidate() ||
            outputs.appYieldController.isAnyTargetInstalled()
    }
    if (!visible) return

    var yieldEnabled by remember(settings) { mutableStateOf(settings.bydYieldAmapDuringProjection) }
    var restoreEnabled by remember(settings) { mutableStateOf(settings.bydRestoreAmapOnProjectionEnd) }
    val status by outputs.appYieldController.status.collectAsState()

    val statusNote = when {
        !status.lastMessage.isNullOrBlank() -> status.lastMessage
        status.disabledByCaro.isNotEmpty() -> stringResource(
            R.string.settings_byd_amap_yield_currently_disabled,
            status.disabledByCaro.joinToString("、"),
        )
        else -> null
    }

    SwitchRow(
        title = stringResource(R.string.settings_byd_amap_yield_title),
        summary = stringResource(R.string.settings_byd_amap_yield_summary),
        checked = yieldEnabled,
        description = stringResource(R.string.settings_byd_amap_yield_hint),
        note = statusNote,
        noteWarn = status.lastWarn,
    ) { checked ->
        yieldEnabled = checked
        settings.bydYieldAmapDuringProjection = checked
        if (checked && app.hasAnyProjectionActive()) outputs.appYieldController.onProjectionAuthenticated("投屏中开启开关")
        if (!checked && status.disabledByCaro.isNotEmpty()) {
            outputs.appYieldController.onProjectionEnded("关闭停用高德开关") { false }
        }
    }

    if (yieldEnabled || status.disabledByCaro.isNotEmpty()) {
        SwitchRow(
            title = stringResource(R.string.settings_byd_amap_restore_title),
            summary = stringResource(R.string.settings_byd_amap_restore_summary),
            checked = restoreEnabled,
        ) { checked ->
            restoreEnabled = checked
            settings.bydRestoreAmapOnProjectionEnd = checked
        }
    }
}

/**
 * 比亚迪车机高德手动维护操作（收进「权限、修复与手动维护」高级折叠区）：
 * - 手动停用高德 / 一键恢复车机高德。
 */
@Composable
internal fun BydAmapManualActions(settings: AppSettings) {
    val context = LocalContext.current
    val app = context.applicationContext as? CaroApp ?: return
    val outputs = remember(context) { bydOutputs(context) } ?: return
    val visible = remember(context) {
        AppUpdater.isBydHeadUnit(context) ||
            outputs.callPopup.isDeviceCandidate() ||
            outputs.appYieldController.isAnyTargetInstalled()
    }
    if (!visible) return
    val status by outputs.appYieldController.status.collectAsState()

    GroupRow {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RowHeader(
                title = stringResource(R.string.settings_byd_amap_manual_yield_title),
                summary = stringResource(R.string.settings_byd_amap_manual_yield_summary),
                help = stringResource(R.string.settings_byd_amap_manual_yield_hint),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            ActionButton(
                text = if (status.busy) {
                    stringResource(R.string.settings_byd_amap_manual_yielding)
                } else {
                    stringResource(R.string.settings_byd_amap_manual_yield_btn)
                },
                kind = ActionKind.NORMAL,
                enabled = !status.busy,
                onClick = { outputs.appYieldController.onProjectionAuthenticated("手动停用", manual = true) },
            )
        }
    }

    GroupRow {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RowHeader(
                title = stringResource(R.string.settings_byd_amap_manual_restore_title),
                help = stringResource(R.string.settings_byd_amap_manual_restore_summary),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            ActionButton(
                text = if (status.busy) {
                    stringResource(R.string.settings_byd_amap_manual_restoring)
                } else {
                    stringResource(R.string.settings_byd_amap_manual_restore_btn)
                },
                kind = ActionKind.NORMAL,
                enabled = !status.busy,
                onClick = { outputs.appYieldController.restoreNow() },
            )
        }
    }
}
