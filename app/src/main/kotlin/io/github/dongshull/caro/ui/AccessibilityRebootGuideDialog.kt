package io.github.dongshull.caro.ui

import android.app.ActivityOptions
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.AppIntents
import io.github.dongshull.caro.R
import io.github.dongshull.caro.input.AccessibilityRecoveryStore
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.settings.MediaKeyPreferences
import io.github.dongshull.caro.settings.WirelessPreferences
import io.github.dongshull.caro.update.AppUpdater
import kotlinx.coroutines.delay
import io.github.dongshull.caro.platform.log.Log

@Composable
internal fun AccessibilityRebootGuide(isSessionActive: Boolean) {
    val context = LocalContext.current
    val connected by CaroWheelKeyService.connected.collectAsStateWithLifecycle()
    var showGuide by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(context, isSessionActive, connected) {
        if (isSessionActive || connected || !AppUpdater.isBydHeadUnit(context)) return@LaunchedEffect
        delay(3_000)
        val keys = MediaKeyPreferences(context)
        val wireless = WirelessPreferences(context)
        val needsService = keys.anyEnabled || keys.blockCarVoiceDuringProjection ||
            (wireless.bluetoothSilentMode && !wireless.wiredOnly)
        if (needsService && AccessibilityRecoveryStore.shouldPromptThisBoot(
                context, CaroWheelKeyService.queryBindState(context),
            )
        ) {
            AccessibilityRecoveryStore.markPromptedThisBoot(context)
            showGuide = true
        }
    }
    if (showGuide && !isSessionActive) {
        AccessibilityRebootGuideDialog(onDismiss = { showGuide = false })
    }
}

/**
 * 车机整机重启后无障碍授权丢失引导卡（U4 + U10 重构复用 [DialogCard] 与 `strings_ui.xml`）：
 * - 强制 `dismissOnClickOutside = false`，防误触框外导致整个开机周期静默不再提醒；
 * - 复用 `DialogCard` 获得统一 640dp 宽限、滚动支持与底部 `FlowRow` 按钮防溢出；
 * - 持续监听 [CaroWheelKeyService.connected] StateFlow，绑定成功后自动收起、拉回 CarO 并提示激活。
 */
@Composable
private fun AccessibilityRebootGuideDialog(
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val connected by CaroWheelKeyService.connected.collectAsStateWithLifecycle()
    var launchedSettings by remember { mutableStateOf(false) }
    var openFailed by remember { mutableStateOf(false) }

    LaunchedEffect(connected) {
        if (connected) {
            Toast.makeText(context, context.getString(R.string.a11y_reboot_activated_toast), Toast.LENGTH_SHORT).show()
            if (launchedSettings) {
                runCatching {
                    val pi = AppIntents.openApp(context)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        val opts = ActivityOptions.makeBasic()
                            .setPendingIntentBackgroundActivityStartMode(
                                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                            )
                            .toBundle()
                        pi.send(context, 0, null, null, null, null, opts)
                    } else {
                        pi.send()
                    }
                }.onFailure { Log.w("AccessibilityGuide", "无法返回 CarO", it) }
            }
            onDismiss()
        }
    }

    LaunchedEffect(launchedSettings) {
        if (launchedSettings) {
            delay(30_000)
            launchedSettings = false
        }
    }

    val dismissForBoot: () -> Unit = {
        AccessibilityRecoveryStore.markDismissedThisBoot(context)
        onDismiss()
    }

    DialogCard(
        title = stringResource(R.string.a11y_reboot_title),
        onDismiss = dismissForBoot,
        dismissOnClickOutside = false,
        titleTrailing = { StatusBadge(stringResource(R.string.a11y_reboot_badge), BadgeTone.WARN) },
        buttons = {
            ActionButton(
                text = stringResource(R.string.a11y_reboot_dismiss_cycle),
                kind = ActionKind.NORMAL,
                onClick = dismissForBoot,
            )
            ActionButton(
                text = stringResource(if (openFailed) R.string.auth_action_open_system_settings else R.string.a11y_reboot_open_settings),
                kind = ActionKind.PRIMARY,
                onClick = {
                    if (openFailed) {
                        val opened = try {
                            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            true
                        } catch (_: ActivityNotFoundException) {
                            false
                        } catch (_: SecurityException) {
                            false
                        }
                        if (!opened) {
                            Toast.makeText(context, context.getString(R.string.a11y_reboot_open_failed), Toast.LENGTH_LONG).show()
                        }
                    } else {
                        val opened = CaroWheelKeyService.openAccessibilitySettings(context)
                        launchedSettings = opened
                        if (!opened) {
                            openFailed = true
                            Toast.makeText(context, context.getString(R.string.a11y_reboot_open_failed), Toast.LENGTH_LONG).show()
                        }
                    }
                },
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            DialogText(
                text = stringResource(if (openFailed) R.string.auth_a11y_manual_guide_body else R.string.a11y_reboot_desc),
                color = Palette.Text2,
            )
            if (launchedSettings) {
                Text(
                    text = stringResource(R.string.a11y_reboot_waiting),
                    style = UiType.rowSummary(compact).copy(fontWeight = FontWeight.Medium),
                    color = Palette.Accent,
                )
            }
        }
    }
}
