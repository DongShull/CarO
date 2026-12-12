package io.github.dongshull.caro.ui

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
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
 * 首页主控卡片：以 0.3.40「车机 × 手机互联」八态主视觉（[LinkTotem] / [LinkHero]）为唯一渲染层，
 * 接入空闲、等待插线、等待扫码、连接中、配对、投屏中、警告、断开中、已断开及扩展协议全部既有分支。
 * 状态机、二维码、六位连接码、按钮回调均保持原有逻辑，只替换视觉。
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
    val scale = LocalUiScale.current
    CardBox(modifier = modifier, glass = true, contentPadding = Dimens.cardPadding(scale)) {
        when {
            activeExt != null -> ExtensionPrimaryContent(
                snapshot = activeExt,
                actions = extensionActions,
                fillHeight = fillHeight,
                applePlugged = applePlugged,
                autoProtocolActive = autoProtocolActive,
            )

            wired.phase != Phase.IDLE -> WiredPrimaryContent(
                wired = wired,
                actions = actions,
                onShowProjection = onShowProjection,
                fillHeight = fillHeight,
            )

            wireless.recoveryStatus == WirelessRecoveryStatus.RECOVERING &&
                wireless.phase == WirelessPhase.IDLE -> {
                LinkHero(
                    fillHeight = fillHeight,
                    top = {
                        LinkStatusHead(
                            mode = LinkTotemMode.CONNECTING,
                            wired = false,
                            title = stringResource(R.string.home_badge_recovering),
                            stepIndex = -1,
                        )
                    },
                    body = {
                        LinkBody(stringResource(R.string.projection_recovering))
                    },
                    buttons = {
                        PillButton(
                            stringResource(R.string.action_cancel_recovery),
                            wirelessActions.onStop,
                            primary = false,
                        )
                    },
                )
            }

            wireless.phase != WirelessPhase.IDLE -> WirelessPrimaryContent(
                wireless = wireless,
                wirelessActions = wirelessActions,
                fillHeight = fillHeight,
                wide = wide,
            )

            else -> IdlePrimaryContent(
                wired = wired,
                wireless = wireless,
                identityLoaded = identityLoaded,
                wiredOnly = wiredOnly,
                plugged = plugged,
                actions = actions,
                wirelessActions = wirelessActions,
                fillHeight = fillHeight,
                autoProtocolActive = autoProtocolActive,
            )
        }
    }
}

// ------------------------------------------------------------------ 八态与全分支内容

@Composable
private fun ColumnScope.IdlePrimaryContent(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    identityLoaded: Boolean,
    wiredOnly: Boolean,
    plugged: Boolean,
    actions: HomeActions,
    wirelessActions: WirelessActions,
    fillHeight: Boolean,
    autoProtocolActive: Boolean,
) {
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

    val ended = wireless.notice as? WirelessNotice.Ended
    val title = if (ended != null) {
        stringResource(R.string.link_title_ended)
    } else {
        stringResource(R.string.home_connect_title)
    }
    val subtitle = if (ended != null) {
        wirelessNoticeText(ended)
    } else {
        stringResource(if (wiredOnly) R.string.home_hero_subtitle_wired else R.string.home_hero_subtitle_both)
    }

    LinkHero(
        fillHeight = fillHeight,
        top = {
            LinkIdleHead(
                mode = if (plugged) LinkTotemMode.PLUGGED else LinkTotemMode.IDLE,
                wired = wiredOnly || plugged,
                title = title,
                subtitle = subtitle,
            )
        },
        body = {
            if (suppressed) {
                LinkNote(stringResource(R.string.home_manual_stopped_subtitle), Palette.Warn)
            }
            if (autoProtocolActive) {
                LinkNote(stringResource(R.string.protocol_mode_auto_banner), Palette.AccentBright)
            }
            if (!wiredOnly && wireless.autoHold != AutoHold.READY) {
                WirelessIdleLines(wireless)
            }
            if (!wiredOnly && !plugged && wireless.shouldSuggestWiredFallback()) {
                LinkNote(stringResource(R.string.home_connect_wired_fallback_hint), Palette.Warn)
            }
        },
        buttons = {
            IdleButtons(wired, wireless, identityLoaded, wiredOnly, plugged, actions, wirelessActions, primaryFocus)
        },
        buttonsFirst = true,
    )
}

@Composable
private fun ColumnScope.WirelessPrimaryContent(
    wireless: WirelessUiState,
    wirelessActions: WirelessActions,
    fillHeight: Boolean,
    wide: Boolean,
) {
    val qr = wireless.qrCode.takeIf { wireless.phase == WirelessPhase.WAITING_FOR_SCAN }
    if (qr != null) {
        LinkScanPanel(
            state = wireless,
            qr = qr,
            actions = wirelessActions,
            fillHeight = fillHeight,
            wide = wide,
        )
        return
    }

    val projecting = wireless.phase == WirelessPhase.PROJECTING
    val stopping = wireless.phase == WirelessPhase.STOPPING
    val mode = when {
        projecting -> LinkTotemMode.PROJECTING
        stopping -> LinkTotemMode.IDLE
        else -> LinkTotemMode.CONNECTING
    }
    val title = when {
        projecting -> stringResource(R.string.wireless_phase_projecting)
        stopping -> stringResource(R.string.wireless_phase_stopping)
        else -> wirelessPhaseTitle(wireless)
    }
    val stepIndex = when (wireless.phase) {
        WirelessPhase.PREPARING, WirelessPhase.CONNECTING -> wirelessStepIndex(wireless)
        else -> -1
    }
    val pin = wireless.pinCode?.takeIf { wireless.phase == WirelessPhase.CONNECTING }

    LinkHero(
        fillHeight = fillHeight,
        top = {
            LinkStatusHead(
                mode = mode,
                // 配对/认证时用单轨实线（与原型 pairing 一致），其余无线态用双轨。
                wired = pin != null,
                title = title,
                stepIndex = stepIndex,
            )
        },
        body = {
            LinkBody(wirelessHint(wireless))
            if (pin != null) {
                LinkPinPanel(pin)
            }
            LinkNote(wirelessNetworkText(wireless), Palette.Muted)
            if (wireless.addressMismatch) {
                LinkNote(stringResource(R.string.wireless_warning_manual_address), Palette.Warn)
            }
            wireless.notice?.let { LinkNote(wirelessNoticeText(it), Palette.Warn) }
            wireless.beacon?.let { wirelessBeaconText(it) }?.let { LinkNote(it, Palette.Muted) }
        },
        buttons = {
            WirelessActiveButtons(wireless, wirelessActions)
        },
    )
}

@Composable
private fun ColumnScope.WiredPrimaryContent(
    wired: ConnectionUiState,
    actions: HomeActions,
    onShowProjection: () -> Unit,
    fillHeight: Boolean,
) {
    val warning = wired.phase == Phase.USB_DEBUGGING_ON ||
        wired.phase == Phase.REPLUG_REQUIRED ||
        wired.step == Step.PHONE_SWITCH_SLOW
    val projecting = wired.phase == Phase.PROJECTING
    val stopping = wired.phase == Phase.STOPPING
    val mode = when {
        warning -> LinkTotemMode.WARNING
        projecting -> LinkTotemMode.PROJECTING
        stopping || wired.phase == Phase.WAITING_FOR_PHONE -> LinkTotemMode.IDLE
        else -> LinkTotemMode.CONNECTING
    }
    val stepIndex = if (warning || projecting || stopping) -1 else wiredStepIndex(wired)
    val pin = wired.pinCode?.takeIf { wired.phase == Phase.PAIRING }

    LinkHero(
        fillHeight = fillHeight,
        top = {
            LinkStatusHead(
                mode = mode,
                wired = true,
                title = phaseTitle(wired.phase),
                titleColor = if (warning) Palette.Warn else Palette.Text,
                stepIndex = stepIndex,
            )
        },
        body = {
            LinkBody(
                text = phaseHint(wired),
                color = if (warning) Palette.Warn else Palette.Text2,
            )
            if (wired.phase == Phase.WAITING_USB_PERMISSION) {
                val context = LocalContext.current
                val changes by io.github.dongshull.caro.connection.UsbAutoConnect.changes.collectAsState()
                val rememberUsb = remember(context, changes) {
                    io.github.dongshull.caro.connection.UsbAutoConnect.isEnabled(context)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Dimens.SpaceXs),
                ) {
                    Checkbox(
                        checked = rememberUsb,
                        onCheckedChange = {
                            io.github.dongshull.caro.connection.UsbAutoConnect.setEnabled(context, it)
                        },
                    )
                    Text(
                        text = stringResource(R.string.home_usb_remember_checkbox),
                        style = UiType.linkStepDesc(LocalUiScale.current),
                        color = Palette.Text2,
                    )
                }
            }
            if (pin != null) {
                LinkPinPanel(pin)
            }
            wired.notice?.let { LinkNote(noticeText(it), Palette.Warn) }
        },
        buttons = {
            WiredButtons(wired, actions, onShowProjection)
        },
    )
}

/** 共用主控卡片的扩展协议态（如 CarPlay）：与无线/有线同构复用 0.3.40 互联主视觉与状态语言。 */
@Composable
private fun ColumnScope.ExtensionPrimaryContent(
    snapshot: ExtensionUiSnapshot,
    actions: ExtensionHomeActions,
    fillHeight: Boolean,
    applePlugged: Boolean = false,
    autoProtocolActive: Boolean = false,
) {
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
            warning -> LinkTotemMode.WARNING
            state.isProjecting -> LinkTotemMode.PROJECTING
            state.phase == ProjectionPhase.STOPPING -> LinkTotemMode.IDLE
            else -> LinkTotemMode.CONNECTING
        }
        val stepIndex = if (warning || state.isProjecting || state.phase == ProjectionPhase.STOPPING) {
            -1
        } else {
            extensionStepIndex(state.phase)
        }
        val title = when {
            state.isProjecting -> extensionPhaseTitle(ProjectionPhase.PROJECTING)
            else -> extensionPhaseTitle(state.phase)
        }
        val stopLabel = when {
            state.isProjecting -> R.string.action_disconnect_projection
            state.phase == ProjectionPhase.STOPPING -> R.string.action_stopping
            else -> R.string.action_cancel_connection
        }
        LinkHero(
            fillHeight = fillHeight,
            top = {
                LinkStatusHead(
                    mode = mode,
                    wired = isWired,
                    title = title,
                    titleColor = if (warning) Palette.Warn else Palette.Text,
                    stepIndex = stepIndex,
                )
            },
            body = {
                LinkBody(
                    text = state.statusDetail ?: snapshot.protocol.summary,
                    color = if (warning) Palette.Warn else Palette.Text2,
                )
                state.deviceName?.let { name ->
                    LinkNote(stringResource(R.string.extensions_connected_device, name), Palette.Text2)
                }
                if (state.isProjecting && state.view.videoWidth > 0 && state.view.videoHeight > 0) {
                    LinkNote("${state.view.videoWidth}×${state.view.videoHeight}", Palette.Muted)
                }
                state.errorMessage?.let { LinkNote(it, Palette.Warn) }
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
                    stringResource(stopLabel),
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
        val ctx = LocalContext.current
        val manualStop by ManualStopGuard.state.collectAsState()
        val suppressed = remember(ctx, manualStop.suppressed) {
            ManualStopGuard.ensureLoaded(ctx).suppressed
        }
        LinkHero(
            fillHeight = fillHeight,
            top = {
                LinkIdleHead(
                    mode = if (snapshot.credentialsReady) LinkTotemMode.IDLE else LinkTotemMode.WARNING,
                    wired = isWired || applePlugged,
                    title = snapshot.protocol.displayName,
                    subtitle = snapshot.selectedMode?.description?.takeIf { it.isNotBlank() }
                        ?: snapshot.protocol.summary,
                    subtitleColor = if (snapshot.credentialsReady) Palette.Text2 else Palette.Warn,
                )
            },
            body = {
                if (suppressed) {
                    LinkNote(stringResource(R.string.home_manual_stopped_subtitle), Palette.Warn)
                }
                if (autoProtocolActive) {
                    LinkNote(stringResource(R.string.protocol_mode_auto_banner), Palette.AccentBright)
                }
                val hint = state.statusDetail?.takeIf { it.isNotBlank() }
                    ?: snapshot.credentialsSummary?.takeIf { snapshot.credentialsReady }
                if (hint != null) {
                    LinkNote(hint, Palette.Muted)
                }
                if (state.suggestWiredFallback && wiredMode != null) {
                    LinkNote(stringResource(R.string.home_connect_wired_fallback_hint), Palette.Warn)
                }
            },
            buttons = {
                PillButton(
                    stringResource(R.string.home_connect_start),
                    { actions.onStart(protocolId) },
                    modifier = Modifier.focusRequester(primaryFocus),
                    enabled = snapshot.credentialsReady,
                    wide = !showWiredFallback,
                    glyph = if (isWired) Glyphs.StartCable else Glyphs.JoinWireless,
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
                        glyph = Glyphs.SwitchToCable,
                    )
                }
            },
            buttonsFirst = true,
        )
    }
}

// ------------------------------------------------------------------ 状态机 → 三步进度纯映射（供 JVM 单测验证）

/** 无线连接当前所处的三段进度（-1 表示不显示进度条）：0=握手认证，1=建立通道，2=准备投屏。 */
internal fun wirelessStepIndex(state: WirelessUiState): Int = when (state.phase) {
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
internal fun wiredStepIndex(state: ConnectionUiState): Int = when (state.phase) {
    Phase.PREPARING,
    Phase.WAITING_USB_PERMISSION,
    Phase.CONFIRM_ON_PHONE,
    Phase.PAIRING,
    -> 0

    Phase.CONNECTING -> when (state.step) {
        Step.OPENING_NETWORK,
        Step.WAITING_PHONE_LINK,
        Step.HANDSHAKE,
        Step.WAITING_AUTH,
        Step.AUTHENTICATING,
        null,
        -> 1

        Step.DEVICE_SESSION,
        Step.WAITING_PROJECTION,
        Step.NEGOTIATING,
        -> 2

        else -> 0
    }

    else -> -1
}

// ------------------------------------------------------------------ 首页顶部提示横幅与操作按钮（保持原有业务行为不变）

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
    showNoticeText: Boolean = true,
) {
    if (wired.phase != Phase.IDLE || wireless.phase != WirelessPhase.IDLE) return
    val wiredNotice = if (showNoticeText) wired.notice?.let { noticeText(it) } else null
    // 已断开态在连接卡内完整呈现（标题 + 原因），顶栏不再重复同一条横幅。
    val wirelessNotice = if (showNoticeText) {
        wireless.notice
            ?.takeUnless { wiredOnly || it == WirelessNotice.WiredOnly || it is WirelessNotice.Ended }
            ?.let { wirelessNoticeText(it) }
    } else {
        null
    }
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
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Dimens.SpaceSm)) {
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
            val suggestWired = !wiredOnly && !plugged && wireless.shouldSuggestWiredFallback()
            if (plugged) {
                PillButton(
                    stringResource(R.string.home_connect_plugged),
                    actions.onStart,
                    modifier = if (wiredOnly) primaryModifier else Modifier,
                    primary = wiredOnly,
                    wide = wiredOnly,
                    glyph = Glyphs.WiredReady,
                )
            } else if (wiredOnly) {
                PillButton(
                    stringResource(R.string.home_wired_wait_start),
                    actions.onStart,
                    modifier = primaryModifier,
                    primary = false,
                    wide = true,
                    glyph = Glyphs.WiredWaiting,
                )
            } else if (suggestWired) {
                PillButton(
                    stringResource(R.string.home_connect_wired_fallback_btn),
                    actions.onStart,
                    primary = false,
                    glyph = Glyphs.SwitchToCable,
                )
            }
            if (!wiredOnly) WirelessIdleButtons(wireless, identityLoaded, wirelessActions, primaryModifier)
        }
    }
}

@Composable
private fun WiredButtons(state: ConnectionUiState, actions: HomeActions, onShowProjection: () -> Unit) {
    if (state.phase == Phase.PROJECTING) {
        PillButton(stringResource(R.string.action_show_projection), onShowProjection, glyph = Glyphs.Monitor)
    }
    if (state.phase == Phase.REPLUG_REQUIRED) {
        PillButton(stringResource(R.string.action_retry_now), actions.onRetryNow)
    }
    val stopLabel = when (state.phase) {
        Phase.PROJECTING -> R.string.action_disconnect_projection
        Phase.STOPPING -> R.string.action_stopping
        else -> R.string.action_cancel_connection
    }
    PillButton(
        stringResource(stopLabel),
        actions.onStop,
        primary = false,
        enabled = state.phase != Phase.STOPPING,
    )
}
