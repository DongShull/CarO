package io.github.gcbond.openhc.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.projection.ExtensionUiSnapshot
import io.github.gcbond.openhc.projection.HiCarProjectionBackend
import io.github.gcbond.openhc.projection.api.ProjectionModeOption
import io.github.gcbond.openhc.projection.api.ProjectionPhase

/**
 * 首页协议切换胶囊栏：仅当存在已启用的扩展协议时渲染；
 * 华为 HiCar 始终位于首位并默认选中，扩展协议随时可通过构建开关切割或在设置中熔断隐藏。
 */
@Composable
internal fun ProtocolSwitcherBar(
    enabledExtensions: List<ExtensionUiSnapshot>,
    selectedProtocolId: String,
    onSelectProtocol: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (enabledExtensions.isEmpty()) return
    val compact = LocalCompact.current
    val items = buildList {
        add(HiCarProjectionBackend.PROTOCOL.id to stringResource(R.string.extensions_protocol_hicar))
        for (ext in enabledExtensions) {
            add(ext.protocol.id to ext.protocol.displayName)
        }
    }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.SegmentBackground)
            .padding(4.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for ((id, label) in items) {
            val selected = id == selectedProtocolId
            val chipShape = RoundedCornerShape(9.dp)
            val interactionSource = remember { MutableInteractionSource() }
            val bg by animateColorAsState(
                targetValue = if (selected) Palette.SegmentSelected else Color.Transparent,
                animationSpec = tween(150),
                label = "proto_bg",
            )
            val fg by animateColorAsState(
                targetValue = if (selected) Palette.Text else Palette.Text2,
                animationSpec = tween(150),
                label = "proto_fg",
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(chipShape)
                    .background(bg)
                    .then(if (selected) Modifier.border(1.dp, Palette.SegmentSelectedBorder, chipShape) else Modifier)
                    .dpadFocusRing(chipShape)
                    .selectable(
                        selected = selected,
                        interactionSource = interactionSource,
                        indication = LocalIndication.current,
                        role = Role.Tab,
                    ) { onSelectProtocol(id) }
                    .padding(horizontal = 14.dp, vertical = if (compact) 7.dp else 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = UiType.option(compact).copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
                    color = fg,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * 扩展协议专属座舱控制卡（与具体扩展协议解耦，自动适配 CarPlay 等任何已接入扩展）。
 */
@Composable
internal fun ExtensionCockpitCard(
    snapshot: ExtensionUiSnapshot,
    modes: List<ProjectionModeOption>,
    onSelectMode: (String) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onShowProjection: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val compact = LocalCompact.current
    val cardShape = RoundedCornerShape(20.dp)
    val phase = snapshot.state.phase
    val (badgeText, badgeTone) = when (phase) {
        ProjectionPhase.PROJECTING -> stringResource(R.string.extensions_badge_projecting) to BadgeTone.POSITIVE
        ProjectionPhase.PREPARING,
        ProjectionPhase.CONNECTING,
        ProjectionPhase.PAIRING,
        -> stringResource(R.string.extensions_badge_connecting) to BadgeTone.ACCENT
        ProjectionPhase.WAITING -> stringResource(R.string.extensions_badge_waiting) to BadgeTone.ACCENT
        ProjectionPhase.STOPPING,
        ProjectionPhase.IDLE,
        -> stringResource(R.string.extensions_badge_idle) to BadgeTone.NEUTRAL
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(Palette.Card)
            .border(1.dp, Palette.Divider, cardShape)
            .padding(if (compact) 18.dp else 24.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = snapshot.protocol.displayName,
                    style = UiType.cardTitle(compact),
                    color = Palette.Text,
                )
                Text(
                    text = snapshot.protocol.summary,
                    style = UiType.rowDesc(compact),
                    color = Palette.Muted,
                )
            }
            StatusBadge(badgeText, badgeTone)
        }

        snapshot.credentialsSummary?.let { summary ->
            RowNote(
                text = if (snapshot.credentialsReady) {
                    stringResource(R.string.extensions_credentials_ready, summary)
                } else {
                    stringResource(R.string.extensions_credentials_missing, summary)
                },
                warn = !snapshot.credentialsReady,
            )
        }

        val statusLine = buildString {
            snapshot.state.deviceName?.let { append("已连设备：$it · ") }
            append(snapshot.state.statusDetail ?: stringResource(R.string.extensions_badge_idle))
        }
        Text(
            text = statusLine,
            style = UiType.option(compact).copy(fontWeight = FontWeight.Medium),
            color = Palette.Text,
        )

        snapshot.state.errorMessage?.let { error ->
            RowNote(text = error, warn = true)
        }

        if (modes.isNotEmpty() && !snapshot.state.isActive) {
            val selectedIndex = modes.indexOfFirst { it.id == snapshot.selectedModeId }.coerceAtLeast(0)
            ChoiceRow(
                title = stringResource(R.string.extensions_mode_title),
                summary = modes.getOrNull(selectedIndex)?.description?.takeIf { it.isNotEmpty() },
                options = modes.map { it.label },
                selected = selectedIndex,
            ) { idx ->
                modes.getOrNull(idx)?.let { onSelectMode(it.id) }
            }
        }

        Spacer(Modifier.height(2.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                snapshot.state.isProjecting -> {
                    ActionButton(
                        text = stringResource(R.string.extensions_action_show_projection),
                        onClick = onShowProjection,
                        kind = ActionKind.PRIMARY,
                    )
                    ActionButton(
                        text = stringResource(R.string.extensions_action_stop),
                        onClick = onStop,
                        kind = ActionKind.DANGER,
                    )
                }
                snapshot.state.isActive -> {
                    ActionButton(
                        text = stringResource(R.string.extensions_action_stop),
                        onClick = onStop,
                        kind = ActionKind.DANGER,
                    )
                }
                else -> {
                    ActionButton(
                        text = stringResource(R.string.extensions_action_start, snapshot.protocol.displayName),
                        onClick = onStart,
                        kind = ActionKind.PRIMARY,
                        enabled = snapshot.credentialsReady,
                    )
                    ActionButton(
                        text = stringResource(R.string.action_settings),
                        onClick = onOpenSettings,
                        kind = ActionKind.NORMAL,
                    )
                }
            }
        }
    }
}
