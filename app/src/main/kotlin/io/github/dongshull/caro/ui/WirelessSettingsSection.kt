package io.github.dongshull.caro.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.diagnostics.DiagnosticDecisionLog
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.settings.WirelessMode
import io.github.dongshull.caro.settings.WirelessPreferences
import io.github.dongshull.caro.startup.BootStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    var connectOnBluetooth by mutableStateOf(prefs.connectOnBluetooth)
        private set
    var bluetoothSilentMode by mutableStateOf(prefs.bluetoothSilentMode)
        private set
    var bluetoothSilentAutoFullscreen by mutableStateOf(prefs.bluetoothSilentAutoFullscreen)
        private set
    var wirelessMode by mutableStateOf(prefs.wirelessMode)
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
        if (value != wiredOnly) DiagnosticDecisionLog.decision("仅数据线连接开关变更：$wiredOnly -> $value")
        wiredOnly = value
        prefs.wiredOnly = value
        controller?.onWiredOnlyChanged()
    }

    /** 无线方式滑块：0 5 GHz 直连、1 车机开热点、2 车机自带热点。下一次无线连接生效，正在进行的连接照旧。 */
    fun changeWirelessMode(mode: Int) {
        val next = WirelessMode.entries.getOrNull(mode) ?: return
        val nextDirect = next == WirelessMode.DIRECT
        val nextCarHotspot = next == WirelessMode.CAR_HOTSPOT
        val changed = next != wirelessMode
        if (changed) {
            val label = when (next) {
                WirelessMode.DIRECT -> "5 GHz 直连"
                WirelessMode.LOCAL_HOTSPOT -> "车机开热点"
                WirelessMode.CAR_HOTSPOT -> "车机自带热点"
            }
            DiagnosticDecisionLog.decision("无线方式变更：$label（mode=$mode）")
        }
        wirelessMode = next
        wifiDirect = nextDirect
        carHotspot = nextCarHotspot
        prefs.wirelessMode = next
        if (changed) {
            (appContext as? CaroApp)?.hostHotspotProvisionerIfCreated?.invalidate("无线方式变更")
            if (nextCarHotspot) (appContext as? CaroApp)?.launchStartupPreProbe("切换车机自带热点")
        }
    }

    fun changeCarHotspotName(value: String) {
        if (value != carHotspotName) {
            (appContext as? CaroApp)?.hostHotspotProvisionerIfCreated?.invalidate("手动热点名变更")
        }
        carHotspotName = value
        prefs.carHotspotName = value
    }

    fun changeCarHotspotPassword(value: String) {
        if (value != carHotspotPassword) {
            (appContext as? CaroApp)?.hostHotspotProvisionerIfCreated?.invalidate("手动热点密码变更")
        }
        carHotspotPassword = value
        prefs.carHotspotPassword = value
    }

    fun changeCarHotspotFiveGhz(value: Boolean) {
        if (value != carHotspotFiveGhz) {
            DiagnosticDecisionLog.decision("车机自带热点频段偏好变更：${if (carHotspotFiveGhz) "5 GHz" else "2.4 GHz"} -> ${if (value) "5 GHz" else "2.4 GHz"}")
            (appContext as? CaroApp)?.hostHotspotProvisionerIfCreated?.invalidate("车机热点频段偏好变更")
        }
        carHotspotFiveGhz = value
        prefs.carHotspotFiveGhz = value
    }

    fun changeConnectOnBluetooth(value: Boolean) {
        if (value != connectOnBluetooth) DiagnosticDecisionLog.decision("自动连接手机开关变更：$connectOnBluetooth -> $value")
        connectOnBluetooth = value
        prefs.connectOnBluetooth = value
        controller?.onConnectOnBluetoothChanged()
    }

    /** 切换「蓝牙触发静默运行」：开启时自动关闭「开机自动打开 CarO」（严格互斥）。 */
    fun changeBluetoothSilentMode(value: Boolean) {
        if (value != bluetoothSilentMode) {
            DiagnosticDecisionLog.decision("蓝牙触发静默运行开关变更：$bluetoothSilentMode -> $value（当前开机自启=${BootStart.isEnabled(appContext)}）")
        }
        bluetoothSilentMode = value
        prefs.bluetoothSilentMode = value
        if (value && BootStart.isEnabled(appContext)) {
            BootStart.setEnabled(appContext, false)
        }
        controller?.onBluetoothSilentModeChanged()
    }

    fun changeBluetoothSilentAutoFullscreen(value: Boolean) {
        if (value != bluetoothSilentAutoFullscreen) {
            DiagnosticDecisionLog.decision("蓝牙静默自动全屏弹出变更：$bluetoothSilentAutoFullscreen -> $value")
        }
        bluetoothSilentAutoFullscreen = value
        prefs.bluetoothSilentAutoFullscreen = value
    }

    fun syncBluetoothSilentFromPrefs() {
        bluetoothSilentMode = prefs.bluetoothSilentMode
        bluetoothSilentAutoFullscreen = prefs.bluetoothSilentAutoFullscreen
    }

}

@Composable
internal fun rememberWirelessSettingsState(): WirelessSettingsState {
    val context = LocalContext.current
    return remember(context) { WirelessSettingsState(context) }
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
        onCheckedChange = state::changeConnectOnBluetooth,
    )
}

/**
 * 蓝牙触发静默运行（免开机自启，默认关）：
 * - 与「开机自动打开 CarO」严格互斥（开启时自动关开机自启）；
 * - 依赖方向盘按键无障碍服务真实处于 Bound 状态，未绑定时明确提示并可一键跳转无障碍开关。
 */
@Composable
internal fun BluetoothSilentSetting(state: WirelessSettingsState, onBootStateChanged: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val a11yConnected by CaroWheelKeyService.connected.collectAsState()
    var bindState by remember(context, a11yConnected) { mutableStateOf(CaroWheelKeyService.queryBindState(context)) }
    DisposableEffect(context) {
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

    SwitchRow(
        title = stringResource(R.string.settings_wireless_bt_silent_title),
        summary = stringResource(R.string.settings_wireless_bt_silent_summary),
        checked = state.bluetoothSilentMode,
        enabled = !state.wiredOnly,
        description = stringResource(R.string.settings_wireless_bt_silent_hint),
        note = note,
        noteWarn = warn,
        onNoteClick = openA11y,
        onCheckedChange = { checked ->
            state.changeBluetoothSilentMode(checked)
            if (checked) onBootStateChanged()
        },
    )

    if (state.bluetoothSilentMode && !state.wiredOnly) {
        SwitchRow(
            title = stringResource(R.string.settings_wireless_bt_silent_fullscreen_title),
            summary = stringResource(R.string.settings_wireless_bt_silent_fullscreen_summary),
            checked = state.bluetoothSilentAutoFullscreen,
            onCheckedChange = state::changeBluetoothSilentAutoFullscreen,
        )
    }
}

/** 无线方式（默认 5 GHz 直连）：长方形滑块左右拖动切 5 GHz 直连 / 车机开热点 / 车机自带热点；失败自动按顺序回退。 */
@Composable
internal fun WirelessModeSetting(state: WirelessSettingsState) {
    if (!WirelessPreferences.wifiDirectSupported) return
    SwipeChoiceRow(
        title = stringResource(R.string.settings_wireless_mode),
        summary = stringResource(R.string.settings_wireless_mode_summary),
        options = listOf(
            stringResource(R.string.settings_wireless_mode_direct),
            stringResource(R.string.settings_wireless_mode_hotspot),
            stringResource(R.string.settings_wireless_mode_car),
        ),
        selected = state.wirelessMode.ordinal,
        description = stringResource(R.string.settings_wireless_mode_hint),
        // 选中的方式自己的设置放在滑块下面的面板里。
        detail = { mode ->
            when (mode) {
                0 -> {
                    {
                        DetailNote(stringResource(R.string.settings_wireless_mode_direct_text))
                        DetailNote(stringResource(R.string.settings_wireless_mode_direct_note), warn = true)
                        ScanPauseSetting()
                    }
                }
                1 -> {
                    {
                        DetailNote(stringResource(R.string.settings_wireless_mode_hotspot_text))
                    }
                }
                2 -> {
                    {
                        val app = LocalContext.current.applicationContext as? CaroApp
                        val hotspotNotice = app?.hostHotspotProvisionerIfCreated?.uiNotice?.collectAsState()?.value
                        DetailNote(stringResource(R.string.settings_wireless_mode_car_text))
                        DetailNote(stringResource(R.string.settings_wireless_mode_car_note))
                        if (hotspotNotice != null) {
                            DetailNote(hotspotNotice.message, warn = hotspotNotice.warn)
                        }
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


/** 车机自带热点的名称、密码（输入即保存，密码显示成圆点；宽屏时并排）和频段。 */
@Composable
private fun CarHotspotFields(state: WirelessSettingsState) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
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
        val password: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedTextField(
                value = state.carHotspotPassword,
                onValueChange = { state.changeCarHotspotPassword(it) },
                label = { Text(stringResource(R.string.settings_car_hotspot_password)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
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
        if (state.carHotspotName.isEmpty() || state.carHotspotPassword.isEmpty()) {
            RowNote(stringResource(R.string.settings_car_hotspot_missing))
        }
    }
    ChoiceRow(
        title = stringResource(R.string.settings_car_hotspot_band),
        summary = stringResource(R.string.settings_car_hotspot_band_summary),
        options = listOf("2.4 GHz", "5 GHz"),
        selected = if (state.carHotspotFiveGhz) 1 else 0,
        description = stringResource(R.string.settings_car_hotspot_band_hint),
    ) { state.changeCarHotspotFiveGhz(it == 1) }
}

/** 热点名和密码并排放的最小宽度。 */
private val FIELDS_ACROSS_MIN = 560.dp
