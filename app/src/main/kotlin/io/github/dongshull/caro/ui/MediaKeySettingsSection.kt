package io.github.dongshull.caro.ui

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.byd.BydBootRepairController
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.input.MediaKeys
import io.github.dongshull.caro.platform.media.WheelAction
import io.github.dongshull.caro.platform.media.WheelKeyPolicy
import io.github.dongshull.caro.settings.MediaKeyPreferences
import io.github.dongshull.caro.wifi.AdbSwitchResult

/**
 * 设置页「方向盘按键」一组（华为 HiCar + 苹果 CarPlay 全协议通用）：
 * - 音乐切歌、语音助手（支持双击/仅长按）、接听/挂断通话三大类开关；
 * - 可选全局无障碍按键服务（仅监听物理键，支持一键本地 ADB 启用）；
 * - 自定义方向盘物理按键学习与映射（实时生效，冲突自动去重、系统保命键防误绑）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MediaKeySettingsSection() {
    val context = LocalContext.current
    val prefs = remember(context) { MediaKeyPreferences(context) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var musicEnabled by remember { mutableStateOf(prefs.enabled) }
    var voiceEnabled by remember { mutableStateOf(prefs.voiceKeysEnabled) }
    var doublePressVoice by remember { mutableStateOf(prefs.doublePressVoice) }
    var voiceLongOnly by remember { mutableStateOf(prefs.voiceLongPressOnly) }
    var blockCarVoice by remember { mutableStateOf(prefs.blockCarVoiceDuringProjection) }
    var callEnabled by remember { mutableStateOf(prefs.callKeysEnabled) }
    var bindings by remember { mutableStateOf(prefs.customBindings()) }
    var learningAction by remember { mutableStateOf<WheelAction?>(null) }
    var adbEnabling by remember { mutableStateOf(false) }
    var adbNote by remember { mutableStateOf<String?>(null) }
    var adbNoteWarn by remember { mutableStateOf(false) }
    val serviceConnected by CaroWheelKeyService.connected.collectAsStateWithLifecycle()
    var bindState by remember(context, serviceConnected) { mutableStateOf(CaroWheelKeyService.queryBindState(context)) }

    val protectedToast = stringResource(R.string.settings_wheel_map_toast_protected)
    val timeoutToast = stringResource(R.string.settings_wheel_map_toast_timeout)
    val resetToast = stringResource(R.string.settings_wheel_map_toast_reset)
    val adbOkText = stringResource(R.string.settings_wheel_service_adb_ok)
    val adbFailText = stringResource(R.string.settings_wheel_service_adb_fail)
    val noA11yPageTip = stringResource(R.string.settings_boot_a11y_manual_tip)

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
    DisposableEffect(Unit) {
        onDispose { MediaKeys.cancelLearning() }
    }

    SettingsGroup(stringResource(R.string.settings_group_keys)) {
        SwitchRow(
            title = stringResource(R.string.settings_media_keys_enabled),
            summary = stringResource(R.string.settings_media_keys_summary),
            checked = musicEnabled,
            description = stringResource(R.string.settings_media_keys_hint),
            iconSpec = SettingsItemSpec.MEDIA_KEYS_MUSIC,
        ) {
            musicEnabled = it
            prefs.enabled = it
            MediaKeys.syncPreferences(context)
        }
        SwitchRow(
            title = stringResource(R.string.settings_media_keys_voice_title),
            summary = stringResource(R.string.settings_media_keys_voice_summary),
            checked = voiceEnabled,
            description = stringResource(R.string.settings_media_keys_voice_hint),
            iconSpec = SettingsItemSpec.MEDIA_KEYS_VOICE,
        ) {
            voiceEnabled = it
            prefs.voiceKeysEnabled = it
            MediaKeys.syncPreferences(context)
        }
        if (voiceEnabled) {
            val preset = when {
                doublePressVoice && voiceLongOnly -> 3
                doublePressVoice -> 1
                voiceLongOnly -> 2
                else -> 0
            }
            ChoiceRow(
                title = stringResource(R.string.settings_wheel_voice_preset_title),
                summary = stringResource(R.string.settings_wheel_voice_preset_summary),
                options = listOf(
                    stringResource(R.string.settings_wheel_voice_preset_single),
                    stringResource(R.string.settings_wheel_voice_preset_double),
                    stringResource(R.string.settings_wheel_voice_preset_long),
                    stringResource(R.string.settings_wheel_voice_preset_double_long),
                ),
                selected = preset,
                description = stringResource(R.string.settings_wheel_voice_preset_summary),
                iconSpec = SettingsItemSpec.MEDIA_KEYS_VOICE_PRESET,
            ) {
                doublePressVoice = it == 1 || it == 3
                voiceLongOnly = it == 2 || it == 3
                prefs.doublePressVoice = doublePressVoice
                prefs.voiceLongPressOnly = voiceLongOnly
                MediaKeys.syncPreferences(context)
            }
        }
        // 独立于「转发语音键」总开关展示：防止关掉语音键后屏蔽开关被隐藏形成死角。
        SwitchRow(
            title = stringResource(R.string.settings_media_keys_voice_block_car_title),
            summary = stringResource(R.string.settings_media_keys_voice_block_car_summary),
            checked = blockCarVoice,
            description = stringResource(R.string.settings_media_keys_voice_block_car_hint),
            iconSpec = SettingsItemSpec.MEDIA_KEYS_BLOCK_CAR_VOICE,
        ) {
            blockCarVoice = it
            prefs.blockCarVoiceDuringProjection = it
            MediaKeys.syncPreferences(context)
        }
        SwitchRow(
            title = stringResource(R.string.settings_media_keys_call_title),
            summary = stringResource(R.string.settings_media_keys_call_summary),
            checked = callEnabled,
            description = stringResource(R.string.settings_media_keys_call_hint),
            iconSpec = SettingsItemSpec.MEDIA_KEYS_CALL,
        ) {
            callEnabled = it
            prefs.callKeysEnabled = it
            MediaKeys.syncPreferences(context)
        }

        // 可选全局方向盘物理按键无障碍服务（U7：上下结构 + FlowRow 防止窄屏挤压按钮与徽章）。
        if (settingsMatch(
            SettingsItemSpec.WHEEL_ACCESSIBILITY_SERVICE,
            stringResource(R.string.settings_wheel_service_title),
        )) IconGroupRow(iconSpec = SettingsItemSpec.WHEEL_ACCESSIBILITY_SERVICE, spacing = 8.dp) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RowTitle(
                    text = stringResource(R.string.settings_wheel_service_title),
                    modifier = Modifier.weight(1f, fill = false),
                )
                StatusBadge(
                    text = when (bindState) {
                        CaroWheelKeyService.BindState.BOUND -> stringResource(R.string.settings_wheel_service_badge_on)
                        CaroWheelKeyService.BindState.ENABLED_NOT_BOUND -> stringResource(R.string.settings_wheel_service_badge_stale)
                        CaroWheelKeyService.BindState.DISABLED -> stringResource(R.string.settings_wheel_service_badge_off)
                    },
                    tone = when (bindState) {
                        CaroWheelKeyService.BindState.BOUND -> BadgeTone.POSITIVE
                        CaroWheelKeyService.BindState.ENABLED_NOT_BOUND -> BadgeTone.WARN
                        CaroWheelKeyService.BindState.DISABLED -> BadgeTone.NEUTRAL
                    },
                )
            }
            RowDescription(stringResource(R.string.settings_wheel_service_summary))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!serviceConnected && bindState == CaroWheelKeyService.BindState.DISABLED &&
                    !CaroWheelKeyService.requiresManualBinding(context)
                ) {
                    ActionButton(
                        text = stringResource(
                            if (adbEnabling) R.string.settings_wheel_service_adb_enabling else R.string.settings_wheel_service_adb_enable,
                        ),
                        kind = ActionKind.PRIMARY,
                        enabled = !adbEnabling,
                        onClick = {
                            adbEnabling = true
                            adbNote = null
                            BydBootRepairController.enableAccessibilityService(
                                context = context,
                                componentName = CaroWheelKeyService.componentName(context),
                                ask = true,
                            ) { result ->
                                mainHandler.post {
                                    adbEnabling = false
                                    val ok = result == AdbSwitchResult.DONE
                                    adbNote = if (ok) adbOkText else adbFailText
                                    adbNoteWarn = !ok
                                }
                            }
                        },
                    )
                }
                ActionButton(
                    text = stringResource(R.string.settings_wheel_service_open_sys),
                    kind = if (serviceConnected) ActionKind.NORMAL else ActionKind.PRIMARY,
                    onClick = {
                        if (!CaroWheelKeyService.openAccessibilitySettings(context)) {
                            Toast.makeText(context, noA11yPageTip, Toast.LENGTH_LONG).show()
                        }
                    },
                )
            }
            if (bindState == CaroWheelKeyService.BindState.ENABLED_NOT_BOUND) {
                RowNote(stringResource(R.string.settings_wheel_service_stale_note_local), warn = true)
            }
            RowDescription(
                text = stringResource(R.string.settings_wheel_service_reboot_hint),
                modifier = Modifier.padding(top = 2.dp),
            )
            if (!serviceConnected) adbNote?.let { RowNote(it, warn = adbNoteWarn) }
        }

        // 自定义方向盘物理按键学习与映射（HiCar 与 CarPlay 共用）。
        val customCount = bindings.size
        var confirmResetAll by remember { mutableStateOf(false) }
        if (settingsMatch(
            SettingsItemSpec.WHEEL_KEY_MAPPING,
            stringResource(R.string.settings_wheel_map_title),
            stringResource(R.string.settings_wheel_map_summary),
            *WheelAction.entries.map { it.title }.toTypedArray(),
        )) ExpandableAdvancedSection(
            title = stringResource(R.string.settings_wheel_map_title),
            summary = stringResource(R.string.settings_wheel_map_summary),
            badge = if (customCount > 0) {
                stringResource(R.string.settings_wheel_map_badge_count, customCount) to BadgeTone.ACCENT
            } else {
                stringResource(R.string.settings_wheel_map_badge_default) to BadgeTone.NEUTRAL
            },
            iconSpec = SettingsItemSpec.WHEEL_KEY_MAPPING,
        ) {
            for (action in WheelAction.entries) {
                val bound = bindings[action]
                GroupRow(spacing = 6.dp) {
                    RowTitle(action.title)
                    RowDescription(
                        text = if (bound != null) {
                            stringResource(R.string.settings_wheel_map_bound, bound.displayLabel())
                        } else {
                            stringResource(R.string.settings_wheel_map_unbound)
                        },
                        color = if (bound != null) Palette.Accent else Palette.Muted,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (bound != null) {
                            ActionButton(
                                text = stringResource(R.string.settings_wheel_map_clear),
                                onClick = {
                                    prefs.setCustomBinding(action, null)
                                    bindings = prefs.customBindings()
                                    MediaKeys.syncPreferences(context)
                                },
                            )
                        }
                        ActionButton(
                            text = stringResource(R.string.settings_wheel_map_learn),
                            kind = if (bound == null) ActionKind.NORMAL else ActionKind.PRIMARY,
                            onClick = {
                                learningAction = action
                                MediaKeys.startLearning(
                                    timeoutMs = 10_000L,
                                    onCaptured = { captured ->
                                        learningAction = null
                                        if (WheelKeyPolicy.isProtectedKey(captured.keyCode, action)) {
                                            Toast.makeText(context, protectedToast, Toast.LENGTH_SHORT).show()
                                        } else {
                                            prefs.setCustomBinding(action, captured)
                                            bindings = prefs.customBindings()
                                            MediaKeys.syncPreferences(context)
                                            Toast.makeText(
                                                context,
                                                context.getString(
                                                    R.string.settings_wheel_map_toast_bound,
                                                    captured.displayLabel(),
                                                    action.title,
                                                ),
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        }
                                    },
                                    onTimeout = {
                                        learningAction = null
                                        Toast.makeText(context, timeoutToast, Toast.LENGTH_SHORT).show()
                                    },
                                )
                            },
                        )
                    }
                }
            }
            if (customCount > 0) {
                GroupRow {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        ActionButton(
                            text = stringResource(R.string.settings_wheel_map_reset_all),
                            kind = ActionKind.DANGER,
                            onClick = { confirmResetAll = true },
                        )
                    }
                }
            }
        }
        if (confirmResetAll) {
            DialogCard(
                title = stringResource(R.string.mediakey_reset_confirm_title),
                onDismiss = { confirmResetAll = false },
                buttons = {
                    ActionButton(
                        text = stringResource(R.string.settings_wheel_map_dialog_cancel),
                        onClick = { confirmResetAll = false },
                    )
                    ActionButton(
                        text = stringResource(R.string.mediakey_reset_confirm_ok),
                        kind = ActionKind.DANGER,
                        onClick = {
                            confirmResetAll = false
                            prefs.clearAllCustomBindings()
                            bindings = prefs.customBindings()
                            MediaKeys.syncPreferences(context)
                            Toast.makeText(context, resetToast, Toast.LENGTH_SHORT).show()
                        },
                    )
                },
            ) {
                DialogText(stringResource(R.string.mediakey_reset_confirm_body), color = Palette.Text2)
            }
        }
    }

    learningAction?.let { action ->
        var remainingSec by remember(action) { mutableIntStateOf(10) }
        LaunchedEffect(action) {
            for (sec in 10 downTo 1) {
                remainingSec = sec
                delay(1_000L)
            }
            remainingSec = 0
        }
        DialogCard(
            title = stringResource(R.string.settings_wheel_map_dialog_title),
            onDismiss = {
                learningAction = null
                MediaKeys.cancelLearning()
            },
            dismissOnClickOutside = false,
            buttons = {
                ActionButton(
                    text = stringResource(R.string.settings_wheel_map_dialog_cancel),
                    onClick = {
                        learningAction = null
                        MediaKeys.cancelLearning()
                    },
                )
            },
        ) {
            RowDescription(stringResource(R.string.settings_wheel_map_dialog_body, action.title, remainingSec))
        }
    }
}
