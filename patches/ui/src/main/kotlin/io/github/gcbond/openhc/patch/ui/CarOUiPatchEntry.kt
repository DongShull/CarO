package io.github.gcbond.openhc.patch.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.DisplayArea
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.host.CarOShellHost
import io.github.gcbond.openhc.host.CarOUiProvider
import io.github.gcbond.openhc.host.HiCarProtocolSpec
import io.github.gcbond.openhc.host.MainActivityUiBridge
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.projection.api.ProjectionPhase
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.PendingSetting
import io.github.gcbond.openhc.settings.ReconnectReminder
import io.github.gcbond.openhc.ui.ExtensionHomeActions
import io.github.gcbond.openhc.ui.HomeActions
import io.github.gcbond.openhc.ui.HomeScreen
import io.github.gcbond.openhc.ui.OpenHcTheme
import io.github.gcbond.openhc.ui.Palette
import io.github.gcbond.openhc.ui.ProjectionScreen
import io.github.gcbond.openhc.ui.ReconnectReminderDialog
import io.github.gcbond.openhc.ui.SettingsScreen
import io.github.gcbond.openhc.ui.WirelessActions
import io.github.gcbond.openhc.ui.pendingSettingsSnapshot
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessUiState
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * CarO 全量界面与交互热更补丁（`ui-v<ver>.hcp`）主入口：
 * 通过 [CarOUiProvider] 接管 [MainActivity] 的 Compose 界面树，实现首页、设置页、投屏页、
 * 诊断页、主题与扩展面板 100% 独立热更新，不依赖主壳内嵌任何 Compose 字节码。
 */
class CarOUiPatchEntry : CarOUiProvider {

    override fun attachMainUi(
        activity: ComponentActivity,
        host: CarOShellHost,
        bridge: MainActivityUiBridge,
    ) {
        val settings = AppSettings(activity)
        syncTheme(settings.themeMode, settings.resolveDark(activity))
        val identity = IdentityLoader.load(activity)
        activity.setContent {
            OpenHcTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = Palette.Background) {
                    CarOAppRoot(
                        host = host,
                        settings = settings,
                        identity = identity,
                        bridge = bridge,
                    )
                }
            }
        }
    }

    override fun syncTheme(themeMode: Int, dark: Boolean) {
        Palette.themeMode = themeMode
        Palette.dark = dark
    }

    override fun isDarkTheme(): Boolean = Palette.dark
}

private const val SCREEN_HOME = "HOME"
private const val SCREEN_SETTINGS = "SETTINGS"
private const val SCREEN_PROJECTION = "PROJECTION"

@Composable
private fun CarOAppRoot(
    host: CarOShellHost,
    settings: AppSettings,
    identity: IdentityLoader.Result,
    bridge: MainActivityUiBridge,
) {
    val hiCar = host.hiCarRuntime
    val hiCarInstalled = hiCar != null
    val fallbackWiredState = remember { MutableStateFlow(ConnectionUiState()) }
    val fallbackWirelessState = remember { MutableStateFlow(WirelessUiState()) }
    val fallbackDecoder = remember { MutableStateFlow<VideoDecoder?>(null) }
    val fallbackResets = remember { MutableStateFlow(0) }

    val state by (hiCar?.wired?.state ?: fallbackWiredState).collectAsState()
    val wState by (hiCar?.wireless?.state ?: fallbackWirelessState).collectAsState()
    val allExtensions by host.projection.extensions.collectAsState()
    val enabledExtensions = remember(allExtensions) { allExtensions.filter { it.enabled } }
    val wirelessProjecting = wState.phase == WirelessPhase.PROJECTING

    // 使用基础 String 存进 rememberSaveable，避免跨进程恢复 Bundle 时查找补丁内部枚举类。
    var screen by rememberSaveable { mutableStateOf(SCREEN_HOME) }
    var selectedProtocolId by rememberSaveable {
        val preferred = settings.defaultProtocolId
        val initial = when {
            allExtensions.any { it.enabled && it.protocol.id == preferred } -> preferred
            !hiCarInstalled && allExtensions.any { it.enabled } -> allExtensions.first { it.enabled }.protocol.id
            else -> HiCarProtocolSpec.PROTOCOL_ID
        }
        mutableStateOf(initial)
    }
    var projectionProtocolId by rememberSaveable { mutableStateOf(HiCarProtocolSpec.PROTOCOL_ID) }
    var projectionWireless by rememberSaveable { mutableStateOf(false) }
    var autoShownAttempt by remember { mutableIntStateOf(0) }
    var autoShownWireless by remember { mutableIntStateOf(0) }
    var autoShownExtKey by remember { mutableStateOf("") }
    val context = LocalContext.current
    var settingsOnEntry by remember { mutableStateOf<Map<PendingSetting, String>?>(null) }
    var reconnectReminder by remember { mutableStateOf<List<PendingSetting>>(emptyList()) }
    var reminderWhileProjecting by remember { mutableStateOf(false) }

    val openSettings = remember(context, settings, bridge) {
        {
            settingsOnEntry = pendingSettingsSnapshot(context, settings)
            bridge.onSettingsOpened()
            screen = SCREEN_SETTINGS
        }
    }

    val projectingExt = enabledExtensions.firstOrNull { it.state.phase == ProjectionPhase.PROJECTING }
    LaunchedEffect(screen) {
        val screenName = when (screen) {
            SCREEN_HOME -> "首页"
            SCREEN_SETTINGS -> "设置页"
            else -> "投屏画面（协议=$projectionProtocolId）"
        }
        Log.i("OpenHC-App", "界面切换：$screenName")
    }
    LaunchedEffect(enabledExtensions) {
        if (selectedProtocolId != HiCarProtocolSpec.PROTOCOL_ID &&
            enabledExtensions.none { it.protocol.id == selectedProtocolId }
        ) {
            selectedProtocolId = HiCarProtocolSpec.PROTOCOL_ID
        }
    }

    LaunchedEffect(
        state.phase,
        state.attempt,
        wState.phase,
        wState.attempt,
        projectingExt?.protocol?.id,
        projectingExt?.state?.attempt,
    ) {
        val extKey = projectingExt?.let { "${it.protocol.id}:${it.state.attempt}" }.orEmpty()
        when {
            wirelessProjecting && autoShownWireless != wState.attempt -> {
                autoShownWireless = wState.attempt
                selectedProtocolId = HiCarProtocolSpec.PROTOCOL_ID
                projectionProtocolId = HiCarProtocolSpec.PROTOCOL_ID
                projectionWireless = true
                screen = SCREEN_PROJECTION
            }
            state.phase == Phase.PROJECTING && autoShownAttempt != state.attempt -> {
                autoShownAttempt = state.attempt
                selectedProtocolId = HiCarProtocolSpec.PROTOCOL_ID
                projectionProtocolId = HiCarProtocolSpec.PROTOCOL_ID
                projectionWireless = false
                screen = SCREEN_PROJECTION
            }
            projectingExt != null && autoShownExtKey != extKey -> {
                autoShownExtKey = extKey
                selectedProtocolId = projectingExt.protocol.id
                projectionProtocolId = projectingExt.protocol.id
                screen = SCREEN_PROJECTION
            }
            screen == SCREEN_PROJECTION && projectionProtocolId != HiCarProtocolSpec.PROTOCOL_ID &&
                projectingExt?.protocol?.id != projectionProtocolId -> screen = SCREEN_HOME
            screen == SCREEN_PROJECTION && projectionProtocolId == HiCarProtocolSpec.PROTOCOL_ID &&
                projectionWireless && !wirelessProjecting -> screen = SCREEN_HOME
            screen == SCREEN_PROJECTION && projectionProtocolId == HiCarProtocolSpec.PROTOCOL_ID &&
                !projectionWireless && state.phase != Phase.PROJECTING -> screen = SCREEN_HOME
            state.phase == Phase.PAIRING && screen == SCREEN_SETTINGS -> screen = SCREEN_HOME
        }
    }

    val closeSettings = {
        val before = settingsOnEntry
        settingsOnEntry = null
        if (before != null) {
            reconnectReminder = ReconnectReminder.changed(
                before,
                pendingSettingsSnapshot(context, settings),
                wiredActive = ReconnectReminder.wiredUsesOldSettings(state.phase),
                wirelessActive = ReconnectReminder.wirelessUsesOldSettings(wState.phase),
            )
            reminderWhileProjecting = state.phase == Phase.PROJECTING || wirelessProjecting
        }
        bridge.onSettingsClosed()
        screen = SCREEN_HOME
    }

    BackHandler(enabled = screen != SCREEN_HOME) {
        if (screen == SCREEN_SETTINGS) closeSettings() else screen = SCREEN_HOME
    }

    val actions = remember(hiCar, bridge) {
        HomeActions(
            onStart = bridge::requestStartWired,
            onStop = { hiCar?.wired?.stop() },
            onRetryNow = { hiCar?.wired?.retryNow() },
            onGrantVpn = bridge::requestStartWired,
            onResetTrustStore = { hiCar?.wired?.resetTrustStoreAndStart() },
            phonePlugged = { hiCar?.wired?.phonePlugged() == true },
        )
    }

    val wirelessActions = remember(hiCar, bridge, openSettings, wirelessProjecting) {
        WirelessActions(
            onStart = bridge::requestStartWireless,
            onStop = { hiCar?.wireless?.stop() },
            onShowProjection = {
                if (wirelessProjecting) {
                    projectionProtocolId = HiCarProtocolSpec.PROTOCOL_ID
                    projectionWireless = true
                    screen = SCREEN_PROJECTION
                }
            },
            onOpenSettings = openSettings,
            onOpenAppSettings = bridge::openWirelessAppSettings,
            onEnableBluetooth = bridge::requestEnableBluetooth,
            onResetTrustStore = { hiCar?.wireless?.resetTrustStoreAndStart() },
        )
    }

    val extensionActions = remember(host, bridge, enabledExtensions) {
        ExtensionHomeActions(
            onSelectMode = { id, modeId ->
                Log.i("OpenHC-App", "切换扩展连接方式：$id -> $modeId")
                host.projection.selectExtensionMode(id, modeId)
            },
            onStart = bridge::requestStartExtension,
            onStop = { id ->
                Log.i("OpenHC-App", "手动停止扩展协议：$id")
                host.projection.stopExtension(id)
            },
            onShowProjection = { id ->
                if (enabledExtensions.any { it.protocol.id == id && it.state.isProjecting }) {
                    projectionProtocolId = id
                    screen = SCREEN_PROJECTION
                }
            },
        )
    }

    when (screen) {
        SCREEN_HOME -> HomeScreen(
            wired = state,
            wireless = wState,
            identity = identity,
            actions = actions,
            wirelessActions = wirelessActions,
            onShowProjection = {
                if (state.phase == Phase.PROJECTING) {
                    projectionProtocolId = HiCarProtocolSpec.PROTOCOL_ID
                    projectionWireless = false
                    screen = SCREEN_PROJECTION
                }
            },
            onOpenSettings = openSettings,
            enabledExtensions = enabledExtensions,
            selectedProtocolId = selectedProtocolId,
            onSelectProtocol = { next ->
                if (next != selectedProtocolId) {
                    Log.i("OpenHC-App", "首页切换投屏协议：$selectedProtocolId -> $next")
                    selectedProtocolId = next
                }
            },
            extensionActions = extensionActions,
            hiCarInstalled = hiCarInstalled,
            onInstallHiCarModule = {
                if (host.hotPatch.state.value.modules.none { it.module == "hicar" }) {
                    host.hotPatch.checkForPatches(silent = false)
                } else {
                    host.hotPatch.installOrUpdate("hicar")
                }
            },
        )
        SCREEN_SETTINGS -> {
            val configuration = LocalConfiguration.current
            val screenSpec = remember(configuration, settings.fullScreen) {
                DisplayArea.screenFor(context, settings.fullScreen)
            }
            val systemBluetooth = remember(context) { DeviceInfo.systemBluetoothAddress(context) }
            SettingsScreen(settings, screenSpec, systemBluetooth, onBack = closeSettings)
        }
        else -> if (projectionProtocolId != HiCarProtocolSpec.PROTOCOL_ID) {
            val extSnapshot = enabledExtensions.firstOrNull { it.protocol.id == projectionProtocolId }
            val extBackend = host.projection.backend(projectionProtocolId)
            if (extSnapshot != null && extBackend != null) {
                ProjectionScreen(
                    state = extSnapshot.state.view.copy(
                        fullScreen = DisplayArea.activeFullScreen,
                    ),
                    decoder = null,
                    touchResets = 0,
                    onInput = extBackend::sendInput,
                    onSurfaceChanged = extBackend::attachSurface,
                )
            }
        } else if (projectionWireless) {
            val wDecoder by (hiCar?.wireless?.decoder ?: fallbackDecoder).collectAsState()
            val wTouchResets by (hiCar?.wireless?.touchResets ?: fallbackResets).collectAsState()
            ProjectionScreen(
                state = wState.projection.toProjectionViewState(DisplayArea.activeFullScreen),
                decoder = wDecoder,
                touchResets = wTouchResets,
                onInput = { hiCar?.wireless?.sendInput(it) },
            )
        } else {
            val decoder by (hiCar?.wired?.decoder ?: fallbackDecoder).collectAsState()
            val touchResets by (hiCar?.wired?.touchResets ?: fallbackResets).collectAsState()
            ProjectionScreen(
                state = state.toProjectionViewState(DisplayArea.activeFullScreen),
                decoder = decoder,
                touchResets = touchResets,
                onInput = { hiCar?.wired?.sendInput(it) },
            )
        }
    }

    if (reconnectReminder.isNotEmpty() && screen == SCREEN_HOME) {
        ReconnectReminderDialog(
            items = reconnectReminder,
            whileProjecting = reminderWhileProjecting,
            onDismiss = { reconnectReminder = emptyList() },
        )
    }
}
