package org.caro.receiver.ui
import org.caro.receiver.vehicle.VehicleUi
import org.caro.receiver.vehicle.rememberVehicleUiHost

import android.content.ClipData
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.input.CaroWheelKeyService
import org.caro.receiver.input.MediaKeys
import org.caro.receiver.platform.media.WheelAction
import org.caro.receiver.platform.media.WheelKeyConfigSnapshot
import org.caro.receiver.platform.media.WheelKeyPolicy
import org.caro.receiver.platform.media.WheelKeyPreset
import org.caro.receiver.settings.MediaKeyPreferences
import org.caro.receiver.vehicle.VehicleBridge
import org.caro.receiver.wifi.AdbSwitchResult

/**
 * 设置页「方向盘按键」一组（华为 HiCar + 苹果 CarPlay 全协议通用）：
 * - 场景预设（标准默认 / 比亚迪投屏导航 / 手机优先全控 / 仅控音乐），一键套用且随时可改；
 * - 音乐切歌、语音助手、接听/挂断通话三大类开关与全局无障碍监听状态；
 * - 全量可控功能自定义按键学习（550 虚拟导航、音乐媒体、语音通话、HiCar 509 直达，实时生效、冲突自动解绑）；
 * - 语音双击/长按、屏蔽原车小迪与星键手势高级细节。
 */
@Composable
internal fun MediaKeySettingsSection() {
    val context = LocalContext.current
    val prefs = remember(context) { MediaKeyPreferences(context) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var starEnabled by remember { mutableStateOf(prefs.starGestures) }
    var musicEnabled by remember { mutableStateOf(prefs.enabled) }
    var voiceEnabled by remember { mutableStateOf(prefs.voiceKeysEnabled) }
    var doublePressVoice by remember { mutableStateOf(prefs.doublePressVoice) }
    var voiceLongOnly by remember { mutableStateOf(prefs.voiceLongPressOnly) }
    var blockCarVoice by remember { mutableStateOf(prefs.blockCarVoiceDuringProjection) }
    var callEnabled by remember { mutableStateOf(prefs.callKeysEnabled) }
    var bindings by remember { mutableStateOf(prefs.customBindings()) }
    var selectedCategoryTab by remember { mutableIntStateOf(0) }
    var learningAction by remember { mutableStateOf<WheelAction?>(null) }
    var adbEnabling by remember { mutableStateOf(false) }
    var adbNote by remember { mutableStateOf<String?>(null) }
    var adbNoteWarn by remember { mutableStateOf(false) }
    val serviceConnected by CaroWheelKeyService.connected.collectAsState()
    var bindState by remember(context, serviceConnected) { mutableStateOf(CaroWheelKeyService.queryBindState(context)) }
    // WRITE_SECURE_SETTINGS 无障碍自愈通道：权限状态、最近结果与手动触发（ADB 一次授权后假绑定自动修复）。
    val accessibility = remember(context) { VehicleBridge.accessibility(context) }
    var healPermGranted by remember { mutableStateOf(accessibility?.writePermissionGranted() ?: false) }
    var healRunning by remember { mutableStateOf(false) }
    var lastHealReport by remember { mutableStateOf(accessibility?.lastReport()) }
    DisposableEffect(accessibility) {
        val unsubscribe = accessibility?.addReportListener { lastHealReport = it }
        onDispose { unsubscribe?.invoke() }
    }
    val grantCommand = remember(context) {
        "adb shell pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS"
    }

    val protectedToast = stringResource(R.string.settings_wheel_map_toast_protected)
    val timeoutToast = stringResource(R.string.settings_wheel_map_toast_timeout)
    val resetToast = stringResource(R.string.settings_wheel_map_toast_reset)
    val adbOkText = stringResource(R.string.settings_wheel_service_adb_ok)
    val adbFailText = stringResource(R.string.settings_wheel_service_adb_fail)
    val noA11yPageTip = stringResource(R.string.settings_boot_a11y_manual_tip)

    val currentSnapshot = WheelKeyConfigSnapshot(
        mediaKeysEnabled = musicEnabled,
        voiceKeysEnabled = voiceEnabled,
        doublePressVoice = doublePressVoice,
        voiceLongPressOnly = voiceLongOnly,
        blockCarVoiceDuringProjection = blockCarVoice,
        callKeysEnabled = callEnabled,
        starGestures = starEnabled,
        customBindings = bindings,
    )
    val host = rememberVehicleUiHost()
    val wheelPresets = remember(host) {
        WheelKeyPreset.all(VehicleUi.pluginFor(host.vehicle.identity.id)?.wheelPresets.orEmpty())
    }
    val matchedPreset = WheelKeyPreset.match(currentSnapshot, wheelPresets)
    val presetOptions = remember(wheelPresets) {
        wheelPresets.map { preset ->
            CardOption(
                title = preset.title,
                text = preset.summary,
                tag = preset.tag,
                tagHighlight = preset.tagHighlight,
            )
        }
    }
    val categoryTabs = remember { listOf("全部", "导航 550", "音乐媒体", "语音通话", "直达 509") }
    val filteredActions = remember(selectedCategoryTab) {
        when (selectedCategoryTab) {
            1 -> WheelAction.entries.filter { it.category == WheelAction.Category.NAV }
            2 -> WheelAction.entries.filter { it.category == WheelAction.Category.MEDIA }
            3 -> WheelAction.entries.filter {
                it.category == WheelAction.Category.VOICE || it.category == WheelAction.Category.CALL
            }
            4 -> WheelAction.entries.filter { it.category == WheelAction.Category.SHORTCUT }
            else -> WheelAction.entries
        }
    }

    DisposableEffect(context) {
        val owner = findLifecycleOwner(context)
        val pollDelays = longArrayOf(0L, 500L, 1_500L, 3_000L, 6_000L, 10_000L)
        val scheduled = ArrayList<Runnable>()
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                for (task in scheduled) mainHandler.removeCallbacks(task)
                scheduled.clear()
                for (delay in pollDelays) {
                    val task = Runnable {
                        bindState = CaroWheelKeyService.queryBindState(context)
                        healPermGranted = accessibility?.writePermissionGranted() ?: false
                    }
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
            MediaKeys.cancelLearning()
        }
    }

    SettingsGroup(stringResource(R.string.settings_media_keys)) {
        CardChoiceRow(
            title = stringResource(R.string.settings_wheel_preset_title),
            summary = stringResource(R.string.settings_wheel_preset_summary),
            options = presetOptions,
            selected = matchedPreset?.let { matched -> wheelPresets.indexOfFirst { it.id == matched.id } } ?: -1,
            note = matchedPreset?.detail
                ?: stringResource(R.string.settings_wheel_preset_custom_note, bindings.size),
        ) { idx ->
            val preset = wheelPresets.getOrNull(idx) ?: return@CardChoiceRow
            prefs.applyPreset(preset)
            musicEnabled = prefs.enabled
            voiceEnabled = prefs.voiceKeysEnabled
            doublePressVoice = prefs.doublePressVoice
            voiceLongOnly = prefs.voiceLongPressOnly
            blockCarVoice = prefs.blockCarVoiceDuringProjection
            callEnabled = prefs.callKeysEnabled
            starEnabled = prefs.starGestures
            bindings = prefs.customBindings()
            MediaKeys.syncPreferences(context)
            Toast.makeText(
                context,
                context.getString(R.string.settings_wheel_preset_toast_applied, preset.title),
                Toast.LENGTH_SHORT,
            ).show()
        }

        SwitchRow(
            title = stringResource(R.string.settings_media_keys_enabled),
            summary = stringResource(R.string.settings_media_keys_summary),
            checked = musicEnabled,
            description = stringResource(R.string.settings_media_keys_hint),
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
        ) {
            voiceEnabled = it
            prefs.voiceKeysEnabled = it
            MediaKeys.syncPreferences(context)
        }
        SwitchRow(
            title = stringResource(R.string.settings_media_keys_call_title),
            summary = stringResource(R.string.settings_media_keys_call_summary),
            checked = callEnabled,
            description = stringResource(R.string.settings_media_keys_call_hint),
        ) {
            callEnabled = it
            prefs.callKeysEnabled = it
            MediaKeys.syncPreferences(context)
        }

        // 全局方向盘物理按键无障碍服务（唯一归口入口）：已绑定时仅显示单行绿色就绪，未绑定/假启用才露出修复按钮。
        GroupRow(spacing = 6.dp) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RowTitle(stringResource(R.string.settings_wheel_service_title))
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
                    RowDescription(
                        text = if (bindState == CaroWheelKeyService.BindState.BOUND) {
                            "后台切歌与方向盘按键无障碍监听已就绪"
                        } else {
                            stringResource(R.string.settings_wheel_service_summary)
                        },
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                if (bindState != CaroWheelKeyService.BindState.BOUND) {
                    Spacer(Modifier.width(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (!serviceConnected) {
                            ActionButton(
                                text = stringResource(
                                    if (adbEnabling) R.string.settings_wheel_service_adb_enabling else R.string.settings_wheel_service_adb_enable,
                                ),
                                kind = ActionKind.PRIMARY,
                                enabled = !adbEnabling,
                                onClick = {
                                    adbEnabling = true
                                    adbNote = null
                                    org.caro.receiver.platform.vehicleui.AdbAccessibilityEnabler.enableAccessibilityService(
                                        context = context,
                                        componentName = CaroWheelKeyService.componentName(context),
                                        ask = true,
                                        logTag = org.caro.receiver.vehicle.VehicleUi.plugin(context)?.adbRepairLogTag ?: "CarO-WheelKeySvc",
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
                            kind = ActionKind.NORMAL,
                            onClick = {
                                if (!org.caro.receiver.vehicle.AccessibilitySettingsLauncher.open(context)) {
                                    Toast.makeText(context, noA11yPageTip, Toast.LENGTH_LONG).show()
                                }
                            },
                        )
                    }
                }
            }
            if (bindState == CaroWheelKeyService.BindState.ENABLED_NOT_BOUND) {
                RowNote(stringResource(R.string.settings_boot_a11y_stale_note), warn = true)
            }
            adbNote?.let { RowNote(it, warn = adbNoteWarn) }

            // WRITE_SECURE_SETTINGS 自愈通道（ADB 电脑授权一次，之后假绑定自动改名单重绑）：
            // 权限状态、上次自愈结果、未授权引导与手动触发。无授权也不报错，退回只读判定 + 上方车机 ADB 修复按钮。
            RowNote(
                text = if (healPermGranted) {
                    "自动自愈：已授权——发现假绑定会自动改名单触发重绑，熄火点火后不用再管"
                } else {
                    "自动自愈：未授权——假绑定自动修复不可用（可点上方「ADB 启用」按钮走车机网络 ADB 修复，或按下方引导授权一次）"
                },
                warn = !healPermGranted,
            )
            RowNote(
                text = lastHealReport?.let { r ->
                    val time = java.text.SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(java.util.Date(r.atMillis))
                    val outcome = when (r.healed) {
                        true -> "成功"
                        false -> "失败"
                        null -> "未动作"
                    }
                    "上次自愈：$time（${r.source}${if (r.manual) "·手动" else ""}·$outcome）· ${r.message.take(100)}"
                } ?: "上次自愈：未自愈过",
                warn = false,
            )
            if (!healPermGranted) {
                RowNote(
                    text = "假绑定自动自愈需要电脑 ADB 授权一次（永久有效）。电脑连接车机后执行下面命令，或点「复制授权命令」：",
                    warn = true,
                )
                RowNote(grantCommand, warn = false)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!healPermGranted) {
                    ActionButton(
                        text = "复制授权命令",
                        kind = ActionKind.NORMAL,
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("CarO ADB grant", grantCommand))
                            Toast.makeText(context, "授权命令已复制，电脑执行后回到本页会自动显示已授权", Toast.LENGTH_LONG).show()
                        },
                    )
                }
                ActionButton(
                    text = if (healRunning) "检测中…" else "立即检测并自愈",
                    kind = ActionKind.PRIMARY,
                    enabled = !healRunning,
                    onClick = {
                        healRunning = true
                        accessibility?.reconcile("手动", manual = true)
                        // 自愈最长等 30 秒重绑 + 写名单耗时；到点刷新权限与结果显示。
                        mainHandler.postDelayed({
                            healRunning = false
                            healPermGranted = accessibility?.writePermissionGranted() ?: false
                        }, 36_000L)
                    },
                )
            }
        }

        // 独立「自定义学习按键」区：按功能分类展示全部可控动作，车主自由选功能学任意方向盘键。
        val customCount = bindings.size
        ExpandableAdvancedSection(
            title = stringResource(R.string.settings_wheel_map_title),
            summary = stringResource(R.string.settings_wheel_map_summary),
            badge = if (customCount > 0) {
                stringResource(R.string.settings_wheel_map_badge_count, customCount) to BadgeTone.ACCENT
            } else {
                stringResource(R.string.settings_wheel_map_badge_default, WheelAction.entries.size) to BadgeTone.NEUTRAL
            },
        ) {
            ChoiceRow(
                title = stringResource(R.string.settings_wheel_map_category_title),
                options = categoryTabs,
                selected = selectedCategoryTab,
            ) {
                selectedCategoryTab = it
            }
            for (action in filteredActions) {
                val bound = bindings[action]
                GroupRow {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                RowTitle(action.title)
                                StatusBadge(
                                    text = action.category.label,
                                    tone = if (bound != null) BadgeTone.ACCENT else BadgeTone.NEUTRAL,
                                )
                            }
                            RowDescription(
                                text = action.summary,
                                color = Palette.Muted,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                            RowDescription(
                                text = if (bound != null) {
                                    stringResource(R.string.settings_wheel_map_bound, bound.displayLabel())
                                } else {
                                    stringResource(R.string.settings_wheel_map_unbound)
                                },
                                color = if (bound != null) Palette.Accent else Palette.Muted,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                                                val replaced = WheelKeyPolicy.conflictFor(bindings, action, captured)
                                                prefs.setCustomBinding(action, captured)
                                                bindings = prefs.customBindings()
                                                MediaKeys.syncPreferences(context)
                                                val toastText = if (replaced != null) {
                                                    context.getString(
                                                        R.string.settings_wheel_map_toast_bound_replaced,
                                                        captured.displayLabel(),
                                                        action.title,
                                                        replaced.title,
                                                    )
                                                } else {
                                                    context.getString(
                                                        R.string.settings_wheel_map_toast_bound,
                                                        captured.displayLabel(),
                                                        action.title,
                                                    )
                                                }
                                                Toast.makeText(context, toastText, Toast.LENGTH_SHORT).show()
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
            }
            if (customCount > 0) {
                GroupRow {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        ActionButton(
                            text = stringResource(R.string.settings_wheel_map_reset_all),
                            onClick = {
                                prefs.clearAllCustomBindings()
                                bindings = prefs.customBindings()
                                MediaKeys.syncPreferences(context)
                                Toast.makeText(context, resetToast, Toast.LENGTH_SHORT).show()
                            },
                        )
                    }
                }
            }
        }

        // 语音触发细节、屏蔽原车语音与星键手势单独收纳，避免干扰常用按键学习。
        ExpandableAdvancedSection(
            title = stringResource(R.string.settings_wheel_voice_detail_title),
            summary = stringResource(R.string.settings_wheel_voice_detail_summary),
        ) {
            if (voiceEnabled) {
                SwitchRow(
                    title = stringResource(R.string.settings_media_keys_voice_double_title),
                    summary = stringResource(R.string.settings_media_keys_voice_double_summary),
                    checked = doublePressVoice,
                ) {
                    doublePressVoice = it
                    prefs.doublePressVoice = it
                    MediaKeys.syncPreferences(context)
                }
                SwitchRow(
                    title = stringResource(R.string.settings_media_keys_voice_long_title),
                    summary = stringResource(R.string.settings_media_keys_voice_long_summary),
                    checked = voiceLongOnly,
                ) {
                    voiceLongOnly = it
                    prefs.voiceLongPressOnly = it
                    MediaKeys.syncPreferences(context)
                }
            }
            SwitchRow(
                title = stringResource(R.string.settings_media_keys_voice_block_car_title),
                summary = stringResource(R.string.settings_media_keys_voice_block_car_summary),
                checked = blockCarVoice,
                description = stringResource(R.string.settings_media_keys_voice_block_car_hint),
            ) {
                blockCarVoice = it
                prefs.blockCarVoiceDuringProjection = it
                MediaKeys.syncPreferences(context)
            }
            SwitchRow(
                title = "星键手势",
                summary = "先将方向盘星键学为播放 / 暂停，再开启。单击播放或暂停，双击下一首，长按上一首。",
                checked = starEnabled,
                enabled = musicEnabled && WheelAction.PLAY_PAUSE in bindings,
            ) {
                starEnabled = it
                prefs.starGestures = it
                MediaKeys.syncPreferences(context)
            }
        }
    }

    learningAction?.let { action ->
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
            RowDescription(stringResource(R.string.settings_wheel_map_dialog_body, action.title, action.summary))
        }
    }
}
