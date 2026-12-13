package io.github.dongshull.caro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.wireless.AutoHold
import io.github.dongshull.caro.wireless.WirelessNotice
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
private val WIDE_CARD_MIN = 680.dp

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
    val audioPrefs = remember(context) { AudioPreferences(context) }
    val identityLoaded = identity is IdentityLoader.Result.Loaded
    val wirelessSettings = rememberWirelessSettingsState()
    val wiredOnly = wirelessSettings.wiredOnly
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
        val registered = runCatching {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        }.onFailure { android.util.Log.w("HomeScreen", "无法监听 USB 插拔", it) }.isSuccess
        onDispose {
            if (registered) {
                runCatching { context.unregisterReceiver(receiver) }
                    .onFailure { android.util.Log.w("HomeScreen", "无法注销 USB 插拔监听", it) }
            }
        }
    }
    val plugged = remember(wiredState.phase, wiredState.notice, wireless.phase, usbTick) { actions.phonePlugged() }
    val applePlugged = remember(context, usbTick) {
        runCatching {
            val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            mgr?.deviceList?.values?.any { it.vendorId == APPLE_USB_VID } == true
        }.onFailure { android.util.Log.w("HomeScreen", "无法查询 iPhone USB 连接", it) }.getOrDefault(false)
    }
    val bootChanges by BootStart.changes.collectAsStateWithLifecycle()
    val bootOn = remember(context, bootChanges) { BootStart.isEnabled(context) }
    val hiCarActive = wiredState.phase != Phase.IDLE || wireless.phase != WirelessPhase.IDLE
    val runningExtension = enabledExtensions.firstOrNull { it.state.isActive }
    val activeExt = runningExtension ?: enabledExtensions.firstOrNull {
        !hiCarActive && it.protocol.id == selectedProtocolId
    }
    val isSessionActive = hiCarActive || runningExtension != null
    val isAnyProjecting = wiredState.phase == Phase.PROJECTING ||
        wireless.phase == WirelessPhase.PROJECTING ||
        enabledExtensions.any { it.state.isProjecting }

    val manualStop by ManualStopGuard.state.collectAsStateWithLifecycle()
    val wiredMessage = wiredState.notice?.let { noticeText(it) }
    val wirelessMessage = wireless.notice
        ?.takeUnless { wiredOnly || it == WirelessNotice.WiredOnly }
        ?.let { wirelessNoticeText(it) }
    val holdMessage = wireless.autoHold
        ?.takeIf { !wiredOnly && it.needsAction() && it != AutoHold.IDENTITY_MISSING }
        ?.let { wirelessAutoHoldText(it) }
    AccessibilityRebootGuide(isSessionActive)
    val notices = listOfNotNull(
        switchingProtocolMessage?.takeIf { it.isNotBlank() },
        activeExt?.state?.errorMessage,
        wiredMessage,
        wirelessMessage,
        holdMessage,
        wiredState.decoderProblem,
        wireless.projection.decoderProblem,
    ).distinct()

    BoxWithConstraints(Modifier.fillMaxSize().cockpitBackdrop().systemBarsPadding()) {
        val scale = UiScale.from(maxWidth.value, maxHeight.value)
        val side = Dimens.pageSide(scale)
        val contentWidth = maxWidth - side * 2
        val wide = contentWidth >= WIDE_CARD_MIN
        val gap = scale.dp(14f, minDp = 8f, maxDp = 22f)
        val noticeWidth = when {
            contentWidth >= 1000.dp -> 300.dp
            contentWidth >= 640.dp -> 200.dp
            contentWidth >= 320.dp -> 112.dp
            else -> 72.dp
        }
        CompositionLocalProvider(LocalCompact provides scale.compact, LocalUiScale provides scale) {
            Column(Modifier.fillMaxSize().padding(horizontal = side)) {
                HomeTopBar(
                    badge = when {
                        manualStop.suppressed && !isSessionActive ->
                            stringResource(R.string.home_badge_manual_stopped) to BadgeTone.NEUTRAL
                        runningExtension?.state?.isProjecting == true ->
                            stringResource(R.string.home_badge_projecting) to BadgeTone.POSITIVE
                        runningExtension?.state?.phase == io.github.dongshull.caro.projection.api.ProjectionPhase.STOPPING ->
                            stringResource(R.string.phase_stopping) to BadgeTone.NEUTRAL
                        runningExtension != null ->
                            stringResource(R.string.home_badge_connecting) to BadgeTone.ACCENT
                        else -> topStatusBadge(wiredState, wireless, wiredOnly)
                    },
                    notices = notices,
                    noticeWidth = noticeWidth,
                    narrow = contentWidth < 640.dp,
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier.padding(vertical = gap),
                )

                val connection: @Composable (Modifier) -> Unit = { modifier ->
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
                        activeExt = activeExt,
                        extensionActions = extensionActions,
                        applePlugged = applePlugged,
                        autoProtocolActive = enabledExtensions.isNotEmpty() && protocolMode == AppSettings.PROTOCOL_MODE_AUTO,
                        modifier = modifier.heightIn(min = scale.dp(330f, minDp = 240f, maxDp = 520f)),
                    )
                }
                val controls: @Composable (Modifier) -> Unit = { modifier ->
                    CockpitControlDock(
                        audioPrefs = audioPrefs,
                        wirelessSettings = wirelessSettings,
                        bootOn = bootOn,
                        onToggleBoot = {
                            BootStart.setEnabled(context, !bootOn)
                        },
                        isSessionActive = isSessionActive,
                        wired = wiredState,
                        wireless = wireless,
                        extensionView = activeExt?.state?.takeIf { it.isProjecting }?.view,
                        modifier = modifier,
                    )
                }
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = gap),
                    verticalArrangement = Arrangement.spacedBy(gap),
                ) {
                    if (activeExt != null) {
                        ExtensionHomeBanners(activeExt, onOpenSettings)
                    } else {
                        IdentityHomeNotice(identity)
                        WifiRestoreCard()
                        HomeBanners(wiredState, wireless, wiredOnly, bootOn, wirelessActions, Modifier, showNoticeText = false)
                    }
                    AdbAuthWaitingBanner()
                    HomeMultiDeviceBar(isAnyProjectionActive = isAnyProjecting)

                    if (wide) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                            connection(Modifier.weight(0.54f))
                            controls(Modifier.weight(0.46f))
                        }
                    } else {
                        connection(Modifier.fillMaxWidth())
                        controls(Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun HomeTopBar(
    badge: Pair<String, BadgeTone>,
    notices: List<String>,
    noticeWidth: Dp,
    narrow: Boolean,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showNotices by remember { mutableStateOf(false) }
    val (badgeText, badgeTone) = badge
    val marquee = if (uiAnimationsEnabled()) Modifier.basicMarquee() else Modifier
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (!narrow) AppMark()
            Text(
                stringResource(R.string.app_name),
                style = UiType.brandTitle(LocalUiScale.current),
                color = Palette.Text,
                maxLines = 1,
            )
            if (!narrow) StatusBadge(badgeText, badgeTone)
            Spacer(Modifier.weight(1f))
            Box(Modifier.width(noticeWidth)) {
                if (notices.isNotEmpty()) {
                    val shape = RoundedCornerShape(20.dp)
                    Text(
                        notices.joinToString("  ·  "),
                        modifier = Modifier.fillMaxWidth().clip(shape).background(Palette.WarnBackground)
                            .clickable { showNotices = true }.padding(horizontal = 10.dp, vertical = 8.dp)
                            .then(marquee),
                        overflow = TextOverflow.Ellipsis,
                        color = Palette.Warn,
                        style = UiType.aux(LocalUiScale.current),
                        maxLines = 1,
                    )
                }
            }
            ThemeToggle(compactSingleButton = true)
            TopBarButton(stringResource(R.string.action_settings), onOpenSettings, glyph = Glyphs.SettingsMenu, iconOnly = narrow)
        }
        if (narrow) StatusBadge(badgeText, badgeTone)
    }
    if (showNotices && notices.isNotEmpty()) {
        DialogCard(
            title = stringResource(R.string.home_current_notices),
            onDismiss = { showNotices = false },
            buttons = { ActionButton(stringResource(R.string.action_close), onClick = { showNotices = false }) },
        ) {
            notices.forEach { DialogText(it) }
        }
    }
}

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
        R.string.link_status_usb_perm to BadgeTone.WARN
    wired.phase == Phase.CONFIRM_ON_PHONE ->
        R.string.link_status_confirm_phone to BadgeTone.WARN
    wired.phase == Phase.PAIRING ->
        R.string.link_status_pairing to BadgeTone.WARN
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
