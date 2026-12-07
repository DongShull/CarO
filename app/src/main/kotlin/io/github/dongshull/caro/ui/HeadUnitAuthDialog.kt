package io.github.dongshull.caro.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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

/**
 * 首次启动及设置页可随时复检的「车机功能授权检测」引导弹窗（0.3.50 第八章升级版）：
 * - 清晰逐项列出核心权限 + 可选增强通道（本机无线 ADB 一次配对 / `WRITE_SECURE_SETTINGS` 命令复制）；
 * - 遵循 Android 安全边界（一次人工授权，后续全自动，不私自绕过系统弹窗）；
 * - 支持底部「一键授权常规权限」批量申请、每项独立授权/配对/复制命令，返回时实时刷新结果。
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
    val noPageTip = stringResource(R.string.settings_boot_no_settings_page)
    val noA11yTip = stringResource(R.string.settings_boot_a11y_manual_tip)

    val launchItemAction: (HeadUnitAuthItem) -> Unit = { item ->
        when (item.id) {
            AuthItemId.OVERLAY -> {
                val opened = listOf(
                    BootStart.overlaySettingsIntent(context),
                    BootStart.appDetailsIntent(context),
                ).any { intent ->
                    try {
                        context.startActivity(intent)
                        true
                    } catch (_: ActivityNotFoundException) {
                        false
                    } catch (_: SecurityException) {
                        false
                    }
                }
                if (!opened) Toast.makeText(context, noPageTip, Toast.LENGTH_LONG).show()
            }
            AuthItemId.ACCESSIBILITY -> {
                if (!CaroWheelKeyService.openAccessibilitySettings(context)) {
                    Toast.makeText(context, noA11yTip, Toast.LENGTH_LONG).show()
                }
            }
            AuthItemId.ADB_PAIRING -> {
                val mgr = app?.localAdbManager
                if (mgr == null) {
                    Toast.makeText(context, "本机 ADB 服务未就绪", Toast.LENGTH_SHORT).show()
                } else {
                    val rekey = adbAuth.state == AdbAuthState.KEY_STALE
                    Toast.makeText(context, "已发起本机 ADB 配对，请在车机弹窗勾选「一律允许」", Toast.LENGTH_LONG).show()
                    mgr.requestAuthorization(
                        rekeyFirst = rekey,
                        reason = "首次启动授权向导",
                    ) { _, message ->
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            AuthItemId.WRITE_SECURE_SETTINGS -> {
                val cmd = item.copyCommand
                if (!cmd.isNullOrBlank()) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("CarO WRITE_SECURE_SETTINGS", cmd))
                    Toast.makeText(context, "已复制命令，在电脑终端执行一次即可永久生效", Toast.LENGTH_LONG).show()
                }
            }
            else -> {
                if (item.runtimePermissions.isNotEmpty()) {
                    permissionLauncher.launch(item.runtimePermissions.toTypedArray())
                }
            }
        }
    }

    val missingRuntime = report.allMissingRuntimePermissions
    DialogCard(
        title = "车机功能授权检测",
        onDismiss = onDismiss,
        dismissOnClickOutside = false,
        buttons = {
            if (missingRuntime.isNotEmpty()) {
                ActionButton(
                    text = "一键授权常规权限",
                    kind = ActionKind.PRIMARY,
                    onClick = { permissionLauncher.launch(missingRuntime.toTypedArray()) },
                )
            }
            ActionButton(
                text = if (report.allRequiredGranted) "核心已就绪，开始使用" else "稍后设置",
                kind = if (report.allRequiredGranted) ActionKind.PRIMARY else ActionKind.NORMAL,
                onClick = onDismiss,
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
                        text = if (report.allGranted) {
                            "全部 ${report.totalCount} 项核心与增强功能均已授权"
                        } else if (report.allRequiredGranted) {
                            "核心 ${report.requiredCount} 项均已授权 · 可选增强项可按需配置"
                        } else {
                            "核心已授权 ${report.requiredGrantedCount} / ${report.requiredCount} 项 · 还有 ${report.requiredMissingCount} 项未授权"
                        },
                        style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                        color = summaryFg,
                    )
                    Text(
                        text = if (report.allRequiredGranted) {
                            "无线连接、通话语音、GPS 转发、方向盘按键与后台弹出均已就绪；一次人工授权后后续全自动运行。"
                        } else {
                            "全部核心项授权后可获得完整车机体验；Android 系统安全边界下需首次人工确认一次，完成后后续全自动运行。"
                        },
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
                    )
                }
            }
        }
    }
}

@Composable
private fun AuthCheckItemCard(
    item: HeadUnitAuthItem,
    adbAuth: AdbAuthSnapshot,
    compact: Boolean,
    onAction: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val badgeBg = when {
        item.state == AuthItemState.GRANTED -> Palette.PositiveBackground
        item.state == AuthItemState.NEEDS_REBIND -> Palette.WarnBackground
        item.optional -> Palette.Button
        else -> Palette.Button
    }
    val badgeFg = when {
        item.state == AuthItemState.GRANTED -> Palette.Positive
        item.state == AuthItemState.NEEDS_REBIND -> Palette.Warn
        item.optional -> Palette.Text2
        else -> Palette.Warn
    }
    val badgeText = when {
        item.state == AuthItemState.GRANTED -> "已授权"
        item.state == AuthItemState.NEEDS_REBIND -> "需重开"
        item.id == AuthItemId.ADB_PAIRING && adbAuth.state == AdbAuthState.WAITING_APPROVAL ->
            "等待确认 ${adbAuth.waitingRemainingSec}s"
        item.optional -> "可选"
        else -> "未授权"
    }
    val actionText = when (item.id) {
        AuthItemId.OVERLAY, AuthItemId.ACCESSIBILITY ->
            if (item.state == AuthItemState.NEEDS_REBIND) "去重开" else "去开启"
        AuthItemId.ADB_PAIRING -> when (adbAuth.state) {
            AdbAuthState.WAITING_APPROVAL -> "重新弹窗"
            AdbAuthState.KEY_STALE -> "重配钥匙"
            else -> "一键配对"
        }
        AuthItemId.WRITE_SECURE_SETTINGS -> "复制命令"
        else -> "去授权"
    }

    Row(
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
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = item.title,
                    style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                    color = Palette.Text,
                )
                Text(
                    text = badgeText,
                    style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
                    color = badgeFg,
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
            val cmd = item.copyCommand
            if (!item.isGranted && !cmd.isNullOrBlank()) {
                Text(
                    text = cmd,
                    color = Palette.Text2,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Palette.Button)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
        if (!item.isGranted) {
            ActionButton(
                text = actionText,
                kind = if (item.optional) ActionKind.NORMAL else ActionKind.ACTIVE,
                onClick = onAction,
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
                RowTitle("车机功能授权检测")
                Text(
                    text = if (report.allGranted) {
                        "全部 ${report.totalCount} 项核心与增强功能均已授权，完整体验已就绪"
                    } else if (report.allRequiredGranted) {
                        "核心 ${report.requiredCount} 项均已授权（另有可选 ADB/增强项可按需配置）"
                    } else {
                        "核心已授权 ${report.requiredGrantedCount} / ${report.requiredCount} 项，还有 ${report.requiredMissingCount} 项未授权（全部授权解锁完整体验）"
                    },
                    style = UiType.rowSummary(compact),
                    color = if (report.allRequiredGranted) Palette.Positive else Palette.Warn,
                )
            }
            ActionButton(
                text = if (report.allRequiredGranted) "查看清单" else "立即检测授权",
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
