package io.github.dongshull.caro.ui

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
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.byd.BydCallPopupController
import io.github.dongshull.caro.byd.BydClusterSongController
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.update.AppUpdater
import io.github.dongshull.caro.wifi.AdbSwitchResult

/**
 * 比亚迪车机原生来电浮窗屏蔽开关（HiCar + CarPlay 通用，可选网络 ADB，默认关）。
 * 仅在检测到比亚迪车机或安装了 com.byd.bluetoothcall 时显示，避免干扰非比亚迪车型。
 */
@Composable
internal fun BydCallPopupSetting(settings: AppSettings) {
    val context = LocalContext.current
    val app = context.applicationContext as? CaroApp ?: return
    val visible = remember(context) {
        AppUpdater.isBydHeadUnit(context) || app.bydCallPopup.isDeviceCandidate()
    }
    if (!visible) return

    var enabled by remember(settings) { mutableStateOf(settings.hideBydCallPopup) }
    var confirming by remember { mutableStateOf(false) }
    val status by app.bydCallPopup.status.collectAsState()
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
            app.bydCallPopup.onSettingChanged(false)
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
                app.bydCallPopup.check()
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
    val visible = remember(context) {
        AppUpdater.isBydHeadUnit(context) || app.bydCallPopup.isDeviceCandidate()
    }
    if (!visible) return

    var enabled by remember(settings) { mutableStateOf(settings.bydClusterSong) }
    var confirming by remember { mutableStateOf(false) }
    val status by app.bydClusterSong.status.collectAsState()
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
            app.bydClusterSong.onSettingChanged(false)
            app.projectionRegistryIfCreated?.setExtensionFeatureToggle("carplay", "byd_cluster_song", false)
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
                app.bydClusterSong.onSettingChanged(true)
                app.bydClusterSong.check()
                app.projectionRegistryIfCreated?.setExtensionFeatureToggle("carplay", "byd_cluster_song", true)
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
    val visible = remember(context) {
        AppUpdater.isBydHeadUnit(context) ||
            app.bydCallPopup.isDeviceCandidate() ||
            app.bydAppYield.isAnyTargetInstalled()
    }
    if (!visible) return

    var yieldEnabled by remember(settings) { mutableStateOf(settings.bydYieldAmapDuringProjection) }
    var restoreEnabled by remember(settings) { mutableStateOf(settings.bydRestoreAmapOnProjectionEnd) }
    val status by app.bydAppYield.status.collectAsState()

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
        if (checked && app.hasAnyProjectionActive()) app.bydAppYield.onProjectionAuthenticated("投屏中开启开关")
        if (!checked && status.disabledByCaro.isNotEmpty()) {
            app.bydAppYield.onProjectionEnded("关闭停用高德开关") { false }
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
    val visible = remember(context) {
        AppUpdater.isBydHeadUnit(context) ||
            app.bydCallPopup.isDeviceCandidate() ||
            app.bydAppYield.isAnyTargetInstalled()
    }
    if (!visible) return
    val status by app.bydAppYield.status.collectAsState()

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
                onClick = { app.bydAppYield.onProjectionAuthenticated("手动停用", manual = true) },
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
                onClick = { app.bydAppYield.restoreNow() },
            )
        }
    }
}
