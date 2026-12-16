package io.github.dongshull.caro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.byd.HiCarCapabilityRegistry
import io.github.dongshull.caro.byd.HiCarCapabilityRegistry.Availability
import io.github.dongshull.caro.diagnostics.DiagnosticsLogPipeline
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.AppSettings

private enum class SpecFilter(val label: String) {
    AVAILABLE("可用"),
    UNSUPPORTED("不支持的"),
}

/**
 * 设置页「华为 HiCar 规范」：逐项呈现官方 DATA TYPE 接口说明、实时 5 步链路状态
 * （① 车/端原始值 → ② 协议翻译 → ③ 插拔开关 → ④ 发送/下发 → ⑤ ACK/回包）
 * 以及可视化插头/插座中断开关（断开后即使拿到车机数据也不传手机，所有开关动作记入诊断日志）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HiCarSpecSettingsSection(settings: AppSettings) {
    val entries by HiCarCapabilityRegistry.entries.collectAsState()
    val compact = LocalCompact.current
    val redact by AppSettings.observeRedactLogs(androidx.compose.ui.platform.LocalContext.current).collectAsState()
    var filter by remember { mutableStateOf(SpecFilter.AVAILABLE) }
    var filterMenuExpanded by remember { mutableStateOf(false) }

    val availableCount = entries.count { it.state == Availability.AVAILABLE || it.state == Availability.WAITING }
    val missingCount = entries.count {
        it.state == Availability.MISSING_VEHICLE_SIGNAL ||
            it.state == Availability.PHONE_NOT_OPENED
    }
    val unpluggedCount = entries.count { !it.plugged }
    val unsupportedCount = entries.count { it.state == Availability.UNSUPPORTED_BY_POLICY }

    val filtered = remember(entries, filter) {
        when (filter) {
            SpecFilter.AVAILABLE -> entries.filter {
                it.state == Availability.AVAILABLE || it.state == Availability.WAITING
            }
            SpecFilter.UNSUPPORTED -> entries.filter {
                it.state != Availability.AVAILABLE && it.state != Availability.WAITING
            }
        }
    }

    SettingsGroup("华为 HiCar 官方接口规范与插拔控制台（共 ${entries.size} 项）") {
        GroupRow {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "每项均配独立「插头/插座」中断开关：点按可在「已插通」与「已拔出」间切换。拔出断开后 CarO 即使拿到车机数据也绝不传给手机（例如拔出 506 即可防止行车锁带 P 图标），并实时展示 5 步状态（原始值 → 翻译 → 开关 → 发送 → ACK）。脱敏随「诊断」页眼睛开关（${if (redact) "已脱敏" else "原始值"}）。",
                    style = UiType.rowSummary(compact),
                    color = Palette.Text2,
                )
                Text(
                    text = "汇总：可用/待连 $availableCount 项 · 缺信号/未开放 $missingCount 项 · 已拔出断开 $unpluggedCount 项 · 形态不支持 $unsupportedCount 项",
                    style = UiType.rowSummary(compact).copy(fontWeight = FontWeight.SemiBold),
                    color = Palette.Text,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box {
                        ActionButton(
                            text = "显示：${filter.label}（${filtered.size}） ▾",
                            kind = ActionKind.NORMAL,
                            onClick = { filterMenuExpanded = true },
                        )
                        DropdownMenu(
                            expanded = filterMenuExpanded,
                            onDismissRequest = { filterMenuExpanded = false },
                            modifier = Modifier
                                .background(Palette.Raised)
                                .border(1.dp, Palette.CardBorder, RoundedCornerShape(12.dp)),
                        ) {
                            SpecFilter.values().forEach { item ->
                                val selected = filter == item
                                DropdownMenuItem(
                                    text = {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                text = item.label,
                                                style = UiType.option(compact).copy(
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                ),
                                                color = if (selected) Palette.Accent else Palette.Text,
                                            )
                                            if (selected) {
                                                Text("✓", style = UiType.option(compact), color = Palette.Accent)
                                            }
                                        }
                                    },
                                    onClick = {
                                        Log.i("CarO-HiCarCaps", "[点击] 华为HiCar规范筛选：${item.label}")
                                        filter = item
                                        filterMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                    if (unpluggedCount > 0) {
                        ActionButton(
                            text = "全部插通（恢复 $unpluggedCount 项）",
                            kind = ActionKind.PRIMARY,
                            onClick = { HiCarCapabilityRegistry.plugAll() },
                        )
                    }
                }
            }
        }
        filtered.forEach { entry ->
            GroupRow {
                HiCarSpecItemCard(entry = entry, redact = redact, compact = compact)
            }
        }
    }
}

@Composable
private fun PlugSocketToggle(
    type: Int,
    plugged: Boolean,
    compact: Boolean,
    onToggle: () -> Unit,
) {
    val bg = if (plugged) Palette.PositiveBackground else Palette.WarnBackground
    val fg = if (plugged) Palette.Positive else Palette.Warn
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(bg)
            .border(1.dp, fg, CircleShape)
            .clickable(onClick = onToggle)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // 视觉化插头/插座连接图示：连通时两段贴合接通，断开时中间留出明显断口。
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (plugged) 0.dp else 5.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(10.dp)
                    .height(6.dp)
                    .clip(RoundedCornerShape(topStart = 3.dp, bottomStart = 3.dp))
                    .background(fg),
            )
            Box(
                modifier = Modifier
                    .width(if (plugged) 4.dp else 2.dp)
                    .height(2.dp)
                    .background(fg),
            )
            Box(
                modifier = Modifier
                    .width(10.dp)
                    .height(6.dp)
                    .clip(RoundedCornerShape(topEnd = 3.dp, bottomEnd = 3.dp))
                    .background(fg),
            )
        }
        Text(
            text = if (plugged) "已插通 · 点此断开" else "已拔出 · 点此插上",
            style = UiType.footer(compact).copy(fontWeight = FontWeight.SemiBold),
            color = fg,
        )
    }
}

@Composable
private fun HiCarSpecItemCard(
    entry: HiCarCapabilityRegistry.Entry,
    redact: Boolean,
    compact: Boolean,
) {
    val badgeBg = when (entry.state) {
        Availability.AVAILABLE -> Palette.PositiveBackground
        Availability.WAITING -> Palette.NavSelected
        Availability.MISSING_VEHICLE_SIGNAL, Availability.PHONE_NOT_OPENED -> Palette.WarnBackground
        Availability.UNSUPPORTED_BY_POLICY -> Palette.CardElevated
    }
    val badgeFg = when (entry.state) {
        Availability.AVAILABLE -> Palette.Positive
        Availability.WAITING -> Palette.Accent
        Availability.MISSING_VEHICLE_SIGNAL, Availability.PHONE_NOT_OPENED -> Palette.Warn
        Availability.UNSUPPORTED_BY_POLICY -> Palette.Muted
    }
    fun maybeRedact(text: String): String = if (redact) DiagnosticsLogPipeline.redactSensitive(text) else text
    val rawText = maybeRedact(entry.stepRaw)
    val translatedText = maybeRedact(entry.stepTranslated)
    val sendText = maybeRedact(entry.stepSend)
    val ackText = maybeRedact(entry.stepAck)
    val evidenceText = maybeRedact(entry.lastEvidence)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Palette.Card)
            .border(
                width = if (entry.plugged) 0.dp else 1.dp,
                color = if (entry.plugged) Palette.Card else Palette.Warn,
                shape = RoundedCornerShape(10.dp),
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Type ${entry.type} · ${entry.title}（${entry.codeName}）",
                style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                color = Palette.Text,
                modifier = Modifier.weight(1f),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = entry.direction,
                    style = UiType.footer(true),
                    color = Palette.Text2,
                )
                Text(
                    text = entry.state.label,
                    style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
                    color = badgeFg,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(badgeBg)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        }
        // 插拔中断开关行
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = if (entry.plugged) "通路状态：已插通（数据正常转发/响应）" else "通路状态：已拔出断开（拿到车机数据也不传给手机）",
                style = UiType.footer(compact).copy(fontWeight = FontWeight.Medium),
                color = if (entry.plugged) Palette.Positive else Palette.Warn,
                modifier = Modifier.weight(1f),
            )
            PlugSocketToggle(
                type = entry.type,
                plugged = entry.plugged,
                compact = true,
                onToggle = { HiCarCapabilityRegistry.setPlugged(entry.type, !entry.plugged) },
            )
        }
        val handshakeHint = when (entry.type) {
            506 -> "提示：506 含连接握手声明 isOnlyParkAllow（插通=1 仅P档可用，拔出=0 始终可用），切换后下次重连生效；运行时档位报文即时生效。"
            501 -> "提示：501 含连接握手声明 DAY_NIGHT_MODE，切换后下次重连生效；运行时深浅同步即时生效。"
            502 -> "提示：502 品牌文字 CAR_BRAND 随连接握手生效，切换后下次重连生效；PNG 图标回复即时生效。"
            else -> null
        }
        if (handshakeHint != null) {
            Text(
                text = handshakeHint,
                style = UiType.footer(true),
                color = Palette.Muted,
            )
        }
        // 5 步实时状态流水线（车原始值 → 翻译 → 开关 → 发送 → ACK）
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(Palette.CardElevated)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            val timePrefix = if (entry.updatedAt.isNotEmpty()) "（最近更新 ${entry.updatedAt}）" else ""
            Text(
                text = "实时链路 5 步状态$timePrefix",
                style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
                color = Palette.Text,
            )
            Text("① 原始值：$rawText", style = UiType.footer(true), color = Palette.Text2)
            Text("② 翻译值：$translatedText", style = UiType.footer(true), color = Palette.Text2)
            Text(
                text = "③ 插拔开关：${if (entry.plugged) "已插通（放行）" else "已拔出（阻断，不传手机）"}",
                style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
                color = if (entry.plugged) Palette.Positive else Palette.Warn,
            )
            Text(
                text = "④ 发送/响应：$sendText",
                style = UiType.footer(true),
                color = if (entry.plugged) Palette.Text else Palette.Warn,
            )
            Text("⑤ ACK/回包：$ackText", style = UiType.footer(true), color = Palette.Text2)
        }
        Text("是什么：${entry.whatIsIt}", style = UiType.footer(compact), color = Palette.Text2)
        Text("值代表什么：${entry.valueMeaning}", style = UiType.footer(compact), color = Palette.Text2)
        Text("怎么翻译：${entry.translationRule}", style = UiType.footer(compact), color = Palette.Text)
        Text("状态来源/缺失：${entry.missingSignal}", style = UiType.footer(compact), color = badgeFg)
        Text("功能影响：${entry.impact}", style = UiType.footer(compact), color = Palette.Text2)
        Text("摘要记录：$evidenceText", style = UiType.footer(true), color = Palette.Muted)
        if (entry.type == 502) {
            BrandProfileEditor(entryPoint = "HiCar规范页502", compact = compact)
        }
    }
}
