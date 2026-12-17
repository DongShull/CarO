package io.github.dongshull.caro.ui

import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.dongshull.caro.R
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.settings.MediaKeyPreferences
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.startup.BootStartPolicy
import io.github.dongshull.caro.wireless.WirelessPermissions

/**
 * 设置页顶部「设置」标题后的提醒徽章数据源：
 * 聚合检测「方向盘无障碍（真实 Bound）」「悬浮窗权限」「无线蓝牙/附近设备权限」三类系统授权；
 * 存在缺失时生成 HomeWarning 并统一收进页面标题后的徽章弹窗，不再在设置内容顶部额外占一条横幅。
 */
@Composable
internal fun rememberSettingsAuthWarnings(wireless: WirelessSettingsState): List<HomeWarning> {
    val context = LocalContext.current
    val a11yConnected by CaroWheelKeyService.connected.collectAsState()
    var refreshTick by remember { mutableIntStateOf(0) }

    DisposableEffect(context) {
        val owner = findLifecycleOwner(context)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick++
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    val a11yState = remember(context, a11yConnected, refreshTick) {
        CaroWheelKeyService.queryBindState(context)
    }
    val keyPrefs = remember(context, refreshTick) { MediaKeyPreferences(context) }
    val needsA11y = keyPrefs.enabled || keyPrefs.voiceKeysEnabled || keyPrefs.callKeysEnabled ||
        keyPrefs.blockCarVoiceDuringProjection || wireless.bluetoothSilentMode
    val a11yMissing = needsA11y && a11yState != CaroWheelKeyService.BindState.BOUND

    val needsOverlay = !wireless.wiredOnly &&
        (BootStart.isEnabled(context) || wireless.connectOnBluetooth || wireless.bluetoothSilentMode) &&
        BootStartPolicy.overlayRequired(Build.VERSION.SDK_INT)
    val overlayMissing = remember(context, needsOverlay, refreshTick) {
        needsOverlay && !BootStart.canDrawOverlays(context)
    }

    val btPermsMissing = remember(context, wireless.wiredOnly, refreshTick) {
        !wireless.wiredOnly && WirelessPermissions.missing(Build.VERSION.SDK_INT) { perm ->
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        }.isNotEmpty()
    }

    if (!a11yMissing && !overlayMissing && !btPermsMissing) return emptyList()

    val noPageTip = stringResource(R.string.settings_boot_no_settings_page)
    val noA11yTip = stringResource(R.string.settings_boot_a11y_manual_tip)
    val a11yAction = stringResource(R.string.settings_boot_a11y_action)
    val overlayAction = stringResource(R.string.settings_boot_overlay_action)
    val fixAction = stringResource(R.string.settings_auth_banner_go_fix)
    val a11yText = stringResource(
        if (a11yState == CaroWheelKeyService.BindState.ENABLED_NOT_BOUND) {
            R.string.settings_auth_banner_a11y_stale
        } else {
            R.string.settings_auth_banner_a11y_disabled
        },
    )
    val overlayText = stringResource(R.string.settings_auth_banner_overlay_missing)
    val btText = stringResource(R.string.settings_auth_banner_bt_missing)

    return buildList {
        if (a11yMissing) {
            add(
                HomeWarning(
                    text = a11yText,
                    actions = listOf(
                        a11yAction to {
                            if (!CaroWheelKeyService.openAccessibilitySettings(context)) {
                                Toast.makeText(context, noA11yTip, Toast.LENGTH_LONG).show()
                            }
                        },
                    ),
                    destination = WarningDestination.KEYS,
                ),
            )
        }
        if (overlayMissing) {
            add(
                HomeWarning(
                    text = overlayText,
                    actions = listOf(
                        overlayAction to {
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
                        },
                    ),
                    destination = WarningDestination.AUTOMATION,
                ),
            )
        }
        if (btPermsMissing) {
            add(
                HomeWarning(
                    text = btText,
                    actions = listOf(
                        fixAction to {
                            val opened = try {
                                context.startActivity(BootStart.appDetailsIntent(context))
                                true
                            } catch (_: ActivityNotFoundException) {
                                false
                            } catch (_: SecurityException) {
                                false
                            }
                            if (!opened) Toast.makeText(context, noPageTip, Toast.LENGTH_LONG).show()
                        },
                    ),
                    destination = WarningDestination.CONNECTION,
                ),
            )
        }
    }
}
