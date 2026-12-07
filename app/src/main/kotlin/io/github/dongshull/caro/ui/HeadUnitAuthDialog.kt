package io.github.dongshull.caro.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.adb.AdbAuthSnapshot
import io.github.dongshull.caro.adb.AdbAuthState
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.startup.AuthItemId
import io.github.dongshull.caro.startup.AuthItemState
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.startup.HeadUnitAuthChecker
import io.github.dongshull.caro.startup.HeadUnitAuthItem
import io.github.dongshull.caro.update.AppUpdater
import io.github.dongshull.caro.wifi.AdbSwitchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 首次启动及设置页可随时复检的「车机功能授权检测」引导弹窗（0.3.51 改进 1 / 2 / 4 / 7）：
 * - 核心权限 + 安装未知应用（比亚迪自动放行）+ 本机无线 ADB 一次配对 + `WRITE_SECURE_SETTINGS` 命令复制/本机 ADB 自授；
 * - 检测到 `WRITE_SECURE_SETTINGS` 授予后自动校验并立即尝试静默写回无障碍列表，监听 `CaroWheelKeyService.connected` 反馈「授权链路全部就绪」；
 * - 全部 UI 文案统一走 `strings_auth.xml` 资源体系，退出时移交全权限看门狗长期守护。
 */
@Composable
internal fun HeadUnitAuthDialog(
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val app = context.applicationContext as? CaroApp
    val a11yConnected by CaroWheelKeyService.connected.collectAsState()
    val adbAuth by (app?.localAdbManager?.authSnapshot?.collectAsState()
        ?: remember { mutableStateOf(AdbAuthSnapshot()) })
    var refreshTick by remember { mutableIntStateOf(0) }
    var selfWriteVerified by remember { mutableStateOf(false) }
    var chainReadyToastShown by remember { mutableStateOf(false) }
    var showA11yManualGuide by remember { mutableStateOf(false) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    DisposableEffect(context) {
        val owner = findLifecycleOwner(context)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick++
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val denied = results.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            Log.i("CarO-AuthGuide", "授权引导有未允许项：${denied.joinToString("、") { it.substringAfterLast('.') }}")
        }
        refreshTick++
    }

    val report = remember(context, a11yConnected, adbAuth.state, refreshTick) {
        HeadUnitAuthChecker.inspect(context, adbStateOverride = adbAuth.state)
    }
    val writeSecureGranted = remember(context, refreshTick) {
        ContextCompat.checkSelfPermission(
            context.applicationContext,
            Manifest.permission.WRITE_SECURE_SETTINGS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    // 改进 1：检测到 WRITE_SECURE_SETTINGS 已授予后立即校验并自写一次无障碍启用列表，监听绑定回调反馈「授权链路全部就绪」。
    LaunchedEffect(writeSecureGranted, a11yConnected) {
        if (writeSecureGranted && !a11yConnected && !selfWriteVerified) {
            selfWriteVerified = true
            val res = withContext(Dispatchers.IO) {
                CaroWheelKeyService.trySelfWriteEnabledList(context, "授权向导验证")
            }
            if (res == CaroWheelKeyService.SelfWriteResult.WRITTEN) {
                refreshTick++
            }
        }
        if (writeSecureGranted && a11yConnected && !chainReadyToastShown) {
            chainReadyToastShown = true
            Toast.makeText(context, context.getString(R.string.auth_chain_ready_toast), Toast.LENGTH_LONG).show()
        }
    }

    val noPageTip = stringResource(R.string.settings_boot_no_settings_page)
    val permOpenFailedTip = stringResource(R.string.update_perm_open_failed)
    val locationOpenFailedTip = stringResource(R.string.auth_location_open_failed)

    val openFirstIntent: (List<Intent>, String) -> Unit = { intents, failMsg ->
        val opened = intents.any { intent ->
            try {
                context.startActivity(intent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
        if (!opened) Toast.makeText(context, failMsg, Toast.LENGTH_LONG).show()
    }

    val launchItemAction: (HeadUnitAuthItem) -> Unit = { item ->
        when (item.id) {
            AuthItemId.LOCATION -> {
                if (item.needsLocationSwitch) {
                    openFirstIntent(
                        listOf(
                            Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        ),
                        locationOpenFailedTip,
                    )
                } else if (item.runtimePermissions.isNotEmpty()) {
                    permissionLauncher.launch(item.runtimePermissions.toTypedArray())
                }
            }
            AuthItemId.OVERLAY -> {
                openFirstIntent(
                    listOf(BootStart.overlaySettingsIntent(context), BootStart.appDetailsIntent(context)),
                    noPageTip,
                )
            }
            AuthItemId.UNKNOWN_APPS -> {
                openFirstIntent(AppUpdater.unknownSourcesIntents(context), permOpenFailedTip)
            }
            AuthItemId.ACCESSIBILITY -> {
                if (!CaroWheelKeyService.openAccessibilitySettings(context)) {
                    showA11yManualGuide = true
                }
            }
            AuthItemId.PRIVATE_SPACE -> {
                openFirstIntent(
                    listOf(
                        Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        BootStart.appDetailsIntent(context),
                    ),
                    noPageTip,
                )
            }
            AuthItemId.ADB_PAIRING -> {
                val mgr = app?.localAdbManager
                if (mgr == null) {
                    Toast.makeText(context, context.getString(R.string.auth_adb_not_ready_toast), Toast.LENGTH_SHORT).show()
                } else {
                    val rekey = adbAuth.state == AdbAuthState.KEY_STALE
                    Toast.makeText(context, context.getString(R.string.auth_adb_pair_started_toast), Toast.LENGTH_LONG).show()
                    mgr.requestAuthorization(
                        rekeyFirst = rekey,
                        reason = "首次启动授权向导",
                    ) { _, message ->
                        mainHandler.post {
                            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                            refreshTick++
                        }
                    }
                }
            }
            AuthItemId.WRITE_SECURE_SETTINGS -> {
                val cmd = item.copyCommand
                if (!cmd.isNullOrBlank()) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("CarO WRITE_SECURE_SETTINGS", cmd))
                    val mgr = app?.localAdbManager
                    if (mgr != null && adbAuth.state == AdbAuthState.APPROVED) {
                        mgr.runSilentShellAsync(cmd, "向导自动授予 WRITE_SECURE_SETTINGS") { res, _ ->
                            mainHandler.post {
                                val grantedNow = ContextCompat.checkSelfPermission(
                                    context.applicationContext,
                                    Manifest.permission.WRITE_SECURE_SETTINGS,
                                ) == PackageManager.PERMISSION_GRANTED
                                if (res == AdbSwitchResult.DONE && grantedNow) {
                                    selfWriteVerified = false
                                    refreshTick++
                                    Toast.makeText(context, context.getString(R.string.auth_adb_granted_toast), Toast.LENGTH_LONG).show()
                                } else {
                                    Toast.makeText(context, context.getString(R.string.auth_copy_cmd_toast), Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    } else {
                        Toast.makeText(context, context.getString(R.string.auth_copy_cmd_toast), Toast.LENGTH_LONG).show()
                    }
                }
            }
            else -> {
                if (item.runtimePermissions.isNotEmpty()) {
                    permissionLauncher.launch(item.runtimePermissions.toTypedArray())
                }
            }
        }
    }

    val finishAndHandoff: () -> Unit = {
        app?.permissionWatchdog?.triggerNow("授权向导完成")
        onDismiss()
    }

    val missingRuntime = report.allMissingRuntimePermissions
    DialogCard(
        title = stringResource(R.string.auth_dialog_title),
        onDismiss = finishAndHandoff,
        dismissOnClickOutside = false,
        buttons = {
            if (missingRuntime.isNotEmpty()) {
                ActionButton(
                    text = stringResource(R.string.auth_action_grant_all_runtime),
                    kind = ActionKind.PRIMARY,
                    onClick = { permissionLauncher.launch(missingRuntime.toTypedArray()) },
                )
            }
            ActionButton(
                text = stringResource(if (report.allRequiredGranted) R.string.auth_action_ready_start else R.string.auth_action_later),
                kind = if (report.allRequiredGranted) ActionKind.PRIMARY else ActionKind.NORMAL,
                onClick = finishAndHandoff,
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val summaryShape = RoundedCornerShape(12.dp)
            val summaryBg = if (report.allRequiredGranted) Palette.PositiveBackground else Palette.WarnBackground
            val summaryBorder = if (report.allRequiredGranted) Palette.PositiveBorder else Palette.WarnBorder
            val summaryFg = if (report.allRequiredGranted) Palette.Positive else Palette.Warn
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(summaryShape)
                    .background(summaryBg)
                    .border(1.dp, summaryBorder, summaryShape)
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = if (report.allRequiredGranted) Glyphs.Check else Glyphs.Alert,
                    contentDescription = null,
                    tint = summaryFg,
                    modifier = Modifier.size(18.dp),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = when {
                            report.allGranted && report.unsupportedCount > 0 -> stringResource(
                                R.string.auth_summary_all_supported_granted,
                                report.grantedCount,
                                report.unsupportedCount,
                            )
                            report.allGranted -> stringResource(R.string.auth_summary_all_granted, report.totalCount)
                            report.allRequiredGranted -> stringResource(R.string.auth_summary_required_granted, report.requiredCount)
                            else -> stringResource(
                                R.string.auth_summary_missing,
                                report.requiredGrantedCount,
                                report.requiredCount,
                                report.requiredMissingCount,
                            )
                        },
                        style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                        color = summaryFg,
                    )
                    Text(
                        text = stringResource(
                            if (report.allRequiredGranted) R.string.auth_summary_desc_ready else R.string.auth_summary_desc_missing,
                        ),
                        style = UiType.footer(true),
                        color = Palette.Text2,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (item in report.items) {
                    AuthCheckItemCard(
                        item = item,
                        adbAuth = adbAuth,
                        compact = compact,
                        onAction = { launchItemAction(item) },
                        onOpenAppDetails = {
                            openFirstIntent(listOf(BootStart.appDetailsIntent(context)), noPageTip)
                        },
                    )
                }
            }
        }
    }

    if (showA11yManualGuide) {
        DialogCard(
            title = stringResource(R.string.auth_a11y_manual_guide_title),
            onDismiss = { showA11yManualGuide = false },
            buttons = {
                ActionButton(
                    text = stringResource(R.string.action_close),
                    onClick = { showA11yManualGuide = false },
                )
                ActionButton(
                    text = stringResource(R.string.auth_action_open_system_settings),
                    kind = ActionKind.PRIMARY,
                    onClick = {
                        showA11yManualGuide = false
                        openFirstIntent(
                            listOf(
                                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                BootStart.appDetailsIntent(context),
                            ),
                            noPageTip,
                        )
                    },
                )
            },
        ) {
            DialogText(stringResource(R.string.auth_a11y_manual_guide_body), color = Palette.Text2)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AuthCheckItemCard(
    item: HeadUnitAuthItem,
    adbAuth: AdbAuthSnapshot,
    compact: Boolean,
    onAction: () -> Unit,
    onOpenAppDetails: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val badgeBg = when {
        item.state == AuthItemState.GRANTED -> Palette.PositiveBackground
        item.state == AuthItemState.NEEDS_REBIND -> Palette.WarnBackground
        else -> Palette.Button
    }
    val badgeFg = when {
        item.state == AuthItemState.GRANTED -> Palette.Positive
        item.state == AuthItemState.NEEDS_REBIND -> Palette.Warn
        item.state == AuthItemState.UNSUPPORTED -> Palette.Muted
        item.optional -> Palette.Text2
        else -> Palette.Warn
    }
    val badgeText = when {
        item.state == AuthItemState.GRANTED -> stringResource(R.string.auth_badge_granted)
        item.state == AuthItemState.UNSUPPORTED -> stringResource(R.string.auth_badge_unsupported)
        item.state == AuthItemState.NEEDS_REBIND -> stringResource(R.string.auth_badge_needs_rebind)
        item.id == AuthItemId.ADB_PAIRING && adbAuth.state == AdbAuthState.WAITING_APPROVAL ->
            stringResource(R.string.auth_badge_waiting, adbAuth.waitingRemainingSec)
        item.optional -> stringResource(R.string.auth_badge_optional)
        else -> stringResource(R.string.auth_badge_missing)
    }
    val actionText = when {
        item.id == AuthItemId.LOCATION && item.needsLocationSwitch ->
            stringResource(R.string.auth_action_open_location)
        item.id == AuthItemId.PRIVATE_SPACE ->
            stringResource(R.string.auth_action_open_system_settings)
        item.id == AuthItemId.OVERLAY || item.id == AuthItemId.UNKNOWN_APPS || item.id == AuthItemId.ACCESSIBILITY ->
            stringResource(if (item.state == AuthItemState.NEEDS_REBIND) R.string.auth_action_reopen else R.string.auth_action_open_settings)
        item.id == AuthItemId.ADB_PAIRING -> when (adbAuth.state) {
            AdbAuthState.WAITING_APPROVAL -> stringResource(R.string.auth_action_adb_reprompt)
            AdbAuthState.KEY_STALE -> stringResource(R.string.auth_action_adb_rekey)
            else -> stringResource(R.string.auth_action_adb_pair)
        }
        item.id == AuthItemId.WRITE_SECURE_SETTINGS -> stringResource(
            if (adbAuth.state == AdbAuthState.APPROVED) R.string.auth_action_adb_grant_and_copy else R.string.auth_action_copy_cmd,
        )
        else -> stringResource(R.string.auth_action_grant)
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Palette.Card)
            .border(
                1.dp,
                if (item.isGranted) Palette.PositiveBorder else Palette.CardBorder,
                shape,
            )
            .padding(horizontal = 13.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(badgeBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (item.isGranted) Glyphs.Check else Glyphs.Alert,
                    contentDescription = badgeText,
                    tint = badgeFg,
                    modifier = Modifier.size(14.dp),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = item.title,
                        style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                        color = Palette.Text,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Text(
                        text = badgeText,
                        style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
                        color = badgeFg,
                        maxLines = 1,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(badgeBg)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                Text(
                    text = item.summary,
                    style = UiType.footer(true),
                    color = Palette.Muted,
                )
            }
            if (!item.isResolved) {
                ActionButton(
                    text = actionText,
                    kind = if (item.optional) ActionKind.NORMAL else ActionKind.ACTIVE,
                    onClick = onAction,
                )
            }
        }
        if (item.needsRestrictedSettingsHint && !item.isResolved) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ActionButton(
                    text = stringResource(R.string.auth_action_restricted_guide),
                    kind = ActionKind.NORMAL,
                    onClick = onOpenAppDetails,
                )
            }
        }
        val cmd = item.copyCommand
        if (!item.isResolved && !cmd.isNullOrBlank()) {
            Text(
                text = cmd,
                color = Palette.Text2,
                fontSize = 12.5.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .background(Palette.Button)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
}

/** 设置页「连接」顶部常驻入口：随时查看车机核心功能授权进度，一键弹出完整授权检测清单。 */
@Composable
internal fun HeadUnitAuthCheckSettingRow() {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val app = context.applicationContext as? CaroApp
    val a11yConnected by CaroWheelKeyService.connected.collectAsState()
    val adbAuth by (app?.localAdbManager?.authSnapshot?.collectAsState()
        ?: remember { mutableStateOf(AdbAuthSnapshot()) })
    var refreshTick by remember { mutableIntStateOf(0) }
    var showDialog by remember { mutableStateOf(false) }

    DisposableEffect(context) {
        val owner = findLifecycleOwner(context)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick++
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    val report = remember(context, a11yConnected, adbAuth.state, refreshTick) {
        HeadUnitAuthChecker.inspect(context, adbStateOverride = adbAuth.state)
    }

    GroupRow(spacing = 6.dp) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                RowTitle(stringResource(R.string.auth_setting_row_title))
                Text(
                    text = when {
                        report.allGranted && report.unsupportedCount > 0 -> stringResource(
                            R.string.auth_setting_row_supported_ok,
                            report.grantedCount,
                            report.unsupportedCount,
                        )
                        report.allGranted -> stringResource(R.string.auth_setting_row_all_ok, report.totalCount)
                        report.allRequiredGranted -> stringResource(R.string.auth_setting_row_req_ok, report.requiredCount)
                        else -> stringResource(
                            R.string.auth_setting_row_missing,
                            report.requiredGrantedCount,
                            report.requiredCount,
                            report.requiredMissingCount,
                        )
                    },
                    style = UiType.rowSummary(compact),
                    color = if (report.allRequiredGranted) Palette.Positive else Palette.Warn,
                )
            }
            ActionButton(
                text = stringResource(if (report.allRequiredGranted) R.string.auth_setting_row_view else R.string.auth_setting_row_check),
                kind = if (report.allRequiredGranted) ActionKind.NORMAL else ActionKind.PRIMARY,
                onClick = { showDialog = true },
            )
        }
    }

    if (showDialog) {
        HeadUnitAuthDialog(
            onDismiss = {
                showDialog = false
                refreshTick++
            },
        )
    }
}

