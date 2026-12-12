package io.github.dongshull.caro.ui

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.ManualStopGuard
import io.github.dongshull.caro.connection.Notice
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.connection.Step
import io.github.dongshull.caro.connection.UsbAutoConnect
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

/** 投屏态右上角实时指标项（仅展示真实视频参数，不伪造延迟或计时）。 */
private data class BridgeMetric(val value: String, val label: String)

/**
 * 首页主控卡片：以「桥梁」[BridgeHero] 为视觉主体，接入空闲、等待扫码、连接中（四站推进）、投屏中四核心态及全部既有分支。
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
                BridgeCardScaffold(
                    fillHeight = fillHeight,
                    statusLabel = stringResource(R.string.bridge_status_recovering),
                    statusTone = BadgeTone.WARN,
                    statusPulsing = true,
                    title = stringResource(R.string.home_badge_recovering),
                    subtitle = stringResource(R.string.projection_recovering),
                    subtitleColor = Palette.Warn,
                    spec = wirelessBridgeSpec(wireless),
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

// ------------------------------------------------------------------ 四核心态与全分支内容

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
    val manualStop by ManualStopGuard.state.collectAsStateWithLifecycle()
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

    val waitingPlug = wiredOnly && !plugged
    val scene = if (waitingPlug) BridgeScene.WAIT_PLUG else BridgeScene.IDLE
    val statusLabel = stringResource(if (waitingPlug) R.string.bridge_status_wired_wait else R.string.bridge_status_waiting)
    val title = stringResource(if (waitingPlug) R.string.phase_waiting_for_phone else R.string.home_connect_status_idle)
    val subtitle = stringResource(if (wiredOnly) R.string.home_hero_subtitle_wired else R.string.home_hero_subtitle_both)

    BridgeCardScaffold(
        fillHeight = fillHeight,
        statusLabel = statusLabel,
        statusTone = if (plugged) BadgeTone.ACCENT else BadgeTone.NEUTRAL,
        title = title,
        subtitle = subtitle,
        spec = BridgeHeroSpec.forScene(scene),
        buttons = {
            IdleButtons(wired, wireless, identityLoaded, wiredOnly, plugged, actions, wirelessActions, primaryFocus)
        },
        auxContent = {
            if (suppressed) {
                Line(stringResource(R.string.home_manual_stopped_subtitle), Palette.Warn)
            }
            if (autoProtocolActive) {
                Line(stringResource(R.string.protocol_mode_auto_banner), Palette.AccentBright)
            }
            if (!wiredOnly && wireless.autoHold != AutoHold.READY) {
                WirelessIdleLines(wireless)
            }
            if (!wiredOnly && !plugged && wireless.shouldSuggestWiredFallback()) {
                Line(stringResource(R.string.home_connect_wired_fallback_hint), Palette.Warn)
            }
        },
    )
}

@Composable
private fun ColumnScope.WirelessPrimaryContent(
    wireless: WirelessUiState,
    wirelessActions: WirelessActions,
    fillHeight: Boolean,
) {
    val qr = wireless.qrCode.takeIf { wireless.phase == WirelessPhase.WAITING_FOR_SCAN }
    if (qr != null) {
        val stopFocus = remember { FocusRequester() }
        val view = LocalView.current
        LaunchedEffect(Unit) {
            if (!view.isInTouchMode) {
                runCatching { stopFocus.requestFocus() }
            }
        }
        BridgeCardScaffold(
            fillHeight = fillHeight,
            statusLabel = stringResource(R.string.bridge_status_scan),
            statusTone = BadgeTone.WARN,
            statusPulsing = true,
            title = wirelessPhaseTitle(wireless),
            subtitle = wirelessHint(wireless),
            spec = BridgeHeroSpec.forScene(BridgeScene.WAITING_FOR_SCAN),
            compactScan = true,
            centerOverlay = {
                BridgeScanOverlay(state = wireless, qr = qr)
            },
            auxContent = {
                ScanMetaLines(wireless)
            },
            buttons = {
                StopButton(wireless, wirelessActions, Modifier.focusRequester(stopFocus))
            },
        )
        return
    }

    val spec = wirelessBridgeSpec(wireless)
    val projecting = wireless.phase == WirelessPhase.PROJECTING
    val stopping = wireless.phase == WirelessPhase.STOPPING
    val preparing = wireless.phase == WirelessPhase.PREPARING
    val statusLabel = stringResource(
        when {
            projecting -> R.string.bridge_status_projecting
            stopping -> R.string.bridge_status_stopping
            preparing -> R.string.bridge_status_preparing
            else -> R.string.bridge_status_connecting
        },
    )
    val statusTone = when {
        projecting -> BadgeTone.POSITIVE
        stopping -> BadgeTone.NEUTRAL
        else -> BadgeTone.ACCENT
    }
    val video = wireless.projection.video
    val metrics = if (projecting && video != null && video.width > 0 && video.height > 0) {
        listOf(
            BridgeMetric("${video.height}p", stringResource(R.string.bridge_stat_video)),
            BridgeMetric("${video.fps} fps", stringResource(R.string.bridge_stat_fps)),
        )
    } else {
        emptyList()
    }
    val title = if (projecting) {
        stringResource(R.string.bridge_title_connected)
    } else {
        wirelessPhaseTitle(wireless)
    }
    val subtitle = if (projecting) {
        "${stringResource(R.string.bridge_sub_projecting)} · ${wirelessHint(wireless)}"
    } else {
        wirelessHint(wireless)
    }
    val pin = wireless.pinCode?.takeIf { wireless.phase == WirelessPhase.CONNECTING }

    BridgeCardScaffold(
        fillHeight = fillHeight,
        statusLabel = statusLabel,
        statusTone = statusTone,
        statusPulsing = wireless.phase == WirelessPhase.CONNECTING || preparing,
        title = title,
        subtitle = subtitle,
        metrics = metrics,
        spec = spec,
        centerOverlay = if (pin != null) {
            {
                BridgePinOverlay(
                    pin = pin,
                    title = stringResource(R.string.bridge_pairing_card_title),
                    subtitle = wirelessHint(wireless),
                )
            }
        } else {
            null
        },
        auxContent = {
            Line(wirelessNetworkText(wireless), Palette.Muted)
            if (wireless.addressMismatch) {
                Line(stringResource(R.string.wireless_warning_manual_address), Palette.Warn)
            }
            wireless.notice?.let { Line(wirelessNoticeText(it), Palette.Warn) }
            wireless.beacon?.let { wirelessBeaconText(it) }?.let { Line(it, Palette.Muted) }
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
    val needsUserAction = wired.phase == Phase.WAITING_USB_PERMISSION ||
        wired.phase == Phase.CONFIRM_ON_PHONE ||
        wired.phase == Phase.PAIRING
    val spec = wiredBridgeSpec(wired)
    val statusLabel = stringResource(
        when {
            warning -> R.string.bridge_status_attention
            projecting -> R.string.bridge_status_projecting_wired
            stopping -> R.string.bridge_status_stopping
            wired.phase == Phase.WAITING_FOR_PHONE -> R.string.bridge_status_wired_wait
            wired.phase == Phase.WAITING_USB_PERMISSION -> R.string.bridge_status_usb_perm
            wired.phase == Phase.CONFIRM_ON_PHONE -> R.string.bridge_status_confirm_phone
            wired.phase == Phase.PAIRING -> R.string.bridge_status_pairing
            wired.phase == Phase.PREPARING -> R.string.bridge_status_preparing
            else -> R.string.bridge_status_connecting
        },
    )
    val statusTone = when {
        warning || needsUserAction -> BadgeTone.WARN
        projecting -> BadgeTone.POSITIVE
        stopping || wired.phase == Phase.WAITING_FOR_PHONE -> BadgeTone.NEUTRAL
        else -> BadgeTone.ACCENT
    }
    val title = when {
        projecting -> stringResource(R.string.bridge_title_connected)
        wired.phase == Phase.WAITING_USB_PERMISSION -> stringResource(R.string.bridge_title_usb_perm)
        wired.phase == Phase.PAIRING -> stringResource(R.string.bridge_title_pairing)
        else -> phaseTitle(wired.phase)
    }
    val video = wired.video
    val metrics = if (projecting && video != null && video.width > 0 && video.height > 0) {
        listOf(
            BridgeMetric("${video.height}p", stringResource(R.string.bridge_stat_video)),
            BridgeMetric("${video.fps} fps", stringResource(R.string.bridge_stat_fps)),
        )
    } else {
        emptyList()
    }
    val pin = wired.pinCode?.takeIf { wired.phase == Phase.PAIRING }
    val subtitle = if (projecting) {
        "${stringResource(R.string.bridge_sub_projecting)} · ${phaseHint(wired)}"
    } else {
        phaseHint(wired)
    }

    BridgeCardScaffold(
        fillHeight = fillHeight,
        statusLabel = statusLabel,
        statusTone = statusTone,
        statusPulsing = wired.phase == Phase.CONNECTING || wired.phase == Phase.PREPARING || needsUserAction || warning,
        title = title,
        titleColor = if (warning) Palette.Warn else Palette.Text,
        subtitle = subtitle,
        subtitleColor = if (warning) Palette.Warn else Palette.Text2,
        metrics = metrics,
        spec = spec,
        centerOverlay = if (pin != null) {
            {
                BridgePinOverlay(
                    pin = pin,
                    title = stringResource(R.string.bridge_pairing_card_title),
                    subtitle = phaseHint(wired),
                )
            }
        } else {
            null
        },
        auxContent = {
            if (wired.phase == Phase.WAITING_USB_PERMISSION) {
                val context = LocalContext.current
                val changes by UsbAutoConnect.changes.collectAsStateWithLifecycle()
                val rememberUsb = remember(context, changes) { UsbAutoConnect.isEnabled(context) }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Checkbox(
                        checked = rememberUsb,
                        onCheckedChange = { UsbAutoConnect.setEnabled(context, it) },
                    )
                    Text(
                        text = stringResource(R.string.home_usb_remember_checkbox),
                        style = UiType.aux(LocalUiScale.current),
                        color = Palette.Text2,
                    )
                }
            }
            wired.notice?.let { Line(noticeText(it), Palette.Warn) }
        },
        buttons = {
            WiredButtons(wired, actions, onShowProjection)
        },
    )
}

/** 共用主控卡片的扩展协议态（如 CarPlay）：与无线/有线同构，共用桥梁主视觉与状态语言。 */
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
        val spec = extensionBridgeSpec(snapshot, applePlugged)
        val statusLabel = stringResource(
            when {
                warning -> R.string.bridge_status_attention
                state.isProjecting -> if (isWired) R.string.bridge_status_projecting_wired else R.string.bridge_status_projecting
                state.phase == ProjectionPhase.STOPPING -> R.string.bridge_status_stopping
                state.phase == ProjectionPhase.PREPARING -> R.string.bridge_status_preparing
                state.phase == ProjectionPhase.PAIRING -> R.string.bridge_status_pairing
                state.phase == ProjectionPhase.WAITING -> if (isWired) R.string.bridge_status_wired_wait else R.string.bridge_status_waiting
                else -> R.string.bridge_status_connecting
            },
        )
        val statusTone = when {
            warning || state.phase == ProjectionPhase.PAIRING || state.phase == ProjectionPhase.WAITING -> BadgeTone.WARN
            state.isProjecting -> BadgeTone.POSITIVE
            state.phase == ProjectionPhase.STOPPING -> BadgeTone.NEUTRAL
            else -> BadgeTone.ACCENT
        }
        val title = when {
            state.isProjecting -> stringResource(R.string.bridge_title_connected)
            state.phase == ProjectionPhase.PAIRING -> stringResource(R.string.bridge_title_pairing)
            else -> extensionPhaseTitle(state.phase)
        }
        val metrics = if (state.isProjecting && state.view.videoWidth > 0 && state.view.videoHeight > 0) {
            listOf(BridgeMetric("${state.view.videoWidth}×${state.view.videoHeight}", stringResource(R.string.bridge_stat_video)))
        } else {
            emptyList()
        }
        val stopLabel = when {
            state.isProjecting -> R.string.action_disconnect_projection
            state.phase == ProjectionPhase.STOPPING -> R.string.action_stopping
            else -> R.string.action_cancel_connection
        }
        BridgeCardScaffold(
            fillHeight = fillHeight,
            statusLabel = statusLabel,
            statusTone = statusTone,
            statusPulsing = !state.isProjecting && state.phase != ProjectionPhase.STOPPING,
            title = title,
            titleColor = if (warning) Palette.Warn else Palette.Text,
            subtitle = state.statusDetail ?: snapshot.protocol.summary,
            subtitleColor = if (warning) Palette.Warn else Palette.Text2,
            metrics = metrics,
            spec = spec,
            auxContent = {
                state.deviceName?.let { name ->
                    Line(stringResource(R.string.extensions_connected_device, name), Palette.Text2)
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
        val manualStop by ManualStopGuard.state.collectAsStateWithLifecycle()
        val suppressed = remember(ctx, manualStop.suppressed) { ManualStopGuard.ensureLoaded(ctx).suppressed }
        val spec = extensionBridgeSpec(snapshot, applePlugged)
        val statusLabel = stringResource(
            when {
                !snapshot.credentialsReady -> R.string.bridge_status_attention
                isWired && !applePlugged -> R.string.bridge_status_wired_wait
                else -> R.string.bridge_status_waiting
            },
        )
        BridgeCardScaffold(
            fillHeight = fillHeight,
            statusLabel = statusLabel,
            statusTone = if (snapshot.credentialsReady) BadgeTone.NEUTRAL else BadgeTone.WARN,
            title = snapshot.protocol.displayName,
            subtitle = snapshot.selectedMode?.description?.takeIf { it.isNotBlank() } ?: snapshot.protocol.summary,
            spec = spec,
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
            auxContent = {
                if (suppressed) {
                    Line(stringResource(R.string.home_manual_stopped_subtitle), Palette.Warn)
                }
                if (autoProtocolActive) {
                    Line(stringResource(R.string.protocol_mode_auto_banner), Palette.AccentBright)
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
        )
    }
}

// ------------------------------------------------------------------ 主卡骨架（状态行 + 桥梁主舞台 + 底部操作区）

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.BridgeCardScaffold(
    fillHeight: Boolean,
    statusLabel: String,
    statusTone: BadgeTone,
    title: String,
    subtitle: String,
    spec: BridgeHeroSpec,
    buttons: @Composable () -> Unit,
    statusPulsing: Boolean = false,
    compactScan: Boolean = false,
    titleColor: Color = Palette.Text,
    subtitleColor: Color = Palette.Text2,
    metrics: List<BridgeMetric> = emptyList(),
    centerOverlay: (@Composable BoxScope.() -> Unit)? = null,
    auxContent: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val scale = LocalUiScale.current
    val ultraShort = scale.tier == ScreenTier.ULTRA_WIDE_SHORT
    val gap = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> Dimens.SpaceXs
        ScreenTier.COMPACT_CAR -> 6.dp
        ScreenTier.STANDARD -> Dimens.SpaceMd
        ScreenTier.LARGE_TABLET -> Dimens.SpaceLg
    }

    // 1. 顶部状态栏（对照原型 .statusline：宽横屏左「胶囊+3倍大标题」+ 中「副文案底对齐」+ 右「投屏指标」，窄屏自动竖排）
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val horizontalHeader = !ultraShort && maxWidth >= 660.dp
        val titleStyle = UiType.heroTitle(scale).let { base ->
            // 长标题（如 10 字「请在手机上点「连接」」）在紧凑横屏下适度微调字号，保证单行零截断且给副文案留足空间
            if (title.length >= 8 && scale.tier == ScreenTier.COMPACT_CAR) {
                base.copy(fontSize = base.fontSize * 0.84f)
            } else {
                base
            }
        }
        when {
            ultraShort -> Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimens.SpaceMd),
            ) {
                StatusBadge(text = statusLabel, tone = statusTone, pulsing = statusPulsing)
                Text(
                    text = title,
                    style = titleStyle,
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = UiType.heroBody(scale),
                    color = subtitleColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (metrics.isNotEmpty()) {
                    MetricsStrip(metrics, scale)
                }
            }

            horizontalHeader -> Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(
                    when (scale.tier) {
                        ScreenTier.COMPACT_CAR -> Dimens.SpaceLg
                        ScreenTier.LARGE_TABLET -> Dimens.Space2Xl
                        else -> Dimens.SpaceXl
                    },
                ),
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(if (scale.tier == ScreenTier.COMPACT_CAR) 4.dp else 6.dp),
                ) {
                    StatusBadge(text = statusLabel, tone = statusTone, pulsing = statusPulsing)
                    Text(
                        text = title,
                        style = titleStyle,
                        color = titleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = subtitle,
                    style = UiType.heroBody(scale),
                    color = subtitleColor,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(bottom = if (scale.tier == ScreenTier.COMPACT_CAR) 2.dp else 4.dp),
                )
                if (metrics.isNotEmpty()) {
                    MetricsStrip(metrics, scale)
                }
            }

            else -> Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(Dimens.SpaceLg),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    StatusBadge(text = statusLabel, tone = statusTone, pulsing = statusPulsing)
                    Text(
                        text = title,
                        style = titleStyle,
                        color = titleColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        style = UiType.heroBody(scale),
                        color = subtitleColor,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 560.dp),
                    )
                }
                if (metrics.isNotEmpty()) {
                    MetricsStrip(metrics, scale)
                }
            }
        }
    }

    Spacer(Modifier.height(gap))

    if (ultraShort && compactScan && fillHeight) {
        Row(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.SpaceXs),
        ) {
            BridgeHero(
                spec = spec,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                statusAccessibilityLabel = "$title · $statusLabel",
                centerOverlay = centerOverlay,
            )
            buttons()
        }
        CompositionLocalProvider(LocalCenteredText provides true) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                auxContent?.invoke(this)
            }
        }
        return
    }

    // 2. 中央桥梁主视觉（fillHeight 时占据卡片全部弹性高度，自动随屏宽等比缩放）
    BridgeHero(
        spec = spec,
        modifier = if (fillHeight) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
        statusAccessibilityLabel = "$title · $statusLabel",
        centerOverlay = centerOverlay,
    )

    Spacer(Modifier.height(gap))

    // 3. 超矮横屏将辅助信息与操作并排，为桥面和控制坞保留高度。
    CompositionLocalProvider(LocalCenteredText provides true) {
        if (ultraShort && auxContent != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimens.SpaceMd),
            ) {
                FlowRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(Dimens.SpaceSm, Alignment.CenterHorizontally),
                ) {
                    buttons()
                }
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    content = auxContent,
                )
            }
            return@CompositionLocalProvider
        }
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Dimens.SpaceXs),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Dimens.SpaceMd, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(Dimens.SpaceSm),
            ) {
                buttons()
            }
            if (auxContent != null) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    content = auxContent,
                )
            }
        }
    }
}

@Composable
private fun MetricsStrip(metrics: List<BridgeMetric>, scale: UiScale) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(scale.dp(24f, minDp = 14f, maxDp = 32f)),
        verticalAlignment = Alignment.Bottom,
    ) {
        metrics.forEach { item ->
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = item.value,
                    style = UiType.statValue(scale),
                    color = Palette.Text,
                    maxLines = 1,
                )
                Text(
                    text = item.label,
                    style = UiType.statLabel(scale),
                    color = Palette.Faint,
                    maxLines = 1,
                )
            }
        }
    }
}

// ------------------------------------------------------------------ 状态机 → 桥梁四站纯映射（供 JVM 单测验证）

/** 无线连接状态映射到桥面四站索引（0=蓝牙握手·认证，1=组建网络，2=投屏协商，3=开始投屏，-1=不显示）。 */
internal fun wirelessBridgeStageIndex(state: WirelessUiState): Int = when (state.phase) {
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
        -> 2

        WirelessStep.WAITING_FIRST_FRAME -> 3
    }

    WirelessPhase.PROJECTING -> if (state.projection.firstFrame) -1 else 3
    else -> -1
}

/** 有线连接状态映射到桥面四站索引（0..3，-1=不显示）。 */
internal fun wiredBridgeStageIndex(state: ConnectionUiState): Int = when (state.phase) {
    Phase.CONNECTING -> when (state.step) {
        Step.HANDSHAKE,
        Step.WAITING_AUTH,
        Step.AUTHENTICATING,
        Step.SENDING_CAR_INFO,
        Step.PHONE_SWITCH,
        Step.PHONE_SWITCH_SLOW,
        Step.USB_PERMISSION_PHONE,
        Step.USB_PERMISSION_NETWORK,
        -> 0

        Step.OPENING_NETWORK,
        Step.WAITING_PHONE_LINK,
        Step.DEVICE_SESSION,
        null,
        -> 1

        Step.WAITING_PROJECTION,
        Step.NEGOTIATING,
        -> 2

        else -> 0
    }

    Phase.PROJECTING -> if (state.firstFrame) -1 else 3
    else -> -1
}

/** 无线状态机 → [BridgeHeroSpec]。 */
internal fun wirelessBridgeSpec(state: WirelessUiState): BridgeHeroSpec = when {
    state.recoveryStatus == WirelessRecoveryStatus.RECOVERING && state.phase == WirelessPhase.IDLE ->
        BridgeHeroSpec.forScene(BridgeScene.RECOVERING)

    state.phase == WirelessPhase.IDLE -> BridgeHeroSpec.forScene(BridgeScene.IDLE)
    state.phase == WirelessPhase.PREPARING -> BridgeHeroSpec.forScene(BridgeScene.PREPARING)
    state.phase == WirelessPhase.WAITING_FOR_SCAN -> BridgeHeroSpec.forScene(BridgeScene.WAITING_FOR_SCAN)
    state.phase == WirelessPhase.CONNECTING -> BridgeHeroSpec.forScene(
        scene = BridgeScene.CONNECTING,
        activeStage = wirelessBridgeStageIndex(state).coerceAtLeast(0),
    ).let { base ->
        if (state.step == WirelessStep.CONFIRM_ON_PHONE) base.copy(phonePulseWarn = true) else base
    }

    state.phase == WirelessPhase.PROJECTING -> BridgeHeroSpec.forScene(BridgeScene.PROJECTING)
    state.phase == WirelessPhase.STOPPING -> BridgeHeroSpec.forScene(BridgeScene.STOPPING)
    else -> BridgeHeroSpec.forScene(BridgeScene.IDLE)
}

/** 扩展协议（CarPlay 等）状态机 → [BridgeHeroSpec]（与无线/有线同构复用桥梁视觉）。 */
internal fun extensionBridgeSpec(
    snapshot: ExtensionUiSnapshot,
    applePlugged: Boolean = false,
): BridgeHeroSpec {
    val state = snapshot.state
    val isWired = snapshot.isWiredMode
    if (!state.isActive) {
        return BridgeHeroSpec.forScene(
            when {
                !snapshot.credentialsReady -> BridgeScene.WARN_REPLUG
                isWired && !applePlugged -> BridgeScene.WAIT_PLUG
                else -> BridgeScene.IDLE
            },
        )
    }
    return when {
        state.errorMessage != null -> BridgeHeroSpec.forScene(BridgeScene.WARN_REPLUG)
        state.isProjecting -> BridgeHeroSpec.forScene(if (isWired) BridgeScene.WIRED_PROJECTING else BridgeScene.PROJECTING)
        state.phase == ProjectionPhase.STOPPING -> BridgeHeroSpec.forScene(BridgeScene.STOPPING)
        state.phase == ProjectionPhase.PREPARING -> BridgeHeroSpec.forScene(BridgeScene.PREPARING)
        state.phase == ProjectionPhase.PAIRING -> BridgeHeroSpec.forScene(BridgeScene.PAIRING)
        state.phase == ProjectionPhase.WAITING -> BridgeHeroSpec.forScene(if (isWired) BridgeScene.WAIT_PLUG else BridgeScene.WAITING_FOR_SCAN)
        else -> BridgeHeroSpec.forScene(
            scene = BridgeScene.CONNECTING,
            activeStage = state.connectionStage?.ordinal ?: extensionStepIndex(state.phase).coerceAtLeast(0),
        )
    }
}

/** 有线状态机 → [BridgeHeroSpec]。 */
internal fun wiredBridgeSpec(state: ConnectionUiState): BridgeHeroSpec = when {
    state.phase == Phase.USB_DEBUGGING_ON -> BridgeHeroSpec.forScene(BridgeScene.WARN_USB_DEBUG)
    state.phase == Phase.REPLUG_REQUIRED || state.step == Step.PHONE_SWITCH_SLOW ->
        BridgeHeroSpec.forScene(BridgeScene.WARN_REPLUG)
    state.phase == Phase.WAITING_FOR_PHONE -> BridgeHeroSpec.forScene(BridgeScene.WAIT_PLUG)
    state.phase == Phase.WAITING_USB_PERMISSION -> BridgeHeroSpec.forScene(BridgeScene.USB_PERMISSION)
    state.phase == Phase.CONFIRM_ON_PHONE -> BridgeHeroSpec.forScene(BridgeScene.CONFIRM_ON_PHONE)
    state.phase == Phase.PAIRING -> BridgeHeroSpec.forScene(BridgeScene.PAIRING)
    state.phase == Phase.PREPARING -> BridgeHeroSpec.forScene(BridgeScene.PREPARING)
    state.phase == Phase.CONNECTING -> BridgeHeroSpec.forScene(
        scene = BridgeScene.CONNECTING,
        activeStage = wiredBridgeStageIndex(state).coerceAtLeast(0),
    )
    state.phase == Phase.PROJECTING -> BridgeHeroSpec.forScene(BridgeScene.WIRED_PROJECTING)
    state.phase == Phase.STOPPING -> BridgeHeroSpec.forScene(BridgeScene.STOPPING)
    else -> BridgeHeroSpec.forScene(BridgeScene.IDLE)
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
    val wirelessNotice = if (showNoticeText) {
        wireless.notice?.takeUnless { wiredOnly || it == WirelessNotice.WiredOnly }?.let { wirelessNoticeText(it) }
    } else null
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
            if (showNoticeText || label != null) WarnBanner(holdText, action = label, onAction = onAction)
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
