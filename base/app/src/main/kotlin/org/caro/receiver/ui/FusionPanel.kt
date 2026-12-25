package org.caro.receiver.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.caro.receiver.protocolhost.FusionAppItem
import org.caro.receiver.protocolhost.FusionMedia515Parser
import org.caro.receiver.protocolhost.FusionMediaState
import org.caro.receiver.protocolhost.FusionMessageItem
import org.caro.receiver.protocolhost.isPhoneDataRequest
import org.caro.receiver.protocolhost.FusionNavRelayState
import org.caro.receiver.protocolhost.FusionPresentation
import org.caro.receiver.protocolhost.FusionSceneItem
import org.caro.receiver.protocolhost.ProjectionDrivingMode
import org.caro.receiver.platform.log.Log
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 融合主页。投屏 Surface 由 AppRoot 独立持有。 */
@Composable
internal fun FusionHomeScreen(
    state: FusionPresentation,
    columns: Int,
    iconDp: Int,
    onSaveOrder: (List<String>) -> Unit,
    onLaunchApp: (String) -> Unit,
    onRefreshApps: () -> Unit,
    onSwitchToProjection: () -> Unit,
    onBackHome: () -> Unit,
    onReply531Message: (FusionMessageItem, Int, String) -> Unit = { _, _, _ -> },
    onNavigateRelay: (FusionNavRelayState) -> Unit = {},
    onDismissNavRelay: () -> Unit = {},
) {
    val compact = LocalCompact.current
    val iconPx = with(LocalDensity.current) { iconDp.dp.roundToPx() }
    LaunchedEffect(columns, iconDp, state.apps) {
        val withIcon = state.apps.count { it.iconPngBytes != null }
        val peekHits = state.apps.count { app ->
            val bytes = app.iconPngBytes ?: return@count false
            FusionIcons.peek(app.packageName, bytes, iconPx) != null
        }
        Log.i("CarO-HiCarCaps", "融合网格 设置列数=$columns iconDp=$iconDp 应用数=${state.apps.size} 图标缓存命中=$peekHits/$withIcon")
        if (peekHits < withIcon) {
            withContext(Dispatchers.Default) { FusionIcons.prewarm(state.apps, iconPx) }
        }
    }
    val grid = rememberLazyGridState()
    val drag = remember(state.attempt, state.apps, columns, iconDp) { FusionGridDrag(grid, state.apps) }
    val saveOrder by rememberUpdatedState(onSaveOrder)
    BackHandler(enabled = drag.active != null) { drag.cancel("系统返回") }
    // 拦截底层投屏 Surface 点击，避免融合页操作穿透到底层画面。
    val swallowClicks = remember { MutableInteractionSource() }
    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Palette.Background)
                .clickable(interactionSource = swallowClicks, indication = null, onClick = { drag.cancel("点击空白") })
                // 滚动视口贴到系统导航栏，避免最后一行被固定的底部留白截断。
                .padding(horizontal = if (compact) 18.dp else 28.dp)
                .padding(top = if (compact) 14.dp else 20.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 16.dp),
        ) {
        // 顶栏：左上角回首页房子按钮 + 标题 + 右上角操作按钮（刷新列表、HiCar）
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
                val homeBoxShape = RoundedCornerShape(12.dp)
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(homeBoxShape)
                        .background(if (Palette.dark) Palette.Tint else Palette.On)
                        .border(1.dp, Palette.TintBorder, homeBoxShape)
                        .clickable {
                            Log.i("CarO-HiCarCaps", "[点击] 融合桌面回首页 来源=左上角房子按钮")
                            onBackHome()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Glyphs.Home, contentDescription = "回首页", tint = Color.White, modifier = Modifier.size(22.dp))
                }
                Column {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("融合桌面", style = UiType.title(compact), color = Palette.Text)
                        val badgeShape = RoundedCornerShape(percent = 50)
                        val hasApps = state.listLoaded || state.apps.isNotEmpty()
                        Text(
                            text = if (hasApps) "${state.apps.size} 个应用" else "加载中",
                            style = UiType.footer(compact),
                            color = if (hasApps) Palette.Positive else Palette.Text2,
                            modifier = Modifier
                                .clip(badgeShape)
                                .background(if (hasApps) Palette.PositiveBackground else Palette.CardElevated)
                                .border(1.dp, if (hasApps) Palette.PositiveBorder else Palette.CardBorder, badgeShape)
                                .padding(horizontal = 10.dp, vertical = 3.dp),
                        )
                        if (state.drivingRestrictionEnabled) {
                            when (state.drivingMode) {
                                ProjectionDrivingMode.DRIVING -> Text(
                                    text = "行车中 · P标锁定",
                                    style = UiType.footer(compact),
                                    color = Palette.Warn,
                                    modifier = Modifier
                                        .clip(badgeShape)
                                        .background(Palette.WarnBackground)
                                        .border(1.dp, Palette.WarnBorder, badgeShape)
                                        .padding(horizontal = 10.dp, vertical = 3.dp),
                                )
                                ProjectionDrivingMode.PARKING -> Text(
                                    text = "P 档",
                                    style = UiType.footer(compact),
                                    color = Palette.Text2,
                                    modifier = Modifier
                                        .clip(badgeShape)
                                        .background(Palette.CardElevated)
                                        .border(1.dp, Palette.CardBorder, badgeShape)
                                        .padding(horizontal = 10.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }
                }
            }

            FusionBarButton(
                label = "刷新列表",
                icon = Glyphs.AutoLink,
                primary = false,
                onClick = onRefreshApps,
            )
            FusionBarButton(
                label = "HiCar",
                icon = Glyphs.Monitor,
                primary = true,
                onClick = onSwitchToProjection,
            )
        }

        // 542 导航接力提示条：仅当收到手机下发真实目的地地址/坐标时显示，支持一键跳转本地导航。
        state.navRelay?.let { relay ->
            FusionNavRelayBanner(
                relay = relay,
                compact = compact,
                onNavigate = { onNavigateRelay(relay) },
                onDismiss = onDismissNavRelay,
            )
        }
        // 530 天气/日历场景卡片：仅当手机下发真实天气(Type=2)或日历(Type=1)数据时展示，无数据时完全隐藏不显示假数据。
        val weatherScene = state.scenes.lastOrNull { it.type == 2 && it.status != 1 && it.hasDisplayInfo }
        val calendarScene = state.scenes.lastOrNull { it.type == 1 && it.status != 1 && it.hasDisplayInfo }
        val activeMedia = state.media?.takeIf { it.hasDisplayInfo }
        val hasCards = activeMedia != null || weatherScene != null || calendarScene != null
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            LaunchedEffect(state.attempt, activeMedia != null, weatherScene?.id, calendarScene?.id) {
                Log.i(
                    "CarO-HiCarCaps",
                    "融合左栏 显示=$hasCards 音乐(515)显示=${activeMedia != null} " +
                        "天气(530 Type=2)显示=${weatherScene != null} id=${weatherScene?.id} " +
                        "日历(530 Type=1)显示=${calendarScene != null} id=${calendarScene?.id}",
                )
            }
            val gap = if (compact) 12.dp else 20.dp
            val cardWidth = (maxWidth * 0.30f).coerceIn(224.dp, 400.dp).coerceAtMost(maxWidth * 0.42f)
            val narrow = compact || cardWidth < 300.dp || maxHeight < 320.dp
            val gridInset = if (compact) 4.dp else 10.dp
            val gridGap = if (compact) 8.dp else 14.dp
            val gridWidth = maxWidth - gridInset * 2 - (if (hasCards) cardWidth + gap else 0.dp)
            // 每格包含图标和左右各 6dp 内边距。优先减少列数，保持图标正方形。
            val tileWidth = (iconDp + 12).dp.coerceAtLeast(84.dp)
            val visibleColumns = ((gridWidth + gridGap) / (tileWidth + gridGap)).toInt().coerceIn(1, columns)
            LaunchedEffect(gridWidth, visibleColumns, hasCards, columns) {
                drag.cancel("融合网格尺寸变化")
                Log.i("CarO-HiCarCaps", "融合布局 左栏=${if (hasCards) cardWidth else 0.dp} 网格=$gridWidth 列数=$visibleColumns/$columns")
            }
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                if (hasCards) {
                    Column(
                        modifier = Modifier.width(cardWidth).fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = gap),
                        verticalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 12.dp),
                    ) {
                        activeMedia?.let { FusionMediaCard(it, narrow) }
                        weatherScene?.let { FusionSceneCard(it, "天气", narrow) }
                        calendarScene?.let { FusionSceneCard(it, "日历", narrow) }
                    }
                }
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    if (state.apps.isNotEmpty()) {
                        val moving = drag.active
                        val edge = with(LocalDensity.current) { 44.dp.toPx() }
                        LaunchedEffect(drag, moving?.packageName) {
                            if (moving == null) return@LaunchedEffect
                            // 靠近边缘时即使手指停住也继续滚动，跨屏让位。
                            while (drag.active != null) {
                                withFrameNanos { }
                                val step = drag.scrollStep(edge)
                                if (step != 0f && grid.scrollBy(step) != 0f) drag.move(Offset.Zero)
                            }
                        }
                        Box(
                            Modifier.fillMaxSize()
                                .padding(horizontal = gridInset)
                                .pointerInput(drag) {
                                    awaitEachGesture {
                                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                        drag.suppressClick = false
                                    }
                                }
                                .pointerInput(drag) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = { drag.start(it) },
                                        onDragCancel = { drag.cancel("手势中断") },
                                        onDragEnd = { drag.finish(saveOrder) },
                                        onDrag = { change, delta ->
                                            if (drag.active != null) {
                                                change.consume()
                                                drag.move(delta)
                                            }
                                        },
                                    )
                                },
                        ) {
                            LazyVerticalGrid(
                                state = grid,
                                userScrollEnabled = moving == null,
                                columns = GridCells.Fixed(visibleColumns),
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(top = if (compact) 8.dp else 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(gridGap),
                                verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 18.dp),
                            ) {
                                items(drag.items, key = { it.packageName }) { app ->
                                    val selected = app.packageName == moving?.packageName
                                    val showParkBadge = state.drivingRestrictionEnabled && app.isParkOnly
                                    val locked = state.isDrivingRestricted && app.isParkOnly
                                    Box(if (selected) Modifier.alpha(0f) else Modifier.animateItem()) {
                                        FusionAppTile(app, compact, iconDp, showParkBadge, locked) {
                                            if (!drag.suppressClick && drag.active == null) onLaunchApp(app.packageName)
                                        }
                                    }
                                }
                            }
                            if (moving != null) {
                                val width = with(LocalDensity.current) { drag.width.toDp() }
                                val showParkBadge = state.drivingRestrictionEnabled && moving.isParkOnly
                                val locked = state.isDrivingRestricted && moving.isParkOnly
                                Box(Modifier.offset { drag.topLeft() }.width(width).scale(1.08f)) {
                                    FusionAppTile(moving, compact, iconDp, showParkBadge, locked) {}
                                }
                            }
                        }
                    } else {
                        FusionEmptyStateCard(
                            state = state,
                            compact = compact,
                            onRefreshApps = onRefreshApps,
                            onSwitchToProjection = onSwitchToProjection,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    state.launchNotice?.let { notice ->
                        val pillShape = RoundedCornerShape(percent = 50)
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 16.dp)
                                .clip(pillShape)
                                .background(Palette.CardElevated)
                                .border(1.dp, Palette.CardBorder, pillShape)
                                .padding(horizontal = 18.dp, vertical = 8.dp),
                        ) {
                            Text(notice, style = UiType.hint, color = Palette.Text)
                        }
                    }
                }
            }
        }
        }
        // 融合 531 Type=2 授权/确认自绘模态弹框：仅当收到需要用户确认的消息时全屏遮罩弹出，无确认需求不弹。
        val authDialog = state.messages.firstOrNull { it.needsUserConfirmation }
        if (authDialog != null) {
            val modalBackdrop = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.56f))
                    .clickable(interactionSource = modalBackdrop, indication = null, onClick = {}),
                contentAlignment = Alignment.Center,
            ) {
                FusionMessage531Dialog(
                    item = authDialog,
                    compact = compact,
                    onClickButton = { index, label ->
                        onReply531Message(authDialog, index, label)
                    },
                )
            }
        }
    }
}

/** 只保留当前手势的预览。手机换表时 remember 用新列表重建，旧手势取消，不写回过期顺序。 */
private class FusionGridDrag(private val grid: LazyGridState, private val original: List<FusionAppItem>) {
    var items by mutableStateOf(original)
        private set
    var active by mutableStateOf<FusionAppItem?>(null)
        private set
    // 系统返回可能早于手指抬起，直到下一次按下前都不把这次长按当作点击。
    var suppressClick = false
    var width = 0
        private set
    private var from = 0
    private var pointer by mutableStateOf(Offset.Zero)
    private var grab = Offset.Zero
    private var before = original

    private fun hit(position: Offset) = grid.layoutInfo.let { layout ->
        // 主轴 item.offset 不含起始 contentPadding，指针坐标包含。
        val y = position.y + layout.viewportStartOffset
        layout.visibleItemsInfo.firstOrNull { item ->
            position.x >= item.offset.x && position.x < item.offset.x + item.size.width &&
                y >= item.offset.y && y < item.offset.y + item.size.height
        }
    }

    fun start(position: Offset) {
        val item = hit(position) ?: return
        val app = items.getOrNull(item.index)?.takeIf { it.packageName == item.key } ?: return
        suppressClick = true
        before = items
        from = item.index
        width = item.size.width
        pointer = position
        grab = position - Offset(item.offset.x.toFloat(), (item.offset.y - grid.layoutInfo.viewportStartOffset).toFloat())
        active = app
        Log.i("CarO-HiCarCaps", "融合长按开始 ${app.packageName} 第${from + 1}位")
    }

    fun topLeft(): IntOffset {
        val pos = pointer - grab
        return IntOffset(pos.x.roundToInt(), pos.y.roundToInt())
    }

    fun scrollStep(edge: Float): Float {
        val height = grid.layoutInfo.viewportSize.height
        val y = pointer.y
        return when {
            y < edge -> (y - edge).coerceAtLeast(-edge) * 0.25f
            y > height - edge -> (y - height + edge).coerceAtMost(edge) * 0.25f
            else -> 0f
        }
    }

    fun move(delta: Offset) {
        val app = active ?: return
        pointer += delta
        val target = hit(pointer)?.index ?: return
        val source = items.indexOfFirst { it.packageName == app.packageName }
        if (target !in items.indices || source < 0 || source == target) return
        items = items.toMutableList().apply { add(target, removeAt(source)) }
    }

    fun finish(save: (List<String>) -> Unit) {
        val app = active ?: return
        active = null
        val to = items.indexOfFirst { it.packageName == app.packageName }
        Log.i("CarO-HiCarCaps", "融合落位 ${app.packageName} 第${from + 1}位 → 第${to + 1}位")
        save(items.map { it.packageName })
    }

    fun cancel(reason: String) {
        val app = active ?: return
        Log.i("CarO-HiCarCaps", "取消融合拖动 ${app.packageName}，$reason，留在融合页")
        active = null
        items = before
    }
}

@Composable
private fun FusionAppTile(
    app: FusionAppItem,
    compact: Boolean,
    iconDp: Int,
    showParkBadge: Boolean,
    locked: Boolean,
    onClick: () -> Unit,
) {
    val tileShape = RoundedCornerShape(18.dp)
    val iconSize = iconDp.dp
    val pixels = with(LocalDensity.current) { iconSize.roundToPx() }
    val iconBitmap = app.iconPngBytes?.let { bytes ->
        key(app.packageName, pixels) {
            // 同步查内存缓存作为首帧初值，避免进出融合桌面、滚动复用或 528 刷新时先闪一帧首字母占位。
            val initial = FusionIcons.peek(app.packageName, bytes, pixels)
            val image by produceState<ImageBitmap?>(initialValue = initial, bytes) {
                val hit = FusionIcons.peek(app.packageName, bytes, pixels)
                if (hit != null) {
                    if (value !== hit) value = hit
                    return@produceState
                }
                value = withContext(Dispatchers.Default) {
                    try {
                        FusionIcons.decode(app.packageName, bytes, pixels)
                    } catch (error: RuntimeException) {
                        Log.w("CarO-HiCarCaps", "融合图标解码失败 ${app.packageName}", error)
                        null
                    }
                }
            }
            image
        }
    }
    val iconShape = RoundedCornerShape(if (compact) 16.dp else 18.dp)
    val lockedFilter = remember(locked) {
        if (locked) ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0.15f) }) else null
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(tileShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = if (compact) 8.dp else 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp, Alignment.CenterVertically),
    ) {
        Box(modifier = Modifier.width(iconSize).aspectRatio(1f)) {
            if (iconBitmap != null) {
                Image(
                    bitmap = iconBitmap,
                    contentDescription = app.name,
                    contentScale = ContentScale.Crop,
                    colorFilter = lockedFilter,
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(if (locked) 0.45f else 1f)
                        .clip(iconShape)
                        .border(0.5.dp, Palette.CardBorder.copy(alpha = 0.4f), iconShape),
                )
            } else {
                val tint = remember(app.packageName) { tileColorFor(app.packageName) }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(if (locked) 0.45f else 1f)
                        .clip(iconShape)
                        .background(tint),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = app.name.firstOrNull()?.uppercase() ?: "A",
                        color = Color.White,
                        fontSize = (iconDp * 0.38f).coerceIn(18f, 42f).sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            if (showParkBadge) {
                // 照经典桌面 HiCar 原厂 P 标样式：蓝色实心圆 + 白字 P + 细白描边与轻阴影，直径约图标边长 1/3 并略突出右下边缘。
                val badgeSize = (iconDp / 3f).coerceIn(20f, 34f).dp
                val protrude = (badgeSize.value * 0.14f).coerceIn(2.5f, 5f).dp
                val badgeFont = (badgeSize.value * 0.56f).coerceIn(11f, 19f).sp
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .offset(x = protrude, y = protrude)
                        .size(badgeSize)
                        .shadow(elevation = 2.dp, shape = CircleShape, clip = false)
                        .clip(CircleShape)
                        .background(Color(0xFF0A59F7))
                        .border(1.5.dp, Color.White, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "P",
                        color = Color.White,
                        fontSize = badgeFont,
                        lineHeight = badgeFont,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
        Text(
            text = app.name,
            style = UiType.rowTitle(compact),
            color = Palette.Text,
            fontSize = (iconDp * (16f / 74f)).coerceIn(13f, 22f).sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().alpha(if (locked) 0.45f else 1f),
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
                    text = if (state.listLoaded) "暂无可显示的应用" else "正在获取手机应用列表…",
                    style = UiType.status,
                    color = Palette.Text,
                )
            }
            Text(
                text = if (state.listLoaded) "手机当前没有可显示的融合应用。" else "连接就绪后会自动同步手机应用列表，稍候片刻即可显示。",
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
                    label = "HiCar",
                    icon = Glyphs.Monitor,
                    primary = false,
                    onClick = onSwitchToProjection,
                )
            }
        }
    }
}

@Composable
private fun FusionMediaCard(
    media: FusionMediaState,
    compact: Boolean,
) {
    val coverDp = if (compact) 46.dp else 54.dp
    val coverPx = with(LocalDensity.current) { coverDp.roundToPx() }
    val displayBytes = media.coverBytes ?: media.appIconBytes
    val coverKey = if (media.coverBytes != null) "media515_cover" else "media515_app_icon"
    val coverBitmap = displayBytes?.let { bytes ->
        key(coverKey, bytes.size, bytes.contentHashCode(), coverPx) {
            val initial = FusionIcons.peek(coverKey, bytes, coverPx)
            val image by produceState<ImageBitmap?>(initialValue = initial, bytes) {
                val hit = FusionIcons.peek(coverKey, bytes, coverPx)
                if (hit != null) {
                    if (value !== hit) value = hit
                    return@produceState
                }
                value = withContext(Dispatchers.Default) {
                    try {
                        FusionIcons.decode(coverKey, bytes, coverPx)
                    } catch (error: RuntimeException) {
                        Log.w("CarO-HiCarCaps", "融合515封面解码失败 key=$coverKey bytes=${bytes.size}", error)
                        null
                    }
                }
            }
            image
        }
    }
    val barShape = RoundedCornerShape(14.dp)
    val coverShape = RoundedCornerShape(10.dp)
    val badgeShape = RoundedCornerShape(percent = 50)
    val statusText = FusionMedia515Parser.statusLabel(media.status)
    val progressText = formatMediaProgress(media.elapsedSec, media.totalSec)
    val progressFraction = mediaProgressFraction(media.elapsedSec, media.totalSec)
    val progressFillColor = Palette.Accent.copy(
        alpha = when {
            media.playing -> if (Palette.dark) 0.20f else 0.14f
            else -> if (Palette.dark) 0.13f else 0.09f
        },
    )
    val subtitle = listOfNotNull(
        media.artist?.takeIf { it.isNotBlank() },
        media.appName?.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(barShape)
            .background(Palette.Card)
            .drawBehind {
                val fraction = progressFraction ?: return@drawBehind
                if (fraction > 0f) {
                    drawRect(
                        color = progressFillColor,
                        topLeft = Offset.Zero,
                        size = Size(size.width * fraction, size.height),
                    )
                }
            }
            .border(1.dp, Palette.CardBorder, barShape)
            .padding(horizontal = if (compact) 12.dp else 16.dp, vertical = if (compact) 8.dp else 10.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(coverDp)
                    .clip(coverShape)
                    .background(Palette.CardElevated)
                    .border(0.5.dp, Palette.CardBorder, coverShape),
                contentAlignment = Alignment.Center,
            ) {
                if (coverBitmap != null) {
                    Image(
                        bitmap = coverBitmap,
                        contentDescription = media.name ?: "专辑封面",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        text = "♪",
                        color = Palette.Accent,
                        fontSize = if (compact) 18.sp else 20.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = media.name?.takeIf { it.isNotBlank() } ?: media.artist.orEmpty(),
                    style = UiType.rowTitle(compact),
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotEmpty()) {
                    Text(
                        text = subtitle,
                        style = UiType.footer(compact),
                        color = Palette.Text2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (progressText != null) {
                Text(
                    text = progressText,
                    modifier = Modifier.weight(1f),
                    overflow = TextOverflow.Ellipsis,
                    style = UiType.footer(compact),
                    color = Palette.Text2,
                    maxLines = 1,
                )
            }
            Text(
                text = statusText,
                maxLines = 1,
                style = UiType.footer(compact),
                color = if (media.playing) Palette.Positive else Palette.Text2,
                modifier = Modifier
                    .clip(badgeShape)
                    .background(if (media.playing) Palette.PositiveBackground else Palette.CardElevated)
                    .border(1.dp, if (media.playing) Palette.PositiveBorder else Palette.CardBorder, badgeShape)
                    .padding(horizontal = 10.dp, vertical = 3.dp),
            )
        }
    }
}

internal fun mediaProgressFraction(elapsedSec: Int?, totalSec: Int?): Float? {
    if (elapsedSec == null || totalSec == null || totalSec <= 0) return null
    return (elapsedSec.toFloat() / totalSec.toFloat()).coerceIn(0f, 1f)
}

private fun formatMediaProgress(elapsedSec: Int?, totalSec: Int?): String? {
    fun fmt(sec: Int): String {
        val safe = sec.coerceAtLeast(0)
        val m = safe / 60
        val s = safe % 60
        return "%d:%02d".format(m, s)
    }
    return when {
        elapsedSec != null && totalSec != null && totalSec > 0 -> "${fmt(elapsedSec)} / ${fmt(totalSec)}"
        elapsedSec != null -> fmt(elapsedSec)
        totalSec != null && totalSec > 0 -> fmt(totalSec)
        else -> null
    }
}

@Composable
private fun FusionSceneCard(
    item: FusionSceneItem,
    tagLabel: String,
    compact: Boolean,
) {
    val iconDp = if (compact) 34.dp else 40.dp
    val iconPx = with(LocalDensity.current) { iconDp.roundToPx() }
    val imageBytes = item.infoImageBytes ?: item.appIconBytes
    val cacheKey = "scene530_${item.type ?: 0}_${item.id}"
    val bitmap = imageBytes?.let { bytes ->
        key(cacheKey, bytes.size, bytes.contentHashCode(), iconPx) {
            val initial = FusionIcons.peek(cacheKey, bytes, iconPx)
            val image by produceState<ImageBitmap?>(initialValue = initial, bytes) {
                val hit = FusionIcons.peek(cacheKey, bytes, iconPx)
                if (hit != null) {
                    if (value !== hit) value = hit
                    return@produceState
                }
                value = withContext(Dispatchers.Default) {
                    try {
                        FusionIcons.decode(cacheKey, bytes, iconPx)
                    } catch (error: RuntimeException) {
                        Log.w("CarO-HiCarCaps", "融合530场景图标解码失败 key=$cacheKey bytes=${bytes.size}", error)
                        null
                    }
                }
            }
            image
        }
    }
    val cardShape = RoundedCornerShape(14.dp)
    val iconShape = RoundedCornerShape(10.dp)
    val badgeShape = RoundedCornerShape(percent = 50)
    val primaryText = when (item.type) {
        2 -> item.mainText?.takeIf { it.isNotBlank() } ?: item.title.orEmpty()
        else -> item.title?.takeIf { it.isNotBlank() } ?: item.mainText.orEmpty()
    }
    val secondaryRaw = when (item.type) {
        2 -> item.subText
        else -> listOfNotNull(
            item.mainText?.takeIf { it.isNotBlank() && it != primaryText },
            item.subText?.takeIf { it.isNotBlank() },
        ).joinToString(" · ").takeIf { it.isNotEmpty() }
    }
    val secondaryText = secondaryRaw?.replace(Regex("""\s*\n\s*"""), " · ")?.trim()
    Row(
        modifier = Modifier.fillMaxWidth()
            .clip(cardShape)
            .background(Palette.Card)
            .border(1.dp, Palette.CardBorder, cardShape)
            .padding(horizontal = if (compact) 12.dp else 14.dp, vertical = if (compact) 8.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = tagLabel,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(iconDp)
                    .clip(iconShape)
                    .background(Palette.CardElevated),
            )
        } else {
            Text(
                text = tagLabel,
                style = UiType.footer(compact),
                color = Palette.Accent,
                modifier = Modifier
                    .clip(badgeShape)
                    .background(Palette.Tint)
                    .border(1.dp, Palette.TintBorder, badgeShape)
                    .padding(horizontal = 9.dp, vertical = 4.dp),
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (primaryText.isNotEmpty()) {
                Text(
                    text = primaryText,
                    style = UiType.rowTitle(compact),
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!secondaryText.isNullOrEmpty()) {
                Text(
                    text = secondaryText,
                    style = UiType.footer(compact),
                    color = Palette.Text2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            item.optText?.takeIf { it.isNotBlank() }?.let { opt ->
                Text(
                    text = opt,
                    style = UiType.footer(compact),
                    color = Palette.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun FusionNavRelayBanner(
    relay: FusionNavRelayState,
    compact: Boolean,
    onNavigate: () -> Unit,
    onDismiss: () -> Unit,
) {
    val barShape = RoundedCornerShape(14.dp)
    val btnShape = RoundedCornerShape(10.dp)
    val coordText = if (relay.hasValidCoords) {
        "%.5f, %.5f".format(relay.latitude, relay.longitude)
    } else null
    val detailText = listOfNotNull(
        relay.address?.takeIf { it != relay.title },
        coordText,
    ).joinToString(" · ")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(barShape)
            .background(Palette.Card)
            .border(1.dp, Palette.TintBorder, barShape)
            .padding(horizontal = if (compact) 12.dp else 16.dp, vertical = if (compact) 8.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "导航接力 · ${relay.title}",
                style = UiType.rowTitle(compact),
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (detailText.isNotEmpty()) {
                Text(
                    text = detailText,
                    style = UiType.footer(compact),
                    color = Palette.Text2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(
            modifier = Modifier
                .clip(btnShape)
                .background(Palette.On)
                .clickable(onClick = onNavigate)
                .padding(horizontal = 12.dp, vertical = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("去导航", style = UiType.footer(compact), color = Palette.OnAccent, maxLines = 1)
        }
        Box(
            modifier = Modifier
                .clip(btnShape)
                .background(Palette.Button)
                .border(1.dp, Palette.ButtonBorder, btnShape)
                .clickable(onClick = onDismiss)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("关闭", style = UiType.footer(compact), color = Palette.ButtonText, maxLines = 1)
        }
    }
}

@Composable
private fun FusionMessage531Dialog(
    item: FusionMessageItem,
    compact: Boolean,
    onClickButton: (Int, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cardShape = RoundedCornerShape(Dimens.CardRadius)
    val iconShape = RoundedCornerShape(10.dp)
    val btnShape = RoundedCornerShape(10.dp)
    val iconDp = if (compact) 32.dp else 38.dp
    val iconPx = with(LocalDensity.current) { iconDp.roundToPx() }
    val iconKey = "msg531_${item.id}"
    val appIconBitmap = item.appIconBytes?.let { bytes ->
        key(iconKey, bytes.size, bytes.contentHashCode(), iconPx) {
            val initial = FusionIcons.peek(iconKey, bytes, iconPx)
            val image by produceState<ImageBitmap?>(initialValue = initial, bytes) {
                val hit = FusionIcons.peek(iconKey, bytes, iconPx)
                if (hit != null) {
                    if (value !== hit) value = hit
                    return@produceState
                }
                value = withContext(Dispatchers.Default) {
                    try {
                        FusionIcons.decode(iconKey, bytes, iconPx)
                    } catch (error: RuntimeException) {
                        Log.w("CarO-HiCarCaps", "融合531弹框图标解码失败 key=$iconKey bytes=${bytes.size}", error)
                        null
                    }
                }
            }
            image
        }
    }
    val headerTitle = item.title?.takeIf { it.isNotBlank() }
        ?: item.appName?.takeIf { it.isNotBlank() }
        ?: "HiCar 授权确认"
    val buttons = listOfNotNull(
        item.button1?.let { 1 to it },
        item.button2?.let { 2 to it },
        item.button3?.let { 3 to it },
    )
    Column(
        modifier = modifier
            .fillMaxWidth(if (compact) 0.88f else 0.56f)
            .shadow(12.dp, cardShape)
            .clip(cardShape)
            .background(Palette.CardElevated)
            .border(1.dp, Palette.Accent.copy(alpha = 0.50f), cardShape)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 22.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (appIconBitmap != null) {
                Image(
                    bitmap = appIconBitmap,
                    contentDescription = headerTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(iconDp)
                        .clip(iconShape)
                        .background(Palette.Card),
                )
            }
            Text(
                text = headerTitle,
                style = UiType.title(compact),
                color = Palette.Text,
                modifier = Modifier.weight(1f),
            )
        }
        val mainText = item.mainText
        if (!mainText.isNullOrBlank()) {
            Text(
                text = mainText,
                style = UiType.rowTitle(compact),
                color = Palette.Text,
            )
        }
        val subText = item.subText
        if (!subText.isNullOrBlank()) {
            Text(
                text = subText,
                style = UiType.hint,
                color = Palette.Text2,
            )
        }
        val optText = item.optText
        if (!optText.isNullOrBlank()) {
            Text(
                text = optText,
                style = UiType.footer(compact),
                color = Palette.Muted,
            )
        }
        if (item.isPhoneDataRequest) {
            Text(
                text = "点「允许」后记住这台手机的选择。可在设置的配对记录中撤销。",
                style = UiType.footer(compact),
                color = Palette.Text2,
            )
        }
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
        ) {
            buttons.forEach { (idx, label) ->
                val primary = idx == 1
                Box(
                    modifier = Modifier
                        .clip(btnShape)
                        .background(if (primary) Palette.On else Palette.Button)
                        .border(1.dp, if (primary) Color.Transparent else Palette.ButtonBorder, btnShape)
                        .clickable { onClickButton(idx, label) }
                        .padding(horizontal = 16.dp, vertical = 9.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = UiType.topButton,
                        color = if (primary) Palette.OnAccent else Palette.ButtonText,
                        maxLines = 1,
                    )
                }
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

/** 按原始内容验证命中，防止同包换图或换手机后使用旧图。内存限额包括压缩数据。 */
internal object FusionIcons {
    private data class Icon(val bytes: ByteArray, val bitmap: Bitmap, val image: ImageBitmap)
    private val icons = object : LruCache<String, Icon>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Icon) = value.bytes.size + value.bitmap.allocationByteCount
    }

    /** 545 重置时清空全部内存图标缓存，返回清理前条目数。 */
    fun clear(): Int {
        val before = icons.snapshot().size
        icons.evictAll()
        Log.i("CarO-HiCarCaps", "545 融合内存图标缓存已清空：清理前=$before -> 清理后=0")
        return before
    }

    /** 仅同步查内存缓存，不触发解码或 IO；供组合首帧直接贴图避免闪首字母。 */
    fun peek(pkg: String, bytes: ByteArray, pixels: Int): ImageBitmap? {
        if (pixels <= 0) return null
        val entry = icons.get("$pkg@$pixels") ?: return null
        return if (entry.bytes === bytes || entry.bytes.contentEquals(bytes)) entry.image else null
    }

    /** 后台按显示顺序预解码图标进 LruCache，超预算时停止以免挤掉首屏图标。 */
    fun prewarm(apps: List<FusionAppItem>, iconDp: Int, density: Float, maxCount: Int = 36) {
        prewarm(apps, (iconDp * density).roundToInt(), maxCount)
    }

    fun prewarm(apps: List<FusionAppItem>, pixels: Int, maxCount: Int = 36) {
        if (pixels <= 0 || apps.isEmpty()) return
        val started = System.nanoTime()
        var hits = 0
        var decoded = 0
        var skipped = 0
        val budget = (icons.maxSize() * 3) / 4
        for (app in apps.take(maxCount)) {
            val bytes = app.iconPngBytes ?: continue
            if (peek(app.packageName, bytes, pixels) != null) {
                hits++
                continue
            }
            if (icons.size() >= budget) {
                skipped++
                continue
            }
            try {
                if (decode(app.packageName, bytes, pixels) != null) decoded++
            } catch (error: RuntimeException) {
                Log.w("CarO-HiCarCaps", "融合图标预解码失败 ${app.packageName}", error)
            }
        }
        if (decoded > 0 || skipped > 0) {
            Log.i(
                "CarO-HiCarCaps",
                "融合图标预解码 px=$pixels 总=${apps.size} 命中=$hits 新解=$decoded 跳过=$skipped 耗时=${(System.nanoTime() - started) / 1_000_000}ms",
            )
        }
    }

    fun decode(pkg: String, bytes: ByteArray, pixels: Int): ImageBitmap? {
        if (pixels <= 0) return null
        peek(pkg, bytes, pixels)?.let { return it }
        val key = "$pkg@$pixels"
        val started = System.nanoTime()
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        val edge = maxOf(options.outWidth, options.outHeight)
        if (edge <= 0) return null
        options.inSampleSize = Integer.highestOneBit((edge / pixels).coerceAtLeast(1))
        options.inJustDecodeBounds = false
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        val image = bitmap.asImageBitmap()
        icons.put(key, Icon(bytes, bitmap, image))
        Log.i("CarO-HiCarCaps", "融合图标解码 $pkg 采样=${options.inSampleSize} 耗时=${(System.nanoTime() - started) / 1_000_000}ms")
        return image
    }
}
