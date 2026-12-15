package io.github.dongshull.caro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
    ALL("全部"),
    AVAILABLE("可用"),
    MISSING("缺状态/待数据"),
    UNSUPPORTED("形态不支持"),
}

/**
 * 设置页「华为 HiCar 规范」：逐项呈现官方 DATA TYPE 接口说明（是什么、值代表什么、车机原始值→HiCar 翻译规则）
 * 以及实时运行状态（拿不到什么、导致什么功能不能用、车机/手机提供后运行时自动可用）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HiCarSpecSettingsSection(settings: AppSettings) {
    val entries by HiCarCapabilityRegistry.entries.collectAsState()
    val compact = LocalCompact.current
    val redact = remember(settings) { settings.diagnosticsRedactEnabled }
    var filter by remember { mutableStateOf(SpecFilter.ALL) }

    val availableCount = entries.count { it.state == Availability.AVAILABLE }
    val missingCount = entries.count {
        it.state == Availability.WAITING ||
            it.state == Availability.MISSING_VEHICLE_SIGNAL ||
            it.state == Availability.PHONE_NOT_OPENED
    }
    val unsupportedCount = entries.count { it.state == Availability.UNSUPPORTED_BY_POLICY }

    val filtered = remember(entries, filter) {
        when (filter) {
            SpecFilter.ALL -> entries
            SpecFilter.AVAILABLE -> entries.filter { it.state == Availability.AVAILABLE }
            SpecFilter.MISSING -> entries.filter {
                it.state == Availability.WAITING ||
                    it.state == Availability.MISSING_VEHICLE_SIGNAL ||
                    it.state == Availability.PHONE_NOT_OPENED
            }
            SpecFilter.UNSUPPORTED -> entries.filter { it.state == Availability.UNSUPPORTED_BY_POLICY }
        }
    }

    SettingsGroup("华为 HiCar 官方接口规范与实时状态（共 ${entries.size} 项）") {
        GroupRow {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "按华为官方 HiCar 接口规范逐项接入：车机提供的状态运行时自动启用，无需改代码重装；车机拿不到或手机未开放的项明确标出缺失来源与影响，绝不编造。当前脱敏随「诊断」页眼睛开关（${if (redact) "已脱敏" else "原始值"}）。",
                    style = UiType.body(compact),
                    color = Palette.Text2,
                )
                Text(
                    text = "汇总：可用 $availableCount 项 · 待数据/缺状态 $missingCount 项 · 形态不支持 $unsupportedCount 项",
                    style = UiType.body(compact).copy(fontWeight = FontWeight.SemiBold),
                    color = Palette.Text,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SpecFilter.values().forEach { item ->
                        ActionButton(
                            text = item.label,
                            kind = if (filter == item) ActionKind.PRIMARY else ActionKind.NORMAL,
                            onClick = {
                                Log.i("CarO-HiCarCaps", "[点击] 华为HiCar规范筛选：${item.label}")
                                filter = item
                            },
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
    val evidenceText = if (redact) DiagnosticsLogPipeline.redactSensitive(entry.lastEvidence) else entry.lastEvidence

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Palette.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Type ${entry.type} · ${entry.title}（${entry.codeName}）",
                style = UiType.body(compact).copy(fontWeight = FontWeight.SemiBold),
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
        Text("是什么：${entry.whatIsIt}", style = UiType.footer(compact), color = Palette.Text2)
        Text("值代表什么：${entry.valueMeaning}", style = UiType.footer(compact), color = Palette.Text2)
        Text("怎么翻译：${entry.translationRule}", style = UiType.footer(compact), color = Palette.Text)
        Text("状态来源/缺失：${entry.missingSignal}", style = UiType.footer(compact), color = badgeFg)
        Text("功能影响：${entry.impact}", style = UiType.footer(compact), color = Palette.Text2)
        val timePrefix = if (entry.updatedAt.isNotEmpty()) "[${entry.updatedAt}] " else ""
        Text("实测证据：$timePrefix$evidenceText", style = UiType.footer(true), color = Palette.Muted)
    }
}
