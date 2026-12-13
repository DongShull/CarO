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
import io.github.dongshull.caro.projection.api.ProjectionViewState
import io.github.dongshull.caro.wireless.WirelessUiState
import io.github.dongshull.caro.settings.AudioPreferences

/** 底部快捷磁贴排列模式：标准/大平板宽屏 1×4 单行，矮宽屏/小车机屏/窄屏 2×2 四宫格。 */
internal enum class DockTileLayout {
    ROW_4,
    GRID_2X2,
}

/** 按屏幕分档与 Dock 实际可用宽度推导底部快捷磁贴排列。 */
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
    extensionView: ProjectionViewState?,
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
    val scale = LocalUiScale.current
    val gap = scale.dp(10f, minDp = 6f, maxDp = 16f)
    val reconnect: @Composable (Modifier) -> Unit = { tile ->
        DockSwitch(
            Glyphs.AutoLink, Palette.TileBlue, stringResource(R.string.home_reconnect),
            wirelessSettings.connectOnBluetooth && !wirelessSettings.wiredOnly, tile,
            enabled = !wirelessSettings.wiredOnly,
        ) { wirelessSettings.changeConnectOnBluetooth(!wirelessSettings.connectOnBluetooth) }
    }
    val audio: @Composable (Modifier) -> Unit = { tile ->
        DockSwitch(
            if (audioOn) Glyphs.Speaker else Glyphs.SpeakerOff,
            Palette.TileAmber, stringResource(R.string.home_tile_audio), audioOn, tile,
        ) {
            audioOn = !audioOn
            audioPrefs.enabled = audioOn
            if (isSessionActive) Toast.makeText(context, nextConnect, Toast.LENGTH_SHORT).show()
        }
    }
    val quality: @Composable (Modifier) -> Unit = { tile ->
        QuickControlTile(
            glyph = Glyphs.UiScale,
            gradient = Palette.TilePurple,
            title = stringResource(R.string.home_quality),
            subtitle = tierLabel,
            active = tierIndex != 0,
            role = Role.Button,
            stateText = tierLabel,
            trailing = {},
            onClick = {
                DeviceProfile.applyManualTierOverride(context, tiers[(tierIndex + 1) % tiers.size])
                if (isSessionActive) Toast.makeText(context, nextConnect, Toast.LENGTH_SHORT).show()
            },
            modifier = tile,
        )
    }
    val boot: @Composable (Modifier) -> Unit = { tile ->
        DockSwitch(Glyphs.Power, Palette.TileGreen, stringResource(R.string.home_tile_boot), bootOn, tile, onClick = onToggleBoot)
    }

    BoxWithConstraints(modifier) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gap)) {
            if (resolveDockTileLayout(scale, maxWidth.value) == DockTileLayout.ROW_4) {
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    reconnect(Modifier.weight(1f))
                    audio(Modifier.weight(1f))
                    quality(Modifier.weight(1f))
                    boot(Modifier.weight(1f))
                }
            } else if (maxWidth >= 326.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    reconnect(Modifier.weight(1f))
                    audio(Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    quality(Modifier.weight(1f))
                    boot(Modifier.weight(1f))
                }
            } else {
                reconnect(Modifier.fillMaxWidth())
                audio(Modifier.fillMaxWidth())
                quality(Modifier.fillMaxWidth())
                boot(Modifier.fillMaxWidth())
            }
            HardwareInfoCard(wired, wireless, extensionView, audioOn = audioOn)
        }
    }
}

@Composable
private fun DockSwitch(
    glyph: ImageVector,
    gradient: TileGradient,
    title: String,
    checked: Boolean,
    modifier: Modifier,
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
        modifier = modifier,
        enabled = enabled,
    )
}

/** 用色调区分功能，深浅主题下保持图标对比度。 */
@Composable
internal fun GradientIconBadge(
    glyph: ImageVector,
    gradient: TileGradient,
    active: Boolean,
    size: Dp,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = Dimens.RadiusMd,
) {
    val color = if (Palette.dark) gradient.start else gradient.end
    val background = lerp(Palette.CardElevated, color, if (active) 0.16f else 0.08f)
    val foreground = lerp(color, Palette.Text, if (active) 0.35f else 0.55f)
    Box(
        modifier.size(size).clip(RoundedCornerShape(cornerRadius)).background(background),
        contentAlignment = Alignment.Center,
    ) {
        Icon(glyph, contentDescription = null, tint = foreground, modifier = Modifier.size(size * 0.56f))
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
        !enabled -> Palette.Card
        highlightCard && positiveTone -> Palette.TilePositive
        highlightCard -> Palette.TileActive
        else -> Color.Transparent
    }
    val targetBorder = when {
        !enabled -> Palette.Card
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
        fontSize = scale.sp(1.10f, minSp = 12f, maxSp = 16f),
        fontWeight = FontWeight.SemiBold,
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
            .cockpitPanel(shape, bg, border)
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
