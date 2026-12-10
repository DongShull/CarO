package io.github.dongshull.caro.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.IdentityLoader
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.ManualStopGuard
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.projection.ExtensionUiSnapshot
import io.github.dongshull.caro.projection.HiCarProjectionBackend
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.AudioPreferences
import io.github.dongshull.caro.settings.WirelessPreferences
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.wireless.AutoHold
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessRecoveryStatus
import io.github.dongshull.caro.wireless.WirelessUiState

/** 首页上和有线连接有关的操作。 */
@androidx.compose.runtime.Immutable
internal class HomeActions(
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onRetryNow: () -> Unit,
    val onGrantVpn: () -> Unit,
    val onResetTrustStore: () -> Unit,
    /** 车机上插着华为 / 荣耀手机。 */
    val phonePlugged: () -> Boolean,
)

/** 宽屏双栏与顶栏居中协议滑块的最小宽度阈值（U5：920dp 起再居中排协议条，避免 740–840dp 挤扁）。 */
private val WIDE_CARD_MIN = 640.dp
private val DUAL_PANE_MIN = 780.dp
private val INLINE_SWITCHER_MIN = 920.dp
private val TOP_BADGE_MIN = 560.dp
private val NARROW_TOPBAR_MAX = 520.dp

/**
 * 首页：横竖屏统一的旗舰极简新能源车机座舱布局（主舞台见 [HomeCockpitCards.kt]，快捷控制坞见 [HomeControlDock.kt]）。
 * - 顶栏：左侧品牌徽标 + 应用名 + 实时状态胶囊，中间（启用扩展协议时）协议切换滑块，右侧宿主机网络徽章 + 日夜切换 + 「设置」；
 * - 横屏宽屏：左侧「连接手机」主舞台卡片（华为 HiCar / 苹果 CarPlay 共用，扫码二维码与配对码也留在卡片内不割裂），右侧「座舱快捷控制坞」；
 * - 竖屏 / 窄屏：完全保留同一套共用座舱主卡与快捷控制坞，由左右双栏自动转为上下单列平滑滚动。
 */
@Composable
internal fun HomeScreen(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    identity: IdentityLoader.Result,
    actions: HomeActions,
    wirelessActions: WirelessActions,
    onShowProjection: () -> Unit,
    onOpenSettings: () -> Unit,
    enabledExtensions: List<ExtensionUiSnapshot> = emptyList(),
    selectedProtocolId: String = HiCarProjectionBackend.PROTOCOL.id,
    protocolMode: String = AppSettings.PROTOCOL_MODE_AUTO,
    switchingProtocolMessage: String? = null,
    onSelectProtocol: (String) -> Unit = {},
    onSelectAutoMode: (() -> Unit)? = null,
    extensionActions: ExtensionHomeActions = ExtensionHomeActions(),
) {
    val context = LocalContext.current
    val prefs = remember(context) { WirelessPreferences(context) }
    val appSettings = remember(context) { AppSettings(context) }
    val audioPrefs = remember(context) { AudioPreferences(context) }
    val identityLoaded = identity is IdentityLoader.Result.Loaded
    // 设置是在设置页里改的，回到首页时首页重新组合，这里每次读到的都是新值。
    val wiredOnly = prefs.wiredOnly
    val wiredState = remember(wired) { wired.withoutIdentityNotice() }
    var usbTick by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                usbTick++
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        runCatching { ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED) }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }
    val plugged = remember(wiredState.phase, wiredState.notice, wireless.phase, usbTick) { actions.phonePlugged() }
    val applePlugged = remember(context, usbTick) {
        runCatching {
            val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            mgr?.deviceList?.values?.any { it.vendorId == APPLE_USB_VID } == true
        }.getOrDefault(false)
    }
    var bootOn by remember(context, wiredState.phase, wireless.phase) { mutableStateOf(BootStart.isEnabled(context)) }
    val activeExt = enabledExtensions.firstOrNull { it.protocol.id == selectedProtocolId }
    val effectiveProtocolId = activeExt?.protocol?.id ?: HiCarProjectionBackend.PROTOCOL.id
    val isSessionActive = wiredState.phase != Phase.IDLE ||
        wireless.phase != WirelessPhase.IDLE ||
        enabledExtensions.any { it.state.isActive }
    val isAnyProjecting = wiredState.phase == Phase.PROJECTING ||
        wireless.phase == WirelessPhase.PROJECTING ||
        enabledExtensions.any { it.state.isProjecting }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .cockpitBackdrop()
            .systemBarsPadding(),
    ) {
        val compact = maxHeight < Dimens.CompactHeight
        val side = if (maxWidth >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
        val contentWidth = maxWidth - side * 2
        val wide = contentWidth >= WIDE_CARD_MIN
        val narrowBar = contentWidth < NARROW_TOPBAR_MAX
        // U5：矮屏（<500dp）回落单列可滚动布局，避免双栏顶部叠加多条横幅时把主卡与控制坞压死。
        val fill = maxHeight >= 500.dp && wide
        val dualPane = fill && contentWidth >= DUAL_PANE_MIN
        val gap = if (compact) 12.dp else 18.dp
        val showTopBadge = contentWidth >= TOP_BADGE_MIN
        val inlineSwitcher = enabledExtensions.isNotEmpty() && contentWidth >= INLINE_SWITCHER_MIN
        val autoProtocolActive = enabledExtensions.isNotEmpty() && protocolMode == AppSettings.PROTOCOL_MODE_AUTO

        CompositionLocalProvider(LocalCompact provides compact) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = side),
            ) {
                HomeTopBar(
                    wired = wiredState,
                    wireless = wireless,
                    wiredOnly = wiredOnly,
                    activeExt = activeExt,
                    enabledExtensions = enabledExtensions,
                    selectedProtocolId = effectiveProtocolId,
                    protocolMode = protocolMode,
                    onSelectProtocol = onSelectProtocol,
                    onSelectAutoMode = onSelectAutoMode,
                    inlineSwitcher = inlineSwitcher,
                    showBadge = showTopBadge,
                    compactActions = narrowBar,
                    isSessionActive = isAnyProjecting,
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier.padding(top = if (compact) 10.dp else 16.dp),
                )

                if (enabledExtensions.isNotEmpty() && !inlineSwitcher) {
                    ProtocolSwitcherBar(
                        enabledExtensions = enabledExtensions,
                        selectedProtocolId = effectiveProtocolId,
                        protocolMode = protocolMode,
                        onSelectProtocol = onSelectProtocol,
                        onSelectAutoMode = onSelectAutoMode,
                        modifier = Modifier
                            .widthIn(max = 340.dp)
                            .fillMaxWidth()
                            .padding(top = if (compact) 8.dp else 10.dp),
                    )
                }

                if (!switchingProtocolMessage.isNullOrBlank()) {
                    WarnBanner(
                        text = switchingProtocolMessage,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }

                val onToggleBoot: () -> Unit = {
                    BootStart.setEnabled(context, !bootOn)
                    bootOn = BootStart.isEnabled(context)
                }

                if (dualPane) {
                    AdbAuthWaitingBanner(modifier = Modifier.padding(top = gap))
                    HomeMultiDeviceBar(
                        isAnyProjectionActive = isAnyProjecting,
                        modifier = Modifier.padding(top = gap),
                    )
                    if (activeExt != null) {
                        ExtensionHomeBanners(activeExt, onOpenSettings, Modifier.padding(top = gap))
                    } else {
                        IdentityHomeNotice(identity, Modifier.padding(top = gap))
                        WifiRestoreCard(Modifier.padding(top = gap))
                        HomeBanners(wiredState, wireless, wiredOnly, bootOn, wirelessActions, Modifier.padding(top = gap))
                    }
                    Row(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(top = gap, bottom = if (compact) 12.dp else 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(if (compact) 14.dp else 20.dp),
                    ) {
                        PrimaryCockpitCard(
                            wired = wiredState,
                            wireless = wireless,
                            identityLoaded = identityLoaded,
                            wiredOnly = wiredOnly,
                            plugged = plugged,
                            actions = actions,
                            wirelessActions = wirelessActions,
                            onShowProjection = onShowProjection,
                            fillHeight = true,
                            wide = wide,
                            activeExt = activeExt,
                            extensionActions = extensionActions,
                            applePlugged = applePlugged,
                            autoProtocolActive = autoProtocolActive,
                            modifier = Modifier
                                .weight(1.6f)
                                .fillMaxHeight(),
                        )
                        CockpitControlDock(
                            appSettings = appSettings,
                            audioPrefs = audioPrefs,
                            bootOn = bootOn,
                            onToggleBoot = onToggleBoot,
                            isSessionActive = isSessionActive,
                            onOpenSettings = onOpenSettings,
                            fillHeight = true,
                            narrowStrip = false,
                            usbTick = usbTick,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        )
                    }
                } else {
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(top = gap, bottom = if (compact) 14.dp else 20.dp),
                        verticalArrangement = Arrangement.spacedBy(gap),
                    ) {
                        AdbAuthWaitingBanner()
                        HomeMultiDeviceBar(isAnyProjectionActive = isAnyProjecting)
                        if (activeExt != null) {
                            ExtensionHomeBanners(activeExt, onOpenSettings)
                        } else {
                            IdentityHomeNotice(identity)
                            WifiRestoreCard()
                            HomeBanners(wiredState, wireless, wiredOnly, bootOn, wirelessActions, Modifier)
                        }
                        PrimaryCockpitCard(
                            wired = wiredState,
                            wireless = wireless,
                            identityLoaded = identityLoaded,
                            wiredOnly = wiredOnly,
                            plugged = plugged,
                            actions = actions,
                            wirelessActions = wirelessActions,
                            onShowProjection = onShowProjection,
                            fillHeight = false,
                            wide = wide,
                            activeExt = activeExt,
                            extensionActions = extensionActions,
                            applePlugged = applePlugged,
                            autoProtocolActive = autoProtocolActive,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        CockpitControlDock(
                            appSettings = appSettings,
                            audioPrefs = audioPrefs,
                            bootOn = bootOn,
                            onToggleBoot = onToggleBoot,
                            isSessionActive = isSessionActive,
                            onOpenSettings = onOpenSettings,
                            fillHeight = false,
                            narrowStrip = narrowBar,
                            usbTick = usbTick,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

/** 顶栏：左侧品牌徽标 + 名称 + 实时状态胶囊，中间（横屏时）协议切换滑块，右侧多手机动态按钮 + 网络徽章 + 深浅色切换 + 「设置」。 */
@Composable
private fun HomeTopBar(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    wiredOnly: Boolean,
    activeExt: ExtensionUiSnapshot?,
    enabledExtensions: List<ExtensionUiSnapshot>,
    selectedProtocolId: String,
    protocolMode: String,
    onSelectProtocol: (String) -> Unit,
    onSelectAutoMode: (() -> Unit)?,
    inlineSwitcher: Boolean,
    showBadge: Boolean,
    compactActions: Boolean,
    isSessionActive: Boolean,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val manualStopState by ManualStopGuard.state.collectAsState()
    val manualStopped = remember(context, manualStopState.suppressed) {
        ManualStopGuard.ensureLoaded(context).suppressed
    }
    val (badgeText, badgeTone) = if (!isSessionActive && manualStopped) {
        stringResource(R.string.home_badge_manual_stopped) to BadgeTone.WARN
    } else if (activeExt != null) {
        extensionStatusBadge(activeExt)
    } else {
        topStatusBadge(wired, wireless, wiredOnly)
    }
    TopBar(
        start = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                AppMark()
                PageTitle(stringResource(R.string.app_name))
            }
            if (showBadge) {
                StatusBadge(badgeText, badgeTone)
            }
        },
        center = if (inlineSwitcher) {
            {
                ProtocolSwitcherBar(
                    enabledExtensions = enabledExtensions,
                    selectedProtocolId = selectedProtocolId,
                    protocolMode = protocolMode,
                    onSelectProtocol = onSelectProtocol,
                    onSelectAutoMode = onSelectAutoMode,
                    modifier = Modifier
                        .widthIn(max = 300.dp)
                        .fillMaxWidth(),
                )
            }
        } else {
            null
        },
        end = {
            MultiDeviceTopBarButton(
                isAnyProjectionActive = isSessionActive,
                compactActions = compactActions,
                onOpenSettings = onOpenSettings,
            )
            ThemeToggle(compactSingleButton = compactActions)
            TopBarButton(
                text = stringResource(R.string.action_settings),
                onClick = onOpenSettings,
                glyph = Glyphs.Gear,
                iconOnly = compactActions,
            )
        },
        modifier = modifier,
    )
}

@Composable
private fun topStatusBadge(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    wiredOnly: Boolean,
): Pair<String, BadgeTone> = when {
    wired.phase == Phase.PROJECTING || wireless.phase == WirelessPhase.PROJECTING ->
        stringResource(R.string.home_badge_projecting) to BadgeTone.POSITIVE
    wired.phase == Phase.USB_DEBUGGING_ON || wired.phase == Phase.REPLUG_REQUIRED ->
        stringResource(R.string.home_badge_attention) to BadgeTone.WARN
    wireless.recoveryStatus == WirelessRecoveryStatus.RECOVERING ->
        stringResource(R.string.home_badge_recovering) to BadgeTone.ACCENT
    wireless.phase == WirelessPhase.WAITING_FOR_SCAN ->
        stringResource(R.string.home_badge_scanning) to BadgeTone.ACCENT
    wired.phase != Phase.IDLE || wireless.phase != WirelessPhase.IDLE ->
        stringResource(R.string.home_badge_connecting) to BadgeTone.ACCENT
    wiredOnly ->
        stringResource(R.string.home_badge_wired_only) to BadgeTone.NEUTRAL
    wireless.autoHold?.needsAction() == true ->
        stringResource(R.string.home_badge_attention) to BadgeTone.WARN
    wireless.autoHold == AutoHold.READY ->
        stringResource(R.string.home_badge_ready) to BadgeTone.POSITIVE
    else ->
        stringResource(R.string.home_badge_idle) to BadgeTone.NEUTRAL
}

private const val APPLE_USB_VID = 0x05AC
