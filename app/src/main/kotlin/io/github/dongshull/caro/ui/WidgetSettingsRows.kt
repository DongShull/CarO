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


// ------------------------------------------------------------------ 设置页：分组与行

/** 设置页左边有目录时，目录已经写了分组名，分组不再重复写（见 [SettingsGroup]）。 */
internal val LocalGroupTitles = compositionLocalOf { true }

internal val LocalSettingsQuery = compositionLocalOf { "" }
internal val LocalAdvancedSettings = compositionLocalOf { false }

@Composable
internal fun settingsMatch(vararg terms: String?): Boolean {
    val query = LocalSettingsQuery.current
    return query.isBlank() || query.split(Regex("\\s+")).all { word ->
        val aliases = when {
            word == "回连" || word == "重连" -> listOf(word, "断线恢复", "自动回连")
            word.equals("wifi", ignoreCase = true) || word.equals("wi-fi", ignoreCase = true) ->
                listOf("Wi-Fi", "WiFi", "WLAN")
            else -> listOf(word)
        }
        terms.any { term -> term != null && aliases.any { term.contains(it, ignoreCase = true) } }
    }
}

@Composable
internal fun AdvancedSetting(content: @Composable () -> Unit) {
    if (LocalAdvancedSettings.current || LocalSettingsQuery.current.isNotBlank()) content()
}

/**
 * 设置页的一个分组：组名（有目录时不写），组里各行放在同一个圆角框里，行与行之间一条左侧缩进的细线。
 *
 * 行要用下面的 [SwitchRow]、[ChoiceRow]、[CardChoiceRow]、[ValueRow]、[GroupRow]：每一行是一个根节点，自己在顶上画分隔线，
 * 分组把第一行顶上那条裁掉。不带分隔线的内容（比如直接放一个 Text）也能放，只是和上一行之间没有线。
 */
@Composable
internal fun SettingsGroup(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    if (LocalSettingsQuery.current.isNotBlank()) {
        Column(modifier.fillMaxWidth(), content = content)
        return
    }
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
                .cockpitGlass(RoundedCornerShape(Dimens.CardRadius))
                .hideFirstDivider(),
            content = content,
        )
    }
}

/** 组里的一行开关：[名称 ? / 一句话 / 提示]  [滑动开关]，整行可点。[description] 收在「?」里。 */
@Composable
internal fun SwitchRow(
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
    if (!settingsMatch(title, summary, description)) return
    SettingsDisclosure(title, description, summary, note, noteWarn, onNoteClick, trailing = {
        val interaction = remember { MutableInteractionSource() }
        Box(
            Modifier
                .heightIn(min = 48.dp)
                .padding(start = 12.dp)
                .dpadFocusRing()
                .toggleable(checked, interaction, LocalIndication.current, enabled, Role.Switch, onCheckedChange)
                .semantics { contentDescription = title }
                .alpha(if (enabled) 1f else DISABLED_ALPHA),
            contentAlignment = Alignment.Center,
        ) { PillSwitch(checked) }
    })
}

/**
 * 组里的一行选项：名称、一句话、提示，加一条分段选择。选项少（不超过 [INLINE_OPTIONS_MAX] 个）、宽度够时摆在名称右边，
 * 否则在下面铺满一行。[selected] 为 -1 时都不高亮。
 */
@Composable
internal fun ChoiceRow(
    title: String,
    options: List<String>,
    selected: Int,
    description: String? = null,
    note: String? = null,
    summary: String? = null,
    onSelect: (Int) -> Unit,
) {
    if (!settingsMatch(title, summary, description)) return
    SettingsDisclosure(title, description, summary, note, trailing = {
        Text(options.getOrNull(selected).orEmpty(), style = UiType.option(LocalCompact.current), color = Palette.Text)
    }) {
        Segmented(options, selected, onSelect, Modifier.fillMaxWidth(), fill = true)
    }
}

/** [CardChoiceRow] 的一个选项：名称、一句话说明、可选的小标签（如「推荐」「试验」）。 */
@androidx.compose.runtime.Immutable
internal class CardOption(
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
internal fun CardChoiceRow(
    title: String,
    options: List<CardOption>,
    selected: Int,
    description: String? = null,
    note: String? = null,
    summary: String? = null,
    currentValue: String? = null,
    detail: (Int) -> (@Composable ColumnScope.() -> Unit)? = { null },
    onSelect: (Int) -> Unit,
) {
    if (!settingsMatch(title, summary, description, *options.map { it.title }.toTypedArray())) return
    SettingsDisclosure(title, description, summary, note, trailing = {
        Text(currentValue ?: options.getOrNull(selected)?.title.orEmpty(), style = UiType.option(LocalCompact.current), color = Palette.Text)
    }) {
        val compact = LocalCompact.current
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val across = maxWidth >= CARD_CHOICE_ACROSS_MIN
            val gap = 12.dp
            val cardWidth = (maxWidth - gap * (options.size - 1)) / options.size
            Column(verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp)) {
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
                .clip(RoundedCornerShape(Dimens.SubCardRadius))
                .background(panelColor)
                .hideFirstDivider(),
            content = content,
        )
    }
}

/** 选项面板里的第一行说明：[warn] 时琥珀色、前面一个提醒图标；否则是普通说明的颜色。 */
@Composable
internal fun DetailNote(text: String, warn: Boolean = false) {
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
    val shape = RoundedCornerShape(Dimens.SubCardRadius)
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
            .topEdgeSheen(Dimens.SubCardRadius)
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
                onClick = onClick,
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
internal fun Tag(text: String, highlight: Boolean = false) {
    Text(
        text,
        style = UiType.footer(false).copy(fontWeight = if (highlight) FontWeight.SemiBold else FontWeight.Normal),
        color = if (highlight) Palette.Accent else Palette.Text2,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(Dimens.RadiusXs))
            .background(if (highlight) Palette.Tint else Palette.Button)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/** 组里的一行数值：[名称 / 一句话]  [当前值 ›]，整行可点（点了去改）。 */
@Composable
internal fun ValueRow(
    title: String,
    value: String,
    description: String? = null,
    valueColor: Color = Palette.Text,
    monospace: Boolean = false,
    note: String? = null,
    summary: String? = null,
    onClick: () -> Unit,
) {
    if (!settingsMatch(title, summary, description)) return
    SettingsDisclosure(title, description, summary, note, trailing = {
        Text(
            value,
            style = if (monospace) UiType.value(LocalCompact.current) else UiType.option(LocalCompact.current),
            color = valueColor,
            maxLines = 1,
        )
    }) {
        ActionButton("修改", onClick = onClick)
    }
}

/** 组里自由排版的一行（列表、输入框、几个按钮）：和别的行一样的内边距和分隔线。[spacing] 是里面各块之间的距离。 */
@Composable
internal fun GroupRow(modifier: Modifier = Modifier, spacing: Dp = 0.dp, content: @Composable ColumnScope.() -> Unit) {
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
internal fun ExpandableAdvancedSection(
    title: String,
    summary: String? = null,
    badge: Pair<String, BadgeTone>? = null,
    defaultExpanded: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (LocalSettingsQuery.current.isNotBlank() || LocalAdvancedSettings.current) {
        Column(Modifier.fillMaxWidth(), content = content)
        return
    }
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
                    RowTitle(title, Modifier.weight(1f, fill = false), color = Palette.Text2)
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
internal fun RowTitle(text: String, modifier: Modifier = Modifier, color: Color = Palette.Text) {
    Text(text, style = UiType.rowTitle(LocalCompact.current), color = color, modifier = modifier)
}

/** 行里的说明文字。 */
@Composable
internal fun RowDescription(text: String, modifier: Modifier = Modifier, color: Color = Palette.Muted) {
    Text(text, style = UiType.rowDesc(LocalCompact.current), color = color, modifier = modifier)
}

/** 行里的提示：默认琥珀色加粗（要用户注意的）；[warn] 为 false 时是普通说明的样子。可点时扩成整行 ≥48dp 热区。 */
@Composable
internal fun RowNote(text: String, warn: Boolean = true, onClick: (() -> Unit)? = null) {
    val compact = LocalCompact.current
    val style = if (warn) UiType.rowNote(compact) else UiType.rowDesc(compact)
    val color = if (warn) Palette.Warn else Palette.Muted
    if (onClick != null) {
        val shape = RoundedCornerShape(Dimens.ChipRadius)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp)
                .heightIn(min = 48.dp)
                .clip(shape)
                .dpadFocusRing(shape)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(vertical = 8.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(text, style = style, color = color)
        }
    } else {
        Text(
            text,
            style = style,
            color = color,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun SettingsDisclosure(
    title: String,
    description: String?,
    summary: String?,
    note: String?,
    noteWarn: Boolean = true,
    onNoteClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit,
    content: (@Composable () -> Unit)? = null,
) {
    val searching = LocalSettingsQuery.current.isNotBlank()
    var expanded by rememberSaveable(title, searching) { mutableStateOf(searching) }
    val compact = LocalCompact.current
    val canExpand = description != null || summary != null || (note != null && !noteWarn) || content != null
    Column(Modifier.fillMaxWidth().groupDivider()) {
        Row(
            modifier = Modifier.fillMaxWidth().rowPadding(compact),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val header = if (canExpand) {
                Modifier.dpadFocusRing().clickable(role = Role.Button) { expanded = !expanded }
                    .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
            } else Modifier
            Row(
                Modifier.weight(1f).then(header).heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RowTitle(title, Modifier.weight(1f))
                if (canExpand) {
                    Icon(
                        Glyphs.Chevron, null, Modifier.size(18.dp).rotate(if (expanded) 90f else 0f),
                        tint = Palette.Muted,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            trailing()
        }
        if (note != null && noteWarn) {
            Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                RowNote(note, true, onNoteClick)
            }
        }
        AnimatedVisibility(expanded) {
            Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
                listOfNotNull(summary, description).distinct().forEach { RowDescription(it) }
                if (note != null && !noteWarn) RowNote(note, false, onNoteClick)
                content?.invoke()
            }
        }
    }
}

/**
 * 行的名称；有说明时名称后面跟一个「?」：说明平时收起，点「?」在下面展开一块、再点收起（每行各自记）。
 * 「?」自己可点，点它不会触发整行的开关或跳转。[summary] 是名称下面一直显示的一句话。
 */
@Composable
internal fun RowHeader(title: String, help: String?, modifier: Modifier = Modifier, summary: String? = null) {
    var shown by rememberSaveable(help) { mutableStateOf(false) }
    val compact = LocalCompact.current
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RowTitle(title, Modifier.weight(1f, fill = false))
            if (help != null) HelpButton(shown) { shown = !shown }
        }
        if (summary != null) {
            Text(
                summary,
                style = UiType.rowSummary(compact),
                color = Palette.Muted,
                modifier = Modifier.padding(top = if (help != null) 0.dp else 2.dp),
            )
        }
        AnimatedVisibility(
            visible = help != null && shown,
            enter = expandVertically(tween(180)) + fadeIn(tween(160)),
            exit = shrinkVertically(tween(150)) + fadeOut(tween(110)),
        ) {
            if (help != null) {
                RowDescription(
                    help,
                    Modifier
                        .padding(top = 8.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Dimens.RadiusMd))
                        .background(Palette.SegmentBackground)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    color = Palette.Text2,
                )
            }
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
            .size(48.dp)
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

/** 滑动开关：开 = 品牌蓝渐变轨道；关 = 哑光中性灰轨道，支持按 ScreenTier 等比微调。 */
@Composable
internal fun PillSwitch(checked: Boolean, compactOverride: Boolean? = null) {
    val scale = LocalUiScale.current
    val compact = compactOverride ?: LocalCompact.current
    val knob = when {
        compact -> 19.dp
        scale.tier == ScreenTier.LARGE_TABLET -> 26.dp
        else -> 22.dp
    }
    val trackWidth = when {
        compact -> 40.dp
        scale.tier == ScreenTier.LARGE_TABLET -> 52.dp
        else -> 46.dp
    }
    val inset = 3.dp
    val x by animateDpAsState(if (checked) trackWidth - knob - inset else inset, label = "开关圆点")
    val shape = CircleShape
    val trackBg = if (checked) {
        Modifier.background(Brush.linearGradient(listOf(Palette.BrandStart, Palette.BrandPrimary)))
    } else {
        Modifier.background(Palette.SwitchOff)
    }
    Box(
        Modifier
            .size(trackWidth, knob + inset * 2)
            .clip(shape)
            .then(trackBg),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .offset { IntOffset(x.roundToPx(), 0) }
                .size(knob)
                .clip(CircleShape)
                .background(Palette.SwitchKnob),
        )
    }
}

/** 分段选择：哑光内嵌槽 + 物理缓动平移中性滑块（单趟 Layout 零抖动，丝滑顺手）。 */
@Composable
private fun Segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier, fill: Boolean) {
    if (options.isEmpty()) return
    val compact = LocalCompact.current
    val troughShape = RoundedCornerShape(Dimens.RadiusMd)
    val itemShape = RoundedCornerShape(Dimens.RadiusSm)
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
                        .topEdgeSheen(Dimens.RadiusSm)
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
        val heightPx = 48.dp.roundToPx()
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
internal fun Modifier.groupDivider(): Modifier = drawBehind {
    val inset = DIVIDER_INSET.toPx()
    drawRect(Palette.Divider, topLeft = Offset(inset, 0f), size = Size((size.width - inset).coerceAtLeast(0f), 1f))
}

/** 分组框把内容往上挪 1 像素、高度少报 1 像素，加上圆角裁剪，第一行顶上那条分隔线就看不见了。 */
private fun Modifier.hideFirstDivider(): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, (placeable.height - 1).coerceAtLeast(0)) { placeable.place(0, -1) }
}

private val DIVIDER_INSET = 20.dp
