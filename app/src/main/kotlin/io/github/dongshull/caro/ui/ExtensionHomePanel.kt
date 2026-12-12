package io.github.dongshull.caro.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.projection.ExtensionUiSnapshot
import io.github.dongshull.caro.projection.api.ProjectionPhase

/** 首页上和可选扩展协议有关的操作（完全协议无关，由共用座舱卡片与控制坞调用）。 */
@Immutable
internal class ExtensionHomeActions(
    val onSelectMode: (protocolId: String, modeId: String) -> Unit = { _, _ -> },
    val onStart: (protocolId: String) -> Unit = {},
    val onStop: (protocolId: String) -> Unit = {},
    val onShowProjection: (protocolId: String) -> Unit = {},
)

/** 共用顶栏与控制坞的状态胶囊文案与色调。 */
@Composable
internal fun extensionStatusBadge(snapshot: ExtensionUiSnapshot): Pair<String, BadgeTone> = when (snapshot.state.phase) {
    ProjectionPhase.PROJECTING -> stringResource(R.string.home_badge_projecting) to BadgeTone.POSITIVE
    ProjectionPhase.PAIRING -> stringResource(R.string.phase_pairing) to BadgeTone.WARN
    ProjectionPhase.PREPARING,
    ProjectionPhase.CONNECTING,
    -> stringResource(R.string.home_badge_connecting) to BadgeTone.ACCENT
    ProjectionPhase.WAITING -> stringResource(R.string.extensions_badge_waiting) to BadgeTone.WARN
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
