package io.github.gcbond.openhc.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import io.github.gcbond.openhc.host.CarOHostLocator
import io.github.gcbond.openhc.host.R
import io.github.gcbond.openhc.host.HotPatchModuleUi
import io.github.gcbond.openhc.host.formatPatchVersion
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.settings.AppSettings

/**
 * 设置页「热更与自检」分类（对应热更方案 §5 启动自检、§4/§6 模块化热更与 A/B 回滚、§8 应急救砖）：
 * - 全部控件自带 D-pad 焦点外框，兼容触屏与车机旋钮/方向键操作；
 * - 主壳不含任何具体扩展业务类引用，仅通过 [OpenHcApp.hotPatchManager] 调度状态。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HotPatchSettingsSection() {
    val context = LocalContext.current
    val host = remember(context) { CarOHostLocator.host(context) }
    val manager = remember(host) { host.hotPatch }
    val includeUpdater = host.includeUpdater
    val appSettings = remember(context) { AppSettings(context) }
    val ui by manager.state.collectAsState()
    var autoCheck by remember(appSettings) { mutableStateOf(appSettings.hotPatchAutoCheck) }
    var showRescueDialog by remember { mutableStateOf(false) }

    LaunchedEffect(manager) {
        if (ui.selfCheck == null) {
            manager.refreshSelfCheck(force = false)
        }
    }

    // 1. 模块化热更新管理
    SettingsGroup(stringResource(R.string.hotpatch_group_modules)) {
        GroupRow(spacing = 10.dp) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RowTitle(stringResource(R.string.hotpatch_modules_title), modifier = Modifier.weight(1f))
                if (includeUpdater) {
                    ActionButton(
                        text = stringResource(
                            if (ui.checking) R.string.hotpatch_action_checking else R.string.hotpatch_action_check,
                        ),
                        kind = ActionKind.PRIMARY,
                        enabled = !ui.checking && ui.downloadingModule == null,
                        onClick = { manager.checkForPatches(silent = false) },
                    )
                }
            }
            RowDescription(stringResource(R.string.hotpatch_modules_desc))
            if (!includeUpdater) {
                RowNote(stringResource(R.string.hotpatch_offline_disabled), warn = false)
            }
            ui.watchdogNote?.let { alert ->
                RowNote(alert, warn = true)
            }
            ui.notice?.let { note ->
                RowNote(note, warn = ui.noticeWarn)
            }
            if (ui.pendingColdRestart) {
                RowNote(stringResource(R.string.hotpatch_pending_restart_note), warn = false)
                ActionButton(
                    text = stringResource(R.string.hotpatch_action_restart_now),
                    kind = ActionKind.PRIMARY,
                    enabled = ui.downloadingModule == null,
                    onClick = { manager.restartAppNow(context) },
                )
            }
        }

        if (includeUpdater) {
            SwitchRow(
                title = stringResource(R.string.hotpatch_auto_check_title),
                summary = stringResource(R.string.hotpatch_auto_check_summary),
                description = stringResource(R.string.hotpatch_auto_check_desc),
                checked = autoCheck,
            ) { checked ->
                autoCheck = checked
                appSettings.hotPatchAutoCheck = checked
                Log.i("OpenHC-HotPatch", "设置变更：启动静默检查热更设为 ${if (checked) "开启" else "关闭"}")
            }
        }

        if (ui.modules.isEmpty()) {
            GroupRow {
                RowDescription(stringResource(R.string.hotpatch_empty_modules))
            }
        } else {
            for (mod in ui.modules) {
                HotPatchModuleRow(
                    mod = mod,
                    busy = ui.checking || ui.downloadingModule != null,
                    isDownloading = ui.downloadingModule == mod.module,
                    downloadPercent = ui.downloadPercent,
                    onUpdate = { manager.installOrUpdate(mod.module) },
                    onRollback = { manager.rollbackModule(mod.module) },
                )
            }
        }
    }

    // 2. 车机运行环境自检
    SettingsGroup(stringResource(R.string.hotpatch_group_selfcheck)) {
        GroupRow(spacing = 10.dp) {
            val report = ui.selfCheck
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    RowTitle(stringResource(R.string.hotpatch_selfcheck_title))
                    if (report != null) {
                        StatusBadge(
                            text = stringResource(
                                if (report.canRunHotPatch) {
                                    R.string.hotpatch_selfcheck_badge_ok
                                } else {
                                    R.string.hotpatch_selfcheck_badge_degraded
                                },
                            ),
                            tone = if (report.canRunHotPatch) BadgeTone.POSITIVE else BadgeTone.WARN,
                        )
                    }
                }
                ActionButton(
                    text = stringResource(R.string.hotpatch_selfcheck_action_refresh),
                    kind = ActionKind.NORMAL,
                    onClick = { manager.refreshSelfCheck(force = true) },
                )
            }

            if (report == null) {
                RowDescription(stringResource(R.string.hotpatch_selfcheck_loading))
            } else {
                val freeMb = (report.freeSpaceBytes / (1024L * 1024L)).toInt().coerceAtLeast(0)
                val dexMode = stringResource(
                    if (report.inMemoryDexSupported) {
                        R.string.hotpatch_selfcheck_dex_inmemory
                    } else {
                        R.string.hotpatch_selfcheck_dex_readonly
                    },
                )
                RowDescription(
                    stringResource(
                        R.string.hotpatch_selfcheck_detail_env,
                        report.androidLabel,
                        report.abiLabel,
                        report.vehicleLabel,
                    ),
                )
                RowDescription(
                    stringResource(
                        R.string.hotpatch_selfcheck_detail_storage,
                        report.privateDirNote,
                        freeMb,
                        dexMode,
                        report.trustedKeyCount,
                    ),
                )
                if (report.wirelessMissingPerms.isEmpty()) {
                    RowDescription(stringResource(R.string.hotpatch_selfcheck_perms_ok))
                } else {
                    RowNote(
                        stringResource(
                            R.string.hotpatch_selfcheck_perms_missing,
                            report.wirelessMissingPerms.joinToString("、"),
                        ),
                        warn = true,
                    )
                }
                if (report.trustedKeyCount == 0) {
                    RowNote(stringResource(R.string.hotpatch_selfcheck_nokey_note), warn = false)
                }
            }
        }
    }

    // 3. 应急救砖
    SettingsGroup(stringResource(R.string.hotpatch_group_rescue)) {
        GroupRow(spacing = 10.dp) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RowTitle(stringResource(R.string.hotpatch_rescue_title), modifier = Modifier.weight(1f))
                ActionButton(
                    text = stringResource(R.string.hotpatch_rescue_action),
                    kind = ActionKind.DANGER,
                    enabled = ui.downloadingModule == null,
                    onClick = { showRescueDialog = true },
                )
            }
            RowDescription(stringResource(R.string.hotpatch_rescue_desc))
        }
    }

    if (showRescueDialog) {
        HotPatchRescueDialog(
            onDismiss = { showRescueDialog = false },
            onConfirm = {
                showRescueDialog = false
                manager.emergencyResetAll()
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HotPatchModuleRow(
    mod: HotPatchModuleUi,
    busy: Boolean,
    isDownloading: Boolean,
    downloadPercent: Int,
    onUpdate: () -> Unit,
    onRollback: () -> Unit,
) {
    val badge = when {
        mod.disabledByRemote -> stringResource(R.string.hotpatch_badge_disabled) to BadgeTone.WARN
        mod.requiresShellUpgrade -> stringResource(R.string.hotpatch_badge_shell_upgrade) to BadgeTone.WARN
        mod.pendingVersion != null -> stringResource(R.string.hotpatch_badge_pending) to BadgeTone.ACCENT
        mod.canUpdate -> stringResource(R.string.hotpatch_badge_updatable) to BadgeTone.ACCENT
        else -> stringResource(R.string.hotpatch_badge_active) to BadgeTone.POSITIVE
    }
    val localVer = if (mod.activeVersion > 0) formatPatchVersion(mod.activeVersion) else stringResource(R.string.hotpatch_version_builtin)
    val remoteVer = mod.remoteVersion?.let { formatPatchVersion(it) } ?: stringResource(R.string.hotpatch_version_none)

    GroupRow(spacing = 8.dp) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val displayTitle = when (mod.module.lowercase()) {
                "ui" -> "CarO 核心界面包（ui）"
                "hicar" -> "华为 HiCar 协议模块（hicar）"
                "carplay" -> "Apple CarPlay 协议模块（carplay）"
                "carlink" -> "ICCOA CarLink 协议模块（carlink）"
                else -> mod.module
            }
            RowTitle(displayTitle, modifier = Modifier.weight(1f))
            StatusBadge(text = badge.first, tone = badge.second)
        }
        RowDescription(stringResource(R.string.hotpatch_slot_meta, mod.activeSlotLabel, localVer, remoteVer))
        RowDescription(mod.statusText)
        if (mod.remoteSummary.isNotBlank()) {
            RowDescription(mod.remoteSummary)
        }
        if (mod.canUpdate || mod.canRollback || isDownloading) {
            FlowRow(
                modifier = Modifier.padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (mod.canUpdate || isDownloading) {
                    ActionButton(
                        text = if (isDownloading) {
                            stringResource(R.string.hotpatch_action_updating, downloadPercent)
                        } else {
                            stringResource(R.string.hotpatch_action_update)
                        },
                        kind = ActionKind.PRIMARY,
                        enabled = !busy && CarOHostLocator.host(LocalContext.current).includeUpdater,
                        onClick = onUpdate,
                    )
                }
                if (mod.canRollback) {
                    ActionButton(
                        text = stringResource(R.string.hotpatch_action_rollback),
                        kind = ActionKind.NORMAL,
                        enabled = !busy,
                        onClick = onRollback,
                    )
                }
            }
        }
    }
}

/** 应急救砖确认弹框（设置页与首页版本栏长按共用）。 */
@Composable
internal fun HotPatchRescueDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    DialogCard(
        title = stringResource(R.string.hotpatch_rescue_dialog_title),
        onDismiss = onDismiss,
        buttons = {
            ActionButton(
                text = stringResource(R.string.hotpatch_rescue_dialog_cancel),
                kind = ActionKind.NORMAL,
                onClick = onDismiss,
            )
            ActionButton(
                text = stringResource(R.string.hotpatch_rescue_dialog_confirm),
                kind = ActionKind.DANGER,
                onClick = onConfirm,
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            DialogText(stringResource(R.string.hotpatch_rescue_dialog_body))
        }
    }
}
