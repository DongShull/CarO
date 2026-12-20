package io.github.dongshull.caro.ui

import android.graphics.BitmapFactory
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.dongshull.caro.byd.FusionAppItem
import io.github.dongshull.caro.byd.FusionPresentation

/**
 * HiCar 融合桌面 CarO 内覆盖层：
 * - 非融合档（[state] == null）直接透传 [content]，零侵入经典与镜像；
 * - 融合档始终保留底层 [content]（投屏 SurfaceView），切面不销毁解码器、不重连；
 * - [FusionPresentation.overlayVisible] 为 true 时展示融合应用网格、实时通道状态、刷新与「切换经典/投屏画面」按钮；
 * - 为 false 时露出底层投屏画面，仅在右上角保留轻巧的「融合桌面」悬浮返回胶囊。
 */
@Composable
internal fun FusionPanel(
    state: FusionPresentation?,
    onLaunchApp: (attemptId: Int, appPackage: String) -> Unit,
    onRefreshApps: (attemptId: Int) -> Unit,
    onSwitchToProjection: (attemptId: Int) -> Unit,
    onSwitchToOverlay: (attemptId: Int) -> Unit,
    onBackHome: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (state == null) {
        content()
        return
    }
    Box(modifier = Modifier.fillMaxSize()) {
        // 底层投屏画面始终保活，本地切面零重连、零 Surface 重建。
        content()

        if (state.overlayVisible) {
            FusionOverlayScreen(
                state = state,
                onLaunchApp = { pkg -> onLaunchApp(state.attempt, pkg) },
                onRefreshApps = { onRefreshApps(state.attempt) },
                onSwitchToProjection = { onSwitchToProjection(state.attempt) },
                onBackHome = onBackHome,
            )
        } else {
            FusionFloatingReturnPill(
                state = state,
                onClick = { onSwitchToOverlay(state.attempt) },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 18.dp, end = 20.dp),
            )
        }
    }
}

@Composable
private fun FusionOverlayScreen(
    state: FusionPresentation,
    onLaunchApp: (String) -> Unit,
    onRefreshApps: () -> Unit,
    onSwitchToProjection: () -> Unit,
    onBackHome: () -> Unit,
) {
    val compact = LocalCompact.current
    // 拦截底层投屏 Surface 点击，避免融合页操作穿透到底层画面。
    val swallowClicks = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Palette.Background)
            .clickable(interactionSource = swallowClicks, indication = null, onClick = {})
            .padding(horizontal = if (compact) 18.dp else 28.dp, vertical = if (compact) 14.dp else 20.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 16.dp),
    ) {
        // 顶栏：标题 + 操作按钮（刷新、切换投屏画面、返回首页）
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Palette.Tint)
                        .border(1.dp, Palette.TintBorder, RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Glyphs.CarLink, contentDescription = null, tint = Palette.Accent, modifier = Modifier.size(22.dp))
                }
                Column {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("融合桌面", style = UiType.title(compact), color = Palette.Text)
                        val badgeShape = RoundedCornerShape(percent = 50)
                        val hasApps = state.listLoaded
                        Text(
                            text = if (hasApps) "${state.apps.size} 个应用" else "等待列表",
                            style = UiType.footer(compact),
                            color = if (hasApps) Palette.Positive else Palette.Text2,
                            modifier = Modifier
                                .clip(badgeShape)
                                .background(if (hasApps) Palette.PositiveBackground else Palette.CardElevated)
                                .border(1.dp, if (hasApps) Palette.PositiveBorder else Palette.CardBorder, badgeShape)
                                .padding(horizontal = 10.dp, vertical = 3.dp),
                        )
                    }
                    Text(
                        text = state.socketStatus,
                        style = UiType.footer(compact),
                        color = Palette.Text2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            FusionBarButton(
                label = "刷新列表",
                icon = Glyphs.AutoLink,
                primary = false,
                onClick = onRefreshApps,
            )
            FusionBarButton(
                label = "查看投屏画面",
                icon = Glyphs.Monitor,
                primary = true,
                onClick = onSwitchToProjection,
            )
            FusionBarButton(
                label = "首页",
                icon = Glyphs.Back,
                primary = false,
                onClick = onBackHome,
            )
        }

        // 实时通道探针条（便于实车一眼确认 type=17 / cmdId=5 / socket / 528 / 532 状态）
        FusionStatusStrip(state = state, compact = compact)

        // 主体：真实应用网格 或 等待状态卡
        if (state.apps.isNotEmpty()) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = if (compact) 124.dp else 144.dp),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 16.dp),
                verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 16.dp),
            ) {
                items(state.apps, key = { it.packageName }) { app ->
                    FusionAppTile(app = app, compact = compact, onClick = { onLaunchApp(app.packageName) })
                }
            }
        } else {
            FusionEmptyStateCard(
                state = state,
                compact = compact,
                onRefreshApps = onRefreshApps,
                onSwitchToProjection = onSwitchToProjection,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun FusionStatusStrip(state: FusionPresentation, compact: Boolean) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Palette.Card)
            .border(1.dp, Palette.CardBorder, shape)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusChip("手机声明", when (state.phoneLauncherSupport) {
                true -> "支持"
                false -> "不支持"
                null -> "未知"
            }, state.phoneLauncherSupport == true, compact)
            StatusChip("能力应答", if (state.featuresQueued) "已排队" else "等待", state.featuresQueued, compact)
            StatusChip("cmdId=5", state.cmd5Port?.toString() ?: "未收到", state.cmd5Port != null, compact)
            StatusChip("Socket", if (state.socketConnected) "已连接" else "未连", state.socketConnected, compact)
            StatusChip("528列表", if (state.listLoaded) "已收到" else "等待", state.listLoaded, compact)
            StatusChip(
                "532",
                when (state.last532Background) {
                    true -> "后台(true)"
                    false -> "前景(false)"
                    null -> "无"
                },
                state.last532Background != null,
                compact,
            )
        }
        val extra = listOfNotNull(state.lastActionNotice, state.lastPayloadSummary).joinToString("  |  ")
        if (extra.isNotEmpty()) {
            Text(
                text = extra,
                style = UiType.footer(compact),
                color = Palette.Text2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun StatusChip(label: String, value: String, active: Boolean, compact: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(if (active) Palette.Positive else Palette.Muted),
        )
        Text(
            text = "$label: $value",
            style = UiType.footer(compact),
            color = if (active) Palette.Text else Palette.Text2,
            maxLines = 1,
        )
    }
}

@Composable
private fun FusionAppTile(app: FusionAppItem, compact: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    val iconBitmap: ImageBitmap? = remember(app.packageName, app.iconPngBytes) {
        val bytes = app.iconPngBytes ?: return@remember null
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
    }
    Column(
        modifier = Modifier
            .clip(shape)
            .background(Palette.Card)
            .border(1.dp, Palette.CardBorder, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = if (compact) 14.dp else 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val iconSize = if (compact) 54.dp else 64.dp
        val iconShape = RoundedCornerShape(16.dp)
        if (iconBitmap != null) {
            Image(
                bitmap = iconBitmap,
                contentDescription = app.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(iconSize).clip(iconShape),
            )
        } else {
            val tint = remember(app.packageName) { tileColorFor(app.packageName) }
            Box(
                modifier = Modifier
                    .size(iconSize)
                    .clip(iconShape)
                    .background(tint),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = app.name.firstOrNull()?.uppercase() ?: "A",
                    color = Color.White,
                    fontSize = if (compact) 22.sp else 26.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Text(
            text = app.name,
            style = UiType.rowTitle(compact),
            color = Palette.Text,
            maxLines = 2,
            textAlign = TextAlign.Center,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun FusionEmptyStateCard(
    state: FusionPresentation,
    compact: Boolean,
    onRefreshApps: () -> Unit,
    onSwitchToProjection: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "fusion_wait")
    val pulse by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 950, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "fusion_pulse",
    )
    val cardShape = RoundedCornerShape(Dimens.CardRadius)
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.72f)
                .clip(cardShape)
                .background(Palette.Card)
                .border(1.dp, Palette.CardBorder, cardShape)
                .padding(horizontal = 28.dp, vertical = if (compact) 22.dp else 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .alpha(pulse)
                        .clip(CircleShape)
                        .background(Palette.Accent),
                )
                Text(
                    text = if (state.listLoaded) "手机已返回空列表" else "等待手机下发融合应用列表",
                    style = UiType.status,
                    color = Palette.Text,
                )
            }
            Text(
                text = state.socketStatus,
                style = UiType.cardText(compact),
                color = Palette.Text2,
                textAlign = TextAlign.Center,
            )
            Text(
                text = if (state.listLoaded) "手机当前没有可显示的融合应用。" else "请在停车后查看投屏画面和手机，确认是否有待处理的 HiCar 提示。收到列表后，可从右上角进入融合桌面。",
                style = UiType.hint,
                color = Palette.Muted,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FusionBarButton(
                    label = "刷新应用列表",
                    icon = Glyphs.AutoLink,
                    primary = true,
                    onClick = onRefreshApps,
                )
                FusionBarButton(
                    label = "查看投屏画面",
                    icon = Glyphs.Monitor,
                    primary = false,
                    onClick = onSwitchToProjection,
                )
            }
        }
    }
}

@Composable
private fun FusionBarButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    primary: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val bg = if (primary) Palette.On else Palette.Button
    val fg = if (primary) Palette.OnAccent else Palette.ButtonText
    val border = if (primary) Color.Transparent else Palette.ButtonBorder
    Row(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(16.dp))
        Text(label, style = UiType.topButton, color = fg, maxLines = 1)
    }
}

@Composable
private fun FusionFloatingReturnPill(
    state: FusionPresentation,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(percent = 50)
    Row(
        modifier = modifier
            .clip(shape)
            .background(Color(0xD9161922))
            .border(1.dp, Color(0x33FFFFFF), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(Glyphs.CarLink, contentDescription = null, tint = Color(0xFF0A84FF), modifier = Modifier.size(16.dp))
        Text(
            text = when {
                state.listLoaded -> "融合桌面 (${state.apps.size})"
                state.socketConnected && state.receivedMedia -> "融合 · 已收媒体，等待列表"
                state.socketConnected -> "融合 · 已连接，等待列表"
                state.cmd5Port != null -> "融合 · 正在连接"
                else -> "融合 · 等待列表"
            },
            style = UiType.topButton,
            color = Color(0xFFF3F4F6),
            maxLines = 1,
        )
    }
}

private val TILE_PALETTE = listOf(
    Color(0xFF2563EB),
    Color(0xFF059669),
    Color(0xFFD97706),
    Color(0xFF7C3AED),
    Color(0xFFDB2777),
    Color(0xFF0891B2),
)

private fun tileColorFor(pkg: String): Color {
    val idx = (pkg.hashCode() and Int.MAX_VALUE) % TILE_PALETTE.size
    return TILE_PALETTE[idx]
}
