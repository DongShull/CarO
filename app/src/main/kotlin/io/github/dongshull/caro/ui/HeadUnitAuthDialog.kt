package io.github.dongshull.caro.ui

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.dongshull.caro.R
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.startup.AuthItemId
import io.github.dongshull.caro.startup.AuthItemState
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.startup.HeadUnitAuthChecker
import io.github.dongshull.caro.startup.HeadUnitAuthItem

/**
 * 首次启动及设置页可随时复检的「车机功能授权检测」引导弹窗：
 * - 清晰逐项列出每一项车机功能授权的实时状态（已授权 / 未授权 / 需重开），明确提示全部授权后才能获得完整体验；
 * - 支持底部「一键授权常规权限」批量申请，以及每项独立的一键授权/跳转系统设置页；
 * - 从系统悬浮窗/无障碍设置返回或系统权限弹窗结束时实时自动刷新检测结果。
 */
@Composable
internal fun HeadUnitAuthDialog(
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val a11yConnected by CaroWheelKeyService.connected.collectAsState()
    var refreshTick by remember { mutableIntStateOf(0) }
    var lastRequestDenied by remember { mutableStateOf(false) }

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
        lastRequestDenied = denied.isNotEmpty()
        if (denied.isNotEmpty()) {
            Log.i("CarO-AuthGuide", "授权引导有未允许项：${denied.joinToString("、") { it.substringAfterLast('.') }}")
        }
        refreshTick++
    }

    val report = remember(context, a11yConnected, refreshTick) {
        HeadUnitAuthChecker.inspect(context)
    }
    val noPageTip = stringResource(R.string.settings_boot_no_settings_page)
    val noA11yTip = stringResource(R.string.settings_boot_a11y_manual_tip)
    val openAppSettings: () -> Unit = {
        val opened = try {
            context.startActivity(BootStart.appDetailsIntent(context))
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (!opened) Toast.makeText(context, noPageTip, Toast.LENGTH_LONG).show()
    }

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
            if (!report.allGranted) {
                ActionButton(
                    text = "稍后设置",
                    onClick = onDismiss,
                )
            }
            if (missingRuntime.isNotEmpty()) {
                ActionButton(
                    text = "一键授权常规权限",
                    kind = ActionKind.PRIMARY,
                    onClick = { permissionLauncher.launch(missingRuntime.toTypedArray()) },
                )
            }
            if (report.allGranted) {
                ActionButton(
                    text = "全部就绪，开始使用",
                    kind = ActionKind.PRIMARY,
                    onClick = onDismiss,
                )
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val summaryShape = RoundedCornerShape(12.dp)
            val summaryBg = if (report.allGranted) Palette.PositiveBackground else Palette.WarnBackground
            val summaryBorder = if (report.allGranted) Palette.PositiveBorder else Palette.WarnBorder
            val summaryFg = if (report.allGranted) Palette.Positive else Palette.Warn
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
                    imageVector = if (report.allGranted) Glyphs.Check else Glyphs.Alert,
                    contentDescription = null,
                    tint = summaryFg,
                    modifier = Modifier.size(18.dp),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = if (report.allGranted) {
                            "全部 ${report.totalCount} 项车机核心功能均已授权"
                        } else {
                            "已授权 ${report.grantedCount} / ${report.totalCount} 项 · 还有 ${report.missingCount} 项未授权"
                        },
                        style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                        color = summaryFg,
                    )
                    Text(
                        text = if (report.allGranted) {
                            "已解锁 CarO 完整车机体验：无线连接、通话语音、GPS 转发、方向盘按键与后台自动弹出画面均已就绪。"
                        } else {
                            "需要全部授权才能实现完整车机体验（含无线 HiCar/CarPlay、语音通话、方向盘按键及自动弹出画面）。未授权项可点右侧按钮一键授权，悬浮窗与无障碍会直接深链接跳转系统设置页。"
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
                        compact = compact,
                        onAction = { launchItemAction(item) },
                    )
                }
            }
            if (lastRequestDenied) {
                val hintShape = RoundedCornerShape(12.dp)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(hintShape)
                        .background(Palette.Button)
                        .border(1.dp, Palette.CardBorder, hintShape)
                        .padding(horizontal = 13.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "刚才有权限未允许？若系统不再弹出授权框，可到车机系统设置中手动开启 CarO 权限。",
                        style = UiType.footer(true),
                        color = Palette.Text2,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(4.dp))
                    ActionButton(
                        text = "打开系统设置",
                        kind = ActionKind.NORMAL,
                        onClick = openAppSettings,
                    )
                }
            }
        }
    }
}

@Composable
private fun AuthCheckItemCard(
    item: HeadUnitAuthItem,
    compact: Boolean,
    onAction: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val badgeBg = when (item.state) {
        AuthItemState.GRANTED -> Palette.PositiveBackground
        AuthItemState.NEEDS_REBIND -> Palette.WarnBackground
        AuthItemState.MISSING -> Palette.Button
    }
    val badgeFg = when (item.state) {
        AuthItemState.GRANTED -> Palette.Positive
        AuthItemState.NEEDS_REBIND -> Palette.Warn
        AuthItemState.MISSING -> Palette.Warn
    }
    val badgeText = when (item.state) {
        AuthItemState.GRANTED -> "已授权"
        AuthItemState.NEEDS_REBIND -> "需重开"
        AuthItemState.MISSING -> "未授权"
    }
    val actionText = when (item.id) {
        AuthItemId.OVERLAY, AuthItemId.ACCESSIBILITY ->
            if (item.state == AuthItemState.NEEDS_REBIND) "去重开" else "去开启"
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
        }
        if (!item.isGranted) {
            ActionButton(
                text = actionText,
                kind = ActionKind.ACTIVE,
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
    val a11yConnected by CaroWheelKeyService.connected.collectAsState()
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

    val report = remember(context, a11yConnected, refreshTick) {
        HeadUnitAuthChecker.inspect(context)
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
                        "全部 ${report.totalCount} 项核心功能均已授权，完整体验已就绪"
                    } else {
                        "已授权 ${report.grantedCount} / ${report.totalCount} 项，还有 ${report.missingCount} 项未授权（全部授权解锁完整体验）"
                    },
                    style = UiType.rowSummary(compact),
                    color = if (report.allGranted) Palette.Positive else Palette.Warn,
                )
            }
            ActionButton(
                text = if (report.allGranted) "查看清单" else "立即检测授权",
                kind = if (report.allGranted) ActionKind.NORMAL else ActionKind.PRIMARY,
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
