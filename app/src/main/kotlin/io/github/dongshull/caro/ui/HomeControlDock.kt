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
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.DisplayPlan
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.AudioPreferences

/**
 * 座舱通用快捷控制坞（0.3.51 改进 6 紧凑化重构 + 改进 7 语义补齐）：
 * - 2×2 全协议通用快捷磁贴改为固定紧凑横向单行（普通档 ≤96dp、compact ≤80dp，热区 ≥48dp），
 *   取消 `fillHeight` 下的无限高度膨胀，把释放的空间全部让给下方信息增强后的「车机信息」卡片；
 * - 「更多设置」与版本号已合并进 [HardwareInfoCard] 头部，控制坞由三段精简为两段；
 * - 开关类磁贴使用 `toggleable(role = Role.Switch)` + `stateDescription`，支持读屏与遥控器精确朗读开关状态。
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
    modifier: Modifier = Modifier,
) {
    val compact = LocalCompact.current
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

    val spacing = if (compact) 8.dp else 10.dp
    // 车机信息按需展开，横屏默认把空间留给快捷控制。
    var hwExpanded by rememberSaveable(fillHeight) { mutableStateOf(false) }
    val tilesFillRemaining = fillHeight && !hwExpanded
    val tileMinHeight = if (compact) 62.dp else 72.dp
    val tileMaxHeight = if (compact) 80.dp else 92.dp
    val tileModifier: RowScope.() -> Modifier = {
        if (tilesFillRemaining) {
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .heightIn(min = tileMinHeight)
        } else {
            Modifier
                .weight(1f)
                .heightIn(min = tileMinHeight, max = tileMaxHeight)
        }
    }

    Column(
        modifier,
        verticalArrangement = Arrangement.spacedBy(spacing),
    ) {
        Column(
            if (tilesFillRemaining) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(spacing),
        ) {
            Row(
                if (tilesFillRemaining) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing),
            ) {
                QuickControlTile(
                    glyph = Glyphs.Monitor,
                    title = stringResource(R.string.home_tile_fullscreen_title),
                    value = stringResource(if (fullScreenOn) R.string.home_tile_fullscreen_on else R.string.home_tile_fullscreen_off),
                    active = fullScreenOn,
                    role = Role.Switch,
                    stateText = stringResource(if (fullScreenOn) R.string.home_tile_state_on else R.string.home_tile_state_off),
                    trailing = {
                        TileStateTag(
                            text = stringResource(if (fullScreenOn) R.string.home_tile_state_on else R.string.home_tile_state_off),
                            active = fullScreenOn,
                        )
                    },
                    onClick = {
                        val next = !fullScreenOn
                        fullScreenOn = next
                        appSettings.fullScreen = next
                        Log.i("CarO-App", "首页快捷开关：全屏显示改为 ${if (next) "开启" else "关闭"}")
                        if (isSessionActive) Toast.makeText(context, nextConnectToast, Toast.LENGTH_SHORT).show()
                    },
                    modifier = tileModifier(),
                )
                QuickControlTile(
                    glyph = if (audioOn) Glyphs.Speaker else Glyphs.SpeakerOff,
                    title = stringResource(R.string.home_tile_audio),
                    value = stringResource(if (audioOn) R.string.home_tile_audio_car else R.string.home_tile_audio_phone),
                    active = audioOn,
                    role = Role.Switch,
                    stateText = stringResource(if (audioOn) R.string.home_tile_state_on else R.string.home_tile_state_off),
                    trailing = {
                        TileStateTag(
                            text = stringResource(if (audioOn) R.string.home_tile_state_on else R.string.home_tile_state_off),
                            active = audioOn,
                        )
                    },
                    onClick = {
                        val next = !audioOn
                        audioOn = next
                        audioPrefs.enabled = next
                        Log.i("CarO-App", "首页快捷开关：车机声音改为 ${if (next) "开启" else "关闭"}")
                        if (isSessionActive) Toast.makeText(context, nextConnectToast, Toast.LENGTH_SHORT).show()
                    },
                    modifier = tileModifier(),
                )
            }
            Row(
                if (tilesFillRemaining) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing),
            ) {
                QuickControlTile(
                    glyph = Glyphs.AutoLink,
                    title = stringResource(R.string.home_tile_scale_title),
                    value = scaleLabel,
                    active = scalePercent != DisplayPlan.DEFAULT_UI_SCALE,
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
                    modifier = tileModifier(),
                )
                QuickControlTile(
                    glyph = Glyphs.Power,
                    title = stringResource(R.string.home_tile_boot),
                    value = stringResource(if (bootOn) R.string.home_tile_boot_on else R.string.home_tile_boot_off),
                    active = bootOn,
                    positiveTone = true,
                    role = Role.Switch,
                    stateText = stringResource(if (bootOn) R.string.home_tile_state_on else R.string.home_tile_state_off),
                    trailing = {
                        TileStateTag(
                            text = stringResource(if (bootOn) R.string.home_tile_state_on else R.string.home_tile_state_off),
                            active = bootOn,
                            positive = true,
                        )
                    },
                    onClick = onToggleBoot,
                    modifier = tileModifier(),
                )
            }
        }

        // 下方信息增强「车机信息」卡片：仅在展开态接管剩余高度，折叠态紧贴内容不留空白。
        HardwareInfoCard(
            usbTick = usbTick,
            isSessionActive = isSessionActive,
            onOpenSettings = onOpenSettings,
            fillHeight = fillHeight,
            expandedOverride = hwExpanded,
            onExpandedChange = { hwExpanded = it },
            modifier = if (fillHeight && hwExpanded) Modifier.weight(1f) else Modifier,
        )
    }
}

@Composable
private fun QuickControlTile(
    glyph: ImageVector,
    title: String,
    value: String,
    active: Boolean,
    role: Role,
    stateText: String,
    trailing: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    positiveTone: Boolean = false,
) {
    val compact = LocalCompact.current
    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    val interactionSource = remember { MutableInteractionSource() }
    val targetBg = when {
        !enabled -> Color.Transparent
        active && positiveTone -> Palette.TilePositive
        active -> Palette.TileActive
        else -> Color.Transparent
    }
    val targetBorder = when {
        !enabled -> Color.Transparent
        active && positiveTone -> Palette.TilePositiveBorder
        active -> Palette.TileActiveBorder
        else -> Color.Transparent
    }
    val targetIconBg = when {
        !enabled -> Palette.CardElevated
        active && positiveTone -> Palette.Positive
        active -> Palette.Accent
        else -> Palette.CardElevated
    }
    val targetIconTint = when {
        !enabled -> Palette.Muted
        active && positiveTone -> Palette.OnPositive
        active -> Palette.OnAccent
        else -> Palette.Text2
    }
    val animationDuration = if (io.github.dongshull.caro.device.LocalDeviceProfile.current.enableUiAnimations) 160 else 0
    val bg by animateColorAsState(targetValue = targetBg, animationSpec = tween(animationDuration), label = "tile_bg")
    val border by animateColorAsState(targetValue = targetBorder, animationSpec = tween(animationDuration), label = "tile_border")
    val iconBg by animateColorAsState(targetValue = targetIconBg, animationSpec = tween(animationDuration), label = "tile_icon_bg")
    val iconTint by animateColorAsState(targetValue = targetIconTint, animationSpec = tween(animationDuration), label = "tile_tint")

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
            .alpha(if (enabled) 1f else 0.45f)
            .pressScale(interactionSource, enabled = enabled, pressedScale = 0.965f)
            .cockpitGlass(shape, bg, border)
            .dpadFocusRing(shape)
            .then(interactionModifier)
            .padding(horizontal = if (compact) 12.dp else 14.dp, vertical = if (compact) 8.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 12.dp),
    ) {
        Box(
            Modifier
                .size(if (compact) 34.dp else 38.dp)
                .clip(RoundedCornerShape(Dimens.ChipRadius))
                .background(iconBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(glyph, contentDescription = null, tint = iconTint, modifier = Modifier.size(if (compact) 18.dp else 20.dp))
        }
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                title,
                style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                value,
                style = UiType.footer(compact),
                color = if (active) Palette.Text2 else Palette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        trailing()
    }
}

@Composable
private fun TileStateTag(text: String, active: Boolean, positive: Boolean = false) {
    val fg = when {
        active && positive -> Palette.Positive
        active -> Palette.Accent
        else -> Palette.Muted
    }
    val bg = when {
        active && positive -> Palette.PositiveBackground
        active -> Palette.Tint
        else -> Palette.CardElevated
    }
    Text(
        text = text,
        style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
        color = fg,
        maxLines = 1,
        modifier = Modifier
            .clip(CircleShape)
            .background(bg)
            .padding(horizontal = 9.dp, vertical = 3.dp),
    )
}

/** 清晰度/缩放四段式紧凑指示条。 */
@Composable
private fun TierBars(level: Int, total: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        for (i in 1..total) {
            Box(
                Modifier
                    .size(width = 9.dp, height = 5.dp)
                    .clip(CircleShape)
                    .background(if (i <= level) Palette.Accent else Palette.Muted.copy(alpha = 0.28f)),
            )
        }
    }
}
