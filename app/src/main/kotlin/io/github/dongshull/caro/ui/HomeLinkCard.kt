package io.github.dongshull.caro.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.device.LocalDeviceProfile
import io.github.dongshull.caro.wireless.WirelessUiState
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

// 首页左卡「车机 × 手机互联」主视觉（0.3.40 八态）：
// 左侧车机屏、右侧手机、中央互联轨道；等待扫码时改为二维码 + 三步引导双栏布局。
// 这里只做渲染，所有连接状态与回调仍由 HomeCockpitCards / WirelessController 驱动。

/** 图腾语义状态，只影响描边与轨道颜色/流动方式，不参与连接状态机。 */
internal enum class LinkTotemMode { IDLE, PLUGGED, CONNECTING, PROJECTING, WARNING }

private const val TOTEM_DESIGN_W = 296f
private const val TOTEM_DESIGN_H = 118f

/**
 * 0.3.40 连接图腾：左车机屏 / 右手机 / 中央双轨。等比绘制在 296×118 的设计坐标里，
 * 宽高都由父布局约束，字体不随图腾缩放。
 */
@Composable
internal fun LinkTotem(
    mode: LinkTotemMode,
    wired: Boolean,
    modifier: Modifier = Modifier,
) {
    val scale = LocalUiScale.current
    val maxWidthCap: Dp = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 220.dp
        ScreenTier.COMPACT_CAR -> 248.dp
        ScreenTier.STANDARD -> 296.dp
        ScreenTier.LARGE_TABLET -> 360.dp
    }
    val animationsEnabled = LocalDeviceProfile.current.enableUiAnimations
    val transition = rememberInfiniteTransition(label = "link_totem")
    val flow by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = when (mode) {
                    LinkTotemMode.PROJECTING -> 1100
                    LinkTotemMode.CONNECTING -> 1700
                    else -> 2600
                },
                easing = LinearEasing,
            ),
            repeatMode = RepeatMode.Restart,
        ),
        label = "link_totem_flow",
    )
    val phase = if (animationsEnabled) flow else 0.5f
    val breath = (0.5f - 0.5f * cos(phase * 2.0 * PI)).toFloat()

    BoxWithConstraints(
        modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        val totemWidth = minOf(maxWidth * 0.78f, maxWidthCap)
        Canvas(
            Modifier
                .width(totemWidth)
                .aspectRatio(TOTEM_DESIGN_W / TOTEM_DESIGN_H),
        ) {
            if (size.width <= 0f || size.height <= 0f) return@Canvas
            val s = size.width / TOTEM_DESIGN_W
            val accent = when (mode) {
                LinkTotemMode.PLUGGED, LinkTotemMode.PROJECTING -> Palette.Positive
                LinkTotemMode.WARNING -> Palette.Warn
                LinkTotemMode.IDLE, LinkTotemMode.CONNECTING -> Palette.Accent
            }
            val border = if (mode == LinkTotemMode.IDLE) Palette.Muted.copy(alpha = 0.55f) else accent
            val surface = Palette.CardElevated
            val screen = Palette.SegmentBackground
            val soft = Palette.Muted.copy(alpha = 0.28f)
            val mutedStroke = Palette.Muted.copy(alpha = 0.70f)
            val route = accent.copy(alpha = if (mode == LinkTotemMode.IDLE) 0.58f else 0.88f)

            // 1. 左侧车机中控屏：外壳 + 内屏 + 左侧 Dock + 导航曲线 + 右侧双卡片。
            val carLeft = 9f * s
            val carTop = 14f * s
            val carW = 115f * s
            val carH = 78f * s
            val carRadius = CornerRadius(11f * s, 11f * s)
            drawRoundRect(surface, Offset(carLeft, carTop), Size(carW, carH), carRadius)
            val bezel = 3.5f * s
            drawRoundRect(
                screen,
                Offset(carLeft + bezel, carTop + bezel),
                Size(carW - bezel * 2f, carH - bezel * 2f),
                CornerRadius(8f * s, 8f * s),
            )
            drawRoundRect(
                border,
                Offset(carLeft, carTop),
                Size(carW, carH),
                carRadius,
                style = Stroke(width = 1.8f * s),
            )

            val pad = 7f * s
            val dockW = 7f * s
            val innerH = carH - pad * 2f
            drawRoundRect(
                soft,
                Offset(carLeft + pad, carTop + pad),
                Size(dockW, innerH),
                CornerRadius(3f * s, 3f * s),
            )
            val mapLeft = carLeft + pad + dockW + 4f * s
            val remainW = carW - pad * 2f - dockW - 8f * s
            val mapW = remainW * 0.58f
            drawRoundRect(
                soft,
                Offset(mapLeft, carTop + pad),
                Size(mapW, innerH),
                CornerRadius(5f * s, 5f * s),
            )
            val routePath = Path()
            routePath.moveTo(mapLeft + mapW * 0.24f, carTop + pad + innerH * 0.78f)
            routePath.quadraticTo(
                mapLeft + mapW * 0.34f,
                carTop + pad + innerH * 0.44f,
                mapLeft + mapW * 0.72f,
                carTop + pad + innerH * 0.28f,
            )
            drawPath(
                path = routePath,
                color = route,
                style = Stroke(width = 1.6f * s, cap = StrokeCap.Round),
            )
            drawCircle(
                color = route,
                radius = 2.4f * s,
                center = Offset(mapLeft + mapW * 0.72f, carTop + pad + innerH * 0.28f),
            )

            val rightX = mapLeft + mapW + 4f * s
            val rightW = remainW - mapW
            val cardH = (innerH - 4f * s) * 0.5f
            drawRoundRect(
                soft,
                Offset(rightX, carTop + pad),
                Size(rightW, cardH),
                CornerRadius(4f * s, 4f * s),
            )
            drawRoundRect(
                soft.copy(alpha = soft.alpha * 0.72f),
                Offset(rightX, carTop + pad + cardH + 4f * s),
                Size(rightW, cardH),
                CornerRadius(4f * s, 4f * s),
            )

            val standY = carTop + carH + 7f * s
            drawLine(
                color = mutedStroke.copy(alpha = 0.55f),
                start = Offset(carLeft + carW * 0.24f, standY),
                end = Offset(carLeft + carW * 0.76f, standY),
                strokeWidth = 2.2f * s,
                cap = StrokeCap.Round,
            )

            // 2. 右侧手机：外壳 + 内屏 + 听筒条 + 空调卡片 + 手势条。
            val phoneW = 50f * s
            val phoneH = 90f * s
            val phoneLeft = 237f * s
            val phoneTop = 14f * s
            val phoneRadius = CornerRadius(9f * s, 9f * s)
            drawRoundRect(surface, Offset(phoneLeft, phoneTop), Size(phoneW, phoneH), phoneRadius)
            val pBezel = 3f * s
            drawRoundRect(
                screen,
                Offset(phoneLeft + pBezel, phoneTop + pBezel),
                Size(phoneW - pBezel * 2f, phoneH - pBezel * 2f),
                CornerRadius(6.5f * s, 6.5f * s),
            )
            drawRoundRect(
                border,
                Offset(phoneLeft, phoneTop),
                Size(phoneW, phoneH),
                phoneRadius,
                style = Stroke(width = 1.8f * s),
            )
            drawLine(
                color = mutedStroke,
                start = Offset(phoneLeft + phoneW * 0.34f, phoneTop + 7f * s),
                end = Offset(phoneLeft + phoneW * 0.66f, phoneTop + 7f * s),
                strokeWidth = 1.8f * s,
                cap = StrokeCap.Round,
            )
            drawRoundRect(
                accent.copy(alpha = if (mode == LinkTotemMode.IDLE) 0.16f else 0.26f),
                Offset(phoneLeft + 7f * s, phoneTop + 16f * s),
                Size(phoneW - 14f * s, phoneH * 0.24f),
                CornerRadius(3.5f * s, 3.5f * s),
            )
            drawRoundRect(
                soft,
                Offset(phoneLeft + 7f * s, phoneTop + 16f * s + phoneH * 0.24f + 4f * s),
                Size(phoneW - 14f * s, phoneH * 0.18f),
                CornerRadius(3f * s, 3f * s),
            )
            drawLine(
                color = if (mode == LinkTotemMode.IDLE) soft else accent.copy(alpha = 0.6f),
                start = Offset(phoneLeft + phoneW * 0.30f, phoneTop + phoneH - 6f * s),
                end = Offset(phoneLeft + phoneW * 0.70f, phoneTop + phoneH - 6f * s),
                strokeWidth = 1.8f * s,
                cap = StrokeCap.Round,
            )

            // 3. 中央互联通道：有线单轨 / 无线双轨 / 警告虚线。
            val linkLeft = 136f * s
            val linkRight = 227f * s
            when {
                mode == LinkTotemMode.WARNING -> {
                    drawLine(
                        color = accent.copy(alpha = 0.80f),
                        start = Offset(linkLeft, 55f * s),
                        end = Offset(linkRight, 55f * s),
                        strokeWidth = 1.5f * s,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f * s, 8f * s)),
                    )
                    val diamond = Path()
                    diamond.moveTo(181f * s, 49f * s)
                    diamond.lineTo(187f * s, 55f * s)
                    diamond.lineTo(181f * s, 61f * s)
                    diamond.lineTo(175f * s, 55f * s)
                    diamond.close()
                    drawPath(diamond, accent)
                }

                wired || mode == LinkTotemMode.PLUGGED -> {
                    drawLine(
                        color = accent.copy(alpha = 0.30f + 0.40f * breath),
                        start = Offset(linkLeft, 55f * s),
                        end = Offset(linkRight, 55f * s),
                        strokeWidth = 2f * s,
                        cap = StrokeCap.Round,
                    )
                    val dotX = linkLeft + (linkRight - linkLeft) * phase
                    drawCircle(accent, 2.8f * s, Offset(dotX, 55f * s))
                }

                else -> {
                    val topY = 48f * s
                    val bottomY = 62f * s
                    drawLine(
                        color = accent.copy(alpha = 0.34f + 0.22f * breath),
                        start = Offset(linkLeft, topY),
                        end = Offset(linkRight, topY),
                        strokeWidth = 1.5f * s,
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = accent.copy(alpha = 0.24f + 0.16f * breath),
                        start = Offset(linkLeft, bottomY),
                        end = Offset(linkRight, bottomY),
                        strokeWidth = 1.5f * s,
                        cap = StrokeCap.Round,
                    )
                    // 上轨：画面 → 车机（右向左）；下轨：触控 → 手机（左向右）。
                    val topX = linkRight - (linkRight - linkLeft) * phase
                    val topAlpha = sin(phase * PI).toFloat().coerceIn(0f, 1f)
                    drawCircle(accent.copy(alpha = topAlpha * 0.22f), 5.5f * s, Offset(topX, topY))
                    drawCircle(accent.copy(alpha = topAlpha * 0.90f), 2.5f * s, Offset(topX, topY))
                    val bottomPhase = (phase + 0.5f) % 1f
                    val bottomX = linkLeft + (linkRight - linkLeft) * bottomPhase
                    drawCircle(
                        accent.copy(alpha = sin(bottomPhase * PI).toFloat().coerceIn(0f, 1f) * 0.55f),
                        2f * s,
                        Offset(bottomX, bottomY),
                    )
                    val chevron = Path()
                    chevron.moveTo(linkLeft + 3f * s, topY - 3f * s)
                    chevron.lineTo(linkLeft, topY)
                    chevron.lineTo(linkLeft + 3f * s, topY + 3f * s)
                    drawPath(
                        chevron,
                        accent.copy(alpha = 0.45f + 0.25f * breath),
                        style = Stroke(width = 1.4f * s, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                }
            }
        }
    }
}

/** 进行中的状态头：图腾 + 标题 + 可选三步进度。 */
@Composable
internal fun ColumnScope.LinkStatusHead(
    mode: LinkTotemMode,
    wired: Boolean,
    title: String,
    titleColor: Color = Palette.Text,
    stepIndex: Int,
) {
    val scale = LocalUiScale.current
    LinkTotem(mode = mode, wired = wired)
    Text(
        text = title,
        style = UiType.linkTitle(scale),
        color = titleColor,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = scale.dp(14f, minDp = 10f, maxDp = 18f)),
    )
    if (stepIndex in 0..2) {
        ConnectionStepBar(
            steps = listOf(
                stringResource(R.string.home_step_handshake),
                stringResource(R.string.home_step_channel),
                stringResource(R.string.home_step_projection),
            ),
            activeStep = stepIndex,
            modifier = Modifier.padding(top = scale.dp(18f, minDp = 12f, maxDp = 24f)),
        )
    }
}

/** 空闲/等待插线头：图腾 + 主标题 + 说明。 */
@Composable
internal fun ColumnScope.LinkIdleHead(
    mode: LinkTotemMode,
    wired: Boolean,
    title: String,
    subtitle: String,
    subtitleColor: Color = Palette.Text2,
) {
    val scale = LocalUiScale.current
    LinkTotem(mode = mode, wired = wired)
    Text(
        text = title,
        style = UiType.linkTitle(scale),
        color = Palette.Text,
        textAlign = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = scale.dp(16f, minDp = 10f, maxDp = 22f)),
    )
    Text(
        text = subtitle,
        style = UiType.linkBody(scale),
        color = subtitleColor,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .widthIn(max = 560.dp)
            .padding(top = scale.dp(6f, minDp = 4f, maxDp = 9f)),
    )
}

/**
 * 居中的一屏：[top]（图腾/状态头）、[body]（说明与连接码）、[buttons]。
 * [buttonsFirst] 时空闲态按钮紧跟在顶部下面、说明放最后；[fillHeight] 时占满卡片并在内容过多时滚动。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.LinkHero(
    fillHeight: Boolean,
    top: @Composable ColumnScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
    buttons: @Composable () -> Unit,
    buttonsFirst: Boolean = false,
) {
    val scale = LocalUiScale.current
    val gap = scale.dp(22f, minDp = 14f, maxDp = 30f)
    val buttonRow: @Composable () -> Unit = {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(
                scale.dp(12f, minDp = 8f, maxDp = 16f),
                Alignment.CenterHorizontally,
            ),
            verticalArrangement = Arrangement.spacedBy(scale.dp(12f, minDp = 8f, maxDp = 16f)),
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
                modifier = Modifier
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
            modifier = Modifier.fillMaxWidth().padding(vertical = Dimens.SpaceSm),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content,
        )
    }
}

/** 连接说明正文：大一点的正文，居中，限宽避免大平板上行太长。 */
@Composable
internal fun LinkBody(
    text: String,
    color: Color = Palette.Text2,
) {
    val scale = LocalUiScale.current
    Text(
        text = text,
        style = UiType.linkBody(scale),
        color = color,
        textAlign = TextAlign.Center,
        modifier = Modifier.widthIn(max = 560.dp),
    )
}

/** 说明行（网络、提示、错误）：比正文小一档，仍保持车机可读。 */
@Composable
internal fun LinkNote(
    text: String,
    color: Color = Palette.Muted,
) {
    val scale = LocalUiScale.current
    Text(
        text = text,
        style = UiType.linkStepDesc(scale),
        color = color,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .widthIn(max = 620.dp)
            .padding(top = scale.dp(6f, minDp = 3f, maxDp = 9f)),
    )
}

/** 六位连接码排（配对/认证时直接显示在说明下面，不另起浮层）。 */
@Composable
internal fun LinkPinPanel(
    pin: String,
    modifier: Modifier = Modifier,
) {
    val scale = LocalUiScale.current
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = scale.dp(16f, minDp = 10f, maxDp = 22f)),
        contentAlignment = Alignment.Center,
    ) {
        val maxBox = scale.dp(72f, minDp = 42f, maxDp = 84f).value
        val (box, gap) = QrPinLayout.pinRow(maxWidth.value, pin.length, maxBox)
        PinBoxes(
            pin = pin,
            box = box.dp,
            gap = gap.dp,
            description = stringResource(R.string.home_pin_description, pin),
        )
    }
}

/**
 * 等待扫码：左侧二维码 + 配对连接码，右侧标题/状态徽章、三步说明、网络胶囊与停止按钮。
 * 卡片窄或屏幕矮时自动改为纵向堆叠并允许滚动，字号不缩小。
 */
@Composable
internal fun ColumnScope.LinkScanPanel(
    state: WirelessUiState,
    qr: String,
    actions: WirelessActions,
    fillHeight: Boolean,
    wide: Boolean,
) {
    val scale = LocalUiScale.current
    val stopFocus = remember { FocusRequester() }
    val view = LocalView.current
    LaunchedEffect(Unit) {
        if (!view.isInTouchMode) {
            runCatching { stopFocus.requestFocus() }
        }
    }
    val boxModifier = if (fillHeight) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth()
    BoxWithConstraints(boxModifier) {
        val boundedHeight = constraints.hasBoundedHeight
        val availableWidth = maxWidth.value
        val availableHeight = if (boundedHeight) maxHeight.value else 420f
        val ultraShort = boundedHeight && availableHeight < 190f
        val canSplit = !ultraShort && boundedHeight && (wide || maxWidth >= 520.dp) &&
            maxWidth >= 460.dp && availableHeight >= 250f
        val qrMax = scale.dp(210f, minDp = 120f, maxDp = 240f).value
        val pinTarget = scale.dp(36f, minDp = 24f, maxDp = 44f).value
        if (ultraShort) {
            // 超矮横屏（如 844×390）：二维码 + 精简三步标题 + 连接码/停止按钮三栏并排，一屏放得下且字号不缩小。
            val gap = scale.dp(12f, minDp = 8f, maxDp = 16f)
            val qrSize = minOf(availableHeight - 8f, 110f, availableWidth * 0.2f).coerceAtLeast(72f)
            val pinColumnWidth = minOf(availableWidth * 0.26f, 220f).coerceAtLeast(150f)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                LinkQrCard(qr = qr, qrSizeDp = qrSize)
                Column(modifier = Modifier.weight(1f)) {
                    LinkScanHeader()
                    Spacer(Modifier.height(scale.dp(6f, minDp = 3f, maxDp = 10f)))
                    LinkScanGuide(showDesc = false, compact = true)
                }
                Column(
                    modifier = Modifier.width(pinColumnWidth.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    state.pinCode?.let { pin ->
                        Text(
                            text = stringResource(R.string.home_scan_pin_label),
                            style = UiType.linkStepDesc(scale),
                            color = Palette.Muted,
                        )
                        Spacer(Modifier.height(2.dp))
                        BoxWithConstraints(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            val (box, pinGap) = QrPinLayout.pinRow(maxWidth.value, pin.length, 28f)
                            PinBoxes(
                                pin = pin,
                                box = box.dp,
                                gap = pinGap.dp,
                                description = stringResource(R.string.home_pin_description, pin),
                            )
                        }
                        Spacer(Modifier.height(scale.dp(8f, minDp = 4f, maxDp = 10f)))
                    }
                    StopButton(state, actions, Modifier.focusRequester(stopFocus))
                }
            }
        } else if (canSplit) {
            val gap = scale.dp(18f, minDp = 10f, maxDp = 24f)
            val labelReserve = scale.dp(34f, minDp = 24f, maxDp = 44f).value
            val qrByHeight = (availableHeight - labelReserve - pinTarget - 24f).coerceAtLeast(96f)
            val qrSize = minOf(maxWidth.value * 0.42f, qrByHeight, qrMax).coerceAtLeast(96f)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (boundedHeight) Modifier.fillMaxHeight() else Modifier),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier
                        .weight(0.92f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    LinkQrCard(qr = qr, qrSizeDp = qrSize)
                    LinkScanPin(pin = state.pinCode, maxBox = pinTarget)
                }
                Spacer(Modifier.width(gap))
                Column(
                    modifier = Modifier
                        .weight(1.08f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.Center,
                ) {
                    LinkScanHeader()
                    Spacer(Modifier.height(scale.dp(12f, minDp = 8f, maxDp = 16f)))
                    LinkScanGuide()
                    Spacer(Modifier.height(scale.dp(12f, minDp = 8f, maxDp = 16f)))
                    ScanMetaLines(state)
                    Spacer(Modifier.height(scale.dp(14f, minDp = 8f, maxDp = 18f)))
                    StopButton(state, actions, Modifier.focusRequester(stopFocus))
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (fillHeight) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                LinkScanHeader()
                Spacer(Modifier.height(scale.dp(10f, minDp = 6f, maxDp = 14f)))
                val qrSize = minOf(availableWidth * 0.64f, qrMax).coerceAtLeast(96f)
                LinkQrCard(qr = qr, qrSizeDp = qrSize)
                LinkScanPin(pin = state.pinCode, maxBox = pinTarget)
                Spacer(Modifier.height(scale.dp(12f, minDp = 8f, maxDp = 16f)))
                LinkScanGuide()
                Spacer(Modifier.height(scale.dp(12f, minDp = 8f, maxDp = 16f)))
                CompositionLocalProvider(LocalCenteredText provides true) {
                    ScanMetaLines(state)
                }
                Spacer(Modifier.height(scale.dp(14f, minDp = 8f, maxDp = 18f)))
                StopButton(state, actions, Modifier.focusRequester(stopFocus))
            }
        }
    }
}

@Composable
private fun LinkScanHeader() {
    val scale = LocalUiScale.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(scale.dp(8f, minDp = 6f, maxDp = 12f)),
    ) {
        Text(
            text = stringResource(R.string.link_scan_title),
            style = UiType.linkTitle(scale),
            color = Palette.Text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        StatusBadge(
            text = stringResource(R.string.home_badge_scanning),
            tone = BadgeTone.ACCENT,
            pulsing = true,
        )
    }
}

@Composable
private fun LinkScanPin(pin: String?, maxBox: Float) {
    if (pin.isNullOrBlank()) return
    val scale = LocalUiScale.current
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = stringResource(R.string.home_scan_pin_label),
            style = UiType.linkStepDesc(scale),
            color = Palette.Muted,
            modifier = Modifier.padding(top = scale.dp(18f, minDp = 10f, maxDp = 24f)),
        )
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = scale.dp(8f, minDp = 5f, maxDp = 12f)),
            contentAlignment = Alignment.Center,
        ) {
            val (box, gap) = QrPinLayout.pinRow(maxWidth.value, pin.length, maxBox)
            PinBoxes(
                pin = pin,
                box = box.dp,
                gap = gap.dp,
                description = stringResource(R.string.home_pin_description, pin),
            )
        }
    }
}

/** 二维码白卡（同心圆弧包角取景框），与原型 .qrWrap/.qrBox 对齐。 */
@Composable
private fun LinkQrCard(qr: String, qrSizeDp: Float) {
    val sizeDp = qrSizeDp.coerceAtLeast(72f)
    val qrCorner = Dimens.RadiusLg
    val qrPad = 8.dp
    val qrShape = RoundedCornerShape(qrCorner)
    val bracketColor = Palette.Accent.copy(alpha = 0.72f)
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .drawWithContent {
                drawContent()
                val stroke = 2.5.dp.toPx()
                val inset = 1.5.dp.toPx()
                val arcRadius = (qrPad + qrCorner).toPx() - inset
                val arcDiameter = arcRadius * 2f
                val arcSize = Size(arcDiameter, arcDiameter)
                val arcStyle = Stroke(width = stroke, cap = StrokeCap.Round)
                val w = this.size.width
                val h = this.size.height
                drawArc(bracketColor, 180f, 90f, false, Offset(inset, inset), arcSize, style = arcStyle)
                drawArc(bracketColor, 270f, 90f, false, Offset(w - inset - arcDiameter, inset), arcSize, style = arcStyle)
                drawArc(bracketColor, 0f, 90f, false, Offset(w - inset - arcDiameter, h - inset - arcDiameter), arcSize, style = arcStyle)
                drawArc(bracketColor, 90f, 90f, false, Offset(inset, h - inset - arcDiameter), arcSize, style = arcStyle)
            },
        contentAlignment = Alignment.Center,
    ) {
        QrCodeImage(
            content = qr,
            modifier = Modifier
                .size(sizeDp.dp)
                .padding(qrPad)
                .clip(qrShape)
                .background(Palette.QrBackground)
                .border(1.dp, Palette.CardBorder, qrShape)
                .padding((sizeDp * 0.03f).dp),
        )
    }
}

/** 扫码三步说明：数字圆点 + 连接线 + 标题/说明，对应原型 .guide/.gstep。 */
@Composable
private fun LinkScanGuide(showDesc: Boolean = true, compact: Boolean = false) {
    val scale = LocalUiScale.current
    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Palette.CardElevated)
            .border(1.dp, Palette.CardBorder, shape)
            .padding(
                horizontal = if (compact) {
                    scale.dp(10f, minDp = 8f, maxDp = 14f)
                } else {
                    scale.dp(16f, minDp = 12f, maxDp = 22f)
                },
                vertical = if (compact) {
                    scale.dp(8f, minDp = 6f, maxDp = 12f)
                } else {
                    scale.dp(14f, minDp = 10f, maxDp = 18f)
                },
            ),
    ) {
        LinkScanStep(
            number = "1",
            title = stringResource(R.string.home_scan_step1_title),
            desc = stringResource(R.string.home_scan_step1_desc),
            showConnector = showDesc,
            showDesc = showDesc,
            compact = compact,
        )
        LinkScanStep(
            number = "2",
            title = stringResource(R.string.home_scan_step2_title),
            desc = stringResource(R.string.home_scan_step2_desc),
            showConnector = showDesc,
            showDesc = showDesc,
            compact = compact,
        )
        LinkScanStep(
            number = "3",
            title = stringResource(R.string.home_scan_step3_title),
            desc = stringResource(R.string.home_scan_step3_desc),
            showConnector = false,
            showDesc = showDesc,
            compact = compact,
        )
    }
}

@Composable
private fun LinkScanStep(
    number: String,
    title: String,
    desc: String,
    showConnector: Boolean,
    showDesc: Boolean,
    compact: Boolean,
) {
    val scale = LocalUiScale.current
    val numberSize = if (compact) {
        scale.dp(18f, minDp = 16f, maxDp = 22f)
    } else {
        scale.dp(22f, minDp = 18f, maxDp = 28f)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(scale.dp(10f, minDp = 8f, maxDp = 14f)),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .size(numberSize)
                    .clip(CircleShape)
                    .background(Palette.Tint),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = number,
                    style = UiType.linkStepDesc(scale).copy(fontWeight = FontWeight.Bold),
                    color = Palette.AccentBright,
                    maxLines = 1,
                )
            }
            if (showConnector) {
                Box(
                    modifier = Modifier
                        .padding(vertical = 3.dp)
                        .width(1.dp)
                        .height(
                            if (compact) {
                                scale.dp(10f, minDp = 8f, maxDp = 14f)
                            } else {
                                scale.dp(22f, minDp = 14f, maxDp = 30f)
                            },
                        )
                        .background(Palette.Divider),
                )
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(bottom = if (showConnector) scale.dp(10f, minDp = 6f, maxDp = 14f) else 0.dp),
        ) {
            Text(
                text = title,
                style = UiType.linkStepTitle(scale),
                color = Palette.Text,
                maxLines = if (compact) 1 else 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (showDesc) {
                Text(
                    text = desc,
                    style = UiType.linkStepDesc(scale),
                    color = Palette.Muted,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}
