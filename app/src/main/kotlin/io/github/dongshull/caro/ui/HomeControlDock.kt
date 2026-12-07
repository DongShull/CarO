package io.github.dongshull.caro.ui

import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.dongshull.caro.BuildConfig
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.DisplayPlan
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.AudioPreferences
import io.github.dongshull.caro.update.AppUpdater
import io.github.dongshull.caro.update.UpdateState

/**
 * 座舱通用快捷控制坞（HiCar 与 CarPlay 完全共用同一套固定卡片，切换协议时零跳变、不重排）：
 * - 2×2 全协议通用快捷磁贴：全屏显示 / 车机声音 / 界面缩放 / 开机自启；
 * - 底部「更多设置」与版本号入口条。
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
    var scalePercent by remember(appSettings, isSessionActive) { mutableStateOf(appSettings.uiScalePercent) }

    val scaleChoices = DisplayPlan.UI_SCALE_CHOICES
    val scaleLevel = (scaleChoices.indexOf(scalePercent).takeIf { it >= 0 } ?: 0) + 1
    val scaleLabel = if (scalePercent == DisplayPlan.DEFAULT_UI_SCALE) {
        stringResource(R.string.settings_ui_scale_default)
    } else {
        "$scalePercent%"
    }

    val spacing = if (compact) 10.dp else 12.dp
    Column(
        modifier,
        verticalArrangement = Arrangement.spacedBy(spacing),
    ) {
        val gridModifier = if (fillHeight) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth()
        val rowModifier: ColumnScope.() -> Modifier = {
            if (fillHeight) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth().height(IntrinsicSize.Min)
        }
        val tileModifier: RowScope.() -> Modifier = {
            if (fillHeight) {
                Modifier.weight(1f).fillMaxHeight()
            } else {
                Modifier.weight(1f).fillMaxHeight().heightIn(min = if (compact) 116.dp else 132.dp)
            }
        }

        Column(
            gridModifier,
            verticalArrangement = Arrangement.spacedBy(spacing),
        ) {
            Row(
                rowModifier(),
                horizontalArrangement = Arrangement.spacedBy(spacing),
            ) {
                QuickControlTile(
                    glyph = Glyphs.Monitor,
                    title = stringResource(R.string.home_tile_fullscreen_title),
                    value = stringResource(if (fullScreenOn) R.string.home_tile_fullscreen_on else R.string.home_tile_fullscreen_off),
                    subtitle = stringResource(if (fullScreenOn) R.string.home_tile_fullscreen_on_sub else R.string.home_tile_fullscreen_off_sub),
                    active = fullScreenOn,
                    role = Role.Switch,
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
                    value = stringResource(if (audioOn) R.string.home_tile_state_on else R.string.home_tile_audio_off),
                    subtitle = stringResource(if (audioOn) R.string.home_tile_audio_car else R.string.home_tile_audio_phone),
                    active = audioOn,
                    role = Role.Switch,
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
                rowModifier(),
                horizontalArrangement = Arrangement.spacedBy(spacing),
            ) {
                QuickControlTile(
                    glyph = Glyphs.AutoLink,
                    title = stringResource(R.string.home_tile_scale_title),
                    value = scaleLabel,
                    subtitle = stringResource(R.string.home_tile_scale_sub),
                    active = scalePercent != DisplayPlan.DEFAULT_UI_SCALE,
                    role = Role.Button,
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
                    subtitle = stringResource(R.string.settings_boot_summary),
                    active = bootOn,
                    positiveTone = true,
                    role = Role.Switch,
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

        // 底部可折叠「车机硬件信息与性能画像」卡片（默认折叠为单行，不改首页布局骨架）
        HardwareInfoCard(usbTick = usbTick)

        // 底部精简「更多设置」与版本号入口条
        MoreSettingsStrip(
            scalePercent = scalePercent,
            showHint = !narrowStrip,
            onClick = onOpenSettings,
        )
    }
}

@Composable
private fun QuickControlTile(
    glyph: ImageVector,
    title: String,
    value: String,
    subtitle: String,
    active: Boolean,
    role: Role,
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
        !enabled -> Palette.Card
        active && positiveTone -> Palette.TilePositive
        active -> Palette.TileActive
        else -> Palette.Card
    }
    val targetBorder = when {
        !enabled -> Palette.CardBorder
        active && positiveTone -> Palette.TilePositiveBorder
        active -> Palette.TileActiveBorder
        else -> Palette.CardBorder
    }
    val targetIconBg = when {
        !enabled -> Palette.CardElevated
        active && positiveTone -> Palette.Positive
        active -> Palette.Accent
        else -> Palette.CardElevated
    }
    val targetIconTint = when {
        !enabled -> Palette.Muted
        active -> Palette.OnAccent
        else -> Palette.Text2
    }
    val bg by animateColorAsState(targetValue = targetBg, animationSpec = tween(160), label = "tile_bg")
    val border by animateColorAsState(targetValue = targetBorder, animationSpec = tween(160), label = "tile_border")
    val iconBg by animateColorAsState(targetValue = targetIconBg, animationSpec = tween(160), label = "tile_icon_bg")
    val iconTint by animateColorAsState(targetValue = targetIconTint, animationSpec = tween(160), label = "tile_tint")

    Column(
        modifier
            .alpha(if (enabled) 1f else 0.45f)
            .pressScale(interactionSource, enabled = enabled, pressedScale = 0.965f)
            .clip(shape)
            .background(bg)
            .topEdgeSheen(Dimens.SubCardRadius)
            .border(1.dp, border, shape)
            .dpadFocusRing(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = role,
                onClick = onClick,
            )
            .padding(horizontal = 18.dp, vertical = if (compact) 12.dp else 16.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Box(
                Modifier
                    .size(if (compact) 36.dp else 40.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(iconBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(glyph, contentDescription = null, tint = iconTint, modifier = Modifier.size(if (compact) 19.dp else 21.dp))
            }
            trailing()
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = UiType.footer(compact).copy(fontWeight = FontWeight.Medium),
                color = Palette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                value,
                style = UiType.status.copy(fontSize = if (compact) 17.sp else 20.sp),
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                style = UiType.footer(compact),
                color = if (active) Palette.Text2 else Palette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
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
            .padding(horizontal = 10.dp, vertical = 3.dp),
    )
}

/** 清晰度三段式能量条：远距离大屏一眼辨识当前画质档位。 */
@Composable
private fun TierBars(level: Int, total: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        for (i in 1..total) {
            Box(
                Modifier
                    .size(width = 14.dp, height = 5.dp)
                    .clip(CircleShape)
                    .background(if (i <= level) Palette.Accent else Palette.Muted.copy(alpha = 0.28f)),
            )
        }
    }
}

@Composable
private fun MoreSettingsStrip(scalePercent: Int, showHint: Boolean, onClick: () -> Unit) {
    val compact = LocalCompact.current
    val updateState by AppUpdater.state.collectAsState()
    val hasUpdate = BuildConfig.INCLUDE_UPDATER && (
        updateState is UpdateState.Available ||
            updateState is UpdateState.Downloading ||
            updateState is UpdateState.ReadyToInstall
        )
    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    val interactionSource = remember { MutableInteractionSource() }
    val hint = if (scalePercent != 100) {
        stringResource(R.string.home_chip_scale, scalePercent) + " · " + stringResource(R.string.home_dock_more_hint)
    } else {
        stringResource(R.string.home_dock_more_hint)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .pressScale(interactionSource, pressedScale = 0.985f)
            .clip(shape)
            .background(Palette.Card)
            .topEdgeSheen(Dimens.SubCardRadius)
            .border(1.dp, Palette.CardBorder, shape)
            .dpadFocusRing(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = if (compact) 10.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Glyphs.Gear, contentDescription = null, tint = Palette.Muted, modifier = Modifier.size(16.dp))
        Text(
            stringResource(R.string.home_dock_more_settings),
            style = UiType.action(compact).copy(fontWeight = FontWeight.Medium),
            color = Palette.Text,
            maxLines = 1,
            modifier = if (showHint) Modifier else Modifier.weight(1f),
        )
        if (showHint) {
            Text(
                hint,
                style = UiType.footer(compact),
                color = Palette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (hasUpdate) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(Palette.UpdateDot),
                )
            }
            Box(contentAlignment = Alignment.CenterEnd) {
                Text(
                    stringResource(R.string.home_version, BuildConfig.VERSION_NAME),
                    style = UiType.footer(compact).copy(
                        fontWeight = if (hasUpdate) FontWeight.Medium else FontWeight.Normal,
                    ),
                    color = if (hasUpdate) Palette.Text else Palette.Muted,
                    maxLines = 1,
                    modifier = Modifier.padding(
                        top = if (hasUpdate) 6.dp else 0.dp,
                        end = if (hasUpdate) 38.dp else 0.dp,
                    ),
                )
                if (hasUpdate) {
                    val badgeText = when (updateState) {
                        is UpdateState.ReadyToInstall -> stringResource(R.string.update_badge_ready)
                        is UpdateState.Downloading -> stringResource(R.string.update_badge_downloading_indet)
                        else -> stringResource(R.string.update_badge_available)
                    }
                    Text(
                        text = badgeText,
                        style = UiType.footer(true).copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                        color = Color.White,
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(y = (-2).dp)
                            .clip(CircleShape)
                            .background(Palette.UpdateDot)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }
        }
        Icon(Glyphs.Chevron, contentDescription = null, tint = Palette.Muted, modifier = Modifier.size(16.dp))
    }
}
