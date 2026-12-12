package io.github.dongshull.caro.ui

import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.ManualStopGuard
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.settings.MediaKeyPreferences
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.startup.BootStartPolicy
import io.github.dongshull.caro.startup.PermissionWatchdogPolicy
import io.github.dongshull.caro.wireless.WirelessPermissions

/**
 * 设置页顶部统一授权状态横幅：
 * 聚合检测「方向盘无障碍（真实 Bound）」「悬浮窗权限」「无线蓝牙/附近设备权限」三类核心授权；
 * 仅在有实际缺失项时弹出醒目黄色提醒并提供一键直达修复入口，全部就绪时自动隐身零噪声。
 */
@Composable
internal fun SettingsAuthStatusBanner(
    wireless: WirelessSettingsState,
    onJumpAutomation: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val a11yState = rememberAccessibilityBindState()
    val manualStop by ManualStopGuard.state.collectAsStateWithLifecycle()
    val manualSuppressed = remember(context, manualStop.suppressed) {
        ManualStopGuard.ensureLoaded(context).suppressed
    }
    val watchdogFlow = remember(context) {
        (context.applicationContext as? CaroApp)?.permissionWatchdog?.a11yState
    }
    val watchdogA11yState = watchdogFlow?.collectAsStateWithLifecycle()?.value
        ?: PermissionWatchdogPolicy.A11yWatchdogState.HEALTHY
    var refreshTick by remember { mutableIntStateOf(0) }
    var showAuthDialog by remember { mutableStateOf(false) }

    val btPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        refreshTick++
        if (results.isEmpty() || results.values.any { !it }) {
            // 若权限被永久拒绝导致系统未弹框，打开完整授权清单便于直达系统详情页。
            showAuthDialog = true
        }
    }

    DisposableEffect(context) {
        val owner = findLifecycleOwner(context)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick++
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    val keyPrefs = remember(context, refreshTick) { MediaKeyPreferences(context) }
    val needsA11y = keyPrefs.enabled || keyPrefs.voiceKeysEnabled || keyPrefs.callKeysEnabled ||
        keyPrefs.blockCarVoiceDuringProjection || (wireless.bluetoothSilentMode && !wireless.wiredOnly)
    val a11yMissing = a11yState == CaroWheelKeyService.BindState.ENABLED_NOT_BOUND ||
        (needsA11y && a11yState == CaroWheelKeyService.BindState.DISABLED)

    val needsOverlay = !wireless.wiredOnly &&
        (BootStart.isEnabled(context) || wireless.connectOnBluetooth || wireless.bluetoothSilentMode) &&
        BootStartPolicy.overlayRequired(Build.VERSION.SDK_INT)
    val overlayMissing = remember(context, needsOverlay, refreshTick) {
        needsOverlay && !BootStart.canDrawOverlays(context)
    }

    val missingBtPerms = remember(context, wireless.wiredOnly, refreshTick) {
        if (wireless.wiredOnly) {
            emptyList()
        } else {
            WirelessPermissions.missing(Build.VERSION.SDK_INT) { perm ->
                ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
            }
        }
    }
    val btPermsMissing = missingBtPerms.isNotEmpty()
    val hasIssues = manualSuppressed || a11yMissing || overlayMissing || btPermsMissing

    if (hasIssues) {
        val noPageTip = stringResource(R.string.settings_boot_no_settings_page)
        val noA11yTip = stringResource(R.string.settings_boot_a11y_manual_tip)
        val shape = RoundedCornerShape(Dimens.BannerRadius)

        Column(
            modifier = modifier
                .fillMaxWidth()
                .clip(shape)
                .background(Palette.WarnBackground)
                .border(1.dp, Palette.WarnBorder, shape)
                .padding(horizontal = if (compact) 14.dp else 18.dp, vertical = if (compact) 10.dp else 14.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp),
        ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Glyphs.Alert,
                contentDescription = null,
                tint = Palette.Warn,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.settings_auth_banner_title),
                style = UiType.rowTitle(compact),
                color = Palette.Warn,
            )
        }
        if (manualSuppressed) {
            AuthIssueRow(
                text = stringResource(R.string.settings_manual_stopped_banner),
                actionText = stringResource(R.string.settings_manual_stopped_resume),
                compact = compact,
                onClick = {
                    ManualStopGuard.clearUserStopped(context, "设置页手动恢复自动连接")
                    (context.applicationContext as? CaroApp)?.wirelessIfCreated?.onSettingsClosed()
                },
            )
        }
        if (a11yMissing) {
            AuthIssueRow(
                text = stringResource(
                    when {
                        a11yState == CaroWheelKeyService.BindState.ENABLED_NOT_BOUND ->
                            R.string.settings_auth_banner_a11y_stale
                        watchdogA11yState == PermissionWatchdogPolicy.A11yWatchdogState.AWAITING_MANUAL ->
                            R.string.settings_auth_banner_a11y_awaiting_manual
                        else -> R.string.settings_auth_banner_a11y_disabled
                    },
                ),
                actionText = stringResource(R.string.settings_boot_a11y_action),
                compact = compact,
                onClick = {
                    if (!CaroWheelKeyService.openAccessibilitySettings(context)) {
                        Toast.makeText(context, noA11yTip, Toast.LENGTH_LONG).show()
                    }
                },
            )
        }
        if (overlayMissing) {
            AuthIssueRow(
                text = stringResource(R.string.settings_auth_banner_overlay_missing),
                actionText = stringResource(R.string.settings_boot_overlay_action),
                compact = compact,
                onClick = {
                    val opened = listOf(BootStart.overlaySettingsIntent(context), BootStart.appDetailsIntent(context)).any { intent ->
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
                },
            )
        }
        if (btPermsMissing) {
            AuthIssueRow(
                text = stringResource(R.string.settings_auth_banner_bt_missing),
                actionText = stringResource(R.string.settings_auth_banner_go_fix),
                compact = compact,
                onClick = {
                    if (missingBtPerms.isNotEmpty()) {
                        btPermissionLauncher.launch(missingBtPerms.toTypedArray())
                    } else {
                        showAuthDialog = true
                    }
                },
            )
        }
        }
    }
    if (showAuthDialog) {
        HeadUnitAuthDialog(
            onDismiss = {
                showAuthDialog = false
                refreshTick++
            },
        )
    }
}

@Composable
private fun AuthIssueRow(
    text: String,
    actionText: String,
    compact: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = text,
            style = UiType.rowSummary(compact),
            color = Palette.Text,
            modifier = Modifier.weight(1f),
        )
        ActionButton(
            text = actionText,
            kind = ActionKind.PRIMARY,
            onClick = onClick,
        )
    }
}


/** Keep enabled-list changes and the actual service connection in sync with settings UI. */
@Composable
internal fun rememberAccessibilityBindState(observeSettings: Boolean = true): CaroWheelKeyService.BindState {
    val context = LocalContext.current
    val connected by CaroWheelKeyService.connected.collectAsStateWithLifecycle()
    var refresh by remember(context) { mutableIntStateOf(0) }
    if (observeSettings) DisposableEffect(context) {
        val resolver = context.contentResolver
        val observer = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                refresh++
            }
        }
        runCatching {
            listOf(
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,
            ).forEach { key ->
                resolver.registerContentObserver(android.provider.Settings.Secure.getUriFor(key), false, observer)
            }
        }
        val owner = findLifecycleOwner(context)
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh++
        }
        owner?.lifecycle?.addObserver(lifecycleObserver)
        onDispose {
            runCatching { resolver.unregisterContentObserver(observer) }
            owner?.lifecycle?.removeObserver(lifecycleObserver)
        }
    }
    return remember(context, connected, refresh) { CaroWheelKeyService.queryBindState(context) }
}
