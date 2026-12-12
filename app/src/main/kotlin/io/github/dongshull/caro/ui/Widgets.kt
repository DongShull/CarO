package io.github.dongshull.caro.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.dongshull.caro.R
import kotlinx.coroutines.delay
import kotlin.math.roundToInt


// 首页和设置页共用的控件。全部自己画（不用系统开关、单选框），深浅两套配色下样子才可控。

/**
 * 遥控器 / 方向键焦点外框：放在 clickable / selectable / toggleable 之前，
 * 仅在非触屏设备方向键聚焦到控件时画出清晰高亮边框，触屏操作时完全不出现。
 */
@Composable
internal fun Modifier.dpadFocusRing(shape: Shape = RectangleShape): Modifier {
    var focused by remember { mutableStateOf(false) }
    return this
        .onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(2.5.dp, Palette.FocusRing, shape) else Modifier)
}

/** 卡片顶部 0.5dp 极细微光高光边，为深浅两套材质提供克制的物理厚度感。使用 drawWithCache 避免每帧重复分配渐变。 */
internal fun Modifier.topEdgeSheen(cornerRadius: Dp): Modifier = drawWithCache {
    val inset = cornerRadius.toPx().coerceAtMost(size.width * 0.4f)
    val y = 0.5.dp.toPx()
    val stroke = 0.5.dp.toPx()
    val sheenColor = Palette.CardSheen
    val brush = if (size.width > inset * 2f) {
        Brush.horizontalGradient(
            colors = listOf(Color.Transparent, sheenColor, Color.Transparent),
            startX = inset,
            endX = size.width - inset,
        )
    } else {
        null
    }
    onDrawWithContent {
        drawContent()
        if (brush != null) {
            drawLine(
                brush = brush,
                start = Offset(inset, y),
                end = Offset(size.width - inset, y),
                strokeWidth = stroke,
            )
        }
    }
}

@Composable
internal fun uiAnimationsEnabled(): Boolean =
    io.github.dongshull.caro.device.LocalDeviceProfile.current.enableUiAnimations

@Composable
internal fun uiAnimateColor(targetValue: Color, durationMillis: Int = 160, label: String): Color =
    if (uiAnimationsEnabled()) {
        animateColorAsState(targetValue = targetValue, animationSpec = tween(durationMillis), label = label).value
    } else {
        targetValue
    }

@Composable
internal fun uiAnimateDp(
    targetValue: Dp,
    animationSpec: AnimationSpec<Dp> = spring(),
    label: String,
): Dp = if (uiAnimationsEnabled()) {
    animateDpAsState(targetValue = targetValue, animationSpec = animationSpec, label = label).value
} else {
    targetValue
}

@Composable
internal fun uiAnimateFloat(
    targetValue: Float,
    animationSpec: AnimationSpec<Float> = spring(),
    label: String,
): Float = if (uiAnimationsEnabled()) {
    animateFloatAsState(targetValue = targetValue, animationSpec = animationSpec, label = label).value
} else {
    targetValue
}

/** 克制的按压微缩物理反馈。 */
@Composable
internal fun Modifier.pressScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = 0.965f,
): Modifier {
    if (!io.github.dongshull.caro.device.LocalDeviceProfile.current.enableUiAnimations) return this
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (enabled && pressed) pressedScale else 1f,
        animationSpec = tween(durationMillis = if (pressed) 100 else 140),
        label = "press_scale",
    )
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

// ------------------------------------------------------------------ 页面骨架

/** 页面标题（首页的应用名、设置页的「设置」）：单行，矮屏收一档。 */
@Composable
internal fun PageTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = UiType.title(LocalCompact.current),
        color = Palette.Text,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

/** 首页左上角无背景品牌标记（双弧 C + 中心点，直接复用 drawable/ic_launcher_symbol.xml，不加底框），按屏宽等比缩放。 */
@Composable
internal fun AppMark(modifier: Modifier = Modifier) {
    val scale = LocalUiScale.current
    val logoRes = brandLogoResource()
    val h = scale.dp(40f, minDp = 28f, maxDp = 50f)
    val w = h * (244f / 280f)
    Image(
        painter = painterResource(logoRes),
        contentDescription = null,
        modifier = modifier.size(width = w, height = h),
    )
}

/** 顶栏的「设置」「返回」：简洁圆角胶囊按钮，窄屏可收为圆形图标按钮，带按压微缩反馈。 */
@Composable
internal fun TopBarButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    glyph: ImageVector? = null,
    iconOnly: Boolean = false,
) {
    val compact = LocalCompact.current
    val shape = CircleShape
    val interactionSource = remember { MutableInteractionSource() }
    if (iconOnly && glyph != null) {
        Box(
            modifier
                .size(48.dp)
                .pressScale(interactionSource, pressedScale = 0.94f)
                .clip(CircleShape)
                .background(Palette.Button)
                .dpadFocusRing(CircleShape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = LocalIndication.current,
                    role = Role.Button,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(glyph, contentDescription = text, tint = Palette.ButtonText, modifier = Modifier.size(19.dp))
        }
        return
    }
    Row(
        modifier
            .heightIn(min = 48.dp)
            .pressScale(interactionSource, pressedScale = 0.96f)
            .clip(shape)
            .background(Palette.Button)
            .dpadFocusRing(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(start = if (glyph != null) 14.dp else 18.dp, end = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (glyph != null) Icon(glyph, contentDescription = null, tint = Palette.ButtonText, modifier = Modifier.size(19.dp))
        Text(text, style = UiType.topButton, color = Palette.ButtonText, maxLines = 1)
    }
}

/**
 * 顶栏：左侧 [start]（品牌 + 状态或返回 + 标题），右侧 [end]（操作按钮与主题切换）。
 */
@Composable
internal fun TopBar(
    start: @Composable RowScope.() -> Unit,
    end: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier,
    center: (@Composable androidx.compose.foundation.layout.BoxScope.() -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            if (center == null) Modifier.weight(1f) else Modifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            content = start,
        )
        if (center != null) {
            Box(
                Modifier
                    .weight(1f)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
                content = center,
            )
        } else {
            Spacer(Modifier.width(12.dp))
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            content = end,
        )
    }
}

/** 圆角卡片：干净的极简平面面板，保留 1dp 发丝边与 0.5dp 顶部微光高光。 */
@Composable
internal fun CardBox(
    modifier: Modifier = Modifier,
    color: Color = Palette.Card,
    border: Color = Palette.CardBorder,
    radius: Dp = Dimens.CardRadius,
    contentPadding: Dp = if (LocalCompact.current) Dimens.CardPaddingCompact else Dimens.CardPadding,
    glass: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(radius)
    val styled = if (glass) modifier.cockpitPanel(shape) else {
        modifier.clip(shape).background(color).topEdgeSheen(radius).border(1.dp, border, shape)
    }
    Column(
        styled.padding(contentPadding),
        content = content,
    )
}

internal enum class BadgeTone { POSITIVE, ACCENT, WARN, NEUTRAL }

/** 状态小胶囊：圆点 + 短文案，柔色底，用于顶栏与连接卡状态头部快速识别状态。 */
@Composable
internal fun StatusBadge(
    text: String,
    tone: BadgeTone,
    modifier: Modifier = Modifier,
    pulsing: Boolean = false,
) {
    val (bg, dot, fg) = when (tone) {
        BadgeTone.POSITIVE -> Triple(Palette.PositiveBackground, Palette.Positive, Palette.Positive)
        BadgeTone.ACCENT -> Triple(Palette.Tint, Palette.AccentBright, Palette.AccentBright)
        BadgeTone.WARN -> Triple(Palette.WarnBackground, Palette.Warn, Palette.Warn)
        BadgeTone.NEUTRAL -> Triple(Palette.Button, Palette.Muted, Palette.Text2)
    }
    val animationsEnabled = io.github.dongshull.caro.device.LocalDeviceProfile.current.enableUiAnimations
    val dotAlpha = if (pulsing && animationsEnabled) {
        val transition = rememberInfiniteTransition(label = "badge_pulse")
        transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.28f,
            animationSpec = infiniteRepeatable(tween(550), RepeatMode.Reverse),
            label = "badge_dot_alpha",
        )
    } else {
        null
    }
    val shape = CircleShape
    Row(
        modifier
            .clip(shape)
            .background(bg)
            .border(0.75.dp, Palette.CardBorder, shape)
            .padding(horizontal = 11.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier
                .size(7.dp)
                .graphicsLayer { alpha = dotAlpha?.value ?: 1f }
                .clip(CircleShape)
                .background(dot),
        )
        Text(
            text,
            style = UiType.footer(LocalCompact.current).copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 图标底块：柔和圆角方块，默认无边框，避免套娃感。 */
@Composable
internal fun IconTile(
    glyph: ImageVector,
    modifier: Modifier = Modifier,
    large: Boolean = false,
    tint: Color = Palette.Accent,
    background: Color = Palette.Tint,
    border: Color = Color.Transparent,
) {
    val compact = LocalCompact.current
    val tile = when {
        large && !compact -> 72.dp
        large || !compact -> 50.dp
        else -> 42.dp
    }
    val shape = RoundedCornerShape(if (large) Dimens.RadiusXl else Dimens.SubCardRadius)
    Box(
        modifier
            .size(tile)
            .clip(shape)
            .background(background)
            .then(if (border != Color.Transparent) Modifier.border(1.dp, border, shape) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Icon(glyph, contentDescription = null, tint = tint, modifier = Modifier.size(tile * 0.5f))
    }
}

/** 连接阶段三步进度条：[activeStep] 取 0..2（小于它显示已完成勾，等于它高亮，大于它灰显）。 */
@Composable
internal fun ConnectionStepBar(steps: List<String>, activeStep: Int, modifier: Modifier = Modifier) {
    val compact = LocalCompact.current
    Row(
        modifier.fillMaxWidth().widthIn(max = 460.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        steps.forEachIndexed { index, label ->
            val done = index < activeStep
            val current = index == activeStep
            val dotBg = when {
                done -> Palette.Positive
                current -> Palette.On
                else -> Palette.Button
            }
            val textColor = when {
                done -> Palette.Positive
                current -> Palette.Text
                else -> Palette.Muted
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    Modifier
                        .size(if (compact) 20.dp else 22.dp)
                        .clip(CircleShape)
                        .background(dotBg)
                        .then(if (!done && !current) Modifier.border(1.dp, Palette.ButtonBorder, CircleShape) else Modifier),
                    contentAlignment = Alignment.Center,
                ) {
                    if (done) {
                        Icon(Glyphs.Check, contentDescription = null, tint = Palette.OnAccent, modifier = Modifier.size(13.dp))
                    } else {
                        Text(
                            "${index + 1}",
                            style = UiType.footer(true).copy(fontWeight = FontWeight.Bold),
                            color = if (current) Palette.OnAccent else Palette.Muted,
                            maxLines = 1,
                        )
                    }
                }
                Text(
                    label,
                    style = UiType.footer(compact).copy(fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal),
                    color = textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (index < steps.lastIndex) {
                Box(
                    Modifier
                        .weight(1f)
                        .padding(horizontal = 8.dp)
                        .height(2.dp)
                        .clip(CircleShape)
                        .background(if (done) Palette.Positive else Palette.Divider),
                )
            }
        }
    }
}

/**
 * 统一顶部警告条（0.3.51 改进 7 统一规格：`Dimens.BannerRadius = 16.dp` + 统一 Alert 图标 + 标题/正文/多按钮）：
 * - 单行模式（[title] == null && [actions] == null）：图标 + 正文 + 右侧单按钮；
 * - 复合模式（带 [title] 或 [actions]）：图标 + 标题/正文 + 下方多按钮 `FlowRow`，统一 AdbAuthWaitingBanner / WifiRestoreCard 视觉层级。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WarnBanner(
    text: String,
    modifier: Modifier = Modifier,
    action: String? = null,
    onAction: (() -> Unit)? = null,
    title: String? = null,
    actions: (@Composable FlowRowScope.() -> Unit)? = null,
) {
    val compact = LocalCompact.current
    val shape = RoundedCornerShape(Dimens.BannerRadius)
    if (title != null || actions != null) {
        Column(
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(Palette.WarnBackground)
                .border(1.dp, Palette.WarnBorder, shape)
                .padding(horizontal = 16.dp, vertical = if (compact) 10.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    Glyphs.Alert,
                    contentDescription = null,
                    tint = Palette.Warn,
                    modifier = Modifier.padding(top = 2.dp).size(20.dp),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!title.isNullOrBlank()) {
                        Text(
                            text = title,
                            style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                            color = Palette.Warn,
                        )
                    }
                    if (text.isNotBlank()) {
                        Text(
                            text = text,
                            style = UiType.dialogHint(compact),
                            color = Palette.Text,
                        )
                    }
                }
            }
            if (actions != null) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    content = actions,
                )
            }
        }
        return
    }
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Palette.WarnBackground)
            .border(1.dp, Palette.WarnBorder, shape)
            .padding(horizontal = 16.dp, vertical = if (compact) 9.dp else 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Glyphs.Alert, contentDescription = null, tint = Palette.Warn, modifier = Modifier.size(20.dp))
        Text(text, style = UiType.dialogMessage(compact), color = Palette.Text, modifier = Modifier.weight(1f))
        if (action != null && onAction != null) {
            val btnShape = CircleShape
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(btnShape)
                    .background(Palette.Warn.copy(alpha = 0.14f))
                    .border(1.dp, Palette.Warn, btnShape)
                    .dpadFocusRing(btnShape)
                    .clickable(role = Role.Button, onClick = onAction)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(action, style = UiType.action(compact), color = Palette.Warn, maxLines = 1)
            }
        }
    }
}


@Composable
internal fun brandLogoResource(): Int {
    val root by io.github.dongshull.caro.root.RootAccess.available.collectAsState()
    return when {
        root == true && Palette.dark -> R.drawable.ic_launcher_symbol_root_dark
        root == true -> R.drawable.ic_launcher_symbol_root
        Palette.dark -> R.drawable.ic_launcher_symbol_dark
        else -> R.drawable.ic_launcher_symbol
    }
}
