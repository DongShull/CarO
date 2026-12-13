package io.github.dongshull.caro.ui

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.dongshull.caro.R
import io.github.dongshull.caro.SystemIntents
import io.github.dongshull.caro.diagnostics.DiagnosticsExport
import io.github.dongshull.caro.diagnostics.DiagnosticsReporter
import io.github.dongshull.caro.diagnostics.LogRecorder
import io.github.dongshull.caro.diagnostics.SessionLogArchiver
import io.github.dongshull.caro.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置页「维护 → 诊断」分组：
 * - 允许诊断上报与一键上报日志（当打包启用诊断上报时呈现，复用 [DiagnosticsReporter] 真实逻辑）；
 * - 导出诊断日志与打开日志目录（与实时日志页共用同一份导出与归档逻辑）；
 * - 上次开机诊断结果与已自动改用 AAC 的手机记录。
 */
@Composable
internal fun DiagnosticsSettingsSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val appSettings = remember(context) { AppSettings(context) }
    val archive by SessionLogArchiver.status.collectAsStateWithLifecycle()
    var allowReporting by remember(appSettings) { mutableStateOf(appSettings.diagnosticsReportingEnabled) }
    var reporting by remember { mutableStateOf(false) }
    var reportResult by remember { mutableStateOf<DiagnosticsReporter.Result?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var exportFeedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val noFileManagerText = stringResource(R.string.update_no_file_manager, archive.directoryLabel)

    SettingsGroup(stringResource(R.string.settings_group_diagnostics)) {
        archive.archiveError?.let { message -> GroupRow { DetailNote(message, warn = true) } }
        if (DiagnosticsReporter.enabled) {
            SwitchRow(
                title = stringResource(R.string.settings_diag_report_toggle_title),
                summary = stringResource(R.string.settings_diag_report_toggle_summary),
                description = stringResource(R.string.settings_diag_report_toggle_desc),
                checked = allowReporting,
                enabled = !reporting,
                iconSpec = SettingsItemSpec.DIAG_REPORT_TOGGLE,
            ) { checked ->
                allowReporting = checked
                appSettings.diagnosticsReportingEnabled = checked
            }
            val resultNote = reportResult?.let { res ->
                val copyLine = res.localCopy?.let { loc ->
                    "\n" + stringResource(R.string.diagnostics_local_copy_saved, loc)
                }.orEmpty()
                res.message + copyLine
            }
            ActionSettingRow(
                title = stringResource(R.string.settings_diag_report_now_title),
                summary = stringResource(R.string.settings_diag_report_now_summary),
                actionText = stringResource(
                    if (reporting) R.string.settings_diag_report_sending else R.string.settings_diag_report_now_action,
                ),
                iconSpec = SettingsItemSpec.DIAG_REPORT_NOW,
                actionKind = ActionKind.PRIMARY,
                enabled = allowReporting && !reporting,
                note = resultNote,
                noteWarn = reportResult?.success == false,
                extraSearchTerms = arrayOf("诊断", "日志", "上报", "反馈"),
                onClick = {
                    reporting = true
                    scope.launch {
                        try {
                            reportResult = withContext(Dispatchers.IO) { DiagnosticsReporter.send(context) }
                        } finally {
                            reporting = false
                        }
                    }
                },
            )
        }
        ActionSettingRow(
            title = stringResource(R.string.settings_diag_export_row_title),
            summary = stringResource(R.string.settings_diag_export_row_summary),
            actionText = stringResource(if (exporting) R.string.settings_diag_exporting else R.string.settings_diag_export_button),
            iconSpec = SettingsItemSpec.DIAG_EXPORT_LOG,
            enabled = !exporting,
            note = exportFeedback?.first,
            noteWarn = exportFeedback?.second == true,
            extraSearchTerms = arrayOf("诊断", "导出", "日志", "报告"),
            onClick = {
                exporting = true
                exportFeedback = null
                val app = context.applicationContext
                val redactNow = appSettings.redactLogs
                scope.launch {
                    try {
                        val res = withContext(Dispatchers.IO) { DiagnosticsExport.export(app, redact = redactNow) }
                        val notice = when (res) {
                            is DiagnosticsExport.Result.Saved -> app.getString(R.string.settings_diag_saved, res.location) to false
                            is DiagnosticsExport.Result.Failed -> app.getString(R.string.settings_diag_failed, res.reason) to true
                        }
                        exportFeedback = notice
                        Toast.makeText(context, notice.first, Toast.LENGTH_LONG).show()
                    } finally {
                        exporting = false
                    }
                }
            },
        )
        ActionSettingRow(
            title = stringResource(R.string.settings_diag_open_dir_title),
            summary = stringResource(R.string.settings_diag_open_dir_summary),
            actionText = stringResource(R.string.settings_diag_open_files),
            iconSpec = SettingsItemSpec.DIAG_OPEN_FILES,
            badge = if (archive.anomalyCount > 0) {
                stringResource(R.string.settings_diag_archive_badge_anomaly, archive.anomalyCount) to BadgeTone.WARN
            } else {
                stringResource(R.string.settings_diag_archive_badge_ok) to BadgeTone.POSITIVE
            },
            extraSearchTerms = arrayOf("文件管理", "归档", "日志", "目录"),
            onClick = {
                LogRecorder.syncArchiveNowAsync()
                if (!SystemIntents.openFileManager(context)) {
                    Toast.makeText(context, noFileManagerText, Toast.LENGTH_LONG).show()
                }
            },
        )
        LastBootDiagnosticRow()
        AacFallbackDiagnostics()
    }
}
