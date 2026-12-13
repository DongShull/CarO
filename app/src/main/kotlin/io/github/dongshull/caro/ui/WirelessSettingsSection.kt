package io.github.dongshull.caro.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.adb.AdbDeviceAutoReader
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.settings.WirelessPreferences
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.wifi.AdbSwitchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 无线连接的两项设置在设置页里分在两组：「连接方式」里是只用数据线连接，「启动」里是自动连接手机。切换立即生效。
 *
 * 这两行分在不同的组里、又互相影响（只用数据线连接开着时提示别的不起作用，自动连接手机开着时「启动」组要列出悬浮窗权限），
 * 所以状态放在这里，由设置页创建一份（[rememberWirelessSettingsState]）传给各行。BLE 广播的调试项随被动等待一起不再显示。
 */
@Stable
internal class WirelessSettingsState(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = WirelessPreferences(context)
    private val controller = (appContext as? CaroApp)?.wireless

    var wiredOnly by mutableStateOf(prefs.wiredOnly)
        private set
    var recoverInterruptedProjection by mutableStateOf(prefs.recoverInterruptedProjection)
        private set
    var connectOnBluetooth by mutableStateOf(prefs.connectOnBluetooth)
        private set
    var bluetoothSilentMode by mutableStateOf(prefs.bluetoothSilentMode)
        private set
    var bluetoothSilentAutoFullscreen by mutableStateOf(prefs.bluetoothSilentAutoFullscreen)
        private set
    var wifiDirect by mutableStateOf(prefs.wifiDirect)
        private set
    var carHotspot by mutableStateOf(prefs.carHotspot)
        private set
    var carHotspotName by mutableStateOf(prefs.carHotspotName)
        private set
    var carHotspotPassword by mutableStateOf(prefs.carHotspotPassword)
        private set
    var carHotspotFiveGhz by mutableStateOf(prefs.carHotspotFiveGhz)
        private set

    fun changeWiredOnly(value: Boolean) {
        prefs.wiredOnly = value
        controller?.onWiredOnlyChanged()
    }

    /** 无线方式：0 车机开热点、1 直连、2 车机自带热点。下一次无线连接生效，正在进行的连接照旧。 */
    fun changeWirelessMode(mode: Int) {
        prefs.wifiDirect = mode == 1
        prefs.carHotspot = mode == 2
    }

    fun changeCarHotspotName(value: String) {
        prefs.carHotspotName = value
    }

    fun changeCarHotspotPassword(value: String) {
        prefs.carHotspotPassword = value
    }

    fun changeCarHotspotFiveGhz(value: Boolean) {
        prefs.carHotspotFiveGhz = value
    }

    /** 将后台自动读取并落盘的车机热点配置同步回界面状态。 */
    fun syncHotspotFromPrefs() {
        carHotspotName = prefs.carHotspotName
        carHotspotPassword = prefs.carHotspotPassword
        carHotspotFiveGhz = prefs.carHotspotFiveGhz
    }

    fun changeProjectionRecovery(enabled: Boolean) {
        prefs.recoverInterruptedProjection = enabled
        controller?.onProjectionRecoverySettingChanged()
    }

    fun changeConnectOnBluetooth(value: Boolean) {
        prefs.connectOnBluetooth = value
        controller?.onConnectOnBluetoothChanged()
    }

    /** 切换「蓝牙触发静默运行」：开启时自动关闭「开机自动打开 CarO」（严格互斥）。 */
    fun changeBluetoothSilentMode(value: Boolean) {
        if (value && BootStart.isEnabled(appContext)) {
            BootStart.setEnabled(appContext, false)
            if (BootStart.isEnabled(appContext)) return
        }
        if (prefs.bluetoothSilentMode != value) {
            prefs.bluetoothSilentMode = value
            controller?.onBluetoothSilentModeChanged()
        }
    }

    fun changeBluetoothSilentAutoFullscreen(value: Boolean) {
        prefs.bluetoothSilentAutoFullscreen = value
    }

    fun syncBluetoothSilentFromPrefs() {
        bluetoothSilentMode = prefs.bluetoothSilentMode
        bluetoothSilentAutoFullscreen = prefs.bluetoothSilentAutoFullscreen
    }

    val preferenceStore get() = prefs.preferenceStore

    fun syncFromPrefs() {
        wiredOnly = prefs.wiredOnly
        recoverInterruptedProjection = prefs.recoverInterruptedProjection
        connectOnBluetooth = prefs.connectOnBluetooth
        wifiDirect = prefs.wifiDirect
        carHotspot = prefs.carHotspot
        syncBluetoothSilentFromPrefs()
        syncHotspotFromPrefs()
    }

}

@Composable
internal fun rememberWirelessSettingsState(): WirelessSettingsState {
    val context = LocalContext.current
    val state = remember(context) { WirelessSettingsState(context) }
    DisposableEffect(state) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            state.syncFromPrefs()
        }
        state.preferenceStore.registerOnSharedPreferenceChangeListener(listener)
        state.syncFromPrefs()
        onDispose { state.preferenceStore.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return state
}

/** 只用数据线连接（默认关）：开着时无线关掉，提示自动连接手机不起作用。 */
@Composable
internal fun WiredOnlySetting(state: WirelessSettingsState) {
    SwitchRow(
        title = stringResource(R.string.settings_wireless_wired_only),
        summary = stringResource(R.string.settings_wireless_wired_only_summary),
        checked = state.wiredOnly,
        description = stringResource(R.string.settings_wireless_wired_only_hint),
        note = if (state.wiredOnly) stringResource(R.string.settings_wireless_wired_only_note) else null,
        noteWarn = false,
        iconSpec = SettingsItemSpec.WIRED_ONLY,
        onCheckedChange = state::changeWiredOnly,
    )
}

/** 自动连接手机（默认开；存储的键沿用旧名「蓝牙连上自动连接」）。 */
@Composable
internal fun ConnectOnBluetoothSetting(state: WirelessSettingsState) {
    SwitchRow(
        title = stringResource(R.string.settings_wireless_connect_on_bt),
        summary = stringResource(R.string.settings_wireless_connect_on_bt_summary),
        checked = state.connectOnBluetooth,
        description = stringResource(R.string.settings_wireless_connect_on_bt_hint),
        iconSpec = SettingsItemSpec.CONNECT_ON_BLUETOOTH,
        onCheckedChange = state::changeConnectOnBluetooth,
    )
}

@Composable
internal fun ProjectionRecoverySetting(state: WirelessSettingsState) {
    SwitchRow(
        title = stringResource(R.string.settings_wireless_recovery_title),
        summary = stringResource(R.string.settings_wireless_recovery_summary),
        checked = state.recoverInterruptedProjection,
        description = stringResource(R.string.settings_wireless_recovery_desc),
        enabled = !state.wiredOnly,
        iconSpec = SettingsItemSpec.PROJECTION_RECOVERY,
        onCheckedChange = state::changeProjectionRecovery,
    )
}

/**
 * 蓝牙触发静默运行（免开机自启，默认关）：
 * - 与「开机自动打开 CarO」严格互斥（开启时自动关开机自启）；
 * - 依赖方向盘按键无障碍服务真实处于 Bound 状态，未绑定时明确提示并可一键跳转无障碍开关。
 */
@Composable
internal fun BluetoothSilentSettingDetails(state: WirelessSettingsState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val a11yConnected by CaroWheelKeyService.connected.collectAsStateWithLifecycle()
    var bindState by remember(context, a11yConnected) { mutableStateOf(CaroWheelKeyService.queryBindState(context)) }
    if (LocalSettingsQuery.current.isBlank()) DisposableEffect(context) {
        val owner = findLifecycleOwner(context)
        var pollJob: kotlinx.coroutines.Job? = null
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                pollJob?.cancel()
                bindState = CaroWheelKeyService.queryBindState(context)
                pollJob = scope.launch {
                    for (waitMs in longArrayOf(500L, 1_000L, 1_500L, 3_000L, 4_000L)) {
                        delay(waitMs)
                        bindState = CaroWheelKeyService.queryBindState(context)
                        if (bindState == CaroWheelKeyService.BindState.BOUND) break
                    }
                }
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose {
            owner?.lifecycle?.removeObserver(observer)
            pollJob?.cancel()
        }
    }

    val note = when {
        state.wiredOnly -> stringResource(R.string.settings_wireless_bt_silent_wired_only)
        !state.bluetoothSilentMode -> null
        bindState == CaroWheelKeyService.BindState.ENABLED_NOT_BOUND ->
            stringResource(R.string.settings_wireless_bt_silent_a11y_stale)
        bindState == CaroWheelKeyService.BindState.DISABLED ->
            stringResource(R.string.settings_wireless_bt_silent_a11y_disabled)
        else -> stringResource(R.string.settings_wireless_bt_silent_ready)
    }
    val warn = state.wiredOnly || (state.bluetoothSilentMode && bindState != CaroWheelKeyService.BindState.BOUND)
    val openA11y: (() -> Unit)? = if (state.bluetoothSilentMode && !state.wiredOnly && bindState != CaroWheelKeyService.BindState.BOUND) {
        { CaroWheelKeyService.openAccessibilitySettings(context) }
    } else {
        null
    }

    if (warn && note != null && LocalSettingsQuery.current.isBlank()) {
        GroupRow { RowNote(note, warn = true, onClick = openA11y) }
    }
    if (state.bluetoothSilentMode && !state.wiredOnly) {
        SwitchRow(
            title = stringResource(R.string.settings_wireless_bt_silent_fullscreen_title),
            summary = stringResource(R.string.settings_wireless_bt_silent_fullscreen_summary),
            checked = state.bluetoothSilentAutoFullscreen,
            iconSpec = SettingsItemSpec.BT_SILENT_AUTO_FULLSCREEN,
            onCheckedChange = state::changeBluetoothSilentAutoFullscreen,
        )
    }
}

/** 主连接设置中的协议选择，与首页和后台路由共用同一份策略。 */
@Composable
internal fun UnifiedProtocolModeSetting(
    mode: String,
    switchingMessage: String?,
    onModeChange: (String) -> Unit,
) {
    val app = LocalContext.current.applicationContext as? CaroApp ?: return
    val extensions by app.projectionRegistry.extensions.collectAsStateWithLifecycle()
    if (extensions.none { it.enabled && it.protocol.id == AppSettings.PROTOCOL_MODE_CARPLAY }) return

    val title = stringResource(R.string.settings_protocol_mode_title)
    val auto = stringResource(R.string.settings_protocol_mode_auto)
    val hiCar = stringResource(R.string.settings_protocol_mode_hicar)
    val carPlay = stringResource(R.string.settings_protocol_mode_carplay)
    if (!settingsMatch(SettingsItemSpec.PROTOCOL_MODE, title, auto, hiCar, carPlay, "切换 协议")) return

    val options = listOf(
        AppSettings.PROTOCOL_MODE_AUTO to auto,
        AppSettings.DEFAULT_PROTOCOL_HICAR to hiCar,
        AppSettings.PROTOCOL_MODE_CARPLAY to carPlay,
    )
    val current = options.firstOrNull { it.first == mode }?.second ?: auto
    var expanded by remember { mutableStateOf(false) }
    IconGroupRow(iconSpec = SettingsItemSpec.PROTOCOL_MODE, spacing = 8.dp) {
        RowHeader(
            title = title,
            help = stringResource(R.string.settings_protocol_mode_hint),
            summary = stringResource(R.string.settings_protocol_mode_summary),
        )
        Box {
            ActionButton(
                text = "$current ▾",
                enabled = switchingMessage == null,
                onClick = { expanded = true },
            )
            DropdownMenu(
                expanded = expanded && switchingMessage == null,
                onDismissRequest = { expanded = false },
                containerColor = Palette.Raised,
            ) {
                for ((id, label) in options) {
                    DropdownMenuItem(
                        modifier = Modifier.heightIn(min = 48.dp).semantics { selected = id == mode },
                        text = {
                            Text(
                                if (id == mode) "$label ✓" else label,
                                style = UiType.rowTitle(LocalCompact.current),
                                color = if (id == mode) Palette.Accent else Palette.Text,
                            )
                        },
                        onClick = {
                            expanded = false
                            onModeChange(id)
                        },
                    )
                }
            }
        }
        switchingMessage?.let { RowNote(it, warn = false) }
    }
}

/**
 * HiCar 与 CarPlay 共用的统一投屏 Wi-Fi 频段设置（改进 8）：
 * 自动（优先 5 GHz，不可用或劣化自动回退 2.4 GHz） / 2.4 GHz / 5 GHz，切换协议即时继承。
 */
@Composable
internal fun UnifiedWifiBandSetting(settings: AppSettings) {
    var band by remember(settings) { mutableIntStateOf(settings.projectionWifiBand) }
    val selectedIdx = when (band) {
        io.github.dongshull.caro.projection.api.ProjectionWifiBand.BAND_2_4_GHZ -> 1
        io.github.dongshull.caro.projection.api.ProjectionWifiBand.BAND_5_GHZ -> 2
        else -> 0
    }
    CardChoiceRow(
        title = stringResource(R.string.settings_projection_wifi_band),
        summary = stringResource(R.string.settings_projection_wifi_band_summary),
        options = listOf(
            CardOption(
                stringResource(R.string.settings_projection_wifi_band_auto),
                stringResource(R.string.settings_projection_wifi_band_auto_desc),
            ),
            CardOption(
                stringResource(R.string.settings_projection_wifi_band_24),
                stringResource(R.string.settings_projection_wifi_band_24_desc),
            ),
            CardOption(
                stringResource(R.string.settings_projection_wifi_band_5),
                stringResource(R.string.settings_projection_wifi_band_5_desc),
            ),
        ),
        selected = selectedIdx,
        description = stringResource(R.string.settings_projection_wifi_band_hint),
        iconSpec = SettingsItemSpec.PROJECTION_WIFI_BAND,
    ) { idx ->
        val next = when (idx) {
            1 -> io.github.dongshull.caro.projection.api.ProjectionWifiBand.BAND_2_4_GHZ
            2 -> io.github.dongshull.caro.projection.api.ProjectionWifiBand.BAND_5_GHZ
            else -> io.github.dongshull.caro.projection.api.ProjectionWifiBand.AUTO
        }
        band = next
        settings.projectionWifiBand = next
    }
}

/** 无线方式（默认车机开热点）：「5 GHz 直连」是试验功能；系统不支持时不显示这一行。 */
@Composable
internal fun WirelessModeSetting(state: WirelessSettingsState) {
    if (!WirelessPreferences.wifiDirectSupported) return
    // 搜索词与当前无线模式解耦：切在任意模式时，搜「车机热点」「热点密码」「暂停扫描」等子项都能命中本卡片。
    val detailSearchResources = listOf(
        R.string.settings_scan_pause,
        R.string.settings_scan_pause_summary,
        R.string.settings_scan_pause_hint,
        R.string.settings_car_hotspot_name,
        R.string.settings_car_hotspot_password,
        R.string.settings_car_hotspot_band,
        R.string.settings_car_hotspot_band_summary,
        R.string.settings_car_hotspot_auto,
        R.string.settings_car_hotspot_auto_summary,
        R.string.settings_car_hotspot_auto_hint,
    )
    val detailSearchTerms = detailSearchResources.map { stringResource(it) }
    CardChoiceRow(
        title = stringResource(R.string.settings_wireless_mode),
        summary = stringResource(R.string.settings_wireless_mode_summary),
        options = listOf(
            CardOption(stringResource(R.string.settings_wireless_mode_hotspot), stringResource(R.string.settings_wireless_mode_hotspot_text)),
            CardOption(stringResource(R.string.settings_wireless_mode_direct), stringResource(R.string.settings_wireless_mode_direct_text)),
            CardOption(stringResource(R.string.settings_wireless_mode_car), stringResource(R.string.settings_wireless_mode_car_text)),
        ),
        selected = when {
            state.carHotspot -> 2
            state.wifiDirect -> 1
            else -> 0
        },
        description = stringResource(R.string.settings_wireless_mode_hint),
        iconSpec = SettingsItemSpec.WIRELESS_MODE,
        detailSearchTerms = detailSearchTerms,
        // 选中的方式自己的设置放在卡片下面的面板里（见 CardChoiceRow）。
        detail = { mode ->
            when (mode) {
                1 -> {
                    {
                        DetailNote(stringResource(R.string.settings_wireless_mode_direct_note), warn = true)
                        ScanPauseSetting()
                    }
                }
                2 -> {
                    {
                        DetailNote(stringResource(R.string.settings_wireless_mode_car_note))
                        CarHotspotFields(state)
                        CarHotspotAutoSetting()
                        ScanPauseSetting()
                    }
                }
                else -> null
            }
        },
    ) { state.changeWirelessMode(it) }
}


/** 车机自带热点的名称、密码（支持一键/自动经本机 ADB 同步，无需手动输入；已同步时折叠手动输入框）和频段。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CarHotspotFields(state: WirelessSettingsState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val syncTick by AdbDeviceAutoReader.hotspotSyncTick.collectAsStateWithLifecycle()
    var autoReading by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val hasCredentials = state.carHotspotName.isNotEmpty() && state.carHotspotPassword.isNotEmpty()
    var showManualFields by remember { mutableStateOf(!hasCredentials) }

    LaunchedEffect(syncTick) {
        state.syncHotspotFromPrefs()
        if (syncTick > 0 && state.carHotspotName.isNotEmpty() && state.carHotspotPassword.isNotEmpty()) {
            showManualFields = false
        }
    }
    // 切入「车机自带热点」且尚未有完整凭据时，自动在 IO 线程静默尝试读取系统热点配置（不弹窗）。
    if (LocalSettingsQuery.current.isBlank()) LaunchedEffect(Unit) {
        if (state.carHotspotName.isEmpty() || state.carHotspotPassword.isEmpty()) {
            val res = withContext(Dispatchers.IO) {
                AdbDeviceAutoReader.probeCarHotspotSync(context, "设置页打开车机自带热点", overwriteExisting = true)
            }
            if (res.outcome == AdbDeviceAutoReader.Outcome.FOUND) {
                state.syncHotspotFromPrefs()
                if (state.carHotspotName.isNotEmpty() && state.carHotspotPassword.isNotEmpty()) {
                    showManualFields = false
                }
            }
        }
    }

    val readOkMsg = stringResource(R.string.settings_car_hotspot_read_ok)
    val readAdbOffMsg = stringResource(R.string.settings_car_hotspot_read_adb_off)
    val readNeedAuthMsg = stringResource(R.string.settings_car_hotspot_read_need_auth)
    val readUnavailableMsg = stringResource(R.string.settings_car_hotspot_read_unavailable)

    val triggerAutoRead: () -> Unit = {
        if (!autoReading) {
            autoReading = true
            feedback = null
            scope.launch {
                val res = withContext(Dispatchers.IO) {
                    AdbDeviceAutoReader.probeCarHotspotSync(
                        context = context,
                        reason = "用户手动自动读取热点",
                        overwriteExisting = true,
                        forceRetry = true,
                    )
                }
                when (res.outcome) {
                    AdbDeviceAutoReader.Outcome.FOUND -> {
                        state.syncHotspotFromPrefs()
                        autoReading = false
                        val cfg = res.config
                        feedback = if (cfg != null && cfg.passphrase.isEmpty()) {
                            context.getString(R.string.settings_car_hotspot_read_open_ap, cfg.ssid) to false
                        } else {
                            readOkMsg to true
                        }
                    }
                    AdbDeviceAutoReader.Outcome.NOT_APPROVED -> {
                        feedback = readNeedAuthMsg to false
                        val adbMgr = (context.applicationContext as? CaroApp)?.localAdbManager
                        if (adbMgr != null) {
                            adbMgr.requestAuthorization(reason = "自动读取车机热点配置") { authRes, _ ->
                                scope.launch {
                                    if (authRes == AdbSwitchResult.DONE) {
                                        val retry = withContext(Dispatchers.IO) {
                                            AdbDeviceAutoReader.probeCarHotspotSync(
                                                context = context,
                                                reason = "授权后自动读取热点",
                                                overwriteExisting = true,
                                                forceRetry = true,
                                            )
                                        }
                                        state.syncHotspotFromPrefs()
                                        val cfg = retry.config
                                        feedback = when {
                                            retry.outcome == AdbDeviceAutoReader.Outcome.FOUND && cfg != null && cfg.passphrase.isEmpty() ->
                                                context.getString(R.string.settings_car_hotspot_read_open_ap, cfg.ssid) to false
                                            retry.outcome == AdbDeviceAutoReader.Outcome.FOUND -> readOkMsg to true
                                            else -> readUnavailableMsg to false
                                        }
                                    } else if (authRes == AdbSwitchResult.ADB_OFF) {
                                        feedback = readAdbOffMsg to false
                                    } else {
                                        feedback = readUnavailableMsg to false
                                    }
                                    autoReading = false
                                }
                            }
                        } else {
                            autoReading = false
                        }
                    }
                    AdbDeviceAutoReader.Outcome.ADB_OFF -> {
                        autoReading = false
                        feedback = readAdbOffMsg to false
                    }
                    else -> {
                        autoReading = false
                        feedback = readUnavailableMsg to false
                    }
                }
            }
        }
    }

    val dpadEscape: Modifier.() -> Modifier = {
        onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when (event.key) {
                Key.DirectionDown -> {
                    keyboardController?.hide()
                    focusManager.moveFocus(FocusDirection.Down)
                    true
                }
                Key.DirectionUp -> {
                    keyboardController?.hide()
                    focusManager.moveFocus(FocusDirection.Up)
                    true
                }
                else -> false
            }
        }
    }
    GroupRow(spacing = 8.dp) {
        if (hasCredentials) {
            val bandLabel = if (state.carHotspotFiveGhz) "5 GHz" else "2.4 GHz"
            RowDescription(
                text = stringResource(R.string.settings_car_hotspot_synced_summary, state.carHotspotName, bandLabel),
                color = Palette.Positive,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ActionButton(
                text = stringResource(
                    when {
                        autoReading -> R.string.settings_car_hotspot_auto_reading
                        hasCredentials -> R.string.settings_car_hotspot_auto_reread_btn
                        else -> R.string.settings_car_hotspot_auto_read_btn
                    },
                ),
                kind = if (hasCredentials) ActionKind.NORMAL else ActionKind.PRIMARY,
                enabled = !autoReading,
                onClick = triggerAutoRead,
            )
            if (hasCredentials) {
                ActionButton(
                    text = stringResource(
                        if (showManualFields) R.string.settings_car_hotspot_manual_hide else R.string.settings_car_hotspot_manual_edit,
                    ),
                    onClick = { showManualFields = !showManualFields },
                )
            }
        }
        feedback?.let { (text, positive) ->
            RowDescription(text, color = if (positive) Palette.Positive else Palette.Warn)
        }

        if (showManualFields || !hasCredentials) {
            val name: @Composable (Modifier) -> Unit = { modifier ->
                OutlinedTextField(
                    value = state.carHotspotName,
                    onValueChange = { state.changeCarHotspotName(it) },
                    label = { Text(stringResource(R.string.settings_car_hotspot_name)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Next) }),
                    modifier = modifier.dpadEscape(),
                )
            }
            var showHotspotPassword by remember { mutableStateOf(false) }
            val password: @Composable (Modifier) -> Unit = { modifier ->
                OutlinedTextField(
                    value = state.carHotspotPassword,
                    onValueChange = { state.changeCarHotspotPassword(it) },
                    label = { Text(stringResource(R.string.settings_car_hotspot_password)) },
                    singleLine = true,
                    visualTransformation = if (showHotspotPassword) {
                        androidx.compose.ui.text.input.VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        androidx.compose.material3.IconButton(onClick = { showHotspotPassword = !showHotspotPassword }) {
                            androidx.compose.material3.Icon(
                                imageVector = if (showHotspotPassword) Glyphs.PasswordVisible else Glyphs.PasswordHidden,
                                contentDescription = stringResource(
                                    if (showHotspotPassword) R.string.settings_password_hide else R.string.settings_password_show,
                                ),
                                tint = Palette.Text2,
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        keyboardController?.hide()
                        focusManager.moveFocus(FocusDirection.Down)
                    }),
                    modifier = modifier.dpadEscape(),
                )
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (maxWidth >= FIELDS_ACROSS_MIN) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        name(Modifier.weight(1f))
                        password(Modifier.weight(1f))
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        name(Modifier.fillMaxWidth())
                        password(Modifier.fillMaxWidth())
                    }
                }
            }
        }
        if (!hasCredentials) {
            RowNote(stringResource(R.string.settings_car_hotspot_missing))
        }
    }
    ChoiceRow(
        title = stringResource(R.string.settings_car_hotspot_band),
        summary = stringResource(R.string.settings_car_hotspot_band_summary),
        options = listOf("2.4 GHz", "5 GHz"),
        selected = if (state.carHotspotFiveGhz) 1 else 0,
        description = stringResource(R.string.settings_car_hotspot_band_hint),
        iconSpec = SettingsItemSpec.CAR_HOTSPOT_BAND,
    ) { state.changeCarHotspotFiveGhz(it == 1) }
}

/** 热点名和密码并排放的最小宽度。 */
private val FIELDS_ACROSS_MIN = 560.dp
