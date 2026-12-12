package io.github.dongshull.caro.ui

import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.DisplayPlan
import io.github.dongshull.caro.device.LocalDeviceProfile
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.AudioPreferences

/** 底部快捷磁贴排列模式：标准/大平板宽屏 1×4 单行，矮宽屏/小车机屏/窄屏 2×2 四宫格。 */
internal enum class DockTileLayout {
    ROW_4,
    GRID_2X2,
}

/** 按屏幕分档与可用宽度推导底部快捷磁贴排列（供 JVM 单测验证）。 */
internal fun resolveDockTileLayout(scale: UiScale, availableWidthDp: Float): DockTileLayout = when (scale.tier) {
    ScreenTier.STANDARD, ScreenTier.LARGE_TABLET ->
        if (availableWidthDp >= 900f) DockTileLayout.ROW_4 else DockTileLayout.GRID_2X2

    ScreenTier.COMPACT_CAR, ScreenTier.ULTRA_WIDE_SHORT -> DockTileLayout.GRID_2X2
}

/**
 * 首页底部快捷磁贴与车机信息控制坞（对齐原型 v15 卡片语言）：
 * - 4 个快捷磁贴升级为「彩色渐变图标方块 + 标题 + 一句说明 + 精致开关/档位条」，四入口各自独立专属图标零复用；
 * - 标准 1280×720 与大平板 1920×1200 采用 1×4 单行舒展排布（大平板按 [UiScale] 等比放大留白）；
 * - 思域 1024×600 与超矮横屏 844×390 采用 2×2 网格，不挤字、不截断、热区 ≥ 48dp；
 * - 下方完整保留 [HardwareInfoCard] 车机信息可折叠玻璃条与「更多设置」入口（含更新红点）。
 */
@Composable
internal fun CockpitControlDock(
    appSettings: AppSettings,
    audioPrefs: AudioPreferences,
    bootOn: Boolean,
    onToggleBoot: () -> Unit,
    isSessionActive: Boolean,
    onOpenSettings: () -> Unit,
    fillHeight: Boolean,
    narrowStrip: Boolean,
    usbTick: Int = 0,
    hwExpandedOverride: Boolean? = null,
    onHwExpandedChange: ((Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val scale = LocalUiScale.current
    val context = LocalContext.current
    val nextConnectToast = stringResource(R.string.home_tile_next_connect_toast)

    var fullScreenOn by remember(appSettings, isSessionActive) { mutableStateOf(appSettings.fullScreen) }
    var audioOn by remember(audioPrefs, isSessionActive) { mutableStateOf(audioPrefs.enabled) }
    var scalePercent by remember(appSettings, isSessionActive) { mutableIntStateOf(appSettings.uiScalePercent) }

    val scaleChoices = DisplayPlan.UI_SCALE_CHOICES
    val scaleLevel = (scaleChoices.indexOf(scalePercent).takeIf { it >= 0 } ?: 0) + 1
    val scaleLabel = if (scalePercent == DisplayPlan.DEFAULT_UI_SCALE) {
        stringResource(R.string.settings_ui_scale_default)
    } else {
        "$scalePercent%"
    }

    val tileGap = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> Dimens.SpaceSm
        ScreenTier.COMPACT_CAR -> 8.dp
        ScreenTier.STANDARD -> Dimens.SpaceMd
        ScreenTier.LARGE_TABLET -> Dimens.SpaceLg
    }
    val sectionGap = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> Dimens.SpaceSm
        ScreenTier.COMPACT_CAR -> 6.dp
        ScreenTier.STANDARD -> 10.dp
        ScreenTier.LARGE_TABLET -> Dimens.SpaceMd
    }

    var localHwExpanded by rememberSaveable(fillHeight) { mutableStateOf(false) }
    val hwExpanded = hwExpandedOverride ?: localHwExpanded
    val updateHwExpanded: (Boolean) -> Unit = { next ->
        if (onHwExpandedChange != null) onHwExpandedChange(next) else localHwExpanded = next
    }

    val fullScreenTile: @Composable (Modifier) -> Unit = { m ->
        QuickControlTile(
            glyph = Glyphs.FullScreen,
            gradient = Palette.TileBlue,
            title = stringResource(R.string.home_tile_fullscreen_title),
            subtitle = stringResource(
                if (fullScreenOn) R.string.home_tile_fullscreen_on_sub else R.string.home_tile_fullscreen_off_sub,
            ),
            active = fullScreenOn,
            role = Role.Switch,
            stateText = stringResource(if (fullScreenOn) R.string.home_tile_state_on else R.string.home_tile_state_off),
            trailing = {
                PillSwitch(
                    checked = fullScreenOn,
                    compactOverride = scale.tier == ScreenTier.COMPACT_CAR || scale.tier == ScreenTier.ULTRA_WIDE_SHORT,
                )
            },
            onClick = {
                val next = !fullScreenOn
                fullScreenOn = next
                appSettings.fullScreen = next
                Log.i("CarO-App", "首页快捷开关：全屏显示改为 ${if (next) "开启" else "关闭"}")
                if (isSessionActive) Toast.makeText(context, nextConnectToast, Toast.LENGTH_SHORT).show()
            },
            modifier = m,
        )
    }
    val audioTile: @Composable (Modifier) -> Unit = { m ->
        QuickControlTile(
            glyph = if (audioOn) Glyphs.Speaker else Glyphs.SpeakerOff,
            gradient = Palette.TileAmber,
            title = stringResource(R.string.home_tile_audio),
            subtitle = stringResource(if (audioOn) R.string.home_tile_audio_car else R.string.home_tile_audio_phone),
            active = audioOn,
            role = Role.Switch,
            stateText = stringResource(if (audioOn) R.string.home_tile_state_on else R.string.home_tile_state_off),
            trailing = {
                PillSwitch(
                    checked = audioOn,
                    compactOverride = scale.tier == ScreenTier.COMPACT_CAR || scale.tier == ScreenTier.ULTRA_WIDE_SHORT,
                )
            },
            onClick = {
                val next = !audioOn
                audioOn = next
                audioPrefs.enabled = next
                Log.i("CarO-App", "首页快捷开关：车机声音改为 ${if (next) "开启" else "关闭"}")
                if (isSessionActive) Toast.makeText(context, nextConnectToast, Toast.LENGTH_SHORT).show()
            },
            modifier = m,
        )
    }
    val scaleTile: @Composable (Modifier) -> Unit = { m ->
        QuickControlTile(
            glyph = Glyphs.UiScale,
            gradient = Palette.TilePurple,
            title = stringResource(R.string.home_tile_scale_title),
            subtitle = stringResource(R.string.home_tile_scale_value_sub, scaleLabel),
            active = true,
            highlightCard = scalePercent != DisplayPlan.DEFAULT_UI_SCALE,
            role = Role.Button,
            stateText = scaleLabel,
            trailing = { TierBars(level = scaleLevel, total = scaleChoices.size) },
            onClick = {
                val idx = scaleChoices.indexOf(scalePercent).coerceAtLeast(0)
                val next = scaleChoices[(idx + 1) % scaleChoices.size]
                scalePercent = next
                appSettings.uiScalePercent = next
                Log.i("CarO-App", "首页快捷开关：界面缩放改为 $next%")
                if (isSessionActive) Toast.makeText(context, nextConnectToast, Toast.LENGTH_SHORT).show()
            },
            modifier = m,
        )
    }
    val bootTile: @Composable (Modifier) -> Unit = { m ->
        QuickControlTile(
            glyph = Glyphs.Power,
            gradient = Palette.TileGreen,
            title = stringResource(R.string.home_tile_boot),
            subtitle = stringResource(if (bootOn) R.string.home_tile_boot_on_sub else R.string.home_tile_boot_off_sub),
            active = bootOn,
            positiveTone = true,
            role = Role.Switch,
            stateText = stringResource(if (bootOn) R.string.home_tile_state_on else R.string.home_tile_state_off),
            trailing = {
                PillSwitch(
                    checked = bootOn,
                    compactOverride = scale.tier == ScreenTier.COMPACT_CAR || scale.tier == ScreenTier.ULTRA_WIDE_SHORT,
                )
            },
            onClick = onToggleBoot,
            modifier = m,
        )
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(sectionGap),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val layout = if (narrowStrip) {
                DockTileLayout.GRID_2X2
            } else {
                resolveDockTileLayout(scale, maxWidth.value)
            }
            when (layout) {
                DockTileLayout.ROW_4 -> Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(tileGap),
                ) {
                    fullScreenTile(Modifier.weight(1f))
                    audioTile(Modifier.weight(1f))
                    scaleTile(Modifier.weight(1f))
                    bootTile(Modifier.weight(1f))
                }

                DockTileLayout.GRID_2X2 -> Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(tileGap),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(tileGap),
                    ) {
                        fullScreenTile(Modifier.weight(1f))
                        audioTile(Modifier.weight(1f))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(tileGap),
                    ) {
                        scaleTile(Modifier.weight(1f))
                        bootTile(Modifier.weight(1f))
                    }
                }
            }
        }

        HardwareInfoCard(
            usbTick = usbTick,
            isSessionActive = isSessionActive,
            onOpenSettings = onOpenSettings,
            fillHeight = fillHeight,
            expandedOverride = hwExpanded,
            onExpandedChange = updateHwExpanded,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * 彩色渐变圆角图标方块（对照原型 v15 `.tile .ic` / `.r-ic`）：
 * 激活态呈 150° 饱和渐变 + 顶部微光边 + 纯白线图标；关闭态柔化去饱和保留色系辨识。
 */
@Composable
internal fun GradientIconBadge(
    glyph: ImageVector,
    gradient: TileGradient,
    active: Boolean,
    size: Dp,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = Dimens.RadiusMd,
) {
    val shape = RoundedCornerShape(cornerRadius)
    val animationsEnabled = LocalDeviceProfile.current.enableUiAnimations
    val animMs = if (animationsEnabled) 180 else 0
    val startColor by animateColorAsState(
        targetValue = if (active) gradient.start else lerp(gradient.start, Palette.CardElevated, 0.72f),
        animationSpec = tween(animMs),
        label = "badge_grad_start",
    )
    val endColor by animateColorAsState(
        targetValue = if (active) gradient.end else lerp(gradient.end, Palette.CardElevated, 0.72f),
        animationSpec = tween(animMs),
        label = "badge_grad_end",
    )
    val iconTint by animateColorAsState(
        targetValue = if (active) Palette.OnAccent else Palette.Muted,
        animationSpec = tween(animMs),
        label = "badge_icon_tint",
    )
    Box(
        modifier = modifier
            .size(size)
            .alpha(if (active) 1f else 0.70f)
            .clip(shape)
            .background(
                Brush.linearGradient(
                    colors = listOf(startColor, endColor),
                    start = Offset.Zero,
                    end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
                ),
            )
            .then(if (active) Modifier.topEdgeSheen(cornerRadius) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = glyph,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(size * 0.52f),
        )
    }
}

@Composable
private fun QuickControlTile(
    glyph: ImageVector,
    gradient: TileGradient,
    title: String,
    subtitle: String,
    active: Boolean,
    role: Role,
    stateText: String,
    trailing: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    highlightCard: Boolean = active,
    enabled: Boolean = true,
    positiveTone: Boolean = false,
) {
    val scale = LocalUiScale.current
    val tileRadius = if (scale.tier == ScreenTier.LARGE_TABLET) Dimens.CardRadius else Dimens.SubCardRadius
    val shape = RoundedCornerShape(tileRadius)
    val interactionSource = remember { MutableInteractionSource() }
    val targetBg = when {
        !enabled -> Color.Transparent
        highlightCard && positiveTone -> Palette.TilePositive
        highlightCard -> Palette.TileActive
        else -> Color.Transparent
    }
    val targetBorder = when {
        !enabled -> Color.Transparent
        highlightCard && positiveTone -> Palette.TilePositiveBorder
        highlightCard -> Palette.TileActiveBorder
        else -> Color.Transparent
    }
    val animMs = if (LocalDeviceProfile.current.enableUiAnimations) 160 else 0
    val bg by animateColorAsState(targetValue = targetBg, animationSpec = tween(animMs), label = "tile_bg")
    val border by animateColorAsState(targetValue = targetBorder, animationSpec = tween(animMs), label = "tile_border")

    val minHeight = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 52.dp
        ScreenTier.COMPACT_CAR -> 52.dp
        ScreenTier.STANDARD -> 70.dp
        ScreenTier.LARGE_TABLET -> scale.dp(84f, minDp = 78f, maxDp = 96f)
    }
    val padH = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 10.dp
        ScreenTier.COMPACT_CAR -> 12.dp
        ScreenTier.STANDARD -> 14.dp
        ScreenTier.LARGE_TABLET -> 18.dp
    }
    val padV = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 6.dp
        ScreenTier.COMPACT_CAR -> 6.dp
        ScreenTier.STANDARD -> 11.dp
        ScreenTier.LARGE_TABLET -> 14.dp
    }
    val iconSize = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 34.dp
        ScreenTier.COMPACT_CAR -> 36.dp
        ScreenTier.STANDARD -> 42.dp
        ScreenTier.LARGE_TABLET -> scale.dp(46f, minDp = 44f, maxDp = 54f)
    }
    val iconRadius = if (scale.tier == ScreenTier.LARGE_TABLET) Dimens.RadiusLg else Dimens.RadiusMd
    val titleStyle = UiType.rowTitle(scale.tier == ScreenTier.ULTRA_WIDE_SHORT).copy(
        fontSize = scale.sp(1.30f, minSp = 13.5f, maxSp = 19f),
        fontWeight = FontWeight.Bold,
    )
    val subStyle = UiType.aux(scale).copy(
        fontSize = scale.sp(0.98f, minSp = 11f, maxSp = 14.5f),
    )

    val interactionModifier = if (role == Role.Switch) {
        Modifier
            .semantics { stateDescription = stateText }
            .toggleable(
                value = active,
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = { onClick() },
            )
    } else {
        Modifier
            .semantics { stateDescription = stateText }
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = role,
                onClick = onClick,
            )
    }

    Row(
        modifier
            .heightIn(min = minHeight)
            .alpha(if (enabled) 1f else 0.45f)
            .pressScale(interactionSource, enabled = enabled, pressedScale = 0.97f)
            .cockpitGlass(shape, bg, border)
            .dpadFocusRing(shape)
            .then(interactionModifier)
            .padding(horizontal = padH, vertical = padV),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (scale.tier == ScreenTier.LARGE_TABLET) Dimens.SpaceMd else 10.dp),
    ) {
        GradientIconBadge(
            glyph = glyph,
            gradient = gradient,
            active = active,
            size = iconSize,
            cornerRadius = iconRadius,
        )
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(if (scale.tier == ScreenTier.COMPACT_CAR) 1.dp else 2.dp),
        ) {
            Text(
                text = title,
                style = titleStyle,
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = subStyle,
                color = if (active) Palette.Text2 else Palette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        trailing()
    }
}

/** 界面缩放四段式紧凑指示条。 */
@Composable
private fun TierBars(level: Int, total: Int) {
    val scale = LocalUiScale.current
    val barW = if (scale.tier == ScreenTier.LARGE_TABLET) 11.dp else 8.dp
    val barH = if (scale.tier == ScreenTier.LARGE_TABLET) 6.dp else 5.dp
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        for (i in 1..total) {
            Box(
                Modifier
                    .size(width = barW, height = barH)
                    .clip(CircleShape)
                    .background(if (i <= level) Palette.Accent else Palette.Muted.copy(alpha = 0.28f)),
            )
        }
    }
}
