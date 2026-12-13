package io.github.dongshull.caro.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import io.github.dongshull.caro.BuildConfig
import io.github.dongshull.caro.R
import io.github.dongshull.caro.byd.BydBootRepairController
import io.github.dongshull.caro.connection.UsbAutoConnect
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.platform.net.VpnConsent
import io.github.dongshull.caro.settings.WirelessPreferences
import io.github.dongshull.caro.startup.BootOutcome
import io.github.dongshull.caro.startup.BootRecord
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.startup.BootStartPolicy
import io.github.dongshull.caro.update.AppUpdater
import io.github.dongshull.caro.wifi.AdbSwitchResult
import io.github.dongshull.caro.wireless.WirelessNetworkPlan
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

/**
 * 设置页「启动」一组：开机自动打开 CarO（默认关，立即生效），[extraRows] 排在它下面（「自动连接手机」），
 * 再下面是开机静默连接（默认关，只在开机自动打开开着时起作用）；开机自动打开或自动连接手机（[autoConnect]）开着时，
 * 再往下列出还要车主做的系统设置：安卓 10 起的悬浮窗权限（带跳转；后台打开界面要靠它，自动连接时开热点也要界面在前台）、
 * 车机系统的自启动管理（比亚迪直接打开它的对话框；别的车机只能说明，带本应用系统设置页的跳转），以及上次开机的结果。
 */
@Composable
internal fun BootStartSettingsSection(
    wireless: WirelessSettingsState,
) {
    val context = LocalContext.current
    val autoConnect = (wireless.connectOnBluetooth || wireless.bluetoothSilentMode) && !wireless.wiredOnly
    val bootChanges by BootStart.changes.collectAsStateWithLifecycle()
    val enabled = remember(context, bootChanges) { BootStart.isEnabled(context) }
    val silent = remember(context, bootChanges) { BootStart.isSilent(context) }
    var notifications by remember(context) { mutableStateOf(notificationsGranted(context)) }
    val vpnGranted = remember(context) { VpnConsent.isGranted(context) }
    var overlay by remember(context) { mutableStateOf(BootStart.canDrawOverlays(context)) }
    var canInstallUnknownApps by remember(context) { mutableStateOf(AppUpdater.canInstallPackages(context)) }
    // 自动连接手机在同一页里能切换：跟着 [autoConnect] 重算。
    val wirelessWanted = remember(context, autoConnect) { BootStart.wirelessWanted(context) }
    val usbChanges by UsbAutoConnect.changes.collectAsStateWithLifecycle()
    val usbAutoConnect = remember(context, usbChanges) { UsbAutoConnect.isEnabled(context) }
    // 从系统设置页回来时重查悬浮窗与安装未知应用权限。
    val settingsPage = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        overlay = BootStart.canDrawOverlays(context)
        notifications = notificationsGranted(context)
        canInstallUnknownApps = AppUpdater.canInstallPackages(context)
    }
    if (LocalSettingsQuery.current.isBlank()) DisposableEffect(context) {
        val owner = findLifecycleOwner(context)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                overlay = BootStart.canDrawOverlays(context)
                notifications = notificationsGranted(context)
                canInstallUnknownApps = AppUpdater.canInstallPackages(context)
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }
    // 静默时等待的常驻通知要通知权限（安卓 13 起）：打开静默时没有就问一次，之后在这一行提示、点提示去系统设置开。
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notifications = notificationsGranted(context)
    }
    val noSettingsPage = stringResource(R.string.settings_boot_no_settings_page)
    val openFirstAvailable = { intents: List<Intent> ->
        val opened = intents.any { intent ->
            try {
                settingsPage.launch(intent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
        if (!opened) Toast.makeText(context, noSettingsPage, Toast.LENGTH_LONG).show()
    }
    // 静默时系统没有本地热点（安卓 8.0 以下，用不了无线）就只等插线，见 SilentConnectPolicy.route。
    val hotspotSupported = WirelessNetworkPlan.hotspotSupported(Build.VERSION.SDK_INT)
    // 开机后等不等插线（见 BootStartPolicy.waitForCable，开机时插着手机的情况不在这里说）、无线怎么自动连；静默时在后台。
    val afterBoot = when {
        silent && (!wirelessWanted || !hotspotSupported) -> R.string.settings_boot_silent_wired
        !wirelessWanted -> R.string.settings_boot_wired
        usbAutoConnect -> if (silent) R.string.settings_boot_silent_wireless_both else R.string.settings_boot_wireless_both
        else -> if (silent) R.string.settings_boot_silent_wireless_blocked else R.string.settings_boot_wireless_blocked
    }
    // 静默那一行的提示：开机自动打开关着时它不起作用；开着时说还缺什么（VPN 授权只影响先等插线的情况）。
    val waitsForCable = !hotspotSupported ||
        BootStartPolicy.waitForCable(
            phonePlugged = false,
            usbAutoConnect = usbAutoConnect,
            wirelessWanted = wirelessWanted,
        )
    val silentNote = when {
        !enabled -> stringResource(R.string.settings_boot_silent_needs_boot)
        !silent -> null
        waitsForCable && !vpnGranted -> stringResource(R.string.settings_boot_silent_needs_vpn)
        !notifications -> stringResource(R.string.settings_boot_silent_needs_notifications)
        else -> null
    }

    SettingsGroup(stringResource(R.string.settings_boot_title)) {
        val mode = when {
            enabled -> 0
            wireless.bluetoothSilentMode -> 1
            else -> 2
        }
        ChoiceRow(
            title = stringResource(R.string.settings_boot_mode_title),
            options = listOf(
                stringResource(R.string.settings_boot_mode_auto),
                stringResource(R.string.settings_boot_mode_bt_silent),
                stringResource(R.string.settings_boot_mode_manual),
            ),
            selected = mode,
            description = stringResource(R.string.settings_boot_mode_desc),
            summary = if (enabled) stringResource(afterBoot) else stringResource(R.string.settings_boot_mode_summary),
            note = if (wireless.wiredOnly) stringResource(R.string.settings_boot_mode_wired_only_note) else null,
            iconSpec = SettingsItemSpec.BOOT_MODE,
        ) { selected ->
            if (selected != 1 || !wireless.wiredOnly) {
                if (BootStart.setEnabled(context, selected == 0)) {
                    wireless.changeBluetoothSilentMode(selected == 1)
                }
            }
        }
        if (wireless.bluetoothSilentMode) BluetoothSilentSettingDetails(wireless)
        SettingsFold(stringResource(R.string.settings_fold_startup)) {
            // 开机静默连接还没在车上验证过，暂时不显示（见 BootStart.SILENT_AVAILABLE）。
            if (BootStart.SILENT_AVAILABLE) SwitchRow(
                title = stringResource(R.string.settings_boot_silent),
                summary = stringResource(R.string.settings_boot_silent_summary),
                checked = silent,
                description = stringResource(R.string.settings_boot_silent_hint),
                note = silentNote,
                onNoteClick = if (enabled && silent && !notifications) {
                    { openFirstAvailable(listOf(notificationSettingsIntent(context), BootStart.appDetailsIntent(context))) }
                } else {
                    null
                },
                enabled = enabled,
                iconSpec = SettingsItemSpec.BOOT_SILENT,
            ) {
                BootStart.setSilent(context, it)
                if (it && !notifications) {
                    try {
                        notificationPermission.launch(POST_NOTIFICATIONS)
                    } catch (e: ActivityNotFoundException) {
                        // 系统没有权限申请页：这一行的提示会让车主去系统设置里开。
                    }
                }
            }
            // 比亚迪车机：开机自动打开、自动连接手机都要在「选择禁止后台启动项」里放行，同时提供一键 ADB 后台保活与权限修复，始终可见不折叠。
            val bydAutostart = remember(context) { BootStart.bydAutostartIntent(context) }
            val isByd = remember(context) { AppUpdater.isBydHeadUnit(context) }
            if (bydAutostart != null) {
                BydAutostartRow { openFirstAvailable(listOf(bydAutostart, BootStart.appDetailsIntent(context))) }
            }
            // 0.3.52 改进 3：比亚迪 ADB 一键保活修复仅在 BYD 车机展示，非 BYD 精简固件自动隐藏。
            if (bydAutostart != null || isByd) {
                BydAdbRepairRow(
                    onRepaired = {
                        overlay = BootStart.canDrawOverlays(context)
                        notifications = notificationsGranted(context)
                        canInstallUnknownApps = AppUpdater.canInstallPackages(context)
                    },
                )
            }
            if (!enabled && !autoConnect) {
                return@SettingsFold
            }

            // 系统权限与自启动：所有必需权限已就绪时折叠为一行绿色就绪摘要；若有缺失则直接展开方便一键开启。
            val overlayRequired = BootStartPolicy.overlayRequired(Build.VERSION.SDK_INT)
            val unknownSourcesNeeded = BuildConfig.INCLUDE_UPDATER && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            val unknownStatus = AppUpdater.evaluateUnknownInstallStatus(
                sdkInt = Build.VERSION.SDK_INT,
                isByd = isByd,
                canRequestInstalls = canInstallUnknownApps,
            )
            val allPermissionsReady = (!overlayRequired || overlay) &&
                (!unknownSourcesNeeded || unknownStatus != AppUpdater.UnknownInstallStatus.MISSING)
            val permissionRows: @Composable () -> Unit = {
                if (settingsMatch(
                    SettingsItemSpec.OVERLAY_PERMISSION,
                    stringResource(R.string.settings_boot_overlay_title),
                    stringResource(R.string.settings_boot_overlay_granted),
                    stringResource(R.string.settings_boot_overlay_missing),
                    stringResource(R.string.settings_boot_overlay_missing_silent),
                )) IconGroupRow(iconSpec = SettingsItemSpec.OVERLAY_PERMISSION) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                RowTitle(stringResource(R.string.settings_boot_overlay_title))
                                when {
                                    !overlayRequired -> StatusBadge(stringResource(R.string.settings_boot_overlay_badge_none), BadgeTone.NEUTRAL)
                                    overlay -> StatusBadge(stringResource(R.string.settings_boot_overlay_badge_ok), BadgeTone.POSITIVE)
                                    else -> StatusBadge(stringResource(R.string.settings_boot_overlay_badge_missing), BadgeTone.WARN)
                                }
                            }
                            when {
                                !overlayRequired -> RowDescription(
                                    stringResource(R.string.settings_boot_overlay_not_needed, Build.VERSION.RELEASE),
                                    Modifier.padding(top = 4.dp),
                                )
                                overlay -> RowDescription(
                                    stringResource(R.string.settings_boot_overlay_granted),
                                    Modifier.padding(top = 4.dp),
                                )
                                else -> RowNote(
                                    stringResource(if (silent) R.string.settings_boot_overlay_missing_silent else R.string.settings_boot_overlay_missing),
                                )
                            }
                        }
                        if (overlayRequired && !overlay) {
                            Spacer(Modifier.width(12.dp))
                            ActionButton(
                                stringResource(R.string.settings_boot_overlay_action),
                                kind = ActionKind.PRIMARY,
                                onClick = {
                                    openFirstAvailable(listOf(BootStart.overlaySettingsIntent(context), BootStart.appDetailsIntent(context)))
                                },
                            )
                        }
                    }
                }
                if (unknownSourcesNeeded && settingsMatch(
                    SettingsItemSpec.INSTALL_UNKNOWN_PERMISSION,
                    stringResource(R.string.update_perm_title),
                    stringResource(R.string.update_perm_granted_hint),
                    stringResource(R.string.update_perm_byd_hint),
                    stringResource(R.string.update_perm_missing_hint),
                )) {
                    IconGroupRow(iconSpec = SettingsItemSpec.INSTALL_UNKNOWN_PERMISSION) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    RowTitle(stringResource(R.string.update_perm_title))
                                    if (canInstallUnknownApps) {
                                        StatusBadge(stringResource(R.string.update_perm_badge_ok), BadgeTone.POSITIVE)
                                    } else if (!isByd) {
                                        StatusBadge(stringResource(R.string.update_perm_badge_missing), BadgeTone.WARN)
                                    }
                                }
                                if (canInstallUnknownApps) {
                                    RowDescription(
                                        stringResource(R.string.update_perm_granted_hint),
                                        Modifier.padding(top = 4.dp),
                                    )
                                } else if (isByd) {
                                    RowDescription(
                                        stringResource(R.string.update_perm_byd_hint),
                                        Modifier.padding(top = 4.dp),
                                    )
                                } else {
                                    RowNote(stringResource(R.string.update_perm_missing_hint))
                                }
                            }
                            if (!canInstallUnknownApps) {
                                Spacer(Modifier.width(12.dp))
                                ActionButton(
                                    stringResource(if (isByd) R.string.settings_boot_open_app_settings else R.string.update_perm_action),
                                    kind = if (isByd) ActionKind.NORMAL else ActionKind.PRIMARY,
                                    onClick = { openFirstAvailable(AppUpdater.unknownSourcesIntents(context)) },
                                )
                            }
                        }
                    }
                }
                if (bydAutostart == null) {
                    ActionSettingRow(
                        title = stringResource(R.string.settings_boot_autostart_title),
                        summary = stringResource(R.string.settings_boot_autostart_note),
                        actionText = stringResource(R.string.settings_boot_open_app_settings),
                        iconSpec = SettingsItemSpec.SYSTEM_AUTOSTART,
                        onClick = { openFirstAvailable(listOf(BootStart.appDetailsIntent(context))) },
                    )
                }
            }
            if (allPermissionsReady) {
                ExpandableAdvancedSection(
                    title = stringResource(R.string.settings_boot_permissions_title),
                    summary = stringResource(R.string.settings_boot_permissions_ready),
                    badge = stringResource(R.string.settings_boot_permissions_badge_ready) to BadgeTone.POSITIVE,
                ) {
                    permissionRows()
                }
            } else {
                permissionRows()
            }
        }
    }
}

@Composable
internal fun LastBootDiagnosticRow() {
    val context = LocalContext.current
    val record = remember(context) { BootStart.lastRecord(context) }
    val title = stringResource(R.string.settings_boot_last_title)
    if (record != null && settingsMatch(SettingsItemSpec.DIAG_LAST_BOOT, title, "上次开机 开机诊断 启动记录")) {
        IconGroupRow(iconSpec = SettingsItemSpec.DIAG_LAST_BOOT, spacing = 4.dp) {
            RowTitle(title)
            RowDescription(lastBootText(record))
        }
    }
}

@Composable
private fun lastBootText(record: BootRecord): String {
    val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(record.atMillis))
    val kind = if (BootStartPolicy.isFreshBoot(record.sinceBootMillis)) {
        stringResource(R.string.settings_boot_fresh)
    } else {
        stringResource(R.string.settings_boot_resent, record.sinceBootMillis / 60_000)
    }
    val outcome = stringResource(
        when (record.outcome) {
            BootOutcome.PENDING -> R.string.settings_boot_outcome_pending
            BootOutcome.OPENED -> R.string.settings_boot_outcome_opened
            BootOutcome.COVERED -> R.string.settings_boot_outcome_covered
            BootOutcome.BLOCKED_NO_OVERLAY -> R.string.settings_boot_outcome_no_overlay
            BootOutcome.NOT_SHOWN -> R.string.settings_boot_outcome_not_shown
            BootOutcome.FAILED -> R.string.settings_boot_outcome_failed
            BootOutcome.SILENT_WIRED -> R.string.settings_boot_outcome_silent_wired
            BootOutcome.SILENT_WIRELESS -> R.string.settings_boot_outcome_silent_wireless
            BootOutcome.SILENT_STANDBY -> R.string.settings_boot_outcome_silent_standby
        },
    )
    return stringResource(R.string.settings_boot_last, time, kind, outcome)
}

/** 比亚迪车机的后台启动放行：说明 + 直接打开它的「选择禁止后台启动项」对话框。 */
@Composable
private fun BydAutostartRow(onOpen: () -> Unit) {
    ActionSettingRow(
        title = stringResource(R.string.settings_boot_byd_title),
        summary = stringResource(R.string.settings_boot_byd_note),
        actionText = stringResource(R.string.settings_boot_open_byd),
        iconSpec = SettingsItemSpec.BYD_AUTOSTART,
        actionKind = ActionKind.PRIMARY,
        onClick = onOpen,
    )
}

/** 比亚迪 / 车机一键本地 ADB 后台保活与系统权限授权修复 + 方向盘无障碍开关快捷入口。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BydAdbRepairRow(onRepaired: () -> Unit) {
    if (!settingsMatch(
        SettingsItemSpec.BYD_ADB_REPAIR,
        stringResource(R.string.settings_boot_adb_repair_title),
        stringResource(R.string.settings_boot_adb_repair_summary),
    )) return
    val context = LocalContext.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var pendingRepair by remember { mutableStateOf<Any?>(null) }
    val running = pendingRepair != null
    var repairTimedOut by remember { mutableStateOf(false) }
    LaunchedEffect(pendingRepair) {
        if (pendingRepair != null) {
            delay(120_000)
            pendingRepair = null
            repairTimedOut = true
            io.github.dongshull.caro.platform.log.Log.w("CarO-BydRepair", "等待后台授权修复结果超时")
        }
    }
    DisposableEffect(Unit) {
        onDispose { pendingRepair = null }
    }
    var report by remember { mutableStateOf<BydBootRepairController.RepairReport?>(null) }
    val copiedTip = stringResource(R.string.settings_boot_adb_repair_copied)
    val noA11yPageTip = stringResource(R.string.settings_boot_a11y_manual_tip)
    val serviceBound by CaroWheelKeyService.connected.collectAsStateWithLifecycle()
    var bindState by remember(context, serviceBound) { mutableStateOf(CaroWheelKeyService.queryBindState(context)) }
    var returnedFromA11y by remember { mutableStateOf(false) }

    // 从系统无障碍开关页返回时轮询复核真实 Bound 状态（Enabled ≠ Bound），最长覆盖 10 秒并避免重复累积任务。
    if (LocalSettingsQuery.current.isBlank()) DisposableEffect(context) {
        val owner = findLifecycleOwner(context)
        val pollDelays = longArrayOf(0L, 500L, 1_500L, 3_000L, 6_000L, 10_000L)
        val scheduled = ArrayList<Runnable>()
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                for (task in scheduled) mainHandler.removeCallbacks(task)
                scheduled.clear()
                for (delay in pollDelays) {
                    val task = Runnable { bindState = CaroWheelKeyService.queryBindState(context) }
                    scheduled += task
                    mainHandler.postDelayed(task, delay)
                }
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose {
            owner?.lifecycle?.removeObserver(observer)
            for (task in scheduled) mainHandler.removeCallbacks(task)
            scheduled.clear()
        }
    }

    val noteText = report?.let { r ->
        when (r.access) {
            AdbSwitchResult.DONE -> r.detail
            AdbSwitchResult.ADB_OFF -> stringResource(R.string.settings_boot_adb_repair_off)
            AdbSwitchResult.NOT_APPROVED -> stringResource(R.string.settings_boot_adb_repair_not_approved)
            AdbSwitchResult.TLS_ONLY -> stringResource(R.string.settings_boot_adb_repair_tls_only)
            else -> stringResource(R.string.settings_boot_adb_repair_failed)
        }
    }
    val showCopy = report != null && report?.access != AdbSwitchResult.DONE
    val a11yBadgeText = when (bindState) {
        CaroWheelKeyService.BindState.BOUND -> stringResource(R.string.settings_boot_a11y_badge_bound)
        CaroWheelKeyService.BindState.ENABLED_NOT_BOUND -> stringResource(R.string.settings_boot_a11y_badge_stale)
        CaroWheelKeyService.BindState.DISABLED -> stringResource(R.string.settings_boot_a11y_badge_unbound)
    }
    val a11yBadgeTone = when (bindState) {
        CaroWheelKeyService.BindState.BOUND -> BadgeTone.POSITIVE
        CaroWheelKeyService.BindState.ENABLED_NOT_BOUND -> BadgeTone.WARN
        CaroWheelKeyService.BindState.DISABLED -> BadgeTone.NEUTRAL
    }

    IconGroupRow(iconSpec = SettingsItemSpec.BYD_ADB_REPAIR, spacing = 8.dp) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RowTitle(
                text = stringResource(R.string.settings_boot_adb_repair_title),
                modifier = Modifier.weight(1f, fill = false),
            )
            StatusBadge(text = a11yBadgeText, tone = a11yBadgeTone)
        }
        RowDescription(stringResource(R.string.settings_boot_adb_repair_summary))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (showCopy) {
                ActionButton(
                    stringResource(R.string.settings_boot_adb_repair_copy),
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(
                            ClipData.newPlainText("CarO ADB", BydBootRepairController.manualShellCommand(context.packageName)),
                        )
                        Toast.makeText(context, copiedTip, Toast.LENGTH_SHORT).show()
                    },
                )
            }
            ActionButton(
                text = stringResource(R.string.settings_boot_a11y_action),
                kind = if (bindState == CaroWheelKeyService.BindState.BOUND) ActionKind.NORMAL else ActionKind.PRIMARY,
                onClick = {
                    returnedFromA11y = true
                    if (!CaroWheelKeyService.openAccessibilitySettings(context)) {
                        Toast.makeText(context, noA11yPageTip, Toast.LENGTH_LONG).show()
                    }
                },
            )
            ActionButton(
                text = stringResource(
                    if (running) R.string.settings_boot_adb_repair_running else R.string.settings_boot_adb_repair_action,
                ),
                kind = ActionKind.NORMAL,
                enabled = !running,
                onClick = {
                    val request = Any()
                    pendingRepair = request
                    repairTimedOut = false
                    report = null
                    BydBootRepairController.runRepair(context) { res ->
                        mainHandler.post {
                            if (pendingRepair !== request) return@post
                            pendingRepair = null
                            report = res
                            bindState = CaroWheelKeyService.queryBindState(context)
                            if (res.access == AdbSwitchResult.DONE) onRepaired()
                        }
                    }
                },
            )
        }
        if (bindState == CaroWheelKeyService.BindState.ENABLED_NOT_BOUND) {
            RowNote(stringResource(R.string.settings_boot_a11y_stale_note), warn = true)
        } else if (returnedFromA11y && bindState == CaroWheelKeyService.BindState.DISABLED) {
            RowNote(stringResource(R.string.settings_boot_a11y_unbound_note), warn = true)
        }
        if (repairTimedOut) {
            RowNote(stringResource(R.string.settings_boot_adb_repair_timeout), warn = true)
        } else if (!noteText.isNullOrBlank()) {
            RowNote(noteText, warn = report?.allOk != true)
        }
    }
}

/** 能显示通知：安卓 13 以前不用申请。 */
private fun notificationsGranted(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

/**
 * 本应用的通知设置页（安卓 8.0 起有；车机没有这一页时退到应用详情页）。只在安卓 13 起缺通知权限时用到；
 * 动作名、参数名直接写字符串：常量只在新版本 SDK 里有，值本身只是字符串。
 */
private fun notificationSettingsIntent(context: Context): Intent =
    Intent("android.settings.APP_NOTIFICATION_SETTINGS").putExtra("android.provider.extra.APP_PACKAGE", context.packageName)

/** 直接写权限名：常量只在新版本 SDK 里有，值本身只是字符串。 */
private const val POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"

internal tailrec fun findLifecycleOwner(context: Context): LifecycleOwner? = when (context) {
    is LifecycleOwner -> context
    is ContextWrapper -> findLifecycleOwner(context.baseContext)
    else -> null
}
