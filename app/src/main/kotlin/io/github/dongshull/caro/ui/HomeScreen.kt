package io.github.dongshull.caro.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.style.TextOverflow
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

/** 首页卡片与双栏布局的宽度阈值。 */
private val WIDE_CARD_MIN = 640.dp
private val DUAL_PANE_MIN = 780.dp
private val TOP_BADGE_MIN = 560.dp
private val NARROW_TOPBAR_MAX = 520.dp

/**
 * 首页：横竖屏统一的旗舰极简新能源车机座舱布局（主舞台见 [HomeCockpitCards.kt]，快捷控制坞见 [HomeControlDock.kt]）。
 * - 顶栏：品牌与实时状态、快捷操作；连接提醒排在顶栏下方。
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
    val hiCarActive = wiredState.phase != Phase.IDLE || wireless.phase != WirelessPhase.IDLE
    val runningExtension = enabledExtensions.firstOrNull { it.state.isActive }
    val activeExt = runningExtension ?: enabledExtensions.firstOrNull {
        !hiCarActive && it.protocol.id == selectedProtocolId
    }
    val isSessionActive = hiCarActive || runningExtension != null
    val isAnyProjecting = wiredState.phase == Phase.PROJECTING ||
        wireless.phase == WirelessPhase.PROJECTING ||
        enabledExtensions.any { it.state.isProjecting }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .cockpitBackdrop()
            .systemBarsPadding(),
    ) {
        val uiScale = UiScale.from(maxWidth.value, maxHeight.value)
        val compact = uiScale.compact
        val side = Dimens.pageSide(uiScale)
        val contentWidth = maxWidth - side * 2
        val wide = contentWidth >= WIDE_CARD_MIN
        val narrowBar = contentWidth < NARROW_TOPBAR_MAX
        // U5：矮屏（<500dp，含手机横屏 844×390）回落单列布局，保证桥梁主卡与主按钮完整展示不裁切。
        val fill = maxHeight >= 500.dp && wide
        val dualPane = fill && contentWidth >= DUAL_PANE_MIN
        val gap = when (uiScale.tier) {
            ScreenTier.ULTRA_WIDE_SHORT -> Dimens.SpaceSm
            ScreenTier.COMPACT_CAR -> Dimens.SpaceMd
            ScreenTier.STANDARD -> Dimens.SpaceLg
            ScreenTier.LARGE_TABLET -> Dimens.SpaceXl
        }
        val showTopBadge = contentWidth >= TOP_BADGE_MIN
        val autoProtocolActive = enabledExtensions.isNotEmpty() && protocolMode == AppSettings.PROTOCOL_MODE_AUTO

        CompositionLocalProvider(
            LocalCompact provides compact,
            LocalUiScale provides uiScale,
        ) {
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
                    showBadge = showTopBadge,
                    compactActions = narrowBar,
                    isSessionActive = isAnyProjecting,
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier.padding(top = if (compact) Dimens.SpaceSm else Dimens.SpaceLg),
                )

                val onToggleBoot: () -> Unit = {
                    BootStart.setEnabled(context, !bootOn)
                    bootOn = BootStart.isEnabled(context)
                }

                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    val bottomPad = when (uiScale.tier) {
                        ScreenTier.ULTRA_WIDE_SHORT -> Dimens.SpaceSm
                        ScreenTier.COMPACT_CAR -> Dimens.SpaceMd
                        ScreenTier.STANDARD -> Dimens.SpaceXl
                        ScreenTier.LARGE_TABLET -> Dimens.Space2Xl
                    }
                    // Keep the wide cards bounded without subtracting the height of the banners above them.
                    val paneHeight = (maxHeight - gap - bottomPad).coerceAtLeast(0.dp)
                    Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(top = gap, bottom = bottomPad),
                        verticalArrangement = Arrangement.spacedBy(gap),
                    ) {
                        if (!switchingProtocolMessage.isNullOrBlank()) {
                            WarnBanner(switchingProtocolMessage)
                        }
                        if (activeExt != null) {
                            ExtensionHomeBanners(activeExt, onOpenSettings)
                        } else {
                            IdentityHomeNotice(identity)
                            WifiRestoreCard()
                            HomeBanners(wiredState, wireless, wiredOnly, bootOn, wirelessActions, Modifier)
                        }
                        AdbAuthWaitingBanner()
                        HomeMultiDeviceBar(isAnyProjectionActive = isAnyProjecting)

                        val primaryCard: @Composable (Modifier) -> Unit = { cardModifier ->
                            PrimaryCockpitCard(
                                wired = wiredState,
                                wireless = wireless,
                                identityLoaded = identityLoaded,
                                wiredOnly = wiredOnly,
                                plugged = plugged,
                                actions = actions,
                                wirelessActions = wirelessActions,
                                onShowProjection = onShowProjection,
                                fillHeight = dualPane,
                                wide = wide,
                                activeExt = activeExt,
                                extensionActions = extensionActions,
                                applePlugged = applePlugged,
                                autoProtocolActive = autoProtocolActive,
                                modifier = cardModifier,
                            )
                        }
                        val controlDock: @Composable (Modifier) -> Unit = { dockModifier ->
                            CockpitControlDock(
                                appSettings = appSettings,
                                audioPrefs = audioPrefs,
                                bootOn = bootOn,
                                onToggleBoot = onToggleBoot,
                                isSessionActive = isSessionActive,
                                onOpenSettings = onOpenSettings,
                                fillHeight = dualPane,
                                narrowStrip = !dualPane && narrowBar,
                                usbTick = usbTick,
                                modifier = dockModifier,
                            )
                        }
                        if (dualPane) {
                            val primaryWeight = if (uiScale.tier == ScreenTier.COMPACT_CAR) 1.58f else 1.68f
                            Row(
                                Modifier.fillMaxWidth().height(paneHeight),
                                horizontalArrangement = Arrangement.spacedBy(gap),
                            ) {
                                primaryCard(Modifier.weight(primaryWeight).fillMaxHeight())
                                controlDock(Modifier.weight(1f).fillMaxHeight())
                            }
                        } else {
                            primaryCard(Modifier.fillMaxWidth())
                            controlDock(Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }
}

/** 首页顶栏：品牌与状态、常用操作和设置入口。 */
@Composable
private fun HomeTopBar(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    wiredOnly: Boolean,
    activeExt: ExtensionUiSnapshot?,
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
    val scale = LocalUiScale.current
    TopBar(
        start = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimens.SpaceSm),
            ) {
                AppMark()
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = UiType.brandTitle(scale),
                        color = Palette.Text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!compactActions && scale.tier != ScreenTier.ULTRA_WIDE_SHORT) {
                        Text(
                            text = stringResource(R.string.home_brand_subtitle),
                            style = UiType.aux(scale).copy(fontSize = scale.sp(0.92f, minSp = 10.5f, maxSp = 13.5f)),
                            color = Palette.Muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (showBadge) {
                StatusBadge(badgeText, badgeTone)
            }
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

/** 顶栏状态胶囊的资源 ID 与色调纯映射（对齐原型 14 态胶囊色，供 JVM 单测覆盖）。 */
internal fun resolveTopStatusBadge(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    wiredOnly: Boolean,
): Pair<Int, BadgeTone> = when {
    wired.phase == Phase.PROJECTING || wireless.phase == WirelessPhase.PROJECTING ->
        R.string.home_badge_projecting to BadgeTone.POSITIVE
    wired.phase == Phase.USB_DEBUGGING_ON ||
        wired.phase == Phase.REPLUG_REQUIRED ||
        wired.step == io.github.dongshull.caro.connection.Step.PHONE_SWITCH_SLOW ->
        R.string.home_badge_attention to BadgeTone.WARN
    wireless.recoveryStatus == WirelessRecoveryStatus.RECOVERING ->
        R.string.home_badge_recovering to BadgeTone.WARN
    wireless.phase == WirelessPhase.WAITING_FOR_SCAN ->
        R.string.home_badge_scanning to BadgeTone.WARN
    wired.phase == Phase.WAITING_USB_PERMISSION ->
        R.string.bridge_status_usb_perm to BadgeTone.WARN
    wired.phase == Phase.CONFIRM_ON_PHONE ->
        R.string.bridge_status_confirm_phone to BadgeTone.WARN
    wired.phase == Phase.PAIRING ->
        R.string.bridge_status_pairing to BadgeTone.WARN
    wired.phase == Phase.STOPPING || wireless.phase == WirelessPhase.STOPPING ->
        R.string.phase_stopping to BadgeTone.NEUTRAL
    wired.phase == Phase.WAITING_FOR_PHONE ->
        R.string.phase_waiting_for_phone to BadgeTone.NEUTRAL
    wired.phase != Phase.IDLE || wireless.phase != WirelessPhase.IDLE ->
        R.string.home_badge_connecting to BadgeTone.ACCENT
    wiredOnly ->
        R.string.home_badge_wired_only to BadgeTone.NEUTRAL
    wireless.autoHold?.needsAction() == true ->
        R.string.home_badge_attention to BadgeTone.WARN
    wireless.autoHold == AutoHold.READY ->
        R.string.home_badge_ready to BadgeTone.POSITIVE
    else ->
        R.string.home_badge_idle to BadgeTone.NEUTRAL
}

@Composable
private fun topStatusBadge(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    wiredOnly: Boolean,
): Pair<String, BadgeTone> {
    val (resId, tone) = resolveTopStatusBadge(wired, wireless, wiredOnly)
    return stringResource(resId) to tone
}

private const val APPLE_USB_VID = 0x05AC
