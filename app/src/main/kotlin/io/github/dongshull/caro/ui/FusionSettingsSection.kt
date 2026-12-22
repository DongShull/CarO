package io.github.dongshull.caro.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.settings.AppSettings
import kotlin.math.roundToInt

@Composable
internal fun FusionSettingsSection(settings: AppSettings) {
    var dpi by remember(settings) { mutableIntStateOf(settings.fusionDpi) }
    var reset by remember { mutableStateOf(false) }
    val columns = settings.fusionGridColumns
    val size = settings.fusionIconSizeDp
    val sliderColors = SliderDefaults.colors(
        thumbColor = Palette.On,
        activeTrackColor = Palette.On,
        inactiveTrackColor = Palette.SegmentBackground,
    )
    SettingsGroup("融合桌面") {
        GroupRow {
            RowHeader(
                "融合投屏 DPI · $dpi",
                help = "仅融合档使用，范围 120 至 640，每次调整 10。不影响经典界面缩放和应用图标。",
                summary = "改完断开重连生效。调低 DPI 可缩小导航栏和投屏界面。",
            )
            Slider(
                value = dpi.toFloat(),
                onValueChange = { value ->
                    val next = (value / 10).roundToInt() * 10
                    if (dpi != next) {
                        settings.fusionDpi = next
                        dpi = next
                    }
                },
                valueRange = 120f..640f,
                steps = 51,
                colors = sliderColors,
            )
        }
        GroupRow {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                RowHeader("每行应用数上限", null, Modifier.weight(1f), summary = "3 至 10 个，空间不足时自动减少列数")
                ActionButton("−", onClick = { settings.fusionGridColumns = columns - 1 }, enabled = columns > 3)
                Text("$columns", style = UiType.status, color = Palette.Text)
                ActionButton("+", onClick = { settings.fusionGridColumns = columns + 1 }, enabled = columns < 10)
            }
        }
        GroupRow(spacing = 8.dp) {
            RowHeader("图标大小 · $size dp", null, summary = "即时生效。图标变大时每行应用数可能减少。")
            Slider(
                value = size.toFloat(),
                onValueChange = { value ->
                    val next = value.roundToInt()
                    if (next != size) settings.fusionIconSizeDp = next
                },
                valueRange = 48f..160f,
                colors = sliderColors,
            )
            Icon(Glyphs.CarLink, "图标大小预览", Modifier.size(size.dp), tint = Palette.Accent)
        }
        GroupRow {
            ActionButton("恢复默认", onClick = { reset = true })
        }
    }
    if (reset) {
        DialogCard(
            title = "恢复融合桌面默认设置？",
            onDismiss = { reset = false },
            buttons = {
                ActionButton("取消", onClick = { reset = false })
                ActionButton("确认恢复", kind = ActionKind.PRIMARY, onClick = {
                    dpi = AppSettings.DEFAULT_FUSION_DPI
                    settings.fusionDpi = dpi
                    settings.fusionGridColumns = AppSettings.DEFAULT_FUSION_COLUMNS
                    settings.fusionIconSizeDp = AppSettings.DEFAULT_FUSION_ICON_DP
                    reset = false
                })
            },
        ) {
            DialogText("恢复为 DPI ${AppSettings.DEFAULT_FUSION_DPI}、每行 ${AppSettings.DEFAULT_FUSION_COLUMNS} 个、图标 ${AppSettings.DEFAULT_FUSION_ICON_DP} dp。DPI 在断开重连后生效。")
        }
    }
}
