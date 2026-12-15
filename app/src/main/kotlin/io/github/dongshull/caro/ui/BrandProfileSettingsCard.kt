package io.github.dongshull.caro.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.BrandProfileStore

/**
 * 502 品牌图标与品牌文字自定义卡片（统一状态源，供设置页与 HiCar 规范页 502 卡片双入口共用）。
 * 两层优先级：未设置用默认（source=default），设置后优先用户（source=user），图标与品牌文字同一优先级。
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

    val previewBitmap = remember(state.iconVersion, state.hasCustomIcon) {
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
                Text(
                    text = "当前图标来源：${if (state.hasCustomIcon) "用户自定义 (user)" else "CarO 默认 (default)"}",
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
            text = "工程限制标注（非华为官方规范）：华为官方文档未规定 502 PNG 像素尺寸、文件大小与 Android 品牌文字字数。CarO 为兼容协议单帧硬上限（65,508 字节），将导入图片自动裁切为方形 192/256px RGBA PNG 且压缩至 ≤48KB，品牌文字限制 UTF-8 ≤64 字节（对齐 Linux SDK Defines）；图标与名称修改后均在下次重新连接后生效。",
            style = UiType.footer(true),
            color = Palette.Muted,
        )
    }
}

private fun formatKb(bytes: Int): String =
    if (bytes <= 0) "0 B" else if (bytes < 1024) "$bytes B" else "${"%.1f".format(bytes / 1024f)} KB"
