package io.github.dongshull.caro.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.SystemClock
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.IdentityLoader
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.projection.ExtensionUiSnapshot
import io.github.dongshull.caro.projection.HiCarProjectionBackend
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.AudioPreferences
import io.github.dongshull.caro.settings.WirelessPreferences
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.wireless.AutoHold
import io.github.dongshull.caro.wireless.WirelessPhase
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

/** 宽屏双栏与顶栏居中协议滑块的最小宽度阈值。 */
private val WIDE_CARD_MIN = 640.dp
private val DUAL_PANE_MIN = 780.dp
private val TOP_BADGE_MIN = 560.dp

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
    extensionActions: ExtensionHomeActions = ExtensionHomeActions(),
    markModifier: Modifier = Modifier,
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
    val isSessionActive = wiredState.phase != Phase.IDLE ||
        wireless.phase != WirelessPhase.IDLE ||
        enabledExtensions.any { it.state.isActive }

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
        val fill = maxHeight >= 420.dp && wide
        // 无论是否正在显示二维码或配对码，横屏宽屏始终保留左右双栏，让二维码与配对码自然呈现在左侧「连接手机」卡片内，不再跳变割裂。
        val dualPane = fill && contentWidth >= DUAL_PANE_MIN
        val gap = if (compact) 12.dp else 18.dp
        val showTopBadge = contentWidth >= TOP_BADGE_MIN

        CompositionLocalProvider(LocalCompact provides compact) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = side),
            ) {
                val warnings = currentHomeWarnings(identity, wired, wireless, activeExt, wiredOnly, bootOn, wirelessActions)
                HomeTopBar(
                    wired = wiredState,
                    wireless = wireless,
                    wiredOnly = wiredOnly,
                    activeExt = activeExt,
                    showBadge = showTopBadge,
                    warnings = warnings,
                    markModifier = markModifier,
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier.padding(top = if (compact) 10.dp else 16.dp),
                )

                val onToggleBoot: () -> Unit = {
                    BootStart.setEnabled(context, !bootOn)
                    bootOn = BootStart.isEnabled(context)
                }

                if (dualPane) {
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
                            modifier = Modifier
                                .weight(1.12f)
                                .fillMaxHeight(),
                        )
                        CockpitControlDock(
                            appSettings = appSettings,
                            audioPrefs = audioPrefs,
                            bootOn = bootOn,
                            onToggleBoot = onToggleBoot,
                            isSessionActive = isSessionActive,
                            modifier = Modifier
                                .weight(0.94f)
                                .fillMaxHeight(),
                        ) {
                            HardwareInfoCard(wiredState, wireless, activeExt, Modifier.weight(1f))
                        }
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
                            modifier = Modifier.fillMaxWidth(),
                        )
                        CockpitControlDock(
                            appSettings = appSettings,
                            audioPrefs = audioPrefs,
                            bootOn = bootOn,
                            onToggleBoot = onToggleBoot,
                            isSessionActive = isSessionActive,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            val infoHeight = if (contentWidth >= 360.dp) 260.dp else 420.dp
                            HardwareInfoCard(wiredState, wireless, activeExt, Modifier.height(infoHeight))
                        }
                    }
                }
            }
        }
    }
}

/** 顶栏：左侧品牌徽标、名称和实时状态，右侧主题切换和设置。 */
@Composable
private fun HomeTopBar(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    wiredOnly: Boolean,
    activeExt: ExtensionUiSnapshot?,
    showBadge: Boolean,
    warnings: List<HomeWarning>,
    markModifier: Modifier,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (badgeText, badgeTone) = if (activeExt != null) {
        extensionStatusBadge(activeExt)
    } else {
        topStatusBadge(wired, wireless, wiredOnly)
    }
    val settingsLabel = stringResource(R.string.home_open_settings)
    val brandShape = RoundedCornerShape(8.dp)
    val logoTapCounter = remember { LogoSettingsTapCounter(requiredTaps = LOGO_SETTINGS_TAP_COUNT) }
    TopBar(
        start = {
            Row(
                modifier = Modifier.clip(brandShape).dpadFocusRing(brandShape)
                    .semantics { contentDescription = settingsLabel }
                    .clickable(
                        role = Role.Button,
                        onClickLabel = settingsLabel,
                        onClick = {
                            if (logoTapCounter.onTap(SystemClock.elapsedRealtime())) {
                                onOpenSettings()
                            }
                        },
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                AppMark(markModifier)
                PageTitle(stringResource(R.string.app_name))
            }
            if (showBadge) {
                StatusBadge(badgeText, badgeTone)
            }
            if (warnings.isNotEmpty()) {
                HomeWarningChip(warnings, Modifier.weight(1f, fill = false))
            }
        },
        end = {
            ThemeToggle()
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

internal const val LOGO_SETTINGS_TAP_COUNT = 10

/** 首页左上角 Logo 连点计数器：连续点击满 [requiredTaps] 次触发打开设置页，间隔超过 [resetWindowMs] 自动清零。 */
internal class LogoSettingsTapCounter(
    private val requiredTaps: Int = LOGO_SETTINGS_TAP_COUNT,
    private val resetWindowMs: Long = 2_000L,
) {
    private var count = 0
    private var lastTapMs = 0L

    fun onTap(nowMs: Long): Boolean {
        if (count > 0 && nowMs - lastTapMs > resetWindowMs) {
            count = 0
        }
        lastTapMs = nowMs
        count += 1
        if (count >= requiredTaps) {
            count = 0
            lastTapMs = 0L
            return true
        }
        return false
    }
}

private const val APPLE_USB_VID = 0x05AC
