package io.github.dongshull.caro.ui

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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.projection.ExtensionUiSnapshot
import io.github.dongshull.caro.projection.HiCarProjectionBackend
import io.github.dongshull.caro.projection.api.ProjectionPhase

/** 首页上和可选扩展协议有关的操作（完全协议无关，由共用座舱卡片与控制坞调用）。 */
@Immutable
internal class ExtensionHomeActions(
    val onSelectMode: (protocolId: String, modeId: String) -> Unit = { _, _ -> },
    val onStart: (protocolId: String) -> Unit = {},
    val onStop: (protocolId: String) -> Unit = {},
    val onShowProjection: (protocolId: String) -> Unit = {},
)

/**
 * 首页协议切换滑块：放置在顶栏「待连接」徽章与「Wi-Fi」徽章中间（窄屏自动回落到底下一行），
 * 仅当存在已启用的扩展协议时渲染；华为 HiCar 始终位于首位并默认选中。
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
            .border(1.dp, Palette.CardBorder, RoundedCornerShape(12.dp))
            .padding(3.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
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
                    .padding(horizontal = 12.dp, vertical = if (compact) 6.dp else 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = UiType.footer(compact).copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
                    color = fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 共用顶栏与控制坞的状态胶囊文案与色调。 */
@Composable
internal fun extensionStatusBadge(snapshot: ExtensionUiSnapshot): Pair<String, BadgeTone> = when (snapshot.state.phase) {
    ProjectionPhase.PROJECTING -> stringResource(R.string.home_badge_projecting) to BadgeTone.POSITIVE
    ProjectionPhase.PREPARING,
    ProjectionPhase.CONNECTING,
    ProjectionPhase.PAIRING,
    -> stringResource(R.string.home_badge_connecting) to BadgeTone.ACCENT
    ProjectionPhase.WAITING -> stringResource(R.string.extensions_badge_waiting) to BadgeTone.ACCENT
    ProjectionPhase.STOPPING,
    ProjectionPhase.IDLE,
    -> when {
        !snapshot.credentialsReady || snapshot.state.errorMessage != null ->
            stringResource(R.string.home_badge_attention) to BadgeTone.WARN
        else -> stringResource(R.string.home_badge_idle) to BadgeTone.NEUTRAL
    }
}

/** 共用主控卡进行中的标题。 */
@Composable
internal fun extensionPhaseTitle(phase: ProjectionPhase): String = when (phase) {
    ProjectionPhase.PREPARING -> stringResource(R.string.phase_preparing)
    ProjectionPhase.WAITING -> stringResource(R.string.extensions_badge_waiting)
    ProjectionPhase.PAIRING -> stringResource(R.string.phase_pairing)
    ProjectionPhase.CONNECTING -> stringResource(R.string.phase_connecting)
    ProjectionPhase.PROJECTING -> stringResource(R.string.phase_projecting)
    ProjectionPhase.STOPPING -> stringResource(R.string.phase_stopping)
    ProjectionPhase.IDLE -> stringResource(R.string.extensions_badge_idle)
}

/** 映射到共用三段连接进度条（0=握手，1=建通道，2=投屏，-1=不显示）。 */
internal fun extensionStepIndex(phase: ProjectionPhase): Int = when (phase) {
    ProjectionPhase.PREPARING,
    ProjectionPhase.WAITING,
    ProjectionPhase.PAIRING,
    -> 0
    ProjectionPhase.CONNECTING -> 1
    else -> -1
}

/** 共用首页顶部提醒横幅（认证缺失或上次连接异常，复用同款 WarnBanner）。 */
@Composable
internal fun ExtensionHomeBanners(
    snapshot: ExtensionUiSnapshot,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val credWarn = if (!snapshot.credentialsReady) {
        snapshot.credentialsSummary?.let { stringResource(R.string.extensions_credentials_missing, it) }
    } else {
        null
    }
    val errWarn = if (!snapshot.state.isActive) snapshot.state.errorMessage else null
    if (credWarn == null && errWarn == null) return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        credWarn?.let {
            WarnBanner(
                text = it,
                action = stringResource(R.string.home_banner_open_settings),
                onAction = onOpenSettings,
            )
        }
        errWarn?.let { WarnBanner(it) }
    }
}
