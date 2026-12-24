package org.caro.receiver.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.caro.receiver.CaroApp
import org.caro.receiver.R
import org.caro.receiver.wifi.ScanPause
import org.caro.receiver.wifi.ScanPausePreferences
import org.caro.receiver.wifi.AdbSwitchResult

/**
 * 无线投屏时暂停车机 WiFi 扫描（默认开，见 [ScanPause]）。打开前先弹框写清用途和风险，车主点「打开」才打开并检查一遍
 * （车机弹授权框）；关掉时马上恢复。提示显示正在做什么或上一次的结果：检查中和失败时直接显示，其他放进「?」里。
 */
@Composable
internal fun ScanPauseSetting() {
    val context = LocalContext.current
    val app = context.applicationContext as? CaroApp ?: return
    val prefs = remember(context) { ScanPausePreferences(context) }
    var enabled by remember { mutableStateOf(prefs.enabled) }
    var confirming by remember { mutableStateOf(false) }
    val status by app.scanPause.status.collectAsState()
    val note = when (status.phase) {
        ScanPause.Phase.CHECKING -> R.string.settings_adb_checking
        ScanPause.Phase.PAUSING -> R.string.settings_scan_pause_pausing
        ScanPause.Phase.PAUSED -> R.string.settings_scan_pause_paused
        ScanPause.Phase.RESTORING -> R.string.settings_scan_pause_restoring
        ScanPause.Phase.IDLE -> if (!enabled) null else when (status.last) {
            null -> null
            AdbSwitchResult.DONE, AdbSwitchResult.READY, AdbSwitchResult.ALREADY_ON -> R.string.settings_scan_pause_ready
            AdbSwitchResult.ADB_OFF -> R.string.settings_adb_adb_off
            AdbSwitchResult.NOT_APPROVED -> R.string.settings_adb_not_approved
            AdbSwitchResult.TLS_ONLY -> R.string.settings_adb_tls_only
            AdbSwitchResult.UNSUPPORTED -> R.string.settings_scan_pause_unsupported
            AdbSwitchResult.DENIED -> R.string.settings_scan_pause_denied
            AdbSwitchResult.FAILED -> R.string.settings_adb_failed
        }
    }
    // 「请在车机上点允许」和失败原因要一眼看到；暂停中、检查通过（含 ALREADY_ON，扫描本来就处于暂停态）放进「?」里。
    val warn = status.phase == ScanPause.Phase.CHECKING ||
        status.phase == ScanPause.Phase.IDLE && status.last != AdbSwitchResult.DONE &&
            status.last != AdbSwitchResult.READY && status.last != AdbSwitchResult.ALREADY_ON
    SwitchRow(
        title = stringResource(R.string.settings_scan_pause),
        summary = stringResource(R.string.settings_scan_pause_summary),
        checked = enabled,
        description = stringResource(R.string.settings_scan_pause_hint),
        note = note?.let { stringResource(it) },
        noteWarn = warn,
    ) {
        if (it) {
            confirming = true
        } else {
            enabled = false
            prefs.enabled = false
            app.scanPause.settingChanged(false)
        }
    }
    if (confirming) {
        AdbConfirmDialog(
            title = stringResource(R.string.settings_scan_pause),
            text = stringResource(R.string.settings_scan_pause_confirm_text),
            onCancel = { confirming = false },
            onConfirm = {
                confirming = false
                enabled = true
                prefs.enabled = true
                app.scanPause.check()
            },
        )
    }
}

/** 用到车机网络 ADB 的功能打开前的确认：用途、要车主自己做的事、风险。点框外不关，免得误触。 */
@Composable
internal fun AdbConfirmDialog(title: String, text: String, onCancel: () -> Unit, onConfirm: () -> Unit) {
    DialogCard(
        title = title,
        onDismiss = onCancel,
        buttons = {
            ActionButton(stringResource(R.string.settings_adb_cancel), onClick = onCancel)
            ActionButton(stringResource(R.string.settings_adb_confirm), onClick = onConfirm, kind = ActionKind.PRIMARY)
        },
    ) {
        DialogText(text)
    }
}
