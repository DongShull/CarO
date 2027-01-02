package org.caro.receiver.ui

import android.widget.Toast
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.connection.DisplayPlan
import org.caro.receiver.platform.log.Log
import org.caro.receiver.settings.AppSettings
import org.caro.receiver.settings.AudioPreferences

/** 全屏、声音、缩放与开机自启的紧凑快捷控制。 */
@Composable
internal fun CockpitControlDock(
    appSettings: AppSettings,
    audioPrefs: AudioPreferences,
    bootOn: Boolean,
    onToggleBoot: () -> Unit,
    isSessionActive: Boolean,
    modifier: Modifier = Modifier,
    hostInfo: @Composable ColumnScope.() -> Unit,
) {
    val context = LocalContext.current
    val nextConnectToast = stringResource(R.string.home_tile_next_connect_toast)
    var fullScreenOn by remember(appSettings, isSessionActive) { mutableStateOf(appSettings.fullScreen) }
    var audioOn by remember(audioPrefs, isSessionActive) { mutableStateOf(audioPrefs.enabled) }
    var scalePercent by remember(appSettings, isSessionActive) { mutableStateOf(appSettings.uiScalePercent) }
    val mirror = appSettings.desktopMode == org.caro.receiver.core.session.DesktopMode.MIRROR
    var showDpi by remember { mutableStateOf(false) }
    if (showDpi) {
        DialogCard(
            title = "投屏设置",
            onDismiss = { showDpi = false },
            buttons = { ActionButton("完成", onClick = { showDpi = false }) },
        ) { ProjectionDpiSlider(appSettings) }
    }
    val scaleChoices = DisplayPlan.UI_SCALE_CHOICES
    val onText = stringResource(R.string.home_tile_boot_on)
    val offText = stringResource(R.string.home_tile_boot_off)
    val tiles = listOf(
        DockTile(
            glyph = Glyphs.Monitor,
            title = stringResource(R.string.home_tile_fullscreen_title),
            status = if (fullScreenOn) onText else offText,
            checked = fullScreenOn,
        ) {
            fullScreenOn = !fullScreenOn
            appSettings.fullScreen = fullScreenOn
            Log.i("CarO-App", "首页快捷开关：全屏显示改为 ${if (fullScreenOn) "开启" else "关闭"}")
            if (isSessionActive) Toast.makeText(context, nextConnectToast, Toast.LENGTH_SHORT).show()
        },
        DockTile(
            glyph = if (audioOn) Glyphs.Speaker else Glyphs.SpeakerOff,
            title = stringResource(R.string.home_tile_audio),
            status = if (audioOn) onText else offText,
            checked = audioOn,
        ) {
            audioOn = !audioOn
            audioPrefs.enabled = audioOn
            Log.i("CarO-App", "首页快捷开关：车机声音改为 ${if (audioOn) "开启" else "关闭"}")
            if (isSessionActive) Toast.makeText(context, nextConnectToast, Toast.LENGTH_SHORT).show()
        },
        DockTile(
            glyph = Glyphs.AutoLink,
            title = stringResource(R.string.home_tile_scale_title),
            status = if (mirror) stringResource(R.string.home_tile_scale_value, scalePercent) else "${appSettings.fusionDpi} DPI",
            checked = null,
            accentStatus = true,
        ) {
            if (!mirror) {
                showDpi = true
                return@DockTile
            }
            val index = scaleChoices.indexOf(scalePercent).coerceAtLeast(0)
            scalePercent = scaleChoices[(index + 1) % scaleChoices.size]
            appSettings.uiScalePercent = scalePercent
            Log.i("CarO-App", "首页快捷开关：界面缩放改为 $scalePercent%")
            if (isSessionActive) Toast.makeText(context, nextConnectToast, Toast.LENGTH_SHORT).show()
        },
        DockTile(
            glyph = Glyphs.Power,
            title = stringResource(R.string.home_tile_boot),
            status = if (bootOn) onText else offText,
            checked = bootOn,
            onClick = onToggleBoot,
        ),
    )

    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // 固定 2x2：两行两列，等宽等高，间距一致。
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            tiles.chunked(2).forEach { rowTiles ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    rowTiles.forEach { tile -> ControlTile(tile, Modifier.weight(1f)) }
                }
            }
        }
        hostInfo()
    }
}

/** 一块快捷开关磁贴：图标 + 标题 + 状态下行；选中态用品牌蓝底/边/点区分。 */
private data class DockTile(
    val glyph: ImageVector,
    val title: String,
    val status: String,
    val checked: Boolean?,
    val accentStatus: Boolean = false,
    val onClick: () -> Unit,
)

@Composable
private fun ControlTile(tile: DockTile, modifier: Modifier) {
    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    val active = tile.checked == true
    val interactionSource = remember { MutableInteractionSource() }
    val interaction = if (tile.checked == null) {
        Modifier.clickable(
            interactionSource = interactionSource,
            indication = LocalIndication.current,
            role = Role.Button,
            onClick = tile.onClick,
        )
    } else {
        Modifier.toggleable(
            value = tile.checked,
            interactionSource = interactionSource,
            indication = LocalIndication.current,
            role = Role.Switch,
            onValueChange = { tile.onClick() },
        )
    }
    Column(
        modifier
            .heightIn(min = 80.dp)
            .pressScale(interactionSource)
            .clip(shape)
            .background(if (active) Palette.TileActive else Palette.Card)
            .border(1.dp, if (active) Palette.TileActiveBorder else Palette.CardBorder, shape)
            .dpadFocusRing(shape)
            .then(interaction)
            .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(24.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (active) Palette.Accent else Palette.CardElevated),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    tile.glyph,
                    contentDescription = null,
                    tint = if (active) Palette.OnAccent else Palette.Text2,
                    modifier = Modifier.size(15.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            if (tile.checked != null) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (active) Palette.Accent else Palette.SwitchOff),
                )
            }
        }
        Spacer(Modifier.size(4.dp))
        Text(
            tile.title,
            style = UiType.footer(LocalCompact.current).copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
            color = Palette.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            tile.status,
            style = UiType.footer(LocalCompact.current).copy(fontSize = 11.sp),
            color = if (active || tile.accentStatus) Palette.Accent else Palette.Muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
