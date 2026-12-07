package io.github.dongshull.caro.ui

import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.multidevice.MultiDeviceLogic
import io.github.dongshull.caro.multidevice.MultiDevicePhase
import io.github.dongshull.caro.multidevice.MultiDeviceUiState
import io.github.dongshull.caro.multidevice.PairedBluetoothCandidate
import io.github.dongshull.caro.platform.log.Log

/**
 * 位于首页顶栏「网络状态徽章」左侧的多手机优先级动态交互按钮：
 * - 实时随状态动态变换颜色、脉冲呼吸灯与标签文案：
 *   - 轮询/自动降级中：呼吸脉冲蓝点 + 动态倒计时（如 `#1 9s` / `降级 #2 12s`）；
 *   - 已连接：常亮绿点 + 当前手机简称；
 *   - 已启用待机：有已配对手机蓝牙在线时亮绿点，显示在线数/设备数（如 `多手机 2`）；
 *   - 未配置/未启用：极简胶囊入口（`多手机`），一键打开首页交互面板。
 * - 点击直接在首页弹出「多手机优先级与降级」快捷面板：开关、一键按优先级连、单机直连、调顺位、从已配对蓝牙添加手机。
 */
@Composable
internal fun MultiDeviceTopBarButton(
    isAnyProjectionActive: Boolean,
    compactActions: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val app = remember(context) { context.applicationContext as CaroApp }
    val coordinator = remember(app) { app.multiDevice }
    val state by coordinator.state.collectAsState()
    val extensions by app.projectionRegistry.extensions.collectAsState()
    val hasCarPlay = remember(extensions) {
        extensions.any { it.protocol.id == MultiDeviceLogic.PROTOCOL_CARPLAY && it.enabled }
    }
    var showSheet by remember { mutableStateOf(false) }

    val compact = LocalCompact.current
    val pillHeight = 48.dp
    val interactionSource = remember { MutableInteractionSource() }

    val onlineCount = remember(state.enabledProfiles, state.connectedBluetoothAddresses) {
        state.enabledProfiles.count { it.bluetoothAddress in state.connectedBluetoothAddresses }
    }

    val isTrying = state.isTrying
    val isConnected = state.phase == MultiDevicePhase.CONNECTED && state.activeProfile != null
    val highlighted = isTrying || isConnected

    val bgColor by animateColorAsState(
        targetValue = when {
            isTrying -> Palette.Tint
            isConnected -> Palette.PositiveBackground
            else -> Palette.SegmentBackground
        },
        animationSpec = tween(220),
        label = "md_pill_bg",
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            isTrying -> Palette.TintBorder
            isConnected -> Palette.PositiveBorder
            else -> Palette.CardBorder
        },
        animationSpec = tween(220),
        label = "md_pill_border",
    )
    val dotColor by animateColorAsState(
        targetValue = when {
            isTrying -> Palette.Accent
            isConnected || onlineCount > 0 -> Palette.Positive
            state.enabled -> Palette.Accent
            else -> Palette.Muted
        },
        animationSpec = tween(220),
        label = "md_pill_dot",
    )
    val iconColor by animateColorAsState(
        targetValue = when {
            isTrying -> Palette.Accent
            isConnected -> Palette.Positive
            else -> Palette.Text
        },
        animationSpec = tween(220),
        label = "md_pill_icon",
    )

    val animationsEnabled = io.github.dongshull.caro.device.LocalDeviceProfile.current.enableUiAnimations
    val pulseScale: Float
    val pulseAlpha: Float
    if (isTrying && animationsEnabled) {
        val pulseTransition = rememberInfiniteTransition(label = "md_pulse")
        pulseScale = pulseTransition.animateFloat(
            initialValue = 0.82f,
            targetValue = 1.32f,
            animationSpec = infiniteRepeatable(
                animation = tween(720, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "md_pulse_scale",
        ).value
        pulseAlpha = pulseTransition.animateFloat(
            initialValue = 0.45f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(720, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "md_pulse_alpha",
        ).value
    } else {
        pulseScale = 1f
        pulseAlpha = 1f
    }

    val activeProfile = state.activeProfile
    val downgradeNote = state.downgradeNote
    val dynamicLabel = when {
        state.isTrying -> {
            val rank = state.candidateIndex + 1
            if (downgradeNote != null) {
                stringResource(R.string.multidevice_pill_downgrade, rank, state.remainingSeconds)
            } else {
                stringResource(R.string.multidevice_pill_trying, rank, state.remainingSeconds)
            }
        }
        state.phase == MultiDevicePhase.CONNECTED && activeProfile != null -> {
            activeProfile.displayName.take(8)
        }
        state.enabled && onlineCount > 0 -> stringResource(R.string.multidevice_pill_online, onlineCount)
        state.enabled && state.enabledProfiles.isNotEmpty() -> stringResource(R.string.multidevice_pill_count, state.enabledProfiles.size)
        else -> stringResource(R.string.multidevice_pill_default)
    }

    Row(
        modifier = modifier
            .height(pillHeight)
            .pressScale(interactionSource, pressedScale = 0.95f)
            .clip(CircleShape)
            .background(bgColor)
            .border(0.75.dp, borderColor, CircleShape)
            .dpadFocusRing(CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = { showSheet = true },
            )
            .padding(horizontal = if (compact) 10.dp else 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier
                .size(7.dp)
                .scale(if (isTrying) pulseScale else 1f)
                .alpha(if (isTrying) pulseAlpha else 1f)
                .clip(CircleShape)
                .background(dotColor),
        )
        Icon(
            imageVector = Glyphs.Phone,
            contentDescription = stringResource(R.string.settings_group_multidevice),
            tint = iconColor,
            modifier = Modifier.size(15.dp),
        )
        if (!compactActions || highlighted) {
            AnimatedContent(
                targetState = dynamicLabel,
                transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(100)) },
                label = "md_pill_label",
            ) { text ->
                Text(
                    text = text,
                    style = UiType.footer(compact).copy(
                        fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = when {
                        isTrying -> Palette.Accent
                        isConnected -> Palette.Positive
                        else -> Palette.Text2
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 112.dp),
                )
            }
        }
    }

    if (showSheet) {
        MultiDeviceQuickDialog(
            state = state,
            hasCarPlay = hasCarPlay,
            isAnyProjectionActive = isAnyProjectionActive,
            onToggleEnabled = { checked ->
                Log.i("CarO-App", "首页多手机按钮：多手机优先级开关设为 ${if (checked) "开启" else "关闭"}")
                coordinator.setEnabled(checked)
            },
            onStartPriority = {
                if (!isAnyProjectionActive) {
                    coordinator.startPrioritySequence("首页顶栏动态按钮触发")
                    showSheet = false
                }
            },
            onSkipNext = { coordinator.skipToNext() },
            onCancel = { coordinator.cancel("首页顶栏面板取消") },
            onConnectSpecific = { id ->
                if (!isAnyProjectionActive) {
                    coordinator.connectSpecificProfile(id, forceSwitch = false)
                    showSheet = false
                }
            },
            onPromoteFirst = { id -> coordinator.promoteProfileToFirst(id) },
            onMove = { id, delta -> coordinator.moveProfile(id, delta) },
            onLoadPairedBt = { coordinator.listPairedBluetoothCandidates() },
            onAddProfile = { mac, name, proto -> coordinator.addOrUpdateProfile(mac, name, proto) },
            onDismiss = { showSheet = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MultiDeviceQuickDialog(
    state: MultiDeviceUiState,
    hasCarPlay: Boolean,
    isAnyProjectionActive: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onStartPriority: () -> Unit,
    onSkipNext: () -> Unit,
    onCancel: () -> Unit,
    onConnectSpecific: (String) -> Unit,
    onPromoteFirst: (String) -> Unit,
    onMove: (String, Int) -> Unit,
    onLoadPairedBt: () -> List<PairedBluetoothCandidate>,
    onAddProfile: (String, String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val compact = LocalCompact.current
    var showBtAdd by remember { mutableStateOf(false) }
    var btCandidates by remember { mutableStateOf<List<PairedBluetoothCandidate>>(emptyList()) }

    DialogCard(
        title = stringResource(R.string.settings_group_multidevice),
        onDismiss = onDismiss,
        dismissOnClickOutside = true,
        buttons = {
            if (state.isTrying) {
                if (state.nextProfile != null) {
                    ActionButton(
                        text = stringResource(R.string.multidevice_home_skip_next),
                        kind = ActionKind.PRIMARY,
                        onClick = onSkipNext,
                    )
                }
                ActionButton(
                    text = stringResource(R.string.multidevice_home_cancel),
                    kind = ActionKind.DANGER,
                    onClick = onCancel,
                )
            } else if (state.enabledProfiles.isNotEmpty() && !isAnyProjectionActive) {
                ActionButton(
                    text = stringResource(R.string.multidevice_home_priority_connect),
                    kind = ActionKind.PRIMARY,
                    onClick = onStartPriority,
                )
            }
            ActionButton(
                text = stringResource(R.string.multidevice_action_close),
                kind = ActionKind.NORMAL,
                onClick = onDismiss,
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val toggleShape = RoundedCornerShape(12.dp)
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(toggleShape)
                    .background(Palette.Card)
                    .border(1.dp, Palette.CardBorder, toggleShape)
                    .dpadFocusRing(toggleShape)
                    .toggleable(
                        value = state.enabled,
                        role = Role.Switch,
                        onValueChange = onToggleEnabled,
                    )
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.multidevice_enable_title),
                        style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                        color = Palette.Text,
                    )
                    Text(
                        text = stringResource(R.string.multidevice_enable_summary),
                        style = UiType.footer(true),
                        color = Palette.Muted,
                    )
                }
                PillSwitch(checked = state.enabled)
            }

            if (isAnyProjectionActive) {
                DetailNote(stringResource(R.string.multidevice_projecting_guard), warn = false)
            } else if (state.isTrying) {
                DetailNote(state.statusMessage ?: stringResource(R.string.multidevice_trying_fallback), warn = false)
            } else if (!state.downgradeNote.isNullOrBlank()) {
                DetailNote(state.downgradeNote, warn = false)
            }

            if (state.profiles.isEmpty()) {
                DialogText(stringResource(R.string.multidevice_list_empty), color = Palette.Muted)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.profiles.forEachIndexed { idx, profile ->
                        val online = profile.bluetoothAddress in state.connectedBluetoothAddresses
                        val isCurrent = state.activeProfile?.id == profile.id &&
                            (state.isTrying || state.phase == MultiDevicePhase.CONNECTED)
                        val cardShape = RoundedCornerShape(12.dp)
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(cardShape)
                                .background(if (isCurrent) Palette.Tint else Palette.Card)
                                .border(1.dp, if (isCurrent) Palette.TintBorder else Palette.CardBorder, cardShape)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Tag(
                                    text = if (idx == 0) {
                                        stringResource(R.string.multidevice_badge_primary)
                                    } else {
                                        stringResource(R.string.multidevice_badge_rank, idx + 1)
                                    },
                                    highlight = idx == 0,
                                )
                                Text(
                                    text = profile.displayName,
                                    style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                                    color = Palette.Text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (online) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Box(
                                            Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(Palette.Positive),
                                        )
                                        Text(
                                            text = stringResource(R.string.multidevice_bt_online),
                                            style = UiType.footer(true),
                                            color = Palette.Positive,
                                        )
                                    }
                                }
                            }
                            val protoLabel = stringResource(
                                if (profile.protocolId == MultiDeviceLogic.PROTOCOL_CARPLAY) R.string.multidevice_proto_carplay else R.string.multidevice_proto_hicar,
                            )
                            Text(
                                text = "$protoLabel · ${MultiDeviceLogic.maskMac(profile.bluetoothAddress)}",
                                style = UiType.footer(true),
                                color = Palette.Muted,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                ActionButton(
                                    text = stringResource(R.string.multidevice_action_connect),
                                    kind = ActionKind.ACTIVE,
                                    enabled = !isAnyProjectionActive,
                                    onClick = { onConnectSpecific(profile.id) },
                                )
                                if (idx > 0) {
                                    ActionButton(
                                        text = stringResource(R.string.multidevice_action_promote_first),
                                        kind = ActionKind.NORMAL,
                                        onClick = { onPromoteFirst(profile.id) },
                                    )
                                    ActionButton(
                                        text = stringResource(R.string.multidevice_action_up),
                                        kind = ActionKind.NORMAL,
                                        onClick = { onMove(profile.id, -1) },
                                    )
                                }
                                if (idx < state.profiles.lastIndex) {
                                    ActionButton(
                                        text = stringResource(R.string.multidevice_action_down),
                                        kind = ActionKind.NORMAL,
                                        onClick = { onMove(profile.id, +1) },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (!showBtAdd) {
                ActionButton(
                    text = stringResource(R.string.multidevice_add_from_bt),
                    kind = ActionKind.ACTIVE,
                    onClick = {
                        btCandidates = onLoadPairedBt()
                        showBtAdd = true
                    },
                )
            } else {
                val existingMacs = state.profiles.map { it.bluetoothAddress }.toSet()
                val available = btCandidates.filter { it.address !in existingMacs }
                if (available.isEmpty()) {
                    DetailNote(stringResource(R.string.multidevice_dialog_empty), warn = true)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.multidevice_bt_pick_hint),
                            style = UiType.rowSummary(compact).copy(fontWeight = FontWeight.SemiBold),
                            color = Palette.Text2,
                        )
                        for (cand in available) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(Dimens.ChipRadius))
                                    .background(Palette.Card)
                                    .border(1.dp, Palette.CardBorder, RoundedCornerShape(Dimens.ChipRadius))
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = cand.name,
                                        style = UiType.rowSummary(compact).copy(fontWeight = FontWeight.Medium),
                                        color = Palette.Text,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = MultiDeviceLogic.maskMac(cand.address),
                                        style = UiType.footer(true),
                                        color = Palette.Muted,
                                    )
                                }
                                ActionButton(
                                    text = stringResource(R.string.multidevice_action_add_hicar),
                                    kind = if (cand.suggestedProtocolId == MultiDeviceLogic.PROTOCOL_HICAR) ActionKind.PRIMARY else ActionKind.NORMAL,
                                    onClick = {
                                        onAddProfile(cand.address, cand.name, MultiDeviceLogic.PROTOCOL_HICAR)
                                        showBtAdd = false
                                    },
                                )
                                if (hasCarPlay) {
                                    ActionButton(
                                        text = stringResource(R.string.multidevice_action_add_carplay),
                                        kind = if (cand.suggestedProtocolId == MultiDeviceLogic.PROTOCOL_CARPLAY) ActionKind.PRIMARY else ActionKind.NORMAL,
                                        onClick = {
                                            onAddProfile(cand.address, cand.name, MultiDeviceLogic.PROTOCOL_CARPLAY)
                                            showBtAdd = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 首页正在执行多手机降级轮询或刚完成降级时的实时横幅（空闲态自动隐藏，保持首页极简，常驻交互由顶栏 [MultiDeviceTopBarButton] 承担）。
 */
@Composable
internal fun HomeMultiDeviceBar(
    isAnyProjectionActive: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val app = remember(context) { context.applicationContext as CaroApp }
    val coordinator = remember(app) { app.multiDevice }
    val state by coordinator.state.collectAsState()
    val showBanner = state.isTrying || (!state.downgradeNote.isNullOrBlank() && state.phase != MultiDevicePhase.IDLE)
    if (!showBanner) return

    val compact = LocalCompact.current
    val shape = RoundedCornerShape(Dimens.BannerRadius)
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (state.isTrying) Palette.Tint else Palette.Card)
            .border(1.dp, if (state.isTrying) Palette.TintBorder else Palette.CardBorder, shape)
            .padding(horizontal = if (compact) 12.dp else 16.dp, vertical = if (compact) 9.dp else 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            Glyphs.Phone,
            contentDescription = null,
            tint = if (state.isTrying) Palette.Accent else Palette.Positive,
            modifier = Modifier.size(18.dp),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val downgradeText = state.downgradeNote
            Text(
                text = state.statusMessage ?: downgradeText.orEmpty(),
                style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (state.isTrying && !downgradeText.isNullOrBlank()) {
                Text(
                    text = downgradeText,
                    style = UiType.footer(true),
                    color = Palette.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (state.isTrying) {
            if (state.nextProfile != null) {
                ActionButton(
                    text = stringResource(R.string.multidevice_home_skip_next),
                    kind = ActionKind.PRIMARY,
                    onClick = { coordinator.skipToNext() },
                )
            }
            ActionButton(
                text = stringResource(R.string.multidevice_home_cancel),
                kind = ActionKind.NORMAL,
                onClick = { coordinator.cancel("首页横幅取消") },
            )
        } else if (!isAnyProjectionActive) {
            ActionButton(
                text = stringResource(R.string.multidevice_home_priority_connect),
                kind = ActionKind.PRIMARY,
                onClick = { coordinator.startPrioritySequence("首页降级提示重试") },
            )
        }
    }
}
