package io.github.dongshull.caro.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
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
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.dongshull.caro.R
import kotlinx.coroutines.delay
import kotlin.math.roundToInt


// ------------------------------------------------------------------ 按钮

/** 大胶囊按钮：主操作采用品牌蓝渐变 + 顶部微光高光，次要操作采用哑光玻璃底 + 清晰描边（对照原型 .primary / .primary.ghost）。 */
@Composable
internal fun PillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = true,
    enabled: Boolean = true,
    wide: Boolean = false,
    glyph: ImageVector? = null,
) {
    val compact = LocalCompact.current
    val scale = LocalUiScale.current
    val shape = CircleShape
    val interactionSource = remember { MutableInteractionSource() }
    val bgModifier = if (primary) {
        Modifier
            .background(Brush.linearGradient(listOf(Palette.BrandStart, Palette.BrandPrimary)))
            .topEdgeSheen(Dimens.RadiusXl)
    } else {
        Modifier
            .background(Palette.Button)
            .border(1.dp, Palette.ButtonBorder, shape)
    }
    val minWidth = if (wide) {
        scale.dp(256f, minDp = 200f, maxDp = 310f)
    } else {
        scale.dp(156f, minDp = 128f, maxDp = 196f)
    }
    val minHeight = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 44.dp
        ScreenTier.COMPACT_CAR -> 46.dp
        ScreenTier.STANDARD -> 50.dp
        ScreenTier.LARGE_TABLET -> scale.dp(54f, minDp = 50f, maxDp = 62f)
    }
    val padH = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 20.dp
        ScreenTier.COMPACT_CAR -> 22.dp
        ScreenTier.STANDARD -> 26.dp
        ScreenTier.LARGE_TABLET -> 32.dp
    }
    val fontSize = scale.sp(1.32f, minSp = 15f, maxSp = 20f)
    Row(
        modifier
            .widthIn(min = minWidth)
            .heightIn(min = minHeight)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .pressScale(interactionSource, enabled = enabled, pressedScale = 0.965f)
            .clip(shape)
            .then(bgModifier)
            .dpadFocusRing(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = padH, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        val fg = if (primary) Palette.OnAccent else Palette.ButtonText
        if (glyph != null) {
            Icon(glyph, contentDescription = null, tint = fg, modifier = Modifier.size(if (compact) 18.dp else 20.dp))
        }
        Text(
            text,
            style = UiType.pill.copy(fontSize = fontSize),
            color = fg,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}

internal enum class ActionKind { NORMAL, PRIMARY, ACTIVE, DANGER }

/** 设置页行内、弹框里的小按钮（保存、清除、试听、知道了等）。 */
@Composable
internal fun ActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ActionKind = ActionKind.NORMAL,
    enabled: Boolean = true,
) {
    val shape = RoundedCornerShape(Dimens.ChipRadius)
    val interactionSource = remember { MutableInteractionSource() }
    val (background, foreground) = when (kind) {
        ActionKind.NORMAL -> Palette.Button to Palette.ButtonText
        ActionKind.PRIMARY -> Palette.On to Palette.OnAccent
        ActionKind.ACTIVE -> Palette.Tint to Palette.Accent
        ActionKind.DANGER -> Palette.Danger to Palette.OnDanger
    }
    Box(
        modifier
            .heightIn(min = 48.dp)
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
                onClick = onClick,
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

internal const val DISABLED_ALPHA = 0.4f

// ------------------------------------------------------------------ 弹框

/**
 * 弹框：标题、可滚动的正文、右下角一排按钮。车机屏幕大、误触多，默认点框外不关，按返回或点按钮才关。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DialogCard(
    title: String,
    onDismiss: () -> Unit,
    dismissOnClickOutside: Boolean = false,
    titleTrailing: (@Composable RowScope.() -> Unit)? = null,
    buttons: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val compact = LocalCompact.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnClickOutside = dismissOnClickOutside,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Column(
            Modifier
                .padding(horizontal = 20.dp, vertical = 16.dp)
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(Dimens.CardRadius))
                .background(Palette.Raised)
                .border(1.dp, Palette.CardBorder, RoundedCornerShape(Dimens.CardRadius))
                .padding(if (compact) 18.dp else 24.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 16.dp),
        ) {
            if (titleTrailing != null) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        title,
                        style = UiType.status,
                        color = Palette.Text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    titleTrailing()
                }
            } else {
                Text(title, style = UiType.status, color = Palette.Text)
            }
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                content = content,
            )
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                buttons()
            }
        }
    }
}

/** 弹框正文的一段。 */
@Composable
internal fun DialogText(text: String, color: Color = Palette.Text) {
    Text(
        text,
        style = UiType.rowTitle(LocalCompact.current).copy(lineHeight = 1.6.em, fontWeight = FontWeight.Normal),
        color = color,
    )
}

// ------------------------------------------------------------------ 连接码

/** 连接码：每位一个圆角方框，字高约为方框的八成，保证车机上醒目易读。 */
@Composable
internal fun PinBoxes(pin: String, box: Dp, gap: Dp, modifier: Modifier = Modifier, description: String? = null) {
    val fontSize = with(LocalDensity.current) { (box * PIN_FONT_RATIO).toSp() }
    val style = TextStyle(
        fontSize = fontSize,
        fontWeight = FontWeight.Bold,
        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
        letterSpacing = 0.sp,
    )
    val corner = if (box < 48.dp) Dimens.RadiusSm else Dimens.SubCardRadius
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
                        .padding(bottom = if (box <= 38.dp) 3.dp else 5.dp)
                        .size(width = accentBarWidth, height = 2.dp)
                        .clip(CircleShape)
                        .background(Palette.Accent.copy(alpha = 0.45f)),
                )
            }
        }
    }
}

private const val PIN_FONT_RATIO = 0.78f

