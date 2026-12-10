package io.github.dongshull.caro.ui

import android.view.Surface
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.platform.media.VideoDecoder
import io.github.dongshull.caro.projection.ProjectionSurface
import io.github.dongshull.caro.projection.api.ProjectionInput
import io.github.dongshull.caro.projection.api.ProjectionViewState
import io.github.dongshull.caro.projection.toProjectionInput
import kotlinx.coroutines.delay

/**
 * 全屏投屏页（协议无关）：
 * - 手机画面铺满屏幕，触摸换算为通用 [ProjectionInput] 交给 [onInput]；
 * - 无物理返回键车机兜底（U1）：等待首帧超 3 秒浮现「返回首页 / 停止」轻按钮，防止黑屏卡死；
 * - 解码异常告警条避让状态栏/挖孔、拦截点击防穿透到手机画面，并提供一键收起按钮。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProjectionScreen(
    state: ProjectionViewState,
    decoder: VideoDecoder?,
    touchResets: Int,
    onInput: (ProjectionInput) -> Unit,
    onSurfaceChanged: ((Surface?) -> Unit)? = null,
    onBackHome: (() -> Unit)? = null,
    onStopProjection: (() -> Unit)? = null,
    recovering: Boolean = false,
    ending: Boolean = false,
    onRetryProjection: (() -> Unit)? = null,
) {
    var showEscapeActions by remember(state.firstFrame) { mutableStateOf(false) }
    LaunchedEffect(state.firstFrame) {
        if (!state.firstFrame) {
            delay(3_000L)
            showEscapeActions = true
        }
    }
    var dismissedProblem by remember(state.decoderProblem) { mutableStateOf<String?>(null) }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        ProjectionSurface(
            decoder = decoder,
            videoWidth = state.videoWidth,
            videoHeight = state.videoHeight,
            onInput = { onInput(it.toProjectionInput()) },
            modifier = Modifier.fillMaxSize(),
            fullScreen = state.fullScreen,
            touchResetKey = touchResets,
            onSurfaceChanged = onSurfaceChanged,
        )
        val motion = io.github.dongshull.caro.device.LocalDeviceProfile.current.enableUiAnimations
        AnimatedVisibility(
            visible = !state.firstFrame || recovering || ending || onRetryProjection != null,
            modifier = Modifier.align(Alignment.Center).safeDrawingPadding().padding(horizontal = 16.dp),
            enter = fadeIn(tween(if (motion) 180 else 0)),
            exit = fadeOut(tween(if (motion) 220 else 0)),
        ) {
            val pillShape = RoundedCornerShape(24.dp)
            val failed = onRetryProjection != null
            Column(
                modifier = Modifier
                    .widthIn(max = 440.dp)
                    .cockpitGlass(pillShape, Color(0xFF192330), Color(0x406E9DBE), overlay = true)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CockpitLinkTotem(
                        mode = when {
                            failed -> TotemMode.WARNING
                            state.firstFrame && !recovering && !ending -> TotemMode.PROJECTING
                            else -> TotemMode.CONNECTING
                        },
                        wired = false,
                        diameter = 36.dp,
                        accent = if (failed) Color(0xFFFFC879) else Color(0xFF91DCFF),
                    )
                    Text(
                        stringResource(
                            when {
                                failed -> R.string.projection_recovery_failed
                                recovering -> R.string.projection_recovering
                                ending -> R.string.projection_ending
                                else -> R.string.projection_waiting_frame
                            },
                        ),
                        style = UiType.topButton,
                        color = Color(0xFFF3F4F6),
                        modifier = Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                AnimatedVisibility(
                    visible = (showEscapeActions || recovering || failed) &&
                        (onBackHome != null || onStopProjection != null || failed),
                    enter = fadeIn(tween(if (motion) 180 else 0)),
                    exit = fadeOut(tween(if (motion) 140 else 0)),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (onRetryProjection != null) {
                            ActionButton(
                                text = stringResource(R.string.action_retry_now),
                                kind = ActionKind.PRIMARY,
                                onClick = onRetryProjection,
                            )
                        }
                        if (onBackHome != null) {
                            ActionButton(
                                text = stringResource(R.string.action_back_home),
                                kind = ActionKind.NORMAL,
                                onClick = onBackHome,
                            )
                        }
                        if (onStopProjection != null && !failed && !ending) {
                            ActionButton(
                                text = stringResource(if (recovering) R.string.action_cancel_recovery else R.string.action_disconnect_projection),
                                kind = ActionKind.DANGER,
                                onClick = onStopProjection,
                            )
                        }
                    }
                }
            }
        }
        val problem = state.decoderProblem
        if (problem != null && problem != dismissedProblem) {
            val warnShape = RoundedCornerShape(12.dp)
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .safeDrawingPadding()
                    .padding(16.dp)
                    .clip(warnShape)
                    .background(Color(0xE6181B22))
                    .border(1.dp, Color(0x66FFB340), warnShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Glyphs.Alert, contentDescription = null, tint = Color(0xFFFFB340), modifier = Modifier.size(18.dp))
                Text(
                    stringResource(R.string.projection_decoder_problem, problem),
                    style = UiType.hint,
                    color = Color(0xFFF3F4F6),
                    modifier = Modifier.weight(1f, fill = false),
                )
                ActionButton(
                    text = stringResource(R.string.action_close),
                    kind = ActionKind.NORMAL,
                    onClick = { dismissedProblem = problem },
                )
            }
        }
    }
}
