package io.github.dongshull.caro.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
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

/** 首页卡片与布局的宽度阈值。 */
private val WIDE_CARD_MIN = 640.dp
private val TOP_BADGE_MIN = 560.dp
private val NARROW_TOPBAR_MAX = 520.dp

/**
 * 首页：对照原型 v15 的「全宽桥梁大舞台 + 底部彩色渐变磁贴与车机信息控制坞」旗舰座舱布局：
 * - 顶栏：无背景双弧 Logo + CarO + 副标题 + 状态胶囊 | 多手机入口 + 昼夜切换 + 设置；
 * - 中央全宽主卡 [PrimaryCockpitCard]：14 状态悬索桥主视觉 + 横排状态行 + 底部主/次操作按钮；
 * - 底部控制坞 [CockpitControlDock]：标准/大平板 1×4 单行磁贴、矮宽屏/小车机屏 2×2 四宫格磁贴 + 车机信息可折叠玻璃条；
 * - 常规折叠态（屏高 ≥ 500dp）一屏零滚动全览；展开车机信息、出现警告横幅或超矮屏时自动平滑滚动兜底。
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
        // 常规桌面/车机屏（高度 ≥ 500dp）且车机信息卡折叠时，主舞台弹性撑满剩余高度实现一屏零滚动全览。
        val canPinFullScreen = wide && (maxHeight >= 500.dp ||
            (maxHeight >= 380.dp && uiScale.tier == ScreenTier.ULTRA_WIDE_SHORT))
        val gap = when (uiScale.tier) {
            ScreenTier.ULTRA_WIDE_SHORT -> Dimens.SpaceXs
            ScreenTier.COMPACT_CAR -> 8.dp
            ScreenTier.STANDARD -> Dimens.SpaceMd
            ScreenTier.LARGE_TABLET -> Dimens.SpaceXl
        }
        val showTopBadge = contentWidth >= TOP_BADGE_MIN
        val autoProtocolActive = enabledExtensions.isNotEmpty() && protocolMode == AppSettings.PROTOCOL_MODE_AUTO
        var hwExpanded by rememberSaveable { mutableStateOf(false) }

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
                    isSessionActive = isSessionActive,
                    isAnyProjecting = isAnyProjecting,
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier.padding(
                        top = when (uiScale.tier) {
                            ScreenTier.ULTRA_WIDE_SHORT -> Dimens.SpaceXs
                            ScreenTier.COMPACT_CAR -> 6.dp
                            ScreenTier.STANDARD -> Dimens.SpaceMd
                            ScreenTier.LARGE_TABLET -> Dimens.SpaceLg
                        },
                    ),
                )

                val onToggleBoot: () -> Unit = {
                    BootStart.setEnabled(context, !bootOn)
                    bootOn = BootStart.isEnabled(context)
                }

                val hasExplicitBanner = !switchingProtocolMessage.isNullOrBlank() ||
                    identity !is IdentityLoader.Result.Loaded ||
                    (activeExt != null && (!activeExt.credentialsReady || (!activeExt.state.isActive && activeExt.state.errorMessage != null))) ||
                    (activeExt == null && wiredState.phase == Phase.IDLE && wireless.phase == WirelessPhase.IDLE && (
                        wiredState.notice != null ||
                            wireless.notice?.takeUnless { wiredOnly || it == io.github.dongshull.caro.wireless.WirelessNotice.WiredOnly } != null ||
                            wireless.autoHold?.takeIf { !wiredOnly && it.needsAction() && it != AutoHold.IDENTITY_MISSING } != null
                        ))

                Box(Modifier.weight(1f).fillMaxWidth()) {
                    val bottomPad = when (uiScale.tier) {
                        ScreenTier.ULTRA_WIDE_SHORT -> Dimens.SpaceXs
                        ScreenTier.COMPACT_CAR -> 8.dp
                        ScreenTier.STANDARD -> 14.dp
                        ScreenTier.LARGE_TABLET -> Dimens.Space2Xl
                    }
                    val pinToViewport = canPinFullScreen && !hwExpanded && !hasExplicitBanner
                    val minPrimaryHeight = when (uiScale.tier) {
                        ScreenTier.ULTRA_WIDE_SHORT -> 260.dp
                        ScreenTier.COMPACT_CAR -> 320.dp
                        ScreenTier.STANDARD -> 420.dp
                        ScreenTier.LARGE_TABLET -> 560.dp
                    }

                    val bodyModifier = if (pinToViewport) {
                        Modifier
                            .fillMaxSize()
                            .padding(top = gap, bottom = bottomPad)
                    } else {
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(top = gap, bottom = bottomPad)
                    }

                    Column(
                        modifier = bodyModifier,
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

                        PrimaryCockpitCard(
                            wired = wiredState,
                            wireless = wireless,
                            identityLoaded = identityLoaded,
                            wiredOnly = wiredOnly,
                            plugged = plugged,
                            actions = actions,
                            wirelessActions = wirelessActions,
                            onShowProjection = onShowProjection,
                            fillHeight = pinToViewport,
                            wide = wide,
                            activeExt = activeExt,
                            extensionActions = extensionActions,
                            applePlugged = applePlugged,
                            autoProtocolActive = autoProtocolActive,
                            modifier = if (pinToViewport) {
                                Modifier.weight(1f).fillMaxWidth()
                            } else {
                                Modifier.fillMaxWidth().heightIn(min = minPrimaryHeight)
                            },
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
                            hwExpandedOverride = hwExpanded,
                            onHwExpandedChange = { hwExpanded = it },
                            modifier = Modifier.fillMaxWidth(),
                        )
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
    isAnyProjecting: Boolean,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val manualStopState by ManualStopGuard.state.collectAsStateWithLifecycle()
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
                isAnyProjectionActive = isAnyProjecting,
                compactActions = compactActions,
                onOpenSettings = onOpenSettings,
            )
            ThemeToggle(compactSingleButton = compactActions)
            TopBarButton(
                text = stringResource(R.string.action_settings),
                onClick = onOpenSettings,
                glyph = Glyphs.SettingsMenu,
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
