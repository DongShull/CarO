package io.github.gcbond.openhc.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.byd.BydCallPopupController
import io.github.gcbond.openhc.byd.BydClusterSongController
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.update.AppUpdater
import io.github.gcbond.openhc.wifi.AdbSwitchResult

/**
 * 比亚迪车机原生来电浮窗屏蔽开关（HiCar + CarPlay 通用，可选网络 ADB，默认关）。
 * 仅在检测到比亚迪车机或安装了 com.byd.bluetoothcall 时显示，避免干扰非比亚迪车型。
 */
@Composable
internal fun BydCallPopupSetting(settings: AppSettings) {
    val context = LocalContext.current
    val app = context.applicationContext as? OpenHcApp ?: return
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
        (status.phase == BydCallPopupController.Phase.IDLE && status.last != AdbSwitchResult.DONE && status.last != AdbSwitchResult.READY)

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
internal fun BydClusterSongSetting(settings: AppSettings) {
    val context = LocalContext.current
    val app = context.applicationContext as? OpenHcApp ?: return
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
            AdbSwitchResult.UNSUPPORTED -> R.string.settings_byd_call_popup_unsupported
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
