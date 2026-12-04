package io.github.gcbond.openhc.ui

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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.host.R
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.host.ExtensionUiSnapshot
import io.github.gcbond.openhc.host.HiCarProtocolSpec
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.wifi.CarHotspotAutoPreferences
import io.github.gcbond.openhc.wireless.AutoHold
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessUiState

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

/** 宽屏双栏与顶栏居中协议滑块的最小宽度阈值。 */
private val WIDE_CARD_MIN = 640.dp
private val DUAL_PANE_MIN = 780.dp
private val INLINE_SWITCHER_MIN = 740.dp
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
    selectedProtocolId: String = HiCarProtocolSpec.PROTOCOL_ID,
    onSelectProtocol: (String) -> Unit = {},
    extensionActions: ExtensionHomeActions = ExtensionHomeActions(),
    hiCarInstalled: Boolean = true,
    onInstallHiCarModule: () -> Unit = {},
) {
    val context = LocalContext.current
    val prefs = remember(context) { WirelessPreferences(context) }
    val appSettings = remember(context) { AppSettings(context) }
    val clarityPrefs = remember(context) { ClarityPreferences(context) }
    val audioPrefs = remember(context) { AudioPreferences(context) }
    val carHotspotAutoPrefs = remember(context) { CarHotspotAutoPreferences(context) }
    val identityLoaded = identity is IdentityLoader.Result.Loaded
    // 设置是在设置页里改的，回到首页时首页重新组合，这里每次读到的都是新值。
    val wiredOnly = prefs.wiredOnly
    val wiredState = remember(wired) { wired.withoutIdentityNotice() }
    val plugged = remember(wiredState.phase, wiredState.notice, wireless.phase) { actions.phonePlugged() }
    var bootOn by remember(context, wiredState.phase, wireless.phase) { mutableStateOf(BootStart.isEnabled(context)) }
    val activeExt = enabledExtensions.firstOrNull { it.protocol.id == selectedProtocolId }
    val effectiveProtocolId = activeExt?.protocol?.id ?: HiCarProtocolSpec.PROTOCOL_ID

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .cockpitBackground()
            .systemBarsPadding(),
    ) {
        val compact = maxHeight < Dimens.CompactHeight
        val side = if (maxWidth >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
        val contentWidth = maxWidth - side * 2
        val wide = contentWidth >= WIDE_CARD_MIN
        val narrowBar = contentWidth < NARROW_TOPBAR_MAX
        val fill = maxHeight >= 420.dp && wide
        // 无论是否正在显示二维码或配对码，横屏宽屏始终保留左右双栏，让二维码与配对码自然呈现在左侧「连接手机」卡片内，不再跳变割裂。
        val dualPane = fill && contentWidth >= DUAL_PANE_MIN
        val gap = if (compact) 12.dp else 18.dp
        val showTopBadge = contentWidth >= TOP_BADGE_MIN
        val inlineSwitcher = enabledExtensions.isNotEmpty() && contentWidth >= INLINE_SWITCHER_MIN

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
                    onSelectProtocol = onSelectProtocol,
                    inlineSwitcher = inlineSwitcher,
                    showBadge = showTopBadge,
                    compactActions = narrowBar,
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier.padding(top = if (compact) 10.dp else 16.dp),
                )

                if (enabledExtensions.isNotEmpty() && !inlineSwitcher) {
                    ProtocolSwitcherBar(
                        enabledExtensions = enabledExtensions,
                        selectedProtocolId = effectiveProtocolId,
                        onSelectProtocol = onSelectProtocol,
                        modifier = Modifier
                            .widthIn(max = 320.dp)
                            .fillMaxWidth()
                            .padding(top = if (compact) 8.dp else 10.dp),
                    )
                }

                val onToggleBoot: () -> Unit = {
                    BootStart.setEnabled(context, !bootOn)
                    bootOn = BootStart.isEnabled(context)
                }

                if (dualPane) {
                    if (activeExt != null) {
                        ExtensionHomeBanners(activeExt, onOpenSettings, Modifier.padding(top = gap))
                    } else {
                        if (!hiCarInstalled) {
                            HiCarMissingModuleBanner(onInstallHiCarModule, Modifier.padding(top = gap))
                        }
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
                            modifier = Modifier
                                .weight(1.12f)
                                .fillMaxHeight(),
                        )
                        CockpitControlDock(
                            wired = wiredState,
                            wireless = wireless,
                            prefs = prefs,
                            appSettings = appSettings,
                            clarityPrefs = clarityPrefs,
                            audioPrefs = audioPrefs,
                            carHotspotAutoPrefs = carHotspotAutoPrefs,
                            bootOn = bootOn,
                            onToggleBoot = onToggleBoot,
                            wiredOnly = wiredOnly,
                            plugged = plugged,
                            identityLoaded = identityLoaded,
                            actions = actions,
                            wirelessActions = wirelessActions,
                            onOpenSettings = onOpenSettings,
                            fillHeight = true,
                            narrowStrip = false,
                            activeExt = activeExt,
                            extensionActions = extensionActions,
                            modifier = Modifier
                                .weight(0.94f)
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
                        if (activeExt != null) {
                            ExtensionHomeBanners(activeExt, onOpenSettings)
                        } else {
                            if (!hiCarInstalled) {
                                HiCarMissingModuleBanner(onInstallHiCarModule)
                            }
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
                            modifier = Modifier.fillMaxWidth(),
                        )
                        CockpitControlDock(
                            wired = wiredState,
                            wireless = wireless,
                            prefs = prefs,
                            appSettings = appSettings,
                            clarityPrefs = clarityPrefs,
                            audioPrefs = audioPrefs,
                            carHotspotAutoPrefs = carHotspotAutoPrefs,
                            bootOn = bootOn,
                            onToggleBoot = onToggleBoot,
                            wiredOnly = wiredOnly,
                            plugged = plugged,
                            identityLoaded = identityLoaded,
                            actions = actions,
                            wirelessActions = wirelessActions,
                            onOpenSettings = onOpenSettings,
                            fillHeight = false,
                            narrowStrip = narrowBar,
                            activeExt = activeExt,
                            extensionActions = extensionActions,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

/** 顶栏：左侧品牌徽标 + 名称 + 实时状态胶囊，中间（横屏时）协议切换滑块，右侧网络徽章 + 深浅色切换 + 「设置」。 */
@Composable
private fun HomeTopBar(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    wiredOnly: Boolean,
    activeExt: ExtensionUiSnapshot?,
    enabledExtensions: List<ExtensionUiSnapshot>,
    selectedProtocolId: String,
    onSelectProtocol: (String) -> Unit,
    inlineSwitcher: Boolean,
    showBadge: Boolean,
    compactActions: Boolean,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (badgeText, badgeTone) = if (activeExt != null) {
        extensionStatusBadge(activeExt)
    } else {
        topStatusBadge(wired, wireless, wiredOnly)
    }
    TopBar(
        start = {
            AppMark()
            PageTitle(stringResource(R.string.app_name))
            if (showBadge) {
                StatusBadge(badgeText, badgeTone)
            }
        },
        center = if (inlineSwitcher) {
            {
                ProtocolSwitcherBar(
                    enabledExtensions = enabledExtensions,
                    selectedProtocolId = selectedProtocolId,
                    onSelectProtocol = onSelectProtocol,
                    modifier = Modifier
                        .widthIn(max = 280.dp)
                        .fillMaxWidth(),
                )
            }
        } else {
            null
        },
        end = {
            HostNetworkBadge()
            ThemeToggle()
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
