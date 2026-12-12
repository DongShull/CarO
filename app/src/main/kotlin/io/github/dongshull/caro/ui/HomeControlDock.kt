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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.device.DeviceProfile
import io.github.dongshull.caro.device.LocalDeviceProfile
import io.github.dongshull.caro.platform.device.PerformanceTier
import io.github.dongshull.caro.wireless.WirelessUiState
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

@Composable
internal fun CockpitControlDock(
    audioPrefs: AudioPreferences,
    wirelessSettings: WirelessSettingsState,
    bootOn: Boolean,
    onToggleBoot: () -> Unit,
    isSessionActive: Boolean,
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val profile = LocalDeviceProfile.current
    val nextConnect = stringResource(R.string.home_tile_next_connect_toast)
    var audioOn by remember(audioPrefs) { mutableStateOf(audioPrefs.enabled) }
    val tiers = listOf(null, PerformanceTier.HIGH, PerformanceTier.MID, PerformanceTier.LOW)
    val tierIndex = tiers.indexOf(profile.manualTierOverride).coerceAtLeast(0)
    val tierLabel = stringResource(
        when (profile.manualTierOverride) {
            PerformanceTier.HIGH -> R.string.settings_perf_tier_opt_high
            PerformanceTier.MID -> R.string.settings_perf_tier_opt_mid
            PerformanceTier.LOW -> R.string.settings_perf_tier_opt_low
            null -> R.string.settings_perf_tier_opt_auto
        },
    )
    val gap = LocalUiScale.current.dp(10f, minDp = 6f, maxDp = 16f)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(gap)) {
        DockSwitch(
            Glyphs.AutoLink, Palette.TileBlue, stringResource(R.string.home_reconnect),
            wirelessSettings.connectOnBluetooth, enabled = !wirelessSettings.wiredOnly,
        ) { wirelessSettings.changeConnectOnBluetooth(!wirelessSettings.connectOnBluetooth) }
        DockSwitch(Glyphs.Speaker, Palette.TileAmber, stringResource(R.string.home_tile_audio), audioOn) {
            audioOn = !audioOn
            audioPrefs.enabled = audioOn
            if (isSessionActive) Toast.makeText(context, nextConnect, Toast.LENGTH_SHORT).show()
        }
        QuickControlTile(
            glyph = Glyphs.UiScale,
            gradient = Palette.TilePurple,
            title = stringResource(R.string.settings_perf_tier_title),
            subtitle = tierLabel,
            active = tierIndex != 0,
            role = Role.Button,
            stateText = tierLabel,
            trailing = { TierBars(level = tierIndex + 1, total = tiers.size) },
            onClick = {
                DeviceProfile.applyManualTierOverride(context, tiers[(tierIndex + 1) % tiers.size])
                if (isSessionActive) Toast.makeText(context, nextConnect, Toast.LENGTH_SHORT).show()
            },
            modifier = Modifier.fillMaxWidth(),
        )
        DockSwitch(Glyphs.Power, Palette.TileGreen, stringResource(R.string.home_tile_boot), bootOn, onClick = onToggleBoot)
        HardwareInfoCard(wired, wireless)
    }
}

@Composable
private fun DockSwitch(
    glyph: ImageVector,
    gradient: TileGradient,
    title: String,
    checked: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val state = stringResource(if (checked) R.string.home_tile_state_on else R.string.home_tile_state_off)
    QuickControlTile(
        glyph = glyph,
        gradient = gradient,
        title = title,
        subtitle = "",
        active = checked,
        role = Role.Switch,
        stateText = state,
        trailing = { PillSwitch(checked, compactOverride = true) },
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
    )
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
            modifier = Modifier.size(size * 0.56f),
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

    val minHeight = scale.dp(48f, minDp = 48f, maxDp = 64f)
    val padH = scale.dp(10f, minDp = 8f, maxDp = 18f)
    val padV = 5.dp
    val iconSize = scale.dp(34f, minDp = 30f, maxDp = 46f)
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
            if (subtitle.isNotEmpty()) Text(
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
