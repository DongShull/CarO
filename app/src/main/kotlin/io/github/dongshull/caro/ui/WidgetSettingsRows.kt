package io.github.dongshull.caro.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

// ------------------------------------------------------------------ 设置页：分组与行（对照原型 v15 玻璃卡片与彩色渐变图标体系）

/** 是否渲染分组卡片上方的小号语义组标题（原型右栏默认开启）。 */
internal val LocalGroupTitles = compositionLocalOf { true }

internal val LocalSettingsQuery = compositionLocalOf { "" }
internal val LocalAdvancedSettings = compositionLocalOf { false }

@Composable
internal fun settingsMatch(vararg terms: String?): Boolean =
    SettingsSearch.matches(LocalSettingsQuery.current, *terms)

@Composable
internal fun settingsMatch(item: SettingsItemSpec?, vararg terms: String?): Boolean =
    SettingsSearch.matchesItem(LocalSettingsQuery.current, item, *terms)

@Composable
internal fun AdvancedSetting(content: @Composable () -> Unit) {
    if (LocalAdvancedSettings.current || LocalSettingsQuery.current.isNotBlank()) content()
}

/** 统一规格的设置行彩色渐变图标方块（尺寸与圆角随 [LocalUiScale] 等比缩放）。 */
@Composable
internal fun SettingRowIcon(
    glyph: ImageVector,
    gradient: TileGradient,
    modifier: Modifier = Modifier,
    active: Boolean = true,
) {
    val scale = LocalUiScale.current
    val size = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 32.dp
        ScreenTier.COMPACT_CAR -> 36.dp
        ScreenTier.STANDARD -> 42.dp
        ScreenTier.LARGE_TABLET -> scale.dp(46f, minDp = 44f, maxDp = 52f)
    }
    val corner = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> Dimens.RadiusSm
        ScreenTier.LARGE_TABLET -> Dimens.RadiusLg
        else -> Dimens.RadiusMd
    }
    GradientIconBadge(
        glyph = glyph,
        gradient = gradient,
        active = active,
        size = size,
        cornerRadius = corner,
        modifier = modifier,
    )
}

@Composable
internal fun SettingRowIcon(
    spec: SettingsItemSpec,
    modifier: Modifier = Modifier,
    active: Boolean = true,
) {
    SettingRowIcon(
        glyph = spec.glyph(),
        gradient = spec.gradient(),
        modifier = modifier,
        active = active,
    )
}

/**
 * 设置页语义分组：上方小号弱化组标题 + 下方玻璃圆角分组卡片（行间 1px 发丝分隔线，首行分隔线自动隐藏）。
 * 当组内所有行均未命中搜索或因条件不渲染时，自动整块折叠为 0 高度不留空白壳。
 */
@Composable
internal fun SettingsGroup(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scale = LocalUiScale.current
    val showHeading = LocalGroupTitles.current && title.isNotBlank()
    val cardRadius = if (scale.tier == ScreenTier.ULTRA_WIDE_SHORT) Dimens.SubCardRadius else Dimens.CardRadius
    val headingBottom = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 4.dp
        ScreenTier.COMPACT_CAR -> 6.dp
        ScreenTier.STANDARD -> 9.dp
        ScreenTier.LARGE_TABLET -> 11.dp
    }
    Layout(
        modifier = modifier.fillMaxWidth(),
        content = {
            if (showHeading) {
                Text(
                    text = title,
                    style = UiType.settingsGroupHeading(scale),
                    color = Palette.Faint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 6.dp, top = 2.dp, bottom = headingBottom),
                )
            } else {
                Spacer(Modifier.height(0.dp))
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .cockpitPanel(RoundedCornerShape(cardRadius))
                    .hideFirstDivider(),
                content = content,
            )
        },
    ) { measurables, constraints ->
        val loose = constraints.copy(minHeight = 0)
        val cardPlaceable = measurables[1].measure(loose)
        if (cardPlaceable.height <= 0) {
            layout(0, 0) {}
        } else {
            val headingPlaceable = if (showHeading) measurables[0].measure(loose) else null
            val headingH = headingPlaceable?.height ?: 0
            val totalWidth = cardPlaceable.width.coerceIn(constraints.minWidth, constraints.maxWidth)
            val totalHeight = (headingH + cardPlaceable.height).coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(totalWidth, totalHeight) {
                headingPlaceable?.placeRelative(0, 0)
                cardPlaceable.placeRelative(0, headingH)
            }
        }
    }
}

/** 组里的一行开关：[彩色渐变图标] [标题 / 一句说明 / 提示] [滑动开关]，整行可点切换，详细说明点「?」平滑展开。 */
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
    iconSpec: SettingsItemSpec? = null,
    iconGlyph: ImageVector? = null,
    iconGradient: TileGradient? = null,
    onCheckedChange: (Boolean) -> Unit,
) {
    if (!settingsMatch(iconSpec, title, summary, description)) return
    val scale = LocalUiScale.current
    val resolvedGlyph = iconGlyph ?: iconSpec?.glyph()
    val resolvedGradient = iconGradient ?: iconSpec?.gradient()
    val inlineSummary = summary?.takeIf { it.isNotBlank() } ?: description?.takeIf { it.length <= 44 }
    val helpDetail = description?.takeIf { it.isNotBlank() && it != inlineSummary }
    var helpExpanded by rememberSaveable(title) { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }

    Column(
        Modifier
            .fillMaxWidth()
            .groupDivider()
            .alpha(if (enabled) 1f else DISABLED_ALPHA),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = rowMinHeight(scale))
                .dpadFocusRing()
                .toggleable(
                    value = checked,
                    interactionSource = interaction,
                    indication = LocalIndication.current,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = onCheckedChange,
                )
                .semantics { contentDescription = title }
                .rowPadding(scale),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(rowGap(scale)),
        ) {
            if (resolvedGlyph != null && resolvedGradient != null) {
                SettingRowIcon(glyph = resolvedGlyph, gradient = resolvedGradient, active = enabled)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = title,
                        style = UiType.settingsRowTitle(scale),
                        color = Palette.Text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (helpDetail != null) {
                        InlineHelpDot(shown = helpExpanded) { helpExpanded = !helpExpanded }
                    }
                }
                if (inlineSummary != null) {
                    Text(
                        text = inlineSummary,
                        style = UiType.settingsRowSub(scale),
                        color = Palette.Muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            PillSwitch(
                checked = checked,
                compactOverride = scale.tier == ScreenTier.ULTRA_WIDE_SHORT || scale.tier == ScreenTier.COMPACT_CAR,
            )
        }
        if (note != null) {
            Box(Modifier.padding(start = noteIndent(scale, resolvedGlyph != null), end = rowHPadding(scale), bottom = 8.dp)) {
                RowNote(note, warn = noteWarn, onClick = onNoteClick)
            }
        }
        val helpAnim = uiAnimationsEnabled()
        AnimatedVisibility(
            visible = helpDetail != null && helpExpanded,
            enter = if (helpAnim) expandVertically(tween(180)) + fadeIn(tween(150)) else EnterTransition.None,
            exit = if (helpAnim) shrinkVertically(tween(150)) + fadeOut(tween(110)) else ExitTransition.None,
        ) {
            if (helpDetail != null) {
                HelpDetailBox(
                    text = helpDetail,
                    modifier = Modifier.padding(
                        start = noteIndent(scale, resolvedGlyph != null),
                        end = rowHPadding(scale),
                        bottom = 12.dp,
                    ),
                )
            }
        }
    }
}

/**
 * 组里的一行分段选择：[彩色渐变图标] [标题 / 一句说明] [分段选择]。
 * 宽度充裕且选项简洁时直接摆在右侧（对照原型 `.seg`）；空间不足或选项较长时自动折到下方铺满。
 */
@Composable
internal fun ChoiceRow(
    title: String,
    options: List<String>,
    selected: Int,
    description: String? = null,
    note: String? = null,
    summary: String? = null,
    iconSpec: SettingsItemSpec? = null,
    iconGlyph: ImageVector? = null,
    iconGradient: TileGradient? = null,
    onSelect: (Int) -> Unit,
) {
    if (!settingsMatch(iconSpec, title, summary, description, *options.toTypedArray())) return
    val scale = LocalUiScale.current
    val resolvedGlyph = iconGlyph ?: iconSpec?.glyph()
    val resolvedGradient = iconGradient ?: iconSpec?.gradient()
    val inlineSummary = summary?.takeIf { it.isNotBlank() } ?: description?.takeIf { it.length <= 44 }
    val helpDetail = description?.takeIf { it.isNotBlank() && it != inlineSummary }
    var helpExpanded by rememberSaveable(title) { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxWidth()
            .groupDivider()
            .rowPadding(scale),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val estSegWidth = estimateSegmentedWidthDp(options, scale)
            val iconAndGap = if (resolvedGlyph != null) 56f else 0f
            val minTitleArea = when (scale.tier) {
                ScreenTier.ULTRA_WIDE_SHORT -> 160f
                ScreenTier.COMPACT_CAR -> 180f
                else -> 210f
            }
            val inline = options.size in 1..4 && (maxWidth.value - iconAndGap - estSegWidth >= minTitleArea)

            if (inline) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = rowMinHeight(scale) - 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(rowGap(scale)),
                ) {
                    if (resolvedGlyph != null && resolvedGradient != null) {
                        SettingRowIcon(glyph = resolvedGlyph, gradient = resolvedGradient)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = title,
                                style = UiType.settingsRowTitle(scale),
                                color = Palette.Text,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (helpDetail != null) {
                                InlineHelpDot(shown = helpExpanded) { helpExpanded = !helpExpanded }
                            }
                        }
                        if (inlineSummary != null) {
                            Text(
                                text = inlineSummary,
                                style = UiType.settingsRowSub(scale),
                                color = Palette.Muted,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Segmented(options = options, selected = selected, onSelect = onSelect, modifier = Modifier, fill = false)
                }
            } else {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(rowGap(scale)),
                    ) {
                        if (resolvedGlyph != null && resolvedGradient != null) {
                            SettingRowIcon(glyph = resolvedGlyph, gradient = resolvedGradient)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = title,
                                    style = UiType.settingsRowTitle(scale),
                                    color = Palette.Text,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (helpDetail != null) {
                                    InlineHelpDot(shown = helpExpanded) { helpExpanded = !helpExpanded }
                                }
                            }
                            if (inlineSummary != null) {
                                Text(
                                    text = inlineSummary,
                                    style = UiType.settingsRowSub(scale),
                                    color = Palette.Muted,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    Segmented(
                        options = options,
                        selected = selected,
                        onSelect = onSelect,
                        modifier = Modifier.fillMaxWidth(),
                        fill = true,
                    )
                }
            }
        }
        if (note != null) {
            Box(Modifier.padding(top = 4.dp)) { RowNote(note, warn = true) }
        }
        val choiceHelpAnim = uiAnimationsEnabled()
        AnimatedVisibility(
            visible = helpDetail != null && helpExpanded,
            enter = if (choiceHelpAnim) expandVertically(tween(180)) + fadeIn(tween(150)) else EnterTransition.None,
            exit = if (choiceHelpAnim) shrinkVertically(tween(150)) + fadeOut(tween(110)) else ExitTransition.None,
        ) {
            if (helpDetail != null) {
                HelpDetailBox(text = helpDetail, modifier = Modifier.padding(top = 8.dp))
            }
        }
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
 * 组里的一行展开式大选项：默认态对齐原型 `[彩色图标] [标题 / 说明] [当前值 ›]`；
 * 点行展开并排选项卡片 + 选中卡片下方尖角子面板（[detail]）。搜索时自动展开以透出子项。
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
    iconSpec: SettingsItemSpec? = null,
    iconGlyph: ImageVector? = null,
    iconGradient: TileGradient? = null,
    detailSearchTerms: List<String> = emptyList(),
    detail: (Int) -> (@Composable ColumnScope.() -> Unit)? = { null },
    onSelect: (Int) -> Unit,
) {
    val searchableTerms = options.flatMap { listOf(it.title, it.text) } + detailSearchTerms
    if (!settingsMatch(iconSpec, title, summary, description, *searchableTerms.toTypedArray())) {
        return
    }
    val scale = LocalUiScale.current
    val searching = LocalSettingsQuery.current.isNotBlank()
    var expanded by rememberSaveable(title, searching) { mutableStateOf(searching) }
    val resolvedGlyph = iconGlyph ?: iconSpec?.glyph()
    val resolvedGradient = iconGradient ?: iconSpec?.gradient()
    val inlineSummary = summary?.takeIf { it.isNotBlank() } ?: description?.takeIf { it.length <= 44 }
    val valueText = currentValue ?: options.getOrNull(selected)?.title.orEmpty()
    val chevronRotation = uiAnimateFloat(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(180),
        label = "card_choice_chevron",
    )
    val stateDesc = stringResource(if (expanded) R.string.settings_row_expanded else R.string.settings_row_collapsed)

    Column(Modifier.fillMaxWidth().groupDivider()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = rowMinHeight(scale))
                .dpadFocusRing()
                .clickable(role = Role.Button) { expanded = !expanded }
                .semantics { stateDescription = stateDesc }
                .rowPadding(scale),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(rowGap(scale)),
        ) {
            if (resolvedGlyph != null && resolvedGradient != null) {
                SettingRowIcon(glyph = resolvedGlyph, gradient = resolvedGradient)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = UiType.settingsRowTitle(scale),
                    color = Palette.Text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (inlineSummary != null) {
                    Text(
                        text = inlineSummary,
                        style = UiType.settingsRowSub(scale),
                        color = Palette.Muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = valueText,
                    style = UiType.settingsRowSub(scale).copy(
                        fontSize = scale.sp(1.18f, minSp = 12f, maxSp = 16.5f),
                        fontWeight = FontWeight.Medium,
                    ),
                    color = Palette.Text2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = Glyphs.Chevron,
                    contentDescription = null,
                    tint = Palette.Muted,
                    modifier = Modifier.size(18.dp).rotate(chevronRotation),
                )
            }
        }
        if (note != null) {
            Box(Modifier.padding(start = noteIndent(scale, resolvedGlyph != null), end = rowHPadding(scale), bottom = 6.dp)) {
                RowNote(note, warn = true)
            }
        }
        val cardAnim = uiAnimationsEnabled()
        AnimatedVisibility(
            visible = expanded,
            enter = if (cardAnim) expandVertically(tween(200)) + fadeIn(tween(160)) else EnterTransition.None,
            exit = if (cardAnim) shrinkVertically(tween(180)) + fadeOut(tween(120)) else ExitTransition.None,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = rowHPadding(scale), end = rowHPadding(scale), bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (description != null && description != inlineSummary) {
                    RowDescription(description)
                }
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val across = maxWidth >= CARD_CHOICE_ACROSS_MIN
                    val gap = 12.dp
                    val cardWidth = (maxWidth - gap * (options.size - 1)) / options.size
                    Column {
                        val cards: @Composable (Modifier) -> Unit = { cardModifier ->
                            options.forEachIndexed { index, option ->
                                OptionCard(option, index == selected, cardModifier) { onSelect(index) }
                            }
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
                        val caretTarget = if (across) cardWidth * (selected + 0.5f) + gap * selected else CARET_HALF_WIDTH + 24.dp
                        val caretX = uiAnimateDp(caretTarget, label = "选项面板尖角")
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
                                if (cardAnim) {
                                    fadeIn(tween(DETAIL_FADE_IN_MS, delayMillis = DETAIL_FADE_OUT_MS)) togetherWith
                                        fadeOut(tween(DETAIL_FADE_OUT_MS)) using SizeTransform(clip = true)
                                } else {
                                    EnterTransition.None togetherWith ExitTransition.None
                                }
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
}

private val CARD_CHOICE_ACROSS_MIN = 500.dp
private val CARET_HALF_WIDTH = 9.dp
private val CARET_HEIGHT = 8.dp
private const val DETAIL_FADE_IN_MS = 180
private const val DETAIL_FADE_OUT_MS = 90
private const val DETAIL_SETTLE_MS = 420L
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
    val scale = LocalUiScale.current
    Row(
        Modifier
            .fillMaxWidth()
            .groupDivider()
            .rowPadding(scale),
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
    val bgColor = uiAnimateColor(
        targetValue = if (selected) Palette.TileActive else Palette.CardElevated,
        durationMillis = 160,
        label = "option_bg",
    )
    val borderColor = uiAnimateColor(
        targetValue = if (selected) Palette.Accent else Palette.CardBorder,
        durationMillis = 160,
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

/** 组里的一行数值：[彩色渐变图标] [标题 / 一句说明] [当前值 ›]，整行可点直接触发操作。 */
@Composable
internal fun ValueRow(
    title: String,
    value: String,
    description: String? = null,
    valueColor: Color = Palette.Text2,
    monospace: Boolean = false,
    note: String? = null,
    summary: String? = null,
    iconSpec: SettingsItemSpec? = null,
    iconGlyph: ImageVector? = null,
    iconGradient: TileGradient? = null,
    onClick: () -> Unit,
) {
    if (!settingsMatch(iconSpec, title, summary, description, value)) return
    val scale = LocalUiScale.current
    val resolvedGlyph = iconGlyph ?: iconSpec?.glyph()
    val resolvedGradient = iconGradient ?: iconSpec?.gradient()
    val inlineSummary = summary?.takeIf { it.isNotBlank() } ?: description?.takeIf { it.length <= 44 }
    val helpDetail = description?.takeIf { it.isNotBlank() && it != inlineSummary }
    var helpExpanded by rememberSaveable(title) { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth().groupDivider()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = rowMinHeight(scale))
                .dpadFocusRing()
                .clickable(role = Role.Button, onClick = onClick)
                .rowPadding(scale),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(rowGap(scale)),
        ) {
            if (resolvedGlyph != null && resolvedGradient != null) {
                SettingRowIcon(glyph = resolvedGlyph, gradient = resolvedGradient)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = title,
                        style = UiType.settingsRowTitle(scale),
                        color = Palette.Text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (helpDetail != null) {
                        InlineHelpDot(shown = helpExpanded) { helpExpanded = !helpExpanded }
                    }
                }
                if (inlineSummary != null) {
                    Text(
                        text = inlineSummary,
                        style = UiType.settingsRowSub(scale),
                        color = Palette.Muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = value,
                    style = if (monospace) {
                        UiType.value(LocalCompact.current)
                    } else {
                        UiType.settingsRowSub(scale).copy(
                            fontSize = scale.sp(1.18f, minSp = 12f, maxSp = 16.5f),
                            fontWeight = FontWeight.Medium,
                        )
                    },
                    color = valueColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = Glyphs.Chevron,
                    contentDescription = null,
                    tint = Palette.Muted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (note != null) {
            Box(Modifier.padding(start = noteIndent(scale, resolvedGlyph != null), end = rowHPadding(scale), bottom = 6.dp)) {
                RowNote(note, warn = true)
            }
        }
        val helpAnim = uiAnimationsEnabled()
        AnimatedVisibility(
            visible = helpDetail != null && helpExpanded,
            enter = if (helpAnim) expandVertically(tween(180)) + fadeIn(tween(150)) else EnterTransition.None,
            exit = if (helpAnim) shrinkVertically(tween(150)) + fadeOut(tween(110)) else ExitTransition.None,
        ) {
            if (helpDetail != null) {
                HelpDetailBox(
                    text = helpDetail,
                    modifier = Modifier.padding(
                        start = noteIndent(scale, resolvedGlyph != null),
                        end = rowHPadding(scale),
                        bottom = 12.dp,
                    ),
                )
            }
        }
    }
}

/** 组里的一行操作项：[彩色渐变图标] [标题 (+可选状态徽章) / 一句说明] [操作按钮]。 */
@Composable
internal fun ActionSettingRow(
    title: String,
    summary: String? = null,
    actionText: String,
    iconSpec: SettingsItemSpec,
    actionKind: ActionKind = ActionKind.NORMAL,
    enabled: Boolean = true,
    badge: Pair<String, BadgeTone>? = null,
    summaryColor: Color = Palette.Muted,
    note: String? = null,
    noteWarn: Boolean = false,
    extraSearchTerms: Array<String> = emptyArray(),
    onClick: () -> Unit,
) {
    if (!settingsMatch(iconSpec, title, summary, actionText, *extraSearchTerms)) return
    val scale = LocalUiScale.current
    Column(Modifier.fillMaxWidth().groupDivider()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = rowMinHeight(scale))
                .rowPadding(scale),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(rowGap(scale)),
        ) {
            SettingRowIcon(spec = iconSpec, active = enabled)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        style = UiType.settingsRowTitle(scale),
                        color = Palette.Text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (badge != null) {
                        StatusBadge(badge.first, badge.second)
                    }
                }
                if (!summary.isNullOrBlank()) {
                    Text(
                        text = summary,
                        style = UiType.settingsRowSub(scale),
                        color = summaryColor,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            ActionButton(
                text = actionText,
                kind = actionKind,
                enabled = enabled,
                onClick = onClick,
            )
        }
        if (!note.isNullOrBlank()) {
            Box(Modifier.padding(start = noteIndent(scale, hasIcon = true), end = rowHPadding(scale), bottom = 8.dp)) {
                RowNote(note, warn = noteWarn)
            }
        }
    }
}

/** 带左侧彩色渐变图标方块的自由排版行（用于滑杆、声道芯片、ADB/哨兵/多设备列表等复合控件）。 */
@Composable
internal fun IconGroupRow(
    iconSpec: SettingsItemSpec,
    modifier: Modifier = Modifier,
    spacing: Dp = 6.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scale = LocalUiScale.current
    Row(
        modifier
            .fillMaxWidth()
            .groupDivider()
            .rowPadding(scale),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(rowGap(scale)),
    ) {
        SettingRowIcon(spec = iconSpec, modifier = Modifier.padding(top = 2.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(spacing),
            content = content,
        )
    }
}

/** 组里自由排版的一行（列表、输入框、几个按钮）：和别的行一样的内边距和分隔线。 */
@Composable
internal fun GroupRow(modifier: Modifier = Modifier, spacing: Dp = 0.dp, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .groupDivider()
            .rowPadding(LocalUiScale.current),
        verticalArrangement = Arrangement.spacedBy(spacing),
        content = content,
    )
}

/**
 * 可折叠的高级选项区：平时只露出一行图标/标题/摘要与折叠箭头，减少普通用户面对的参数选择；
 * 点击后平滑展开内部设置项，所有功能完整保留。支持触屏与遥控器/方向键焦点。
 */
@Composable
internal fun ExpandableAdvancedSection(
    title: String,
    summary: String? = null,
    badge: Pair<String, BadgeTone>? = null,
    defaultExpanded: Boolean = false,
    iconSpec: SettingsItemSpec? = null,
    iconGlyph: ImageVector? = null,
    iconGradient: TileGradient? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (LocalSettingsQuery.current.isNotBlank() || LocalAdvancedSettings.current) {
        Column(Modifier.fillMaxWidth(), content = content)
        return
    }
    var expanded by rememberSaveable(title) { mutableStateOf(defaultExpanded) }
    val scale = LocalUiScale.current
    val resolvedGlyph = iconGlyph ?: iconSpec?.glyph()
    val resolvedGradient = iconGradient ?: iconSpec?.gradient()
    val interactionSource = remember { MutableInteractionSource() }
    val chevronRotation = uiAnimateFloat(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(180),
        label = "advanced_chevron",
    )
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = rowMinHeight(scale))
                .groupDivider()
                .dpadFocusRing()
                .clickable(
                    interactionSource = interactionSource,
                    indication = LocalIndication.current,
                    role = Role.Button,
                ) { expanded = !expanded }
                .rowPadding(scale),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(rowGap(scale)),
        ) {
            if (resolvedGlyph != null && resolvedGradient != null) {
                SettingRowIcon(glyph = resolvedGlyph, gradient = resolvedGradient)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        style = UiType.settingsRowTitle(scale),
                        color = Palette.Text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (badge != null) {
                        StatusBadge(badge.first, badge.second)
                    }
                }
                if (!summary.isNullOrBlank()) {
                    Text(
                        summary,
                        style = UiType.settingsRowSub(scale),
                        color = Palette.Muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Icon(
                Glyphs.Chevron,
                contentDescription = stringResource(if (expanded) R.string.settings_advanced_collapse else R.string.settings_advanced_expand),
                tint = Palette.Muted,
                modifier = Modifier
                    .size(18.dp)
                    .rotate(chevronRotation),
            )
        }
        val advAnim = uiAnimationsEnabled()
        AnimatedVisibility(
            visible = expanded,
            enter = if (advAnim) expandVertically(tween(200)) + fadeIn(tween(180)) else EnterTransition.None,
            exit = if (advAnim) shrinkVertically(tween(180)) + fadeOut(tween(120)) else ExitTransition.None,
        ) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

/** 行里的小标题（名称那一级）。 */
@Composable
internal fun RowTitle(text: String, modifier: Modifier = Modifier, color: Color = Palette.Text) {
    Text(text, style = UiType.settingsRowTitle(LocalUiScale.current), color = color, modifier = modifier)
}

/** 行里的说明文字。 */
@Composable
internal fun RowDescription(text: String, modifier: Modifier = Modifier, color: Color = Palette.Muted) {
    Text(text, style = UiType.settingsRowSub(LocalUiScale.current), color = color, modifier = modifier)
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
private fun HelpDetailBox(text: String, modifier: Modifier = Modifier) {
    RowDescription(
        text = text,
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Dimens.RadiusMd))
            .background(Palette.SegmentBackground)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        color = Palette.Text2,
    )
}

/**
 * 行的名称；有说明时名称后面跟一个「?」：说明平时收起，点「?」在下面展开一块、再点收起（每行各自记）。
 */
@Composable
internal fun RowHeader(title: String, help: String?, modifier: Modifier = Modifier, summary: String? = null) {
    var shown by rememberSaveable(help) { mutableStateOf(false) }
    val scale = LocalUiScale.current
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            RowTitle(title, Modifier.weight(1f, fill = false))
            if (help != null) InlineHelpDot(shown) { shown = !shown }
        }
        if (summary != null) {
            Text(
                summary,
                style = UiType.settingsRowSub(scale),
                color = Palette.Muted,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        val rowHelpAnim = uiAnimationsEnabled()
        AnimatedVisibility(
            visible = help != null && shown,
            enter = if (rowHelpAnim) expandVertically(tween(180)) + fadeIn(tween(160)) else EnterTransition.None,
            exit = if (rowHelpAnim) shrinkVertically(tween(150)) + fadeOut(tween(110)) else ExitTransition.None,
        ) {
            if (help != null) {
                HelpDetailBox(help, Modifier.padding(top = 8.dp))
            }
        }
    }
}

/** 标题旁低调小巧的「?」帮助按钮（视觉 20dp 圆点、点击区 34dp 不挤占行高）。 */
@Composable
private fun InlineHelpDot(shown: Boolean, onClick: () -> Unit) {
    val label = stringResource(R.string.row_help)
    val state = stringResource(if (shown) R.string.row_help_shown else R.string.row_help_hidden)
    Box(
        Modifier
            .size(32.dp)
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
                .size(18.dp)
                .clip(CircleShape)
                .background(if (shown) Palette.Tint else Palette.Button),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "?",
                style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold, lineHeight = UiType.footer(true).fontSize),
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
    val x = uiAnimateDp(if (checked) trackWidth - knob - inset else inset, label = "开关圆点")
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

/** 分段选择（对照原型 `.seg`）：柔和底槽 + 品牌蓝渐变物理缓动滑块，纯白选中字。 */
@Composable
internal fun Segmented(
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier,
    fill: Boolean,
) {
    if (options.isEmpty()) return
    val scale = LocalUiScale.current
    val compact = LocalCompact.current
    val troughShape = RoundedCornerShape(Dimens.RadiusMd)
    val itemShape = RoundedCornerShape(Dimens.RadiusSm)
    val hasSelection = selected in options.indices
    val slideIndex = uiAnimateFloat(
        targetValue = if (hasSelection) selected.toFloat() else 0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "segment_slide",
    )
    val segHeight = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 34.dp
        ScreenTier.COMPACT_CAR -> 38.dp
        ScreenTier.STANDARD -> 42.dp
        ScreenTier.LARGE_TABLET -> 46.dp
    }
    val minSlot = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 48.dp
        ScreenTier.COMPACT_CAR -> 56.dp
        ScreenTier.STANDARD -> 64.dp
        ScreenTier.LARGE_TABLET -> 76.dp
    }
    val itemFont = UiType.option(compact).copy(
        fontSize = scale.sp(1.12f, minSp = 11.5f, maxSp = 16f),
    )

    Layout(
        modifier = modifier
            .clip(troughShape)
            .background(Palette.SegmentBackground)
            .border(0.75.dp, Palette.CardBorder, troughShape)
            .padding(3.dp)
            .selectableGroup(),
        content = {
            if (hasSelection) {
                Box(
                    Modifier
                        .clip(itemShape)
                        .background(Brush.linearGradient(listOf(Palette.BrandStart, Palette.BrandPrimary)))
                        .topEdgeSheen(Dimens.RadiusSm),
                )
            }
            options.forEachIndexed { index, label ->
                val on = index == selected
                val textColor = uiAnimateColor(
                    targetValue = if (on) Palette.OnAccent else Palette.Muted,
                    durationMillis = 160,
                    label = "segment_text",
                )
                Box(
                    Modifier
                        .clip(itemShape)
                        .dpadFocusRing(itemShape)
                        .selectable(selected = on, role = Role.RadioButton) { onSelect(index) }
                        .padding(horizontal = if (scale.tier == ScreenTier.ULTRA_WIDE_SHORT) 8.dp else 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        style = itemFont.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium),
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
        val minSlotPx = minSlot.roundToPx()
        val heightPx = segHeight.roundToPx()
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

private fun estimateSegmentedWidthDp(options: List<String>, scale: UiScale): Float {
    if (options.isEmpty()) return 0f
    val charPx = 13.5f * scale.factor
    val asciiPx = 8f * scale.factor
    val padH = if (scale.tier == ScreenTier.ULTRA_WIDE_SHORT) 18f else 26f
    val minSlot = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 50f
        ScreenTier.COMPACT_CAR -> 58f
        ScreenTier.STANDARD -> 66f
        ScreenTier.LARGE_TABLET -> 78f
    }
    val slot = options.maxOf { label ->
        var w = padH
        for (ch in label) w += if (ch.code <= 127) asciiPx else charPx
        w.coerceAtLeast(minSlot)
    }
    return slot * options.size + (options.size - 1) * 2f + 10f
}

private fun rowHPadding(scale: UiScale): Dp = when (scale.tier) {
    ScreenTier.ULTRA_WIDE_SHORT -> 14.dp
    ScreenTier.COMPACT_CAR -> 16.dp
    ScreenTier.STANDARD -> 20.dp
    ScreenTier.LARGE_TABLET -> 24.dp
}

private fun rowVPadding(scale: UiScale): Dp = when (scale.tier) {
    ScreenTier.ULTRA_WIDE_SHORT -> 8.dp
    ScreenTier.COMPACT_CAR -> 11.dp
    ScreenTier.STANDARD -> 14.dp
    ScreenTier.LARGE_TABLET -> 17.dp
}

private fun rowMinHeight(scale: UiScale): Dp = when (scale.tier) {
    ScreenTier.ULTRA_WIDE_SHORT -> 48.dp
    ScreenTier.COMPACT_CAR -> 56.dp
    ScreenTier.STANDARD -> 66.dp
    ScreenTier.LARGE_TABLET -> 76.dp
}

private fun rowGap(scale: UiScale): Dp = when (scale.tier) {
    ScreenTier.ULTRA_WIDE_SHORT -> 10.dp
    ScreenTier.COMPACT_CAR -> 12.dp
    ScreenTier.STANDARD -> 14.dp
    ScreenTier.LARGE_TABLET -> 16.dp
}

private fun noteIndent(scale: UiScale, hasIcon: Boolean): Dp {
    if (!hasIcon) return rowHPadding(scale)
    val iconW = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 32.dp
        ScreenTier.COMPACT_CAR -> 36.dp
        ScreenTier.STANDARD -> 42.dp
        ScreenTier.LARGE_TABLET -> scale.dp(46f, minDp = 44f, maxDp = 52f)
    }
    return rowHPadding(scale) + iconW + rowGap(scale)
}

private fun Modifier.rowPadding(scale: UiScale): Modifier =
    padding(horizontal = rowHPadding(scale), vertical = rowVPadding(scale))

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
