package io.github.dongshull.caro.ui

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.ManualStopGuard
import io.github.dongshull.caro.connection.Notice
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.connection.Step
import io.github.dongshull.caro.projection.ExtensionUiSnapshot
import io.github.dongshull.caro.projection.api.ProjectionPhase
import io.github.dongshull.caro.projection.api.ProjectionTransport
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.startup.BootStartPolicy
import io.github.dongshull.caro.wireless.AutoHold
import io.github.dongshull.caro.wireless.WirelessNotice
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessRecoveryStatus
import io.github.dongshull.caro.wireless.WirelessStep
import io.github.dongshull.caro.wireless.WirelessUiState

/**
 * 主控卡片：「车机 × 手机互联视觉主舞台」与核心操作按钮，横竖屏统一使用同一套座舱主视觉；扫码时全宽展示。
 */
@Composable
internal fun PrimaryCockpitCard(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    identityLoaded: Boolean,
    wiredOnly: Boolean,
    plugged: Boolean,
    actions: HomeActions,
    wirelessActions: WirelessActions,
    onShowProjection: () -> Unit,
    fillHeight: Boolean,
    wide: Boolean,
    modifier: Modifier,
    activeExt: ExtensionUiSnapshot? = null,
    extensionActions: ExtensionHomeActions = ExtensionHomeActions(),
    applePlugged: Boolean = false,
    autoProtocolActive: Boolean = false,
) {
    CardBox(modifier, glass = true) {
        when {
            activeExt != null -> ExtensionPrimaryContent(activeExt, extensionActions, fillHeight, applePlugged, autoProtocolActive)
            wired.phase != Phase.IDLE -> {
                val warning = wired.phase == Phase.USB_DEBUGGING_ON || wired.phase == Phase.REPLUG_REQUIRED ||
                    wired.step == Step.PHONE_SWITCH_SLOW
                val projecting = wired.phase == Phase.PROJECTING
                val mode = when {
                    warning -> TotemMode.WARNING
                    projecting -> TotemMode.PROJECTING
                    wired.phase == Phase.STOPPING -> TotemMode.IDLE
                    else -> TotemMode.CONNECTING
                }
                val stepIndex = wiredStepIndex(wired)
                Hero(
                    fillHeight,
                    top = {
                        StatusHead(
                            mode = mode,
                            wired = true,
                            title = phaseTitle(wired.phase),
                            titleColor = if (warning) Palette.Warn else Palette.Text,
                            stepIndex = stepIndex,
                        )
                    },
                    body = { WiredBody(wired, warning) },
                    buttons = { WiredButtons(wired, actions, onShowProjection) },
                )
            }
            wireless.recoveryStatus == WirelessRecoveryStatus.RECOVERING &&
                wireless.phase == WirelessPhase.IDLE -> {
                Hero(
                    fillHeight,
                    top = {
                        StatusHead(
                            mode = TotemMode.CONNECTING,
                            wired = false,
                            title = stringResource(R.string.home_badge_recovering),
                            titleColor = Palette.Text,
                            stepIndex = -1,
                        )
                    },
                    body = { BodyText(stringResource(R.string.projection_recovering)) },
                    buttons = {
                        PillButton(stringResource(R.string.action_cancel_recovery), wirelessActions.onStop, primary = false)
                    },
                )
            }
            wireless.phase != WirelessPhase.IDLE -> {
                val qr = wireless.qrCode.takeIf { wireless.phase == WirelessPhase.WAITING_FOR_SCAN }
                if (qr != null) {
                    WirelessScanContent(wireless, qr, wirelessActions, fillHeight, wide)
                } else {
                    val projecting = wireless.phase == WirelessPhase.PROJECTING
                    val mode = when {
                        projecting -> TotemMode.PROJECTING
                        wireless.phase == WirelessPhase.STOPPING -> TotemMode.IDLE
                        else -> TotemMode.CONNECTING
                    }
                    val stepIndex = wirelessStepIndex(wireless)
                    Hero(
                        fillHeight,
                        top = {
                            StatusHead(
                                mode = mode,
                                wired = false,
                                title = wirelessPhaseTitle(wireless),
                                titleColor = Palette.Text,
                                stepIndex = stepIndex,
                            )
                        },
                        body = { WirelessStatusBody(wireless) },
                        buttons = { WirelessActiveButtons(wireless, wirelessActions) },
                    )
                }
            }
            else -> {
                val context = LocalContext.current
                val manualStop by ManualStopGuard.state.collectAsState()
                val suppressed = remember(context, manualStop.suppressed) {
                    ManualStopGuard.ensureLoaded(context).suppressed
                }
                val primaryFocus = remember { FocusRequester() }
                val view = LocalView.current
                LaunchedEffect(wiredOnly, plugged, identityLoaded) {
                    if (!view.isInTouchMode) {
                        runCatching { primaryFocus.requestFocus() }
                    }
                }
                Hero(
                    fillHeight,
                    top = {
                        CockpitIdleHero(wiredOnly, plugged)
                    },
                    body = {
                        if (suppressed) {
                            Line(stringResource(R.string.home_manual_stopped_subtitle), Palette.Warn)
                        }
                        if (autoProtocolActive) {
                            Line(stringResource(R.string.protocol_mode_auto_banner), Palette.Accent)
                        }
                        if (!wiredOnly && wireless.autoHold != AutoHold.READY) {
                            WirelessIdleLines(wireless)
                        }
                        if (!wiredOnly && !plugged && wireless.shouldSuggestWiredFallback()) {
                            Line(stringResource(R.string.home_connect_wired_fallback_hint), Palette.Warn)
                        }
                    },
                    buttons = {
                        IdleButtons(wired, wireless, identityLoaded, wiredOnly, plugged, actions, wirelessActions, primaryFocus)
                    },
                    buttonsFirst = true,
                )
            }
        }
    }
}

/** 共用主控卡片的扩展协议态：复用同款动态图腾、三段进度条、主按钮与排版，不再单独堆叠第二张卡片。 */
@Composable
private fun ColumnScope.ExtensionPrimaryContent(
    snapshot: ExtensionUiSnapshot,
    actions: ExtensionHomeActions,
    fillHeight: Boolean,
    applePlugged: Boolean = false,
    autoProtocolActive: Boolean = false,
) {
    val compact = LocalCompact.current
    val state = snapshot.state
    val protocolId = snapshot.protocol.id
    val isWired = snapshot.isWiredMode
    val wiredMode = remember(snapshot.modes) {
        snapshot.modes.firstOrNull { it.transport == ProjectionTransport.WIRED }
    }
    val showWiredFallback = !isWired && wiredMode != null && (applePlugged || state.suggestWiredFallback)

    if (state.isActive) {
        val warning = state.errorMessage != null
        val mode = when {
            warning -> TotemMode.WARNING
            state.isProjecting -> TotemMode.PROJECTING
            state.phase == ProjectionPhase.STOPPING -> TotemMode.IDLE
            else -> TotemMode.CONNECTING
        }
        Hero(
            fillHeight,
            top = {
                StatusHead(
                    mode = mode,
                    wired = isWired,
                    title = extensionPhaseTitle(state.phase),
                    titleColor = if (warning) Palette.Warn else Palette.Text,
                    stepIndex = extensionStepIndex(state.phase),
                )
            },
            body = {
                BodyText(state.statusDetail ?: snapshot.protocol.summary)
                state.deviceName?.let { name ->
                    Line(stringResource(R.string.extensions_connected_device, name), Palette.Text2)
                }
                if (state.isProjecting && state.view.videoWidth > 0 && state.view.videoHeight > 0) {
                    Line("${state.view.videoWidth}×${state.view.videoHeight}", Palette.Muted)
                }
                state.errorMessage?.let { Line(it, Palette.Warn) }
            },
            buttons = {
                if (state.isProjecting) {
                    PillButton(
                        stringResource(R.string.action_show_projection),
                        { actions.onShowProjection(protocolId) },
                        glyph = Glyphs.Monitor,
                    )
                }
                PillButton(
                    stringResource(if (state.isProjecting) R.string.action_disconnect_projection else R.string.action_cancel_connection),
                    { actions.onStop(protocolId) },
                    primary = false,
                    enabled = state.phase != ProjectionPhase.STOPPING,
                )
            },
        )
    } else {
        val primaryFocus = remember { FocusRequester() }
        val view = LocalView.current
        LaunchedEffect(protocolId, snapshot.credentialsReady) {
            if (!view.isInTouchMode) {
                runCatching { primaryFocus.requestFocus() }
            }
        }
        Hero(
            fillHeight,
            top = {
                CockpitLinkTotem(
                    mode = if (snapshot.credentialsReady) TotemMode.IDLE else TotemMode.WARNING,
                    wired = isWired,
                )
                Text(
                    snapshot.protocol.displayName,
                    style = UiType.cardTitle(compact),
                    color = Palette.Text,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = if (compact) 10.dp else 16.dp),
                )
                Text(
                    snapshot.selectedMode?.description?.takeIf { it.isNotBlank() } ?: snapshot.protocol.summary,
                    style = UiType.cardText(compact),
                    color = Palette.Text2,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .widthIn(max = 380.dp)
                        .padding(top = 6.dp),
                )
            },
            body = {
                val ctx = LocalContext.current
                val manualStop by ManualStopGuard.state.collectAsState()
                val suppressed = remember(ctx, manualStop.suppressed) {
                    ManualStopGuard.ensureLoaded(ctx).suppressed
                }
                if (suppressed) {
                    Line(stringResource(R.string.home_manual_stopped_subtitle), Palette.Warn)
                }
                if (autoProtocolActive) {
                    Line(stringResource(R.string.protocol_mode_auto_banner), Palette.Accent)
                }
                val hint = state.statusDetail?.takeIf { it.isNotBlank() }
                    ?: snapshot.credentialsSummary?.takeIf { snapshot.credentialsReady }
                if (hint != null) {
                    Line(hint, Palette.Muted)
                }
                if (state.suggestWiredFallback && wiredMode != null) {
                    Line(stringResource(R.string.home_connect_wired_fallback_hint), Palette.Warn)
                }
            },
            buttons = {
                PillButton(
                    stringResource(R.string.home_connect_start),
                    { actions.onStart(protocolId) },
                    modifier = Modifier.focusRequester(primaryFocus),
                    enabled = snapshot.credentialsReady,
                    wide = !showWiredFallback,
                    glyph = if (isWired) Glyphs.Plug else Glyphs.Wifi,
                )
                if (showWiredFallback) {
                    PillButton(
                        stringResource(
                            if (applePlugged) R.string.home_connect_plugged else R.string.home_connect_wired_fallback_btn,
                        ),
                        {
                            actions.onSelectMode(protocolId, wiredMode.id)
                            actions.onStart(protocolId)
                        },
                        primary = false,
                        enabled = snapshot.credentialsReady,
                        glyph = Glyphs.Plug,
                    )
                }
            },
            buttonsFirst = true,
        )
    }
}

/** 待连接卡使用 CarO 连接环、标题和连接方式提示。 */
@Composable
private fun CockpitIdleHero(wiredOnly: Boolean, plugged: Boolean) {
    val compact = LocalCompact.current
    CockpitLinkTotem(
        mode = if (plugged) TotemMode.PLUGGED_READY else TotemMode.IDLE,
        wired = wiredOnly || plugged,
    ) { iconModifier, accent ->
        IdleConnectionGlyph(wired = wiredOnly || plugged, plugged = plugged, accent = accent, modifier = iconModifier)
    }
    Text(
        stringResource(R.string.home_connect_title),
        style = UiType.cardTitle(compact),
        color = Palette.Text,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = if (compact) 10.dp else 16.dp),
    )
    Text(
        stringResource(if (wiredOnly) R.string.home_hero_subtitle_wired else R.string.home_hero_subtitle_both),
        style = UiType.cardText(compact),
        color = Palette.Text2,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .widthIn(max = 380.dp)
            .padding(top = 6.dp),
    )
}

/** 无线连接当前所处的三段进度（-1 表示不显示进度条）。 */
private fun wirelessStepIndex(state: WirelessUiState): Int = when (state.phase) {
    WirelessPhase.PREPARING -> 0
    WirelessPhase.CONNECTING -> when (state.step) {
        WirelessStep.BLUETOOTH_HANDSHAKE,
        WirelessStep.WAITING_AUTH,
        WirelessStep.CONFIRM_ON_PHONE,
        WirelessStep.AUTH_PAIRING,
        WirelessStep.AUTH_TRUSTED,
        null,
        -> 0
        WirelessStep.NEGOTIATING_WIFI,
        WirelessStep.SENDING_NETWORK,
        WirelessStep.WAITING_PHONE_JOIN,
        WirelessStep.WIFI_HANDSHAKE,
        WirelessStep.DEVICE_SESSION,
        -> 1
        WirelessStep.WAITING_PROJECTION,
        WirelessStep.NEGOTIATING_PROJECTION,
        WirelessStep.WAITING_FIRST_FRAME,
        -> 2
    }
    else -> -1
}

/** 有线连接当前所处的三段进度（-1 表示不显示进度条）。 */
private fun wiredStepIndex(state: ConnectionUiState): Int = when (state.phase) {
    Phase.PREPARING, Phase.WAITING_USB_PERMISSION, Phase.CONFIRM_ON_PHONE, Phase.PAIRING -> 0
    Phase.CONNECTING -> when (state.step) {
        Step.OPENING_NETWORK, Step.WAITING_PHONE_LINK, Step.HANDSHAKE, Step.WAITING_AUTH, Step.AUTHENTICATING, null -> 1
        Step.DEVICE_SESSION, Step.WAITING_PROJECTION, Step.NEGOTIATING -> 2
        else -> 0
    }
    else -> -1
}

/**
 * 居中的一屏：[top]（互联图腾和状态，或两种连法），[body]（说明），[buttons]。[buttonsFirst] 时按钮紧跟在 [top] 下面、
 * 说明放最后（空闲时「开始连接」要显眼）。[fillHeight] 时在卡片里上下居中，内容多了能滚动。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.Hero(
    fillHeight: Boolean,
    top: @Composable ColumnScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
    buttons: @Composable () -> Unit,
    buttonsFirst: Boolean = false,
) {
    val compact = LocalCompact.current
    val gap = if (compact) 14.dp else 22.dp
    val buttonRow: @Composable () -> Unit = {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) { buttons() }
    }
    val content: @Composable ColumnScope.() -> Unit = {
        top()
        Spacer(Modifier.height(gap))
        CompositionLocalProvider(LocalCenteredText provides true) {
            if (buttonsFirst) {
                buttonRow()
                Spacer(Modifier.height(gap / 2))
                body()
            } else {
                body()
                Spacer(Modifier.height(gap))
                buttonRow()
            }
        }
    }
    if (fillHeight) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                content = content,
            )
        }
    } else {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content,
        )
    }
}

/** 进行中的状态：动态车机×手机互联图腾、标题、可选三步连接进度条。 */
@Composable
private fun StatusHead(
    mode: TotemMode,
    wired: Boolean,
    title: String,
    titleColor: Color,
    stepIndex: Int,
) {
    val compact = LocalCompact.current
    CockpitLinkTotem(mode = mode, wired = wired)
    Text(
        title,
        style = UiType.cardTitle(compact),
        color = titleColor,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = if (compact) 10.dp else 14.dp),
    )
    if (stepIndex in 0..2) {
        ConnectionStepBar(
            steps = listOf(
                stringResource(R.string.home_step_handshake),
                stringResource(R.string.home_step_channel),
                stringResource(R.string.home_step_projection),
            ),
            activeStep = stepIndex,
            modifier = Modifier.padding(top = if (compact) 12.dp else 18.dp),
        )
    }
}

/**
 * 空闲时要车主注意的事，放在卡片上方的琥珀色提示条里：上次连接为什么结束、为什么开始不了、自动连接缺什么、
 * 比亚迪更新后后台启动放行提醒（缺的能直接去处理时带一个按钮）。连接进行中这些写在卡片里。
 */
@Composable
internal fun HomeBanners(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    wiredOnly: Boolean,
    bootEnabled: Boolean,
    actions: WirelessActions,
    modifier: Modifier,
) {
    if (wired.phase != Phase.IDLE || wireless.phase != WirelessPhase.IDLE) return
    val wiredNotice = wired.notice?.let { noticeText(it) }
    val wirelessNotice = wireless.notice?.takeUnless { wiredOnly || it == WirelessNotice.WiredOnly }?.let { wirelessNoticeText(it) }
    // 缺身份参数由上面的身份提示卡片说，不重复。
    val hold = wireless.autoHold?.takeIf { !wiredOnly && it.needsAction() && it != AutoHold.IDENTITY_MISSING }
    val holdText = hold?.let { wirelessAutoHoldText(it) }
    val context = LocalContext.current
    val bydAutostart = remember(context) { BootStart.bydAutostartIntent(context) }
    val bootMissingNotice = if (
        bootEnabled &&
        bydAutostart != null &&
        !BootStartPolicy.bootSeenSinceInstall(BootStart.lastRecord(context), BootStart.installedAtMillis(context))
    ) {
        stringResource(R.string.home_banner_byd_autostart)
    } else {
        null
    }
    if (wiredNotice == null && wirelessNotice == null && holdText == null && bootMissingNotice == null) return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        wiredNotice?.let { WarnBanner(it) }
        wirelessNotice?.let { WarnBanner(it) }
        if (bootMissingNotice != null && bydAutostart != null) {
            val noSettingsPage = stringResource(R.string.settings_boot_no_settings_page)
            WarnBanner(
                bootMissingNotice,
                action = stringResource(R.string.home_banner_byd_autostart_action),
                onAction = {
                    val opened = listOf(bydAutostart, BootStart.appDetailsIntent(context)).any { intent ->
                        try {
                            context.startActivity(intent)
                            true
                        } catch (_: ActivityNotFoundException) {
                            false
                        }
                    }
                    if (!opened) Toast.makeText(context, noSettingsPage, Toast.LENGTH_LONG).show()
                },
            )
        }
        if (hold != null && holdText != null) {
            val (label, onAction) = when (hold) {
                AutoHold.OVERLAY_MISSING, AutoHold.UI_NOT_SHOWN, AutoHold.BLUETOOTH_ADDRESS_MISSING ->
                    stringResource(R.string.home_banner_open_settings) to actions.onOpenSettings
                AutoHold.BLUETOOTH_OFF -> stringResource(R.string.wireless_action_enable_bt) to actions.onEnableBluetooth
                AutoHold.PERMISSIONS_MISSING -> stringResource(R.string.wireless_action_grant) to actions.onStart
                else -> null to null
            }
            WarnBanner(holdText, action = label, onAction = onAction)
        }
    }
}

@Composable
private fun IdleButtons(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    identityLoaded: Boolean,
    wiredOnly: Boolean,
    plugged: Boolean,
    actions: HomeActions,
    wirelessActions: WirelessActions,
    primaryFocus: FocusRequester,
) {
    val primaryModifier = Modifier.focusRequester(primaryFocus)
    when {
        wired.notice == Notice.VpnConsentRequired ->
            PillButton(stringResource(R.string.action_grant_vpn), actions.onGrantVpn, modifier = primaryModifier, wide = true)
        wired.notice is Notice.TrustStoreCorrupt ->
            PillButton(stringResource(R.string.action_reset_trust), actions.onResetTrustStore, modifier = primaryModifier, wide = true)
        else -> {
            // 仅在检测到真实插线，或无线 Wi-Fi 建连失败引导用户尝试 USB 时才显示有线连接入口，平时保持清爽不误弹。
            val suggestWired = !wiredOnly && !plugged && wireless.shouldSuggestWiredFallback()
            if (plugged) {
                PillButton(
                    stringResource(R.string.home_connect_plugged),
                    actions.onStart,
                    modifier = if (wiredOnly) primaryModifier else Modifier,
                    primary = wiredOnly,
                    wide = wiredOnly,
                    glyph = Glyphs.Plug,
                )
            } else if (wiredOnly) {
                // U13：仅走有线但系统未即时枚举到手机 USB 时保留手动等待按钮，避免空白死胡同。
                PillButton(
                    stringResource(R.string.home_wired_wait_start),
                    actions.onStart,
                    modifier = primaryModifier,
                    primary = false,
                    wide = true,
                    glyph = Glyphs.Plug,
                )
            } else if (suggestWired) {
                PillButton(
                    stringResource(R.string.home_connect_wired_fallback_btn),
                    actions.onStart,
                    primary = false,
                    glyph = Glyphs.Plug,
                )
            }
            if (!wiredOnly) WirelessIdleButtons(wireless, identityLoaded, wirelessActions, primaryModifier)
        }
    }
}

/** 有线连接中的正文：现在在做什么，配对时一排连接码，要注意的事。 */
@Composable
private fun WiredBody(state: ConnectionUiState, warning: Boolean) {
    val compact = LocalCompact.current
    BodyText(phaseHint(state), if (warning) Palette.Warn else Palette.Text2)
    if (state.phase == Phase.WAITING_USB_PERMISSION) {
        val context = LocalContext.current
        val changes by io.github.dongshull.caro.connection.UsbAutoConnect.changes.collectAsState()
        val rememberUsb = remember(context, changes) {
            io.github.dongshull.caro.connection.UsbAutoConnect.isEnabled(context)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.Checkbox(
                checked = rememberUsb,
                onCheckedChange = { io.github.dongshull.caro.connection.UsbAutoConnect.setEnabled(context, it) },
            )
            BodyText("插线时不再询问（系统授权框中请选择始终用 CarO 打开）", Palette.Text2)
        }
    }
    val pin = state.pinCode
    if (state.phase == Phase.PAIRING && pin != null) {
        BoxWithConstraints(
            Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                .padding(top = 14.dp),
        ) {
            val (box, gap) = QrPinLayout.pinRow(
                maxWidth.value,
                pin.length,
                if (compact) QrPinLayout.PIN_BOX_COMPACT else QrPinLayout.PIN_BOX,
            )
            PinBoxes(pin, box.dp, gap.dp, Modifier.fillMaxWidth(), description = stringResource(R.string.home_pin_description, pin))
        }
    }
    state.notice?.let { Line(noticeText(it), Palette.Warn) }
}

@Composable
private fun WiredButtons(state: ConnectionUiState, actions: HomeActions, onShowProjection: () -> Unit) {
    if (state.phase == Phase.PROJECTING) {
        PillButton(stringResource(R.string.action_show_projection), onShowProjection, glyph = Glyphs.Monitor)
    }
    if (state.phase == Phase.REPLUG_REQUIRED) {
        PillButton(stringResource(R.string.action_retry_now), actions.onRetryNow)
    }
    PillButton(
        stringResource(if (state.phase == Phase.PROJECTING) R.string.action_disconnect_projection else R.string.action_cancel_connection),
        actions.onStop,
        primary = false,
        enabled = state.phase != Phase.STOPPING,
    )
}
