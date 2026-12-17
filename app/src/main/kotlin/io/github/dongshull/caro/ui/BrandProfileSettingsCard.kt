package io.github.dongshull.caro.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.BrandProfileStore

/**
 * 502 品牌图标与品牌文字自定义卡片（统一状态源，供设置页与 HiCar 规范页 502 卡片双入口共用）。
 * 图标优先级：用户自定义（source=user）> 内置预设（source=preset）> CarO 默认（source=default）；
 * 内置预设含 CarO 默认与比亚迪王朝 / 海洋 / 方程豹 / 腾势 / 仰望 5 个 192×192 PNG。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BrandProfileEditor(
    entryPoint: String,
    compact: Boolean = LocalCompact.current,
) {
    val context = LocalContext.current
    val state by BrandProfileStore.state.collectAsState()
    var brandInput by remember { mutableStateOf(state.customBrandName.orEmpty()) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var feedbackIsError by remember { mutableStateOf(false) }

    LaunchedEffect(state.customBrandName) {
        val stored = state.customBrandName.orEmpty()
        if (brandInput != stored) brandInput = stored
    }

    val previewBitmap = remember(state.iconVersion, state.hasCustomIcon, state.selectedPresetId) {
        runCatching {
            val resolved = BrandProfileStore.resolveIconPng(context)
            BitmapFactory.decodeByteArray(resolved.bytes, 0, resolved.bytes.size)?.asImageBitmap()
        }.getOrNull()
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            Log.i("CarO-502", "[点击] $entryPoint 取消选择品牌图标")
            return@rememberLauncherForActivityResult
        }
        val res = BrandProfileStore.importIcon(context, uri, entryPoint)
        res.onSuccess { info ->
            feedbackIsError = false
            feedback = "图标已导入（${info.outWidth}×${info.outHeight} PNG，${formatKb(info.outBytes)}），下次重连生效"
        }.onFailure { err ->
            feedbackIsError = true
            feedback = "图标导入失败：${err.message ?: "未知错误"}"
        }
    }

    val cleanedInput = BrandProfileStore.sanitizeBrandName(brandInput)
    val inputUtf8Bytes = cleanedInput.toByteArray(Charsets.UTF_8).size
    val inputOverLimit = inputUtf8Bytes > BrandProfileStore.MAX_BRAND_UTF8_BYTES

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(if (compact) 56.dp else 64.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Palette.CardElevated)
                    .border(1.dp, Palette.Divider, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (previewBitmap != null) {
                    Image(
                        bitmap = previewBitmap,
                        contentDescription = "502 品牌图标预览",
                        modifier = Modifier.size(if (compact) 48.dp else 56.dp),
                    )
                } else {
                    Text("PNG", style = UiType.footer(true), color = Palette.Muted)
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val iconSourceText = when {
                    state.hasCustomIcon -> "用户自定义 (user)"
                    state.selectedPresetId != null -> "内置预设 ${state.selectedPresetLabel ?: state.selectedPresetId} (preset)"
                    else -> "CarO 默认 (default)"
                }
                Text(
                    text = "当前图标来源：$iconSourceText",
                    style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                    color = Palette.Text,
                )
                Text(
                    text = "PNG ${state.iconWidth}×${state.iconHeight} · ${formatKb(state.iconBytes)} · 品牌名来源：${if (state.customBrandName != null) "用户 (${state.customBrandName})" else "默认 (default)"}",
                    style = UiType.footer(compact),
                    color = Palette.Text2,
                )
            }
        }

        Text(
            text = "内置 502 图标预设",
            style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
            color = Palette.Text,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BrandProfileStore.BUILT_IN_PRESETS.forEach { preset ->
                val isDefaultPreset = preset.id == BrandProfileStore.DEFAULT_PRESET_ID
                val selected = !state.hasCustomIcon && if (isDefaultPreset) {
                    state.selectedPresetId == null
                } else {
                    state.selectedPresetId == preset.id
                }
                PresetIconTile(
                    preset = preset,
                    selected = selected,
                    compact = compact,
                    onClick = {
                        BrandProfileStore.selectPreset(context, preset.id, entryPoint)
                            .onSuccess { label ->
                                feedbackIsError = false
                                val source = if (preset.id == BrandProfileStore.DEFAULT_PRESET_ID) "default" else "preset"
                                feedback = "已选择内置图标「$label」（source=$source），下次重连生效"
                            }
                            .onFailure { err ->
                                feedbackIsError = true
                                feedback = "切换内置图标失败：${err.message ?: "未知错误"}"
                            }
                    },
                )
            }
        }
        Text(
            text = "点选即切换内置 PNG；仅影响 502 图标，品牌文字仍按上方设置，下次重连生效。",
            style = UiType.footer(true),
            color = Palette.Muted,
        )

        OutlinedTextField(
            value = brandInput,
            onValueChange = { brandInput = it },
            singleLine = true,
            isError = inputOverLimit,
            label = { Text("自定义品牌/车型名称（留空则使用默认）") },
            supportingText = {
                Text(
                    text = "UTF-8：$inputUtf8Bytes / ${BrandProfileStore.MAX_BRAND_UTF8_BYTES} 字节（非官方规范，对齐 Linux Defines 64 字节上限）",
                    color = if (inputOverLimit) Palette.Warn else Palette.Muted,
                )
            },
            modifier = Modifier.fillMaxWidth(),
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ActionButton(
                text = "选择品牌图标",
                kind = ActionKind.PRIMARY,
                onClick = {
                    Log.i("CarO-502", "[点击] $entryPoint 打开品牌图标选择器")
                    picker.launch(arrayOf("image/png", "image/jpeg", "image/webp"))
                },
            )
            ActionButton(
                text = "保存名称",
                kind = ActionKind.NORMAL,
                enabled = cleanedInput.isNotEmpty() && !inputOverLimit,
                onClick = {
                    BrandProfileStore.setBrandName(context, brandInput, entryPoint)
                        .onSuccess { saved ->
                            feedbackIsError = false
                            feedback = "品牌名称已保存为「$saved」（source=user），下次重连生效"
                        }
                        .onFailure { err ->
                            feedbackIsError = true
                            feedback = err.message
                        }
                },
            )
            if (state.hasAnyCustom) {
                ActionButton(
                    text = "恢复默认",
                    kind = ActionKind.NORMAL,
                    onClick = {
                        BrandProfileStore.resetToDefault(context, entryPoint)
                        brandInput = ""
                        feedbackIsError = false
                        feedback = "已恢复默认品牌图标与名称（source=default），下次重连生效"
                    },
                )
            }
        }

        feedback?.let { msg ->
            Text(
                text = msg,
                style = UiType.footer(compact),
                color = if (feedbackIsError) Palette.Warn else Palette.Positive,
            )
        }

        Text(
            text = "工程限制标注（实车验证）：华为手机 DMSDP 控制通道单帧超过 ~2 KB 会导致 502 图标失效且阻塞 506 等控制报文。CarO 将内置预设与导入图片统一优化为 ≤1,380 B（含帧头 <1,460 B 单 TCP 包）的方形 8-bit 索引色 PNG，品牌文字限制 UTF-8 ≤64 字节；修改后均在下次重新连接后生效。",
            style = UiType.footer(true),
            color = Palette.Muted,
        )
    }
}

@Composable
private fun PresetIconTile(
    preset: BrandProfileStore.BuiltInPreset,
    selected: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(12.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val bitmap = remember(preset.id, preset.rawRes) {
        runCatching {
            context.resources.openRawResource(preset.rawRes).use { BitmapFactory.decodeStream(it) }?.asImageBitmap()
        }.getOrNull()
    }
    Column(
        modifier = Modifier
            .width(if (compact) 72.dp else 80.dp)
            .pressScale(interactionSource, pressedScale = 0.97f)
            .clip(shape)
            .background(if (selected) Palette.TileActive else Palette.CardElevated)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) Palette.Accent else Palette.CardBorder,
                shape = shape,
            )
            .dpadFocusRing(shape)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.RadioButton,
            ) {
                Log.i("CarO-502", "点击内置 502 图标预设：${preset.id}")
                onClick()
            }
            .padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = "内置 502 图标 ${preset.label}",
                    modifier = Modifier.size(44.dp),
                )
            } else {
                Text("PNG", style = UiType.footer(true), color = Palette.Muted)
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = preset.label,
                style = UiType.footer(compact).copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = if (selected) Palette.Accent else Palette.Text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (selected) {
                Icon(
                    imageVector = Glyphs.Check,
                    contentDescription = null,
                    tint = Palette.Accent,
                    modifier = Modifier.size(11.dp),
                )
            }
        }
    }
}

private fun formatKb(bytes: Int): String =
    if (bytes <= 0) "0 B" else if (bytes < 1024) "$bytes B" else "${"%.1f".format(bytes / 1024f)} KB"
