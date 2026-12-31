package org.caro.receiver.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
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
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.caro.receiver.platform.R
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

// 首页和设置页共用的控件。全部自己画（不用系统开关、单选框），深浅两套配色下样子才可控。

/**
 * 遥控器 / 方向键焦点外框：放在 clickable / selectable / toggleable 之前，
 * 仅在非触屏设备方向键聚焦到控件时画出清晰高亮边框，触屏操作时完全不出现。
 */
@Composable
fun Modifier.dpadFocusRing(shape: Shape = RectangleShape): Modifier {
    var focused by remember { mutableStateOf(false) }
    return this
        .onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(2.5.dp, Palette.FocusRing, shape) else Modifier)
}

/** 卡片顶部 0.5dp 极细微光高光边，为深浅两套材质提供克制的物理厚度感。 */
fun Modifier.topEdgeSheen(cornerRadius: Dp): Modifier = drawWithContent {
    drawContent()
    val inset = cornerRadius.toPx().coerceAtMost(size.width * 0.4f)
    if (size.width > inset * 2f) {
        val y = 0.5.dp.toPx()
        drawLine(
            brush = Brush.horizontalGradient(
                colors = listOf(Color.Transparent, Palette.CardSheen, Color.Transparent),
                startX = inset,
                endX = size.width - inset,
            ),
            start = Offset(inset, y),
            end = Offset(size.width - inset, y),
            strokeWidth = 0.5.dp.toPx(),
        )
    }
}

/** 克制的按压微缩物理反馈：放在 clip / border / dpadFocusRing 之前，保证描边与焦点框同步缩放。 */
@Composable
fun Modifier.pressScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = 0.965f,
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (enabled && pressed) pressedScale else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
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
fun PageTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = UiType.title(LocalCompact.current),
        color = Palette.Text,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

/** 首页左上角的应用标记：紧裁左右透明留白，与旁侧应用名保持协调比例（日间炫彩蓝 / 夜间亮霓虹蓝）。 */
@Composable
fun AppMark(modifier: Modifier = Modifier) {
    val compact = LocalCompact.current
    val logoRes = caroLogoResource()
    Image(
        painter = painterResource(logoRes),
        contentDescription = null,
        modifier = modifier.size(
            width = if (compact) 28.dp else 33.dp,
            height = if (compact) 32.dp else 38.dp,
        ),
    )
}

/** 顶栏的「设置」「返回」：简洁圆角胶囊按钮，窄屏可收为圆形图标按钮，带按压微缩反馈。 */
@Composable
fun TopBarButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    glyph: ImageVector? = null,
    iconOnly: Boolean = false,
) {
    val compact = LocalCompact.current
    val shape = RoundedCornerShape(percent = 50)
    val interactionSource = remember { MutableInteractionSource() }
    if (iconOnly && glyph != null) {
        Box(
            modifier
                .size(if (compact) 38.dp else 42.dp)
                .pressScale(interactionSource, pressedScale = 0.94f)
                .clip(CircleShape)
                .background(Palette.Button)
                .dpadFocusRing(CircleShape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = LocalIndication.current,
                    role = Role.Button,
                    onClick = { org.caro.receiver.platform.log.Log.i("CarO-UI", "点击 $text"); onClick() },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(glyph, contentDescription = text, tint = Palette.ButtonText, modifier = Modifier.size(19.dp))
        }
        return
    }
    Row(
        modifier
            .heightIn(min = if (compact) 40.dp else 44.dp)
            .pressScale(interactionSource, pressedScale = 0.96f)
            .clip(shape)
            .background(Palette.Button)
            .dpadFocusRing(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = { org.caro.receiver.platform.log.Log.i("CarO-UI", "点击 $text"); onClick() },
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
fun TopBar(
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
fun CardBox(
    modifier: Modifier = Modifier,
    color: Color = Palette.Card,
    border: Color = Palette.CardBorder,
    radius: Dp = Dimens.CardRadius,
    contentPadding: Dp = if (LocalCompact.current) Dimens.CardPaddingCompact else Dimens.CardPadding,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(radius)
    Column(
        modifier
            .clip(shape)
            .background(color)
            .topEdgeSheen(radius)
            .border(1.dp, border, shape)
            .padding(contentPadding),
        content = content,
    )
}

enum class BadgeTone { POSITIVE, ACCENT, WARN, NEUTRAL }

/** 状态小胶囊：圆点 + 短文案，无框柔色底，用于顶栏与概览卡片快速识别状态。 */
@Composable
fun StatusBadge(text: String, tone: BadgeTone, modifier: Modifier = Modifier) {
    val (bg, dot, fg) = when (tone) {
        BadgeTone.POSITIVE -> Triple(Palette.PositiveBackground, Palette.Positive, Palette.Positive)
        BadgeTone.ACCENT -> Triple(Palette.Tint, Palette.Accent, Palette.Accent)
        BadgeTone.WARN -> Triple(Palette.WarnBackground, Palette.Warn, Palette.Warn)
        BadgeTone.NEUTRAL -> Triple(Palette.Button, Palette.Muted, Palette.Text2)
    }
    val shape = RoundedCornerShape(percent = 50)
    Row(
        modifier
            .clip(shape)
            .background(bg)
            .padding(horizontal = 11.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier
                .size(6.dp)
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
fun IconTile(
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
    val shape = RoundedCornerShape(if (large) 20.dp else 14.dp)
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
fun ConnectionStepBar(steps: List<String>, activeStep: Int, modifier: Modifier = Modifier) {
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
                        Icon(Glyphs.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(13.dp))
                    } else {
                        Text(
                            "${index + 1}",
                            style = UiType.footer(true).copy(fontWeight = FontWeight.Bold),
                            color = if (current) Color.White else Palette.Muted,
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
                        .clip(RoundedCornerShape(1.dp))
                        .background(if (done) Palette.Positive else Palette.Divider),
                )
            }
        }
    }
}

// ------------------------------------------------------------------ 按钮

/** 大胶囊按钮：主操作采用纯色品牌蓝，次要操作采用哑光中性按钮底，带按压微缩反馈。 */
@Composable
fun PillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = true,
    enabled: Boolean = true,
    wide: Boolean = false,
    glyph: ImageVector? = null,
) {
    val compact = LocalCompact.current
    val shape = RoundedCornerShape(percent = 50)
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier
            .widthIn(min = if (wide) (if (compact) 220.dp else 272.dp) else if (compact) 132.dp else 160.dp)
            .heightIn(min = if (compact) 46.dp else 52.dp)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .pressScale(interactionSource, enabled = enabled, pressedScale = 0.965f)
            .clip(shape)
            .background(if (primary) Palette.On else Palette.Button)
            .dpadFocusRing(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
                onClick = { org.caro.receiver.platform.log.Log.i("CarO-UI", "点击 $text"); onClick() },
            )
            .padding(horizontal = 24.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        val fg = if (primary) Palette.OnAccent else Palette.ButtonText
        if (glyph != null) {
            Icon(glyph, contentDescription = null, tint = fg, modifier = Modifier.size(if (compact) 18.dp else 20.dp))
        }
        Text(
            text,
            style = UiType.pill.copy(fontSize = if (compact) 16.sp else 17.sp),
            color = fg,
            textAlign = TextAlign.Center,
        )
    }
}

enum class ActionKind { NORMAL, PRIMARY, ACTIVE, DANGER }

/** 设置页行内、弹框里的小按钮（保存、清除、试听、知道了等）。 */
@Composable
fun ActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ActionKind = ActionKind.NORMAL,
    enabled: Boolean = true,
) {
    val shape = RoundedCornerShape(10.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val (background, foreground) = when (kind) {
        ActionKind.NORMAL -> Palette.Button to Palette.ButtonText
        ActionKind.PRIMARY -> Palette.On to Palette.OnAccent
        ActionKind.ACTIVE -> Palette.Tint to Palette.Accent
        ActionKind.DANGER -> Palette.Warn to Palette.Background
    }
    Box(
        modifier
            .heightIn(min = 40.dp)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .pressScale(interactionSource, enabled = enabled, pressedScale = 0.96f)
            .clip(shape)
            .background(background)
            .then(if (kind == ActionKind.ACTIVE) Modifier.border(1.dp, Palette.TintBorder, shape) else Modifier)
            .dpadFocusRing(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
                onClick = { org.caro.receiver.platform.log.Log.i("CarO-UI", "点击 $text"); onClick() },
            )
            .padding(horizontal = 16.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = UiType.action(LocalCompact.current).copy(
                fontWeight = if (kind == ActionKind.ACTIVE || kind == ActionKind.PRIMARY) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = foreground,
        )
    }
}

private const val DISABLED_ALPHA = 0.4f

// ------------------------------------------------------------------ 弹框

/**
 * 弹框：标题、可滚动的正文、右下角一排按钮。车机屏幕大、误触多，默认点框外不关，按返回或点按钮才关。
 */
@Composable
fun DialogCard(
    title: String,
    onDismiss: () -> Unit,
    dismissOnClickOutside: Boolean = false,
    buttons: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(dismissOnClickOutside = dismissOnClickOutside)) {
        Column(
            Modifier
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(Dimens.CardRadius))
                .background(Palette.Raised)
                .border(1.dp, Palette.CardBorder, RoundedCornerShape(Dimens.CardRadius))
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(title, style = UiType.status, color = Palette.Text)
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                content = content,
            )
            Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(12.dp), content = buttons)
        }
    }
}

/** 弹框正文的一段。 */
@Composable
fun DialogText(text: String, color: Color = Palette.Text) {
    Text(
        text,
        style = UiType.rowTitle(LocalCompact.current).copy(lineHeight = 1.6.em, fontWeight = FontWeight.Normal),
        color = color,
    )
}

// ------------------------------------------------------------------ 连接码

/** 连接码：每位一个圆角方框，字高约为方框的八成。 */
@Composable
fun PinBoxes(pin: String, box: Dp, gap: Dp, modifier: Modifier = Modifier, description: String? = null) {
    val fontSize = with(LocalDensity.current) { (box * PIN_FONT_RATIO).toSp() }
    val style = TextStyle(
        fontSize = fontSize,
        fontWeight = FontWeight.Bold,
        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
        letterSpacing = 0.sp,
    )
    val corner = if (box < 48.dp) 10.dp else 14.dp
    val shape = RoundedCornerShape(corner)
    val accentBarWidth = (box * 0.28f).coerceIn(10.dp, 20.dp)
    Row(
        modifier.semantics(mergeDescendants = true) { if (description != null) contentDescription = description },
        horizontalArrangement = Arrangement.Center,
    ) {
        for (digit in pin) {
            Box(
                Modifier
                    .padding(horizontal = gap)
                    .size(box)
                    .clip(shape)
                    .background(Palette.PinBox)
                    .topEdgeSheen(corner)
                    .border(1.dp, Palette.CardBorder, shape),
                contentAlignment = Alignment.Center,
            ) {
                Text(digit.toString(), style = style, color = Palette.PinText, maxLines = 1)
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 5.dp)
                        .size(width = accentBarWidth, height = 2.dp)
                        .clip(CircleShape)
                        .background(Palette.Accent.copy(alpha = 0.45f)),
                )
            }
        }
    }
}

private const val PIN_FONT_RATIO = 0.68f

// ------------------------------------------------------------------ 设置页：分组与行

/** 设置页左边有目录时，目录已经写了分组名，分组不再重复写（见 [SettingsGroup]）。 */
val LocalGroupTitles = compositionLocalOf { true }

/**
 * 设置页的一个分组：组名（有目录时不写），组里各行放在同一个圆角框里，行与行之间一条左侧缩进的细线。
 *
 * 行要用下面的 [SwitchRow]、[ChoiceRow]、[CardChoiceRow]、[ValueRow]、[GroupRow]：每一行是一个根节点，自己在顶上画分隔线，
 * 分组把第一行顶上那条裁掉。不带分隔线的内容（比如直接放一个 Text）也能放，只是和上一行之间没有线。
 */
@Composable
fun SettingsGroup(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val compact = LocalCompact.current
    Column(modifier.fillMaxWidth()) {
        if (LocalGroupTitles.current) {
            Text(
                title,
                style = UiType.groupTitle(compact),
                color = Palette.Muted,
                modifier = Modifier.padding(start = 4.dp, bottom = if (compact) 6.dp else 8.dp),
            )
        }
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Dimens.CardRadius))
                .background(Palette.Card)
                .topEdgeSheen(Dimens.CardRadius)
                .border(1.dp, Palette.CardBorder, RoundedCornerShape(Dimens.CardRadius))
                .hideFirstDivider(),
            content = content,
        )
    }
}

/** 组里的一行开关：[名称 ? / 一句话 / 提示]  [滑动开关]，整行可点。[description] 收在「?」里。 */
@Composable
fun SwitchRow(
    title: String,
    checked: Boolean,
    description: String? = null,
    note: String? = null,
    noteWarn: Boolean = true,
    onNoteClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    summary: String? = null,
    onCheckedChange: (Boolean) -> Unit,
) {
    val compact = LocalCompact.current
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .groupDivider()
            .dpadFocusRing()
            .toggleable(
                value = checked,
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = { org.caro.receiver.platform.log.Log.i("CarO-UI", "开关 $title $checked -> $it"); onCheckedChange(it) },
            )
            .rowPadding(compact)
            .alpha(if (enabled) 1f else DISABLED_ALPHA),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowTexts(title, summary, description, note, noteWarn, onNoteClick, Modifier.weight(1f))
        Spacer(Modifier.width(16.dp))
        PillSwitch(checked)
    }
}

/**
 * 组里的一行选项：名称、一句话、提示，加一条分段选择。选项少（不超过 [INLINE_OPTIONS_MAX] 个）、宽度够时摆在名称右边，
 * 否则在下面铺满一行。[selected] 为 -1 时都不高亮。
 */
@Composable
fun ChoiceRow(
    title: String,
    options: List<String>,
    selected: Int,
    description: String? = null,
    note: String? = null,
    summary: String? = null,
    onSelect: (Int) -> Unit,
) {
    val compact = LocalCompact.current
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .groupDivider()
            .rowPadding(compact),
    ) {
        val width = maxWidth
        if (options.size <= INLINE_OPTIONS_MAX && width >= INLINE_CHOICE_MIN) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RowTexts(title, summary, description, note, true, null, Modifier.weight(1f))
                Spacer(Modifier.width(16.dp))
                Segmented(options, selected, onSelect, Modifier.widthIn(max = width * 0.55f), fill = false)
            }
        } else {
            Column {
                RowTexts(title, summary, description, note, true, null, Modifier)
                Spacer(Modifier.height(if (compact) 8.dp else 10.dp))
                Segmented(options, selected, onSelect, Modifier.fillMaxWidth(), fill = true)
            }
        }
    }
}

private const val INLINE_OPTIONS_MAX = 4
private val INLINE_CHOICE_MIN = 560.dp

/** [CardChoiceRow] 的一个选项：名称、一句话说明、可选的小标签（如「推荐」「试验」）。 */
@androidx.compose.runtime.Immutable
class CardOption(
    val title: String,
    val text: String,
    val tag: String? = null,
    val tagHighlight: Boolean = false,
)

/**
 * 组里的一行大选项：名称、一句话，下面几张并排的选项卡片，每张写名称和适合什么情况（文字长、分段放不下时用）。
 * 窄屏时卡片竖着排。
 *
 * 选中的选项有自己的设置时（[detail] 对它返回内容），卡片下面接一块和选中卡片同色的面板，顶上一个小尖角指着选中的卡片，
 * 表明这些设置属于它；换选项时面板淡入淡出、高度跟着平滑变化，展开完把整块面板滚进可见范围（刚打开页面时不滚）。
 * 面板里放 [DetailNote] 和普通的行（[SwitchRow] 等），行间分隔线照常画，第一条裁掉。
 */
@Composable
fun CardChoiceRow(
    title: String,
    options: List<CardOption>,
    selected: Int,
    description: String? = null,
    note: String? = null,
    summary: String? = null,
    detail: (Int) -> (@Composable ColumnScope.() -> Unit)? = { null },
    onSelect: (Int) -> Unit,
) {
    val compact = LocalCompact.current
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .groupDivider()
            .rowPadding(compact),
    ) {
        val across = maxWidth >= CARD_CHOICE_ACROSS_MIN
        val gap = 12.dp
        val cardWidth = (maxWidth - gap * (options.size - 1)) / options.size
        Column(verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp)) {
            RowTexts(title, summary, description, note, true, null, Modifier)
            Column {
                val cards: @Composable (Modifier) -> Unit = { cardModifier ->
                    options.forEachIndexed { index, option -> OptionCard(option, index == selected, cardModifier) { onSelect(index) } }
                }
                if (across) {
                    Row(
                        Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(gap),
                    ) {
                        cards(Modifier.weight(1f).fillMaxHeight())
                    }
                } else {
                    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        cards(Modifier.fillMaxWidth())
                    }
                }
                // 尖角：并排时指着选中卡片的中间，竖排时靠左。
                val caretTarget = if (across) cardWidth * (selected + 0.5f) + gap * selected else CARET_HALF_WIDTH + 24.dp
                val caretX by animateDpAsState(caretTarget, label = "选项面板尖角")
                // 车主换了选项、新选项有面板时，等面板展开完把它整块滚进来；页面刚打开时的选中项不算。
                // 面板底下再多露一截（下一行的开头），一看就知道面板到底了。
                val panel = remember { BringIntoViewRequester() }
                var panelSize by remember { mutableStateOf(IntSize.Zero) }
                val margin = with(LocalDensity.current) { DETAIL_SCROLL_MARGIN.toPx() }
                var shownFor by remember { mutableIntStateOf(selected) }
                LaunchedEffect(selected) {
                    if (selected == shownFor) return@LaunchedEffect
                    shownFor = selected
                    if (detail(selected) == null) return@LaunchedEffect
                    delay(DETAIL_SETTLE_MS)
                    panel.bringIntoView(Rect(0f, 0f, panelSize.width.toFloat(), panelSize.height + margin))
                }
                AnimatedContent(
                    targetState = selected,
                    modifier = Modifier
                        .bringIntoViewRequester(panel)
                        .onSizeChanged { panelSize = it },
                    transitionSpec = {
                        fadeIn(tween(DETAIL_FADE_IN_MS, delayMillis = DETAIL_FADE_OUT_MS)) togetherWith
                            fadeOut(tween(DETAIL_FADE_OUT_MS)) using SizeTransform(clip = true)
                    },
                    label = "选项面板",
                ) { index ->
                    val content = detail(index)
                    if (content != null) OptionDetail({ caretX }, content) else Spacer(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

/**
 * 组里的一行「左右滑动滑块」选项：一个长方形槽分成若干等宽选项，按住滑块左右拖动到左/中/右档位，
 * 松手选中最近的一档（不靠点击卡片；方向键左右也能切换）。[detail] 和 [CardChoiceRow] 一样显示选中项专属设置。
 */
@Composable
fun SwipeChoiceRow(
    title: String,
    options: List<String>,
    selected: Int,
    description: String? = null,
    note: String? = null,
    summary: String? = null,
    detail: (Int) -> (@Composable ColumnScope.() -> Unit)? = { null },
    onSelect: (Int) -> Unit,
) {
    if (options.isEmpty()) return
    val compact = LocalCompact.current
    val count = options.size
    val selection = selected.coerceIn(0, count - 1)
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .groupDivider()
            .rowPadding(compact),
    ) {
        val innerWidth = (maxWidth - 6.dp).coerceAtLeast(1.dp)
        val slotWidth = innerWidth / count
        val slotWidthPx = with(LocalDensity.current) { slotWidth.toPx() }.coerceAtLeast(1f)
        val selectionState by rememberUpdatedState(selection)
        val slotState by rememberUpdatedState(slotWidthPx)
        var dragging by remember { mutableStateOf(false) }
        var dragOffsetPx by remember { mutableFloatStateOf(0f) }
        val dragState = rememberDraggableState { delta ->
            val minPx = -selectionState * slotState
            val maxPx = (count - 1 - selectionState) * slotState
            dragOffsetPx = (dragOffsetPx + delta).coerceIn(minPx, maxPx)
        }
        val visualPosition = if (dragging) selection + dragOffsetPx / slotWidthPx else selection.toFloat()
        val animatedPosition by animateFloatAsState(
            targetValue = visualPosition,
            animationSpec = if (dragging) {
                snap()
            } else {
                spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)
            },
            label = "swipe_choice_slide",
        )
        val visualIndex = if (dragging) {
            (selection + (dragOffsetPx / slotWidthPx).roundToInt()).coerceIn(0, count - 1)
        } else {
            selection
        }
        val troughShape = RoundedCornerShape(12.dp)
        val itemShape = RoundedCornerShape(9.dp)
        val thumbOffset = slotWidth * animatedPosition
        Column(verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp)) {
            RowTexts(title, summary, description, note, true, null, Modifier)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (compact) 40.dp else 44.dp)
                    .clip(troughShape)
                    .background(Palette.SegmentBackground)
                    .dpadFocusRing(troughShape)
                    .focusable()
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.DirectionLeft -> {
                                if (selection > 0) onSelect(selection - 1)
                                true
                            }
                            Key.DirectionRight -> {
                                if (selection < count - 1) onSelect(selection + 1)
                                true
                            }
                            else -> false
                        }
                    }
                    .draggable(
                        state = dragState,
                        orientation = Orientation.Horizontal,
                        onDragStarted = { dragging = true },
                        onDragStopped = {
                            val target = (selectionState + (dragOffsetPx / slotState).roundToInt()).coerceIn(0, count - 1)
                            dragging = false
                            dragOffsetPx = 0f
                            if (target != selectionState) onSelect(target)
                        },
                    )
                    .padding(3.dp),
            ) {
                Box(
                    modifier = Modifier
                        .offset(x = thumbOffset)
                        .width(slotWidth)
                        .fillMaxHeight()
                        .clip(itemShape)
                        .background(Palette.SegmentSelected)
                        .topEdgeSheen(9.dp)
                        .border(0.5.dp, Palette.SegmentSelectedBorder, itemShape),
                )
                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    options.forEachIndexed { index, label ->
                        val on = index == visualIndex
                        val textColor by animateColorAsState(
                            targetValue = if (on) Palette.Text else Palette.Muted,
                            animationSpec = tween(160),
                            label = "swipe_choice_text",
                        )
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                label,
                                style = UiType.option(compact).copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal),
                                color = textColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
            val panel = remember { BringIntoViewRequester() }
            var panelSize by remember { mutableStateOf(IntSize.Zero) }
            val margin = with(LocalDensity.current) { DETAIL_SCROLL_MARGIN.toPx() }
            var shownFor by remember { mutableIntStateOf(selection) }
            LaunchedEffect(selection) {
                if (selection == shownFor) return@LaunchedEffect
                shownFor = selection
                if (detail(selection) == null) return@LaunchedEffect
                delay(DETAIL_SETTLE_MS)
                panel.bringIntoView(Rect(0f, 0f, panelSize.width.toFloat(), panelSize.height + margin))
            }
            AnimatedContent(
                targetState = selection,
                modifier = Modifier
                    .bringIntoViewRequester(panel)
                    .onSizeChanged { panelSize = it },
                transitionSpec = {
                    fadeIn(tween(DETAIL_FADE_IN_MS, delayMillis = DETAIL_FADE_OUT_MS)) togetherWith
                        fadeOut(tween(DETAIL_FADE_OUT_MS)) using SizeTransform(clip = true)
                },
                label = "滑动选项面板",
            ) { index ->
                val content = detail(index)
                if (content != null) OptionDetail({ slotWidth * index + slotWidth / 2 }, content) else Spacer(Modifier.fillMaxWidth())
            }
        }
    }
}

private val CARD_CHOICE_ACROSS_MIN = 520.dp
private val CARET_HALF_WIDTH = 9.dp
private val CARET_HEIGHT = 8.dp
private const val DETAIL_FADE_IN_MS = 180
private const val DETAIL_FADE_OUT_MS = 90

/** 面板展开（淡入加高度变化）大致用的时间，过了再滚。 */
private const val DETAIL_SETTLE_MS = 420L

/** 滚动时面板下面多露出的高度。 */
private val DETAIL_SCROLL_MARGIN = 64.dp

/** 选中选项的设置面板：顶上的尖角加一块干净的次级圆角面板。 */
@Composable
private fun OptionDetail(caretX: () -> Dp, content: @Composable ColumnScope.() -> Unit) {
    val caret = remember { Path() }
    val panelColor = Palette.CardElevated
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Spacer(
            Modifier
                .fillMaxWidth()
                .height(CARET_HEIGHT)
                .drawBehind {
                    val x = caretX().toPx()
                    val half = CARET_HALF_WIDTH.toPx()
                    caret.rewind()
                    caret.moveTo(x - half, size.height)
                    caret.lineTo(x, 0f)
                    caret.lineTo(x + half, size.height)
                    caret.close()
                    drawPath(caret, panelColor)
                },
        )
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(panelColor)
                .hideFirstDivider(),
            content = content,
        )
    }
}

/** 选项面板里的第一行说明：[warn] 时琥珀色、前面一个提醒图标；否则是普通说明的颜色。 */
@Composable
fun DetailNote(text: String, warn: Boolean = false) {
    val compact = LocalCompact.current
    Row(
        Modifier
            .fillMaxWidth()
            .groupDivider()
            .rowPadding(compact),
        verticalAlignment = Alignment.Top,
    ) {
        if (warn) {
            Icon(
                Glyphs.Alert,
                contentDescription = null,
                tint = Palette.Warn,
                modifier = Modifier.padding(top = 1.dp, end = 8.dp).size(if (compact) 18.dp else 20.dp),
            )
        }
        Text(
            text,
            style = if (warn) UiType.rowNote(compact) else UiType.rowDesc(compact),
            color = if (warn) Palette.Warn else Palette.Text2,
        )
    }
}

@Composable
private fun OptionCard(option: CardOption, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val compact = LocalCompact.current
    val shape = RoundedCornerShape(16.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val bgColor by animateColorAsState(
        targetValue = if (selected) Palette.TileActive else Palette.CardElevated,
        animationSpec = tween(160),
        label = "option_bg",
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) Palette.Accent else Palette.CardBorder,
        animationSpec = tween(160),
        label = "option_border",
    )
    Column(
        modifier
            .pressScale(interactionSource, pressedScale = 0.98f)
            .clip(shape)
            .background(bgColor)
            .topEdgeSheen(16.dp)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = borderColor,
                shape = shape,
            )
            .dpadFocusRing(shape)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.RadioButton,
                onClick = { org.caro.receiver.platform.log.Log.i("CarO-UI", "点击 ${option.title}"); onClick() },
            )
            .padding(horizontal = 16.dp, vertical = if (compact) 12.dp else 15.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    option.title,
                    style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                option.tag?.let { Tag(it, highlight = option.tagHighlight) }
            }
            Box(
                Modifier
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(if (selected) Palette.Accent else Color.Transparent)
                    .then(
                        if (!selected) {
                            Modifier.border(1.5.dp, Palette.Muted.copy(alpha = 0.45f), CircleShape)
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) {
                    Icon(Glyphs.Check, contentDescription = null, tint = Palette.OnAccent, modifier = Modifier.size(11.dp))
                }
            }
        }
        Text(option.text, style = UiType.rowSummary(compact), color = Palette.Text2, modifier = Modifier.padding(top = 6.dp))
    }
}

/** 轻量小标签（[highlight] 为真时用柔蓝强调底色突出「推荐」档位）。 */
@Composable
fun Tag(text: String, highlight: Boolean = false) {
    Text(
        text,
        style = UiType.footer(false).copy(fontWeight = if (highlight) FontWeight.SemiBold else FontWeight.Normal),
        color = if (highlight) Palette.Accent else Palette.Text2,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (highlight) Palette.Tint else Palette.Button)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/** 组里的一行数值：[名称 / 一句话]  [当前值 ›]，整行可点（点了去改）。 */
@Composable
fun ValueRow(
    title: String,
    value: String,
    description: String? = null,
    valueColor: Color = Palette.Text,
    monospace: Boolean = false,
    note: String? = null,
    summary: String? = null,
    onClick: () -> Unit,
) {
    val compact = LocalCompact.current
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .groupDivider()
            .dpadFocusRing()
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onClick,
            )
            .rowPadding(compact),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowTexts(title, summary, description, note, true, null, Modifier.weight(1f))
        Text(
            value,
            style = if (monospace) UiType.value(compact) else UiType.option(compact),
            color = valueColor,
            maxLines = 1,
            modifier = Modifier.padding(start = 16.dp),
        )
        Icon(Glyphs.Chevron, contentDescription = null, tint = Palette.Muted, modifier = Modifier.padding(start = 6.dp).size(20.dp))
    }
}

/** 组里自由排版的一行（列表、输入框、几个按钮）：和别的行一样的内边距和分隔线。[spacing] 是里面各块之间的距离。 */
@Composable
fun GroupRow(modifier: Modifier = Modifier, spacing: Dp = 0.dp, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .groupDivider()
            .rowPadding(LocalCompact.current),
        verticalArrangement = Arrangement.spacedBy(spacing),
        content = content,
    )
}

/**
 * 可折叠的高级选项区：平时只露出一行标题、摘要与折叠箭头，减少普通用户面对的参数选择；
 * 点击后平滑展开内部设置项，所有功能完整保留。支持触屏与遥控器/方向键焦点。
 */
@Composable
fun ExpandableAdvancedSection(
    title: String,
    summary: String? = null,
    badge: Pair<String, BadgeTone>? = null,
    defaultExpanded: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable(title) { mutableStateOf(defaultExpanded) }
    val compact = LocalCompact.current
    val interactionSource = remember { MutableInteractionSource() }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(180),
        label = "advanced_chevron",
    )
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .groupDivider()
                .dpadFocusRing()
                .clickable(
                    interactionSource = interactionSource,
                    indication = LocalIndication.current,
                    role = Role.Button,
                ) { expanded = !expanded }
                .rowPadding(compact),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RowTitle(title, color = Palette.Text2)
                    if (badge != null) {
                        StatusBadge(badge.first, badge.second)
                    }
                }
                if (!summary.isNullOrBlank()) {
                    Text(
                        summary,
                        style = UiType.rowSummary(compact),
                        color = Palette.Muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Icon(
                Glyphs.Chevron,
                contentDescription = stringResource(if (expanded) R.string.settings_advanced_collapse else R.string.settings_advanced_expand),
                tint = Palette.Muted,
                modifier = Modifier
                    .size(20.dp)
                    .rotate(chevronRotation),
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(tween(200)) + fadeIn(tween(180)),
            exit = shrinkVertically(tween(180)) + fadeOut(tween(120)),
        ) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

/** 行里的小标题（名称那一级）。 */
@Composable
fun RowTitle(text: String, modifier: Modifier = Modifier, color: Color = Palette.Text) {
    Text(text, style = UiType.rowTitle(LocalCompact.current), color = color, modifier = modifier)
}

/** 行里的说明文字。 */
@Composable
fun RowDescription(text: String, modifier: Modifier = Modifier, color: Color = Palette.Muted) {
    Text(text, style = UiType.rowDesc(LocalCompact.current), color = color, modifier = modifier)
}

/** 行里的提示：默认琥珀色加粗（要用户注意的）；[warn] 为 false 时是普通说明的样子。可点时点它去处理。 */
@Composable
fun RowNote(text: String, warn: Boolean = true, onClick: (() -> Unit)? = null) {
    val compact = LocalCompact.current
    Text(
        text,
        style = if (warn) UiType.rowNote(compact) else UiType.rowDesc(compact),
        color = if (warn) Palette.Warn else Palette.Muted,
        modifier = Modifier
            .padding(top = 4.dp)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
    )
}

/**
 * 行里的名称和文字：名称下面一句话（[summary]）一直显示；更长的解释（说明、非警告的附注）收进名称后的「?」，点开才显示；
 * 警告和可点的附注照常显示，免得车主漏看要处理的事。
 */
@Composable
private fun RowTexts(
    title: String,
    summary: String?,
    description: String?,
    note: String?,
    noteWarn: Boolean,
    onNoteClick: (() -> Unit)?,
    modifier: Modifier,
) {
    val noteInHelp = note != null && !noteWarn && onNoteClick == null
    val help = listOfNotNull(description, note.takeIf { noteInHelp }).joinToString("\n").ifEmpty { null }
    Column(modifier) {
        RowHeader(title, help, summary = summary)
        if (note != null && !noteInHelp) RowNote(note, noteWarn, onNoteClick)
    }
}

/**
 * 行的名称；有说明时名称后面跟一个「?」：说明平时收起，点「?」在下面展开一块、再点收起（每行各自记）。
 * 「?」自己可点，点它不会触发整行的开关或跳转。[summary] 是名称下面一直显示的一句话。
 */
@Composable
fun RowHeader(title: String, help: String?, modifier: Modifier = Modifier, summary: String? = null) {
    var shown by rememberSaveable(help) { mutableStateOf(false) }
    val compact = LocalCompact.current
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RowTitle(title, Modifier.weight(1f, fill = false))
            if (help != null) HelpButton(shown) { shown = !shown }
        }
        if (summary != null) {
            Text(summary, style = UiType.rowSummary(compact), color = Palette.Muted, modifier = Modifier.padding(top = 2.dp))
        }
        if (help != null && shown) {
            RowDescription(
                help,
                Modifier
                    .padding(top = 8.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Palette.SegmentBackground)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                color = Palette.Text2,
            )
        }
    }
}

/** 「?」按钮：低调柔和的灰底小圆点，仅在展开时以品牌蓝提示，不再满屏抢眼。可点区域保持车机友好大小。 */
@Composable
private fun HelpButton(shown: Boolean, onClick: () -> Unit) {
    val compact = LocalCompact.current
    val label = stringResource(R.string.row_help)
    val state = stringResource(if (shown) R.string.row_help_shown else R.string.row_help_hidden)
    Box(
        Modifier
            .padding(start = 2.dp)
            .size(if (compact) 30.dp else 34.dp)
            .clip(CircleShape)
            .dpadFocusRing(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = label
                stateDescription = state
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(if (compact) 18.dp else 20.dp)
                .clip(CircleShape)
                .background(if (shown) Palette.Tint else Palette.Button),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "?",
                style = UiType.footer(compact).copy(fontWeight = FontWeight.SemiBold, lineHeight = UiType.footer(compact).fontSize),
                color = if (shown) Palette.Accent else Palette.Muted,
                maxLines = 1,
            )
        }
    }
}

/** 滑动开关：开 = 纯色品牌蓝轨道；关 = 哑光中性灰轨道，无多余描边。 */
@Composable
fun PillSwitch(checked: Boolean, compactOverride: Boolean = false) {
    val compact = compactOverride || LocalCompact.current
    val knob = if (compactOverride) 14.dp else if (compact) 22.dp else 25.dp
    val trackWidth = if (compactOverride) 32.dp else if (compact) 46.dp else 52.dp
    val inset = 3.dp
    val x by animateDpAsState(if (checked) trackWidth - knob - inset else inset, label = "开关圆点")
    val shape = RoundedCornerShape(percent = 50)
    Box(
        Modifier
            .size(trackWidth, knob + inset * 2)
            .clip(shape)
            .background(if (checked) Palette.On else Palette.SwitchOff),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .offset { IntOffset(x.roundToPx(), 0) }
                .size(knob)
                .clip(CircleShape)
                .background(Color.White),
        )
    }
}

/** 分段选择：哑光内嵌槽 + 物理缓动平移中性滑块（单趟 Layout 零抖动，丝滑顺手）。 */
@Composable
private fun Segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier, fill: Boolean) {
    if (options.isEmpty()) return
    val compact = LocalCompact.current
    val troughShape = RoundedCornerShape(12.dp)
    val itemShape = RoundedCornerShape(9.dp)
    val hasSelection = selected in options.indices
    val slideIndex by animateFloatAsState(
        targetValue = if (hasSelection) selected.toFloat() else 0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "segment_slide",
    )
    Layout(
        modifier = modifier
            .clip(troughShape)
            .background(Palette.SegmentBackground)
            .padding(3.dp)
            .selectableGroup(),
        content = {
            if (hasSelection) {
                Box(
                    Modifier
                        .clip(itemShape)
                        .background(Palette.SegmentSelected)
                        .topEdgeSheen(9.dp)
                        .border(0.5.dp, Palette.SegmentSelectedBorder, itemShape),
                )
            }
            options.forEachIndexed { index, label ->
                val on = index == selected
                val textColor by animateColorAsState(
                    targetValue = if (on) Palette.Text else Palette.Muted,
                    animationSpec = tween(160),
                    label = "segment_text",
                )
                Box(
                    Modifier
                        .clip(itemShape)
                        .dpadFocusRing(itemShape)
                        .selectable(selected = on, role = Role.RadioButton) { onSelect(index) }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        style = UiType.option(compact).copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal),
                        color = textColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
    ) { measurables, constraints ->
        val indicatorMeasurable = if (hasSelection) measurables.first() else null
        val itemMeasurables = if (hasSelection) measurables.drop(1) else measurables
        val count = itemMeasurables.size
        val gapPx = 2.dp.roundToPx()
        val totalGap = gapPx * (count - 1).coerceAtLeast(0)
        val minSlotPx = (if (compact) 58.dp else 68.dp).roundToPx()
        val heightPx = (if (compact) 36.dp else 40.dp).roundToPx()
        val maxAvailable = if (constraints.hasBoundedWidth) {
            ((constraints.maxWidth - totalGap) / count).coerceAtLeast(1)
        } else {
            Int.MAX_VALUE
        }
        val slotWidth = if (fill && constraints.hasBoundedWidth) {
            maxAvailable
        } else {
            val intrinsicMax = itemMeasurables.maxOf { it.maxIntrinsicWidth(heightPx) }
            intrinsicMax.coerceAtLeast(minSlotPx).coerceAtMost(maxAvailable)
        }
        val fixed = Constraints.fixed(slotWidth, heightPx)
        val indicatorPlaceable = indicatorMeasurable?.measure(fixed)
        val itemPlaceables = itemMeasurables.map { it.measure(fixed) }
        val totalWidth = (slotWidth * count + totalGap).coerceIn(constraints.minWidth, constraints.maxWidth)
        layout(totalWidth, heightPx) {
            indicatorPlaceable?.placeRelative(
                x = (slideIndex * (slotWidth + gapPx)).roundToInt(),
                y = 0,
            )
            itemPlaceables.forEachIndexed { index, placeable ->
                placeable.placeRelative(x = index * (slotWidth + gapPx), y = 0)
            }
        }
    }
}

private fun Modifier.rowPadding(compact: Boolean) =
    padding(horizontal = 20.dp, vertical = if (compact) 10.dp else 14.dp)

/** 在这一行顶上画分隔线（左侧缩进、1 像素）。 */
fun Modifier.groupDivider(): Modifier = drawBehind {
    val inset = DIVIDER_INSET.toPx()
    drawRect(Palette.Divider, topLeft = Offset(inset, 0f), size = Size((size.width - inset).coerceAtLeast(0f), 1f))
}

/** 分组框把内容往上挪 1 像素、高度少报 1 像素，加上圆角裁剪，第一行顶上那条分隔线就看不见了。 */
private fun Modifier.hideFirstDivider(): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, (placeable.height - 1).coerceAtLeast(0)) { placeable.place(0, -1) }
}

private val DIVIDER_INSET = 20.dp

/** 用到车机网络 ADB 的功能打开前的确认：用途、要车主自己做的事、风险。点框外不关，免得误触。 */
@Composable
fun AdbConfirmDialog(title: String, text: String, onCancel: () -> Unit, onConfirm: () -> Unit) {
    DialogCard(
        title = title,
        onDismiss = onCancel,
        buttons = {
            ActionButton(stringResource(R.string.settings_adb_cancel), onClick = onCancel)
            ActionButton(stringResource(R.string.settings_adb_confirm), onClick = onConfirm, kind = ActionKind.PRIMARY)
        },
    ) {
        DialogText(text)
    }
}
