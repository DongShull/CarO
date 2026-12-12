package io.github.dongshull.caro.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
    val status by app.bydCallPopup.status.collectAsStateWithLifecycle()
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
        (status.phase == BydCallPopupController.Phase.IDLE && status.last != AdbSwitchResult.DONE && status.last != AdbSwitchResult.READY)

    SwitchRow(
        title = stringResource(R.string.settings_byd_call_popup_title),
        summary = stringResource(R.string.settings_byd_call_popup_summary),
        checked = enabled,
        description = stringResource(R.string.settings_byd_call_popup_hint),
        note = note?.let { stringResource(it) },
        noteWarn = warn,
        onNoteClick = if (enabled && warn) { { app.bydCallPopup.check() } } else null,
        iconSpec = SettingsItemSpec.BYD_CALL_POPUP,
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
internal fun BydClusterSongSetting(settings: AppSettings) {
    val context = LocalContext.current
    val app = context.applicationContext as? CaroApp ?: return
    val visible = remember(context) {
        AppUpdater.isBydHeadUnit(context) || app.bydCallPopup.isDeviceCandidate()
    }
    if (!visible) return

    var enabled by remember(settings) { mutableStateOf(settings.bydClusterSong) }
    var confirming by remember { mutableStateOf(false) }
    val status by app.bydClusterSong.status.collectAsStateWithLifecycle()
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
        (status.phase == BydClusterSongController.Phase.IDLE && status.last != AdbSwitchResult.DONE && status.last != AdbSwitchResult.READY)

    SwitchRow(
        title = stringResource(R.string.settings_byd_song_title),
        summary = stringResource(R.string.settings_byd_song_summary),
        checked = enabled,
        description = stringResource(R.string.settings_byd_song_hint),
        note = note?.let { stringResource(it) },
        noteWarn = warn,
        onNoteClick = if (enabled && warn) { { app.bydClusterSong.check() } } else null,
        iconSpec = SettingsItemSpec.BYD_CLUSTER_SONG,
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

    if (confirming) {
        AdbConfirmDialog(
            title = stringResource(R.string.settings_byd_song_title),
            text = stringResource(R.string.settings_byd_song_confirm_text),
            onCancel = { confirming = false },
            onConfirm = {
                confirming = false
                enabled = true
                settings.bydClusterSong = true
                app.bydClusterSong.check()
                app.projectionRegistryIfCreated?.setExtensionFeatureToggle("carplay", "byd_cluster_song", true)
            },
        )
    }
}

/**
 * 投屏认证期间自动停用车机高德 + 全退出路径强还原（HiCar + CarPlay 双协议通用）：
 * - 总开关「投屏时停用车机高德」（默认开）；
 * - 子开关「投屏结束时恢复高德」（默认开）；
 * - 手动按钮「恢复车机高德」（随时一键恢复，复用同一本机网络 ADB 钥匙）。
 */
@Composable
internal fun BydAmapYieldSetting(settings: AppSettings) {
    val context = LocalContext.current
    val app = context.applicationContext as? CaroApp ?: return
    val visible = remember(context) {
        AppUpdater.isBydHeadUnit(context) || app.bydCallPopup.isDeviceCandidate()
    }
    if (!visible) return

    var yieldEnabled by remember(settings) { mutableStateOf(settings.bydYieldAmapDuringProjection) }
    var restoreEnabled by remember(settings) { mutableStateOf(settings.bydRestoreAmapOnProjectionEnd) }
    var confirmingYield by remember { mutableStateOf(false) }
    val status by app.bydAppYield.status.collectAsStateWithLifecycle()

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
        iconSpec = SettingsItemSpec.BYD_AMAP_YIELD,
    ) { checked ->
        if (checked) {
            confirmingYield = true
        } else {
            yieldEnabled = false
            settings.bydYieldAmapDuringProjection = false
            app.bydAppYield.onSettingChanged(enabled = false, projecting = false)
        }
    }

    if (confirmingYield) {
        AdbConfirmDialog(
            title = stringResource(R.string.settings_byd_amap_yield_title),
            text = stringResource(R.string.settings_byd_amap_yield_confirm_text),
            onCancel = { confirmingYield = false },
            onConfirm = {
                confirmingYield = false
                yieldEnabled = true
                settings.bydYieldAmapDuringProjection = true
                app.bydAppYield.onSettingChanged(enabled = true, projecting = app.hasAnyProjectionActive())
            },
        )
    }

    SwitchRow(
        title = stringResource(R.string.settings_byd_amap_restore_title),
        summary = stringResource(R.string.settings_byd_amap_restore_summary),
        checked = restoreEnabled,
        enabled = yieldEnabled || status.disabledByCaro.isNotEmpty(),
        iconSpec = SettingsItemSpec.BYD_AMAP_RESTORE,
    ) { checked ->
        restoreEnabled = checked
        settings.bydRestoreAmapOnProjectionEnd = checked
    }

    ActionSettingRow(
        title = stringResource(R.string.settings_byd_amap_manual_restore_title),
        summary = stringResource(R.string.settings_byd_amap_manual_restore_summary),
        actionText = if (status.busy) {
            stringResource(R.string.settings_byd_amap_manual_restoring)
        } else {
            stringResource(R.string.settings_byd_amap_manual_restore_btn)
        },
        iconSpec = SettingsItemSpec.BYD_AMAP_MANUAL_RESTORE,
        actionKind = ActionKind.NORMAL,
        enabled = !status.busy,
        extraSearchTerms = arrayOf("高德", "恢复", "比亚迪"),
        onClick = {
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            app.bydAppYield.restoreNow { _, msg ->
                main.post {
                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        },
    )
}
