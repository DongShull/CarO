package io.github.dongshull.caro.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.DisplayPlan
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.AudioPreferences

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
    val scaleChoices = DisplayPlan.UI_SCALE_CHOICES
    val spacing = 6.dp

    Column(modifier, verticalArrangement = Arrangement.spacedBy(spacing)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(spacing)) {
            CompactControl(
                glyph = Glyphs.Monitor,
                title = stringResource(R.string.home_tile_fullscreen_title),
                checked = fullScreenOn,
                modifier = Modifier.weight(1f),
                onClick = {
                    fullScreenOn = !fullScreenOn
                    appSettings.fullScreen = fullScreenOn
                    Log.i("CarO-App", "首页快捷开关：全屏显示改为 ${if (fullScreenOn) "开启" else "关闭"}")
                    if (isSessionActive) Toast.makeText(context, nextConnectToast, Toast.LENGTH_SHORT).show()
                },
            ) { PillSwitch(fullScreenOn, compactOverride = true) }
            CompactControl(
                glyph = if (audioOn) Glyphs.Speaker else Glyphs.SpeakerOff,
                title = stringResource(R.string.home_tile_audio),
                checked = audioOn,
                modifier = Modifier.weight(1f),
                onClick = {
                    audioOn = !audioOn
                    audioPrefs.enabled = audioOn
                    Log.i("CarO-App", "首页快捷开关：车机声音改为 ${if (audioOn) "开启" else "关闭"}")
                    if (isSessionActive) Toast.makeText(context, nextConnectToast, Toast.LENGTH_SHORT).show()
                },
            ) { PillSwitch(audioOn, compactOverride = true) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(spacing)) {
            CompactControl(
                glyph = Glyphs.AutoLink,
                title = stringResource(R.string.home_tile_scale_title),
                modifier = Modifier.weight(1f),
                onClick = {
                    val index = scaleChoices.indexOf(scalePercent).coerceAtLeast(0)
                    scalePercent = scaleChoices[(index + 1) % scaleChoices.size]
                    appSettings.uiScalePercent = scalePercent
                    Log.i("CarO-App", "首页快捷开关：界面缩放改为 $scalePercent%")
                    if (isSessionActive) Toast.makeText(context, nextConnectToast, Toast.LENGTH_SHORT).show()
                },
            ) {
                Text("$scalePercent%", style = UiType.footer(true), color = Palette.Accent, maxLines = 1)
            }
            CompactControl(
                glyph = Glyphs.Power,
                title = stringResource(R.string.home_tile_boot),
                checked = bootOn,
                modifier = Modifier.weight(1f),
                onClick = onToggleBoot,
            ) { PillSwitch(bootOn, compactOverride = true) }
        }
        hostInfo()
    }
}

@Composable
private fun CompactControl(
    glyph: ImageVector,
    title: String,
    modifier: Modifier,
    onClick: () -> Unit,
    checked: Boolean? = null,
    trailing: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    val interaction = if (checked == null) {
        Modifier.clickable(role = Role.Button, onClick = onClick)
    } else {
        Modifier.toggleable(value = checked, role = Role.Switch, onValueChange = { onClick() })
    }
    Row(
        modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(Palette.Card)
            .border(1.dp, Palette.CardBorder, shape)
            .dpadFocusRing(shape)
            .then(interaction)
            .padding(horizontal = 7.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(glyph, contentDescription = null, tint = if (checked == true) Palette.Accent else Palette.Text2, modifier = Modifier.size(15.dp))
        Text(title, Modifier.weight(1f), style = UiType.footer(true), color = Palette.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        trailing()
    }
}
