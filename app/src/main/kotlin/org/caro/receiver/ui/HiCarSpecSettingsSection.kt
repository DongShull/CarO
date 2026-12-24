package org.caro.receiver.ui

import org.caro.receiver.core.dmsdp.ModemProbe
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.caro.receiver.hicar.HiCarCapabilityRegistry
import org.caro.receiver.hicar.HiCarCapabilityRegistry.Availability
import org.caro.receiver.diagnostics.DiagnosticsLogPipeline
import org.caro.receiver.platform.log.Log
import org.caro.receiver.settings.AppSettings

private enum class SpecTab(val label: String) {
    SUPPORTED("已对接"),
    UNSUPPORTED("未支持"),
    ALL("全部"),
}

private data class SpecSection(
    val title: String,
    val entries: List<HiCarCapabilityRegistry.Entry>,
)

private val CORE_CONTROL_TYPES = listOf(506, 501, 502, 2, 503, 504, 523, 505, 509, 550)
private val METADATA_TYPES = listOf(514, 515, 516, 517, 530, 531, 555, 556)
private val SESSION_AUX_TYPES = listOf(508, 511, 518, 519, 521, 522, 528, 529, 532, 533, 535, 537, 542, 545, 546)
private val INTEGRATED_TYPE_SET = (CORE_CONTROL_TYPES + METADATA_TYPES + SESSION_AUX_TYPES).toSet()
private val HANDSHAKE_TYPES = setOf(506, 501, 502)

internal fun isIntegratedHiCarEntry(entry: HiCarCapabilityRegistry.Entry): Boolean =
    entry.type in INTEGRATED_TYPE_SET || entry.state == Availability.AVAILABLE

private fun buildSections(
    entries: List<HiCarCapabilityRegistry.Entry>,
    tab: SpecTab,
): List<SpecSection> {
    val byType = entries.associateBy { it.type }
    return when (tab) {
        SpecTab.SUPPORTED -> {
            val core = CORE_CONTROL_TYPES.mapNotNull { byType[it] }
            val metadata = METADATA_TYPES.mapNotNull { byType[it] }
            val session = SESSION_AUX_TYPES.mapNotNull { byType[it] }
            val dynamicExtras = entries.filter { it.type !in INTEGRATED_TYPE_SET && it.state == Availability.AVAILABLE }
            listOfNotNull(
                core.takeIf { it.isNotEmpty() }?.let { SpecSection("常用控制与联动（${it.size}）", it) },
                metadata.takeIf { it.isNotEmpty() }?.let { SpecSection("元数据与仪表同步（${it.size}）", it) },
                (session + dynamicExtras).takeIf { it.isNotEmpty() }?.let { SpecSection("会话与状态辅助（${it.size}）", it) },
            )
        }
        SpecTab.UNSUPPORTED -> {
            val unsupported = entries.filterNot(::isIntegratedHiCarEntry)
            val missingSignal = unsupported.filter { it.state == Availability.MISSING_VEHICLE_SIGNAL }
            val policyOrReserved = unsupported.filter { it.state != Availability.MISSING_VEHICLE_SIGNAL }
            listOfNotNull(
                missingSignal.takeIf { it.isNotEmpty() }?.let { SpecSection("车机未提供信号（${it.size}）", it) },
                policyOrReserved.takeIf { it.isNotEmpty() }?.let { SpecSection("投屏形态不适用 / 官方预留（${it.size}）", it) },
            )
        }
        SpecTab.ALL -> listOf(SpecSection("全部官方接口（${entries.size}）", entries))
    }
}

/**
 * 设置页「华为 HiCar 规范」：
 * - 顶部精简概览 + 三段式筛选（已对接 / 未支持 / 全部）+ 已拔出快捷恢复栏；
 * - 每项默认收起为两行清晰条目，右侧常驻可点击/左右拖拉的热插拔插头控件；
 * - 点按条目平滑展开：实时 5 步链路时间轴、简洁说明、502 高级车标入口，以及二级折叠的协议字段详情。
 */
@Composable
internal fun HiCarSpecSettingsSection(settings: AppSettings) {
    val entries by HiCarCapabilityRegistry.entries.collectAsState()
    val compact = LocalCompact.current
    val redact by AppSettings.observeRedactLogs(LocalContext.current).collectAsState()
    var selectedTab by remember { mutableStateOf(SpecTab.SUPPORTED) }
    var expandedTypes by remember { mutableStateOf(setOf<Int>()) }

    val supportedCount = remember(entries) { entries.count(::isIntegratedHiCarEntry) }
    val unsupportedCount = entries.size - supportedCount
    val activeCount = remember(entries) { entries.count { it.state == Availability.AVAILABLE } }
    val waitingCount = remember(entries) { entries.count { it.state == Availability.WAITING } }
    val unpluggedEntries = remember(entries) { entries.filter { !it.plugged } }
    val sections = remember(entries, selectedTab) { buildSections(entries, selectedTab) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 16.dp),
    ) {
        HiCarSpecOverviewCard(
            totalCount = entries.size,
            supportedCount = supportedCount,
            unsupportedCount = unsupportedCount,
            activeCount = activeCount,
            waitingCount = waitingCount,
            unpluggedEntries = unpluggedEntries,
            redact = redact,
            selectedTab = selectedTab,
            compact = compact,
            onSelectTab = { next ->
                Log.i("CarO-HiCarCaps", "[点击] 华为HiCar规范筛选：${next.label}")
                selectedTab = next
            },
            onPlugAll = { HiCarCapabilityRegistry.plugAll() },
        )

        CompositionLocalProvider(LocalGroupTitles provides true) {
            sections.forEach { section ->
                SettingsGroup(section.title) {
                    section.entries.forEach { entry ->
                        val expanded = entry.type in expandedTypes
                        HiCarSpecItemRow(
                            entry = entry,
                            settings = settings,
                            redact = redact,
                            compact = compact,
                            expanded = expanded,
                            onToggleExpand = {
                                expandedTypes = if (expanded) expandedTypes - entry.type else expandedTypes + entry.type
                            },
                            onSetPlugged = { plugged ->
                                HiCarCapabilityRegistry.setPlugged(entry.type, plugged)
                            },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HiCarSpecOverviewCard(
    totalCount: Int,
    supportedCount: Int,
    unsupportedCount: Int,
    activeCount: Int,
    waitingCount: Int,
    unpluggedEntries: List<HiCarCapabilityRegistry.Entry>,
    redact: Boolean,
    selectedTab: SpecTab,
    compact: Boolean,
    onSelectTab: (SpecTab) -> Unit,
    onPlugAll: () -> Unit,
) {
    SettingsGroup("接口热插拔控制台") {
        GroupRow(spacing = if (compact) 10.dp else 12.dp) {
            RowHeader(
                title = "热插拔控制台",
                summary = "点按或右拉插头可立即断开通道，点条目展开链路与规则",
                help = "每一项均配独立热插拔插头：点击或向右拉出即可断开，断开后 CarO 即使拿到车机数据也不传给手机（例如拔出 506 可解除行车锁带 P 标应用）。\n" +
                    "展开条目可查看实时 5 步链路（原始 → 翻译 → 插拔 → 发送 → 回包）与官方协议字段。数据脱敏跟随「诊断」页眼睛开关（当前${if (redact) "已脱敏" else "原始值"}）。",
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatChip(label = "可用", count = activeCount, tone = BadgeTone.POSITIVE, compact = compact)
                StatChip(label = "待连", count = waitingCount, tone = BadgeTone.ACCENT, compact = compact)
                StatChip(
                    label = "已拔出",
                    count = unpluggedEntries.size,
                    tone = if (unpluggedEntries.isNotEmpty()) BadgeTone.WARN else BadgeTone.NEUTRAL,
                    compact = compact,
                )
                StatChip(label = "未支持", count = unsupportedCount, tone = BadgeTone.NEUTRAL, compact = compact)
            }

            SpecFilterBar(
                tabs = listOf(
                    SpecTab.SUPPORTED to "已对接 ($supportedCount)",
                    SpecTab.UNSUPPORTED to "未支持 ($unsupportedCount)",
                    SpecTab.ALL to "全部 ($totalCount)",
                ),
                selected = selectedTab,
                compact = compact,
                onSelect = onSelectTab,
            )

            AnimatedVisibility(
                visible = unpluggedEntries.isNotEmpty(),
                enter = expandVertically(tween(180)) + fadeIn(tween(150)),
                exit = shrinkVertically(tween(160)) + fadeOut(tween(110)),
            ) {
                val preview = remember(unpluggedEntries) {
                    val shown = unpluggedEntries.take(3).joinToString("、") {
                        if (unpluggedEntries.size == 1) "${it.type} ${it.title}" else "${it.type}"
                    }
                    if (unpluggedEntries.size > 3) "$shown 等 ${unpluggedEntries.size} 项" else shown
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Palette.WarnBackground)
                        .border(1.dp, Palette.WarnBorder, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(Palette.Warn),
                    )
                    Text(
                        text = "已拔出：$preview",
                        style = UiType.rowSummary(compact).copy(fontWeight = FontWeight.Medium),
                        color = Palette.Warn,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    ActionButton(
                        text = "全部插通",
                        kind = ActionKind.PRIMARY,
                        onClick = onPlugAll,
                    )
                }
            }
        }
    }
}

@Composable
private fun StatChip(
    label: String,
    count: Int,
    tone: BadgeTone,
    compact: Boolean,
) {
    val (bg, dot, fg) = when (tone) {
        BadgeTone.POSITIVE -> Triple(Palette.PositiveBackground, Palette.Positive, Palette.Positive)
        BadgeTone.ACCENT -> Triple(Palette.Tint, Palette.Accent, Palette.Accent)
        BadgeTone.WARN -> Triple(Palette.WarnBackground, Palette.Warn, Palette.Warn)
        BadgeTone.NEUTRAL -> Triple(Palette.CardElevated, Palette.Muted, Palette.Text2)
    }
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 4.dp),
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
            text = "$label $count",
            style = UiType.footer(compact).copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
        )
    }
}

/** 三段式筛选条：与设置页分段器同套哑光槽 + 平滑弹簧滑块。 */
@Composable
private fun SpecFilterBar(
    tabs: List<Pair<SpecTab, String>>,
    selected: SpecTab,
    compact: Boolean,
    onSelect: (SpecTab) -> Unit,
) {
    val selectedIndex = tabs.indexOfFirst { it.first == selected }.coerceAtLeast(0)
    val slideIndex by animateFloatAsState(
        targetValue = selectedIndex.toFloat(),
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "spec_filter_slide",
    )
    val troughShape = RoundedCornerShape(12.dp)
    val itemShape = RoundedCornerShape(9.dp)
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(if (compact) 38.dp else 42.dp)
            .clip(troughShape)
            .background(Palette.SegmentBackground)
            .padding(3.dp)
            .selectableGroup(),
    ) {
        val slotWidth = maxWidth / tabs.size
        Box(
            modifier = Modifier
                .offset(x = slotWidth * slideIndex)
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
            tabs.forEach { (tab, label) ->
                val isSelected = tab == selected
                val textColor by animateColorAsState(
                    targetValue = if (isSelected) Palette.Text else Palette.Muted,
                    animationSpec = tween(160),
                    label = "spec_filter_text",
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(itemShape)
                        .dpadFocusRing(itemShape)
                        .selectable(
                            selected = isSelected,
                            role = Role.Tab,
                            onClick = { onSelect(tab) },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = UiType.option(compact).copy(
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = textColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

/**
 * 拟物化「热插拔」通断控件：
 * - 点击：立即在「已插通」与「已拔出」之间切换，带触觉反馈与机械弹簧插拔动效；
 * - 横向拖拽：向右拉出即拔出断开，向左推进即插上连通，插头与插针实时跟随手指位移；
 * - 方向键：左键插上、右键拔出、确认键切换。
 */
@Composable
private fun HotPlugControl(
    type: Int,
    plugged: Boolean,
    compact: Boolean,
    onSetPlugged: (Boolean) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val dragRangePx = with(LocalDensity.current) { 30.dp.toPx() }.coerceAtLeast(1f)
    val pluggedState by rememberUpdatedState(plugged)
    val baseSep = if (plugged) 0f else 1f
    val baseSepState by rememberUpdatedState(baseSep)

    var dragging by remember { mutableStateOf(false) }
    var dragOffsetPx by remember { mutableFloatStateOf(0f) }

    val dragState = rememberDraggableState { delta ->
        val minOffset = -baseSepState * dragRangePx
        val maxOffset = (1f - baseSepState) * dragRangePx
        dragOffsetPx = (dragOffsetPx + delta).coerceIn(minOffset, maxOffset)
    }

    val rawSep = if (dragging) (baseSep + dragOffsetPx / dragRangePx).coerceIn(0f, 1f) else baseSep
    val animatedSep by animateFloatAsState(
        targetValue = rawSep,
        animationSpec = if (dragging) {
            snap()
        } else {
            spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow)
        },
        label = "hot_plug_sep",
    )

    val visualPlugged = animatedSep < 0.5f
    val fg = lerp(Palette.Positive, Palette.Warn, animatedSep)
    val bg = lerp(Palette.PositiveBackground, Palette.WarnBackground, animatedSep)
    val border = lerp(Palette.PositiveBorder, Palette.Warn, animatedSep)
    val shape = CircleShape

    Row(
        modifier = Modifier
            .heightIn(min = if (compact) 34.dp else 38.dp)
            .pressScale(interactionSource, pressedScale = 0.95f)
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .dpadFocusRing(shape)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionLeft -> {
                        if (!pluggedState) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onSetPlugged(true)
                        }
                        true
                    }
                    Key.DirectionRight -> {
                        if (pluggedState) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onSetPlugged(false)
                        }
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
                    val finalSep = (baseSepState + dragOffsetPx / dragRangePx).coerceIn(0f, 1f)
                    dragging = false
                    dragOffsetPx = 0f
                    val nextPlugged = if (pluggedState) finalSep < 0.45f else finalSep <= 0.55f
                    if (nextPlugged != pluggedState) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onSetPlugged(nextPlugged)
                    }
                },
            )
            .toggleable(
                value = plugged,
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Switch,
                onValueChange = { next ->
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onSetPlugged(next)
                },
            )
            .semantics {
                contentDescription = "Type $type 热插拔开关"
                stateDescription = if (plugged) "已插通" else "已拔出"
            }
            .padding(horizontal = if (compact) 10.dp else 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PlugConnectorGlyph(
            separation = animatedSep,
            color = fg,
            dotColor = bg,
            modifier = Modifier.size(width = 32.dp, height = 16.dp),
        )
        Text(
            text = if (visualPlugged) "已插通" else "已拔出",
            style = UiType.footer(compact).copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
        )
    }
}

/** 物理插头/插座矢量绘制：[separation] 0f=完全插紧连通，1f=完全拔出并露出双插针与断口。 */
@Composable
private fun PlugConnectorGlyph(
    separation: Float,
    color: Color,
    dotColor: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val sx = size.width / 34f
        val sy = size.height / 18f
        val sep = separation.coerceIn(0f, 1f)
        // 插紧时整体略微居中，拔出时插座左靠、插头右移，形成对称张力感。
        val shift = (1f - sep) * 3.0f
        val travel = sep * 7.0f
        val cy = 9f * sy

        // 左侧线缆段
        drawLine(
            color = color,
            start = Offset((1.0f + shift) * sx, cy),
            end = Offset((4.0f + shift) * sx, cy),
            strokeWidth = 2.0f * sy,
            cap = StrokeCap.Round,
        )
        // 插座主体
        drawRoundRect(
            color = color,
            topLeft = Offset((3.5f + shift) * sx, 4.0f * sy),
            size = Size(8.0f * sx, 10.0f * sy),
            cornerRadius = CornerRadius(2.4f * sx, 2.4f * sy),
        )
        // 插座接口凸缘
        drawRoundRect(
            color = color,
            topLeft = Offset((10.5f + shift) * sx, 2.8f * sy),
            size = Size(2.0f * sx, 12.4f * sy),
            cornerRadius = CornerRadius(1.0f * sx, 1.0f * sy),
        )
        // 插座状态小圆点（插通时清晰点亮）
        drawCircle(
            color = dotColor.copy(alpha = 0.85f - sep * 0.45f),
            radius = 1.4f * sy,
            center = Offset((7.0f + shift) * sx, cy),
        )

        val plugLeft = 13.0f + shift + travel
        // 双金属插针（插紧时藏入插座，拔出时清晰露出并与插座拉开 4 单位空气断口）
        val prongStart = (plugLeft - 3.5f) * sx
        val prongEnd = (plugLeft + 0.6f) * sx
        drawLine(
            color = color,
            start = Offset(prongStart, 6.2f * sy),
            end = Offset(prongEnd, 6.2f * sy),
            strokeWidth = 1.8f * sy,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(prongStart, 11.8f * sy),
            end = Offset(prongEnd, 11.8f * sy),
            strokeWidth = 1.8f * sy,
            cap = StrokeCap.Round,
        )
        // 插头握柄主体
        drawRoundRect(
            color = color,
            topLeft = Offset(plugLeft * sx, 4.0f * sy),
            size = Size(8.5f * sx, 10.0f * sy),
            cornerRadius = CornerRadius(2.4f * sx, 2.4f * sy),
        )
        // 右侧线缆尾段
        drawLine(
            color = color,
            start = Offset((plugLeft + 8.0f) * sx, cy),
            end = Offset((plugLeft + 11.2f) * sx, cy),
            strokeWidth = 2.0f * sy,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
private fun HiCarSpecItemRow(
    entry: HiCarCapabilityRegistry.Entry,
    settings: AppSettings,
    redact: Boolean,
    compact: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onSetPlugged: (Boolean) -> Unit,
) {
    val rowBg by animateColorAsState(
        targetValue = if (entry.plugged) Color.Transparent else Palette.WarnBackground.copy(alpha = 0.35f),
        animationSpec = tween(180),
        label = "spec_row_bg",
    )
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(180),
        label = "spec_row_chevron",
    )

    val (stateLabel, stateBg, stateFg) = stateChipStyle(entry.state)
    val summaryLine = remember(entry, redact) { buildCollapsedSubtitle(entry, redact) }
    val summaryColor = if (!entry.plugged) Palette.Warn else Palette.Muted

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .groupDivider()
            .background(rowBg),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = if (compact) 10.dp else 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 左侧信息区：整块可点展开/收起，与右侧热插拔控件互不干扰
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .dpadFocusRing(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button, onClick = onToggleExpand)
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .widthIn(min = if (compact) 42.dp else 46.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (entry.plugged) Palette.CardElevated else Palette.WarnBackground)
                        .border(
                            width = 1.dp,
                            color = if (entry.plugged) Palette.CardBorder else Palette.WarnBorder,
                            shape = RoundedCornerShape(8.dp),
                        )
                        .padding(horizontal = 7.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "${entry.type}",
                        style = UiType.value(compact).copy(fontWeight = FontWeight.Bold),
                        color = if (entry.plugged) Palette.Text else Palette.Warn,
                        maxLines = 1,
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = entry.title,
                            style = UiType.rowTitle(compact),
                            color = Palette.Text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Text(
                            text = stateLabel,
                            style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
                            color = stateFg,
                            maxLines = 1,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(stateBg)
                                .padding(horizontal = 7.dp, vertical = 1.5.dp),
                        )
                    }
                    Text(
                        text = summaryLine,
                        style = UiType.rowSummary(compact),
                        color = summaryColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(Modifier.width(10.dp))

            HotPlugControl(
                type = entry.type,
                plugged = entry.plugged,
                compact = compact,
                onSetPlugged = onSetPlugged,
            )

            Box(
                modifier = Modifier
                    .padding(start = 4.dp)
                    .size(32.dp)
                    .clip(CircleShape)
                    .dpadFocusRing(CircleShape)
                    .clickable(role = Role.Button, onClick = onToggleExpand),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Glyphs.Chevron,
                    contentDescription = if (expanded) "收起详情" else "展开详情",
                    tint = Palette.Muted,
                    modifier = Modifier
                        .size(18.dp)
                        .rotate(chevronRotation),
                )
            }
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(tween(200)) + fadeIn(tween(160)),
            exit = shrinkVertically(tween(170)) + fadeOut(tween(110)),
        ) {
            HiCarSpecExpandedDetail(
                entry = entry,
                settings = settings,
                redact = redact,
                compact = compact,
            )
        }
    }
}

@Composable
private fun HiCarSpecExpandedDetail(
    entry: HiCarCapabilityRegistry.Entry,
    settings: AppSettings,
    redact: Boolean,
    compact: Boolean,
) {
    fun maybeRedact(text: String): String = if (redact) DiagnosticsLogPipeline.redactSensitive(text) else text
    val rawText = maybeRedact(entry.stepRaw)
    val translatedText = maybeRedact(entry.stepTranslated)
    val sendText = maybeRedact(entry.stepSend)
    val ackText = maybeRedact(entry.stepAck)
    val evidenceText = maybeRedact(entry.lastEvidence)
    var showProtocolDetail by remember(entry.type) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, bottom = if (compact) 12.dp else 16.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Palette.CardElevated)
            .border(1.dp, Palette.CardBorder, RoundedCornerShape(14.dp))
            .padding(if (compact) 12.dp else 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (entry.type == 523) {
            var selected by remember { mutableStateOf(HiCarCapabilityRegistry.modemProbe) }
            Text("523 探针 · 插通后选择，断开重连生效 · 拔出回原厂", color = Palette.Text2)
            ModemProbe.values().forEach { mode ->
                Text(
                    (if (mode == selected) "● " else "○ ") + mode.label,
                    modifier = Modifier.fillMaxWidth().clickable {
                        HiCarCapabilityRegistry.selectModemProbe(mode)
                        selected = mode
                    }.padding(10.dp),
                    color = Palette.Text2,
                )
            }
            Text("标记胶囊出现时间（手动）", color = Palette.Text2, modifier = Modifier.clickable {
                org.caro.receiver.platform.log.Log.i("CarO-HiCarCaps", "523 胶囊目视标记 wallMs=${System.currentTimeMillis()}")
            }.padding(10.dp))
        }
        // 顶行：官方常量名 + 方向 + 更新时间
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "${entry.codeName} · ${entry.direction}",
                style = UiType.footer(compact).copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium),
                color = Palette.Text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (entry.updatedAt.isNotEmpty()) {
                Text(
                    text = "更新 ${entry.updatedAt}",
                    style = UiType.footer(true).copy(fontFamily = FontFamily.Monospace),
                    color = Palette.Muted,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }

        // 握手项简洁提示（仅 506 / 501 / 502）
        handshakeHintFor(entry.type)?.let { hint ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Palette.Tint)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(Palette.Accent),
                )
                Text(
                    text = hint,
                    style = UiType.footer(compact),
                    color = Palette.Accent,
                )
            }
        }

        // 514 掩码开关：1=仅媒体原厂 / 63=全请，本地保存，下次连接生效
        if (entry.type == 514) {
            val mask by AppSettings.observeMeta514RequestMask(LocalContext.current).collectAsState()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Palette.Card)
                    .border(1.dp, Palette.CardBorder, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "514 请求掩码（RequestAAData）",
                        style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                        color = Palette.Text,
                    )
                    Text(
                        text = "融合默认 63，经典和镜像默认 1。各模式单独保存，下次连接生效。",
                        style = UiType.footer(compact),
                        color = Palette.Muted,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(
                        AppSettings.META_514_MASK_MEDIA_ONLY to "1 · 仅媒体（原厂）",
                        AppSettings.META_514_MASK_ALL to "63 · 全部元数据",
                    ).forEach { (value, label) ->
                        val selected = mask == value
                        val chipShape = RoundedCornerShape(9.dp)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(chipShape)
                                .background(if (selected) Palette.Tint else Palette.CardElevated)
                                .border(1.dp, if (selected) Palette.Accent else Palette.CardBorder, chipShape)
                                .dpadFocusRing(chipShape)
                                .selectable(
                                    selected = selected,
                                    role = Role.RadioButton,
                                    onClick = { settings.meta514RequestMask = value },
                                )
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                style = UiType.footer(compact).copy(
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                                color = if (selected) Palette.Accent else Palette.Text2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        // 502 高级入口：默认收起，仅进阶用户主动展开修改桌面车标与品牌名
        if (entry.type == 502) {
            var showBrandEditor by remember(entry.type) { mutableStateOf(false) }
            val brandChevron by animateFloatAsState(
                targetValue = if (showBrandEditor) 90f else 0f,
                animationSpec = tween(160),
                label = "brand_editor_chevron",
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Palette.Card)
                    .border(1.dp, Palette.CardBorder, RoundedCornerShape(12.dp)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { showBrandEditor = !showBrandEditor }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "高级：桌面车标与品牌名",
                            style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                            color = Palette.Text,
                        )
                        Text(
                            text = if (showBrandEditor) {
                                "修改 PNG 图标或品牌文字，下次重连生效；请勿随意更改，避免 502 车标异常。"
                            } else {
                                "默认收起，点击展开自定义 502 图标与品牌名（谨慎修改）"
                            },
                            style = UiType.footer(compact),
                            color = Palette.Muted,
                        )
                    }
                    Icon(
                        imageVector = Glyphs.Chevron,
                        contentDescription = if (showBrandEditor) "收起品牌设置" else "展开品牌设置",
                        tint = Palette.Muted,
                        modifier = Modifier.size(18.dp).rotate(brandChevron),
                    )
                }
                AnimatedVisibility(
                    visible = showBrandEditor,
                    enter = expandVertically(tween(200)) + fadeIn(tween(160)),
                    exit = shrinkVertically(tween(170)) + fadeOut(tween(110)),
                ) {
                    Box(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp)) {
                        BrandProfileEditor(entryPoint = "HiCar规范页502高级", compact = compact)
                    }
                }
            }
        }

        // 实时 5 步链路时间轴
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Palette.Card)
                .border(1.dp, Palette.CardBorder, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "实时链路",
                style = UiType.footer(compact).copy(fontWeight = FontWeight.SemiBold),
                color = Palette.Text,
            )
            PipelineStepRow(
                step = 1,
                label = "原始",
                value = rawText,
                tone = if (rawText.startsWith("暂无")) StepTone.IDLE else StepTone.ACTIVE,
                compact = compact,
            )
            PipelineStepRow(
                step = 2,
                label = "翻译",
                value = translatedText,
                tone = if (translatedText.startsWith("暂无")) StepTone.IDLE else StepTone.ACTIVE,
                compact = compact,
            )
            PipelineStepRow(
                step = 3,
                label = "插拔",
                value = if (entry.plugged) "已插通（放行）" else "已拔出（阻断，不传手机）",
                tone = if (entry.plugged) StepTone.POSITIVE else StepTone.WARN,
                compact = compact,
            )
            PipelineStepRow(
                step = 4,
                label = "发送",
                value = sendText,
                tone = when {
                    !entry.plugged -> StepTone.WARN
                    sendText == "未发送" -> StepTone.IDLE
                    else -> StepTone.ACTIVE
                },
                compact = compact,
            )
            PipelineStepRow(
                step = 5,
                label = "回包",
                value = ackText,
                tone = if (ackText.startsWith("暂无") || ackText.startsWith("未发送")) StepTone.IDLE else StepTone.ACTIVE,
                compact = compact,
            )
        }

        // 核心功能与状态说明（精简两项）
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            DetailKeyValue(label = "说明", value = entry.whatIsIt, compact = compact)
            DetailKeyValue(label = "状态", value = entry.missingSignal, compact = compact)
            DetailKeyValue(label = "影响", value = entry.impact, compact = compact)
        }

        // 二级折叠：协议字段、翻译规则与原始摘要（平时收起，需要排查协议时点开）
        val protoChevron by animateFloatAsState(
            targetValue = if (showProtocolDetail) 90f else 0f,
            animationSpec = tween(160),
            label = "proto_chevron",
        )
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .dpadFocusRing(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button) { showProtocolDetail = !showProtocolDetail }
                    .padding(vertical = 4.dp, horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = if (showProtocolDetail) "收起协议字段与映射规则" else "查看协议字段与映射规则",
                    style = UiType.footer(compact).copy(fontWeight = FontWeight.Medium),
                    color = Palette.Accent,
                )
                Icon(
                    imageVector = Glyphs.Chevron,
                    contentDescription = null,
                    tint = Palette.Accent,
                    modifier = Modifier
                        .size(14.dp)
                        .rotate(protoChevron),
                )
            }
            AnimatedVisibility(
                visible = showProtocolDetail,
                enter = expandVertically(tween(180)) + fadeIn(tween(150)),
                exit = shrinkVertically(tween(150)) + fadeOut(tween(100)),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Palette.Card)
                        .border(1.dp, Palette.CardBorder, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    DetailKeyValue(label = "字段", value = entry.valueMeaning, compact = compact)
                    DetailKeyValue(label = "映射", value = entry.translationRule, compact = compact)
                    DetailKeyValue(label = "记录", value = evidenceText, compact = compact, muted = true)
                }
            }
        }
    }
}

private enum class StepTone { IDLE, ACTIVE, POSITIVE, WARN }

@Composable
private fun PipelineStepRow(
    step: Int,
    label: String,
    value: String,
    tone: StepTone,
    compact: Boolean,
) {
    val (dotBg, dotFg, valueColor) = when (tone) {
        StepTone.POSITIVE -> Triple(Palette.PositiveBackground, Palette.Positive, Palette.Positive)
        StepTone.WARN -> Triple(Palette.WarnBackground, Palette.Warn, Palette.Warn)
        StepTone.ACTIVE -> Triple(Palette.Tint, Palette.Accent, Palette.Text)
        StepTone.IDLE -> Triple(Palette.CardElevated, Palette.Muted, Palette.Muted)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .padding(top = 1.dp)
                .size(18.dp)
                .clip(CircleShape)
                .background(dotBg),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "$step",
                style = UiType.footer(true).copy(fontWeight = FontWeight.Bold),
                color = dotFg,
                maxLines = 1,
            )
        }
        Text(
            text = label,
            style = UiType.footer(compact).copy(fontWeight = FontWeight.Medium),
            color = Palette.Text2,
            modifier = Modifier.width(34.dp),
        )
        Text(
            text = value,
            style = UiType.footer(compact).copy(
                fontWeight = if (tone == StepTone.POSITIVE || tone == StepTone.WARN) FontWeight.Medium else FontWeight.Normal,
            ),
            color = valueColor,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun DetailKeyValue(
    label: String,
    value: String,
    compact: Boolean,
    muted: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            style = UiType.footer(compact).copy(fontWeight = FontWeight.Medium),
            color = Palette.Muted,
            modifier = Modifier.width(34.dp),
        )
        Text(
            text = value,
            style = UiType.footer(compact),
            color = if (muted) Palette.Muted else Palette.Text2,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun stateChipStyle(state: Availability): Triple<String, Color, Color> = when (state) {
    Availability.AVAILABLE -> Triple("可用", Palette.PositiveBackground, Palette.Positive)
    Availability.WAITING -> Triple("待连", Palette.Tint, Palette.Accent)
    Availability.MISSING_VEHICLE_SIGNAL -> Triple("车机未提供", Palette.WarnBackground, Palette.Warn)
    Availability.MISSING_BACKEND -> Triple("缺后台", Palette.WarnBackground, Palette.Warn)
    Availability.PHONE_NOT_OPENED -> Triple("手机未开放", Palette.WarnBackground, Palette.Warn)
    Availability.RESERVED -> Triple("预留", Palette.CardElevated, Palette.Muted)
    Availability.UNSUPPORTED_BY_POLICY -> Triple("不适用", Palette.CardElevated, Palette.Muted)
}

private fun handshakeHintFor(type: Int): String? = when (type) {
    506 -> "含握手声明 isOnlyParkAllow（插通=仅 P 档可用 / 拔出=始终可用），切换后下次重连生效；运行时档位报文即时生效。"
    501 -> "含握手声明 DAY_NIGHT_MODE，切换后下次重连生效；运行时深浅同步即时生效。"
    502 -> "品牌名 CAR_BRAND 随握手生效，切换后下次重连生效；PNG 图标回复即时生效。需要自定义可展开下方「高级：桌面车标与品牌名」。"
    else -> null
}

private fun buildCollapsedSubtitle(entry: HiCarCapabilityRegistry.Entry, redact: Boolean): String {
    if (!entry.plugged) {
        return if (entry.type in HANDSHAKE_TYPES) {
            "已拔出阻断 · 握手项下次重连生效"
        } else {
            "已拔出阻断 · 车机数据不传手机"
        }
    }
    val hasLiveEvidence = entry.updatedAt.isNotEmpty() &&
        entry.lastEvidence != "暂无运行记录" &&
        !entry.lastEvidence.startsWith("插头已") &&
        !entry.lastEvidence.startsWith("一键全部")
    if (hasLiveEvidence) {
        val ev = if (redact) DiagnosticsLogPipeline.redactSensitive(entry.lastEvidence) else entry.lastEvidence
        return "${entry.updatedAt} · $ev"
    }
    val shortDesc = shortDescriptionFor(entry.type) ?: entry.whatIsIt
    val suffix = when (entry.type) {
        506, 501 -> " · 握手项"
        else -> ""
    }
    return "${entry.direction} · $shortDesc$suffix"
}

private fun shortDescriptionFor(type: Int): String? = when (type) {
    2 -> "方向盘语音键唤醒手机小艺"
    500 -> "小艺控制原车空调/车窗/天窗"
    501 -> "车机日夜主题同步至 HiCar"
    502 -> "HiCar 桌面车标与品牌名"
    503 -> "手机与车机导航焦点互斥协商"
    504 -> "来电/微信语音音频与回声联动"
    505 -> "小艺聆听/播报音频焦点联动"
    506 -> "P/D 档同步，行车锁带 P 标应用"
    507 -> "低油量/低电量/胎压车身告警"
    508 -> "车服务通道（已接分发，缺车企后台鉴权）"
    550 -> "优先使用 HiSight 虚拟键，800ms 无响应时补发普通按键"
    509 -> "物理快捷键并行通道（默认拔出）"
    510 -> "车速/光照/三轴惯导融合定位"
    511 -> "共享上网协商通道（默认拔出，不改路由/热点）"
    514 -> "音频/通话/导航等元数据总开关"
    515 -> "同步歌名/歌手/播放态到仪表"
    516 -> "通话联系人与号码元数据"
    517 -> "下一路口与转向箭头元数据"
    518 -> "手机主动断开时平稳收尾"
    519 -> "小艺提示音由手机或车机播放"
    521 -> "息屏/亮屏控制（无电源权限，按官方回不支持）"
    522 -> "车机摄像头拍照（摄像头已移除，按官方回100004）"
    523 -> "默认原厂 100003/showCallUI=0，展开选择探针，重连生效"
    524, 525, 526, 527 -> "华为官方预留、无定义（仅探针，拔出停探针）"
    528 -> "融合桌面手机应用列表同步"
    529 -> "融合桌面手机应用启停操作"
    530 -> "日历/天气/情景智能卡片同步"
    531 -> "低电量/过热/授权提示消息"
    532 -> "融合桌面投屏前后台切换"
    533 -> "视频等娱乐应用前后台通知"
    535 -> "解码拥塞时动态调帧协商"
    536 -> "壁纸同步（实测经典/融合均无下发）"
    537 -> "HarmonyOS 4+ 前台应用切换"
    542 -> "手机目的地经纬度/地址导航接力"
    545 -> "重置 528 列表与图标缓存并刷新"
    546 -> "镜像小窗尺寸、全屏与安全显示"
    555 -> "媒体控制并行通道（默认拔出）"
    556 -> "播放状态与播控能力查询（默认拔出）"
    561 -> "queryRemaining（官方/SDK 未查到，仅探针不编造回包）"
    else -> null
}
