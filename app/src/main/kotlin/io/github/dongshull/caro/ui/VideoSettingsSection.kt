package io.github.dongshull.caro.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.DisplayPlan
import io.github.dongshull.caro.connection.ScreenSpec
import io.github.dongshull.caro.diagnostics.DiagnosticDecisionLog
import io.github.dongshull.caro.settings.AppSettings

/**
 * 设置页「画面」一组：帧率、界面大小、清晰度、全屏显示。分辨率不给选，一律按屏幕实际尺寸。改动在下次连接时生效。
 * 新的画面设置做成一行（[ChoiceRow] / [SwitchRow]）放进这一组。
 */
@Composable
internal fun PictureSettingsSection(settings: AppSettings, screen: ScreenSpec) {
    var fps by remember { mutableIntStateOf(settings.fps) }
    var dynamicIcon by remember { mutableStateOf(settings.dynamicLauncherIcon) }
    val fpsLabel = if (fps == 0) stringResource(R.string.settings_choice_auto) else stringResource(R.string.settings_fps_fixed, fps)
    val iconLabel = stringResource(if (dynamicIcon) R.string.settings_picture_icon_auto else R.string.settings_picture_icon_fixed)

    SettingsGroup(stringResource(R.string.settings_group_picture)) {
        UiScaleSetting(settings)
        ClaritySettingsSection()
        FullScreenSetting(settings)
        FramePacingSetting()
        ExpandableAdvancedSection(
            title = stringResource(R.string.settings_picture_advanced_title),
            summary = stringResource(R.string.settings_picture_advanced_summary, fpsLabel, iconLabel),
        ) {
            FpsSetting(screen, fps) {
                if (it != fps) DiagnosticDecisionLog.decision("帧率档位变更：${if (fps == 0) "自动" else "${fps}fps"} -> ${if (it == 0) "自动" else "${it}fps"}")
                fps = it
                settings.fps = it
            }
            DynamicLauncherIconSetting(dynamicIcon) {
                if (it != dynamicIcon) DiagnosticDecisionLog.decision("动态图标开关变更：$dynamicIcon -> $it")
                dynamicIcon = it
                settings.dynamicLauncherIcon = it
            }
        }
    }
}

/** 帧率：自动（按屏幕刷新率）或固定几档。 */
@Composable
internal fun FpsSetting(screen: ScreenSpec, fps: Int, onChange: (Int) -> Unit) {
    val values = listOf(0) + DisplayPlan.FPS_CHOICES
    ChoiceRow(
        title = stringResource(R.string.settings_fps),
        summary = stringResource(R.string.settings_fps_summary),
        options = values.map {
            if (it == 0) stringResource(R.string.settings_choice_auto) else stringResource(R.string.settings_fps_fixed, it)
        },
        selected = values.indexOf(fps),
        description = stringResource(R.string.settings_fps_auto, screen.autoFps) + "。" +
            stringResource(R.string.settings_fps_hint),
    ) { index ->
        onChange(values[index])
    }
}

/** 界面大小：声明给手机的 DPI 按百分比缩小，大屏车机上手机界面显得太大时用。下次连接生效。 */
@Composable
internal fun UiScaleSetting(settings: AppSettings) {
    var percent by remember { mutableIntStateOf(settings.uiScalePercent) }
    val values = DisplayPlan.UI_SCALE_CHOICES
    ChoiceRow(
        title = stringResource(R.string.settings_ui_scale),
        summary = stringResource(R.string.settings_ui_scale_summary),
        options = values.map {
            if (it == DisplayPlan.DEFAULT_UI_SCALE) stringResource(R.string.settings_ui_scale_default) else "$it%"
        },
        selected = values.indexOf(percent),
        description = stringResource(R.string.settings_ui_scale_hint),
    ) { index ->
        val next = values[index]
        if (next != percent) DiagnosticDecisionLog.decision("界面缩放档位变更：${percent}% -> ${next}%")
        percent = next
        settings.uiScalePercent = next
    }
}

/** 「全屏显示」开关：关掉后保留底部导航栏，画面让出它的位置。改动在下次连接时生效。 */
@Composable
internal fun FullScreenSetting(settings: AppSettings) {
    var on by remember { mutableStateOf(settings.fullScreen) }
    SwitchRow(
        title = stringResource(R.string.settings_full_screen),
        summary = stringResource(R.string.settings_full_screen_summary),
        checked = on,
        description = stringResource(R.string.settings_full_screen_hint),
    ) {
        if (it != on) DiagnosticDecisionLog.decision("全屏显示开关变更：$on -> $it")
        on = it
        settings.fullScreen = it
    }
}

/** 「桌面图标随主题切换」开关：深色/夜间自动显示深邃霓虹蓝图标，浅色/日间显示标准炫彩蓝图标，返回桌面生效。 */
@Composable
internal fun DynamicLauncherIconSetting(checked: Boolean, onChange: (Boolean) -> Unit) {
    SwitchRow(
        title = stringResource(R.string.settings_dynamic_icon_title),
        summary = stringResource(R.string.settings_dynamic_icon_summary),
        checked = checked,
        description = stringResource(R.string.settings_dynamic_icon_hint),
        onCheckedChange = onChange,
    )
}
