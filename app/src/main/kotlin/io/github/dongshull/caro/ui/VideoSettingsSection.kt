package io.github.dongshull.caro.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import android.widget.Toast
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.DisplayPlan
import io.github.dongshull.caro.connection.ScreenSpec
import io.github.dongshull.caro.device.DeviceProfile
import io.github.dongshull.caro.device.LocalDeviceProfile
import io.github.dongshull.caro.platform.device.PerformanceTier
import io.github.dongshull.caro.settings.AppSettings

/**
 * 设置页「通用 → 外观」一组：深浅色、全屏显示、界面大小、桌面图标随主题自动切换。
 */
@Composable
internal fun AppearanceSettingsSection(settings: AppSettings) {
    var dynamicIcon by remember { mutableStateOf(settings.dynamicLauncherIcon) }
    SettingsGroup(stringResource(R.string.settings_group_appearance)) {
        ThemeModeSettingRow(settings)
        FullScreenSetting(settings)
        UiScaleSetting(settings)
        DynamicLauncherIconSetting(dynamicIcon) {
            dynamicIcon = it
            settings.dynamicLauncherIcon = it
        }
    }
}

/**
 * 设置页「车辆 → 画面」一组：投屏画质档位与画面流畅度（帧率）。分辨率按车机屏幕实际尺寸自动适配，改动在下次连接时生效。
 */
@Composable
internal fun CarPictureSettingsSection(settings: AppSettings, screen: ScreenSpec) {
    var fps by remember { mutableIntStateOf(settings.fps) }
    SettingsGroup(stringResource(R.string.settings_group_picture)) {
        PerformanceTierSetting(settings)
        FpsSetting(screen, fps) {
            fps = it
            settings.fps = it
        }
    }
}

/** 兼容入口：保留原有画面全量组合供预览调用。 */
@Composable
internal fun PictureSettingsSection(settings: AppSettings, screen: ScreenSpec) {
    AppearanceSettingsSection(settings)
    CarPictureSettingsSection(settings, screen)
}

/** 投屏画质档位：自动（硬件+投屏实测校准）或手动覆盖高/中/低档。 */
@Composable
internal fun PerformanceTierSetting(settings: AppSettings) {
    val context = LocalContext.current
    val profile = LocalDeviceProfile.current
    val benchmarkRunning by DeviceProfile.isBenchmarkRunning.collectAsState()
    val telemetry by DeviceProfile.telemetry.collectAsState()
    var overrideTier by remember(profile.manualTierOverride) {
        mutableStateOf(profile.manualTierOverride ?: settings.performanceTierOverride)
    }
    val values: List<PerformanceTier?> = listOf(null, PerformanceTier.HIGH, PerformanceTier.MID, PerformanceTier.LOW)
    val selectedOverride = overrideTier
    val baseSummary = if (selectedOverride == null) {
        stringResource(R.string.settings_perf_tier_summary_auto, profile.autoTier.label, profile.effectiveMaxFps)
    } else {
        stringResource(R.string.settings_perf_tier_summary_manual, selectedOverride.label, profile.effectiveMaxFps)
    }
    ChoiceRow(
        title = stringResource(R.string.settings_perf_tier_title),
        summary = stringResource(R.string.settings_perf_tier_summary_suffix, baseSummary),
        options = listOf(
            stringResource(R.string.settings_perf_tier_opt_auto),
            stringResource(R.string.settings_perf_tier_opt_high),
            stringResource(R.string.settings_perf_tier_opt_mid),
            stringResource(R.string.settings_perf_tier_opt_low),
        ),
        selected = values.indexOf(overrideTier).coerceAtLeast(0),
        description = stringResource(R.string.settings_perf_tier_hint),
        iconSpec = SettingsItemSpec.PERFORMANCE_TIER,
    ) { index ->
        val chosen = values[index]
        overrideTier = chosen
        DeviceProfile.applyManualTierOverride(context, chosen)
    }
    ActionButton(
        text = stringResource(if (benchmarkRunning) R.string.settings_decode_benchmark_running else R.string.settings_decode_benchmark_retry),
        enabled = !benchmarkRunning,
        onClick = {
            if (telemetry.active) {
                Toast.makeText(context, R.string.settings_decode_benchmark_busy, Toast.LENGTH_SHORT).show()
            } else {
                DeviceProfile.ensureDecodeBenchmark(context, force = true)
            }
        },
    )
}

/** 帧率：自动（按屏幕刷新率）或固定几档。 */
@Composable
internal fun FpsSetting(screen: ScreenSpec, fps: Int, onChange: (Int) -> Unit) {
    val values = (listOf(0) + DisplayPlan.FPS_CHOICES + fps).distinct()
    ChoiceRow(
        title = stringResource(R.string.settings_fps),
        summary = stringResource(R.string.settings_fps_summary),
        options = values.map {
            if (it == 0) stringResource(R.string.settings_choice_auto) else stringResource(R.string.settings_fps_fixed, it)
        },
        selected = values.indexOf(fps),
        description = stringResource(R.string.settings_fps_auto, screen.autoFps) + "。" +
            stringResource(R.string.settings_fps_hint),
        iconSpec = SettingsItemSpec.VIDEO_FPS,
    ) { index ->
        onChange(values[index])
    }
}

/** 界面大小：声明给手机的 DPI 按百分比缩小，大屏车机上手机界面显得太大时用。下次连接生效。 */
@Composable
internal fun UiScaleSetting(settings: AppSettings) {
    var percent by remember { mutableIntStateOf(settings.uiScalePercent) }
    val values = (DisplayPlan.UI_SCALE_CHOICES + percent).distinct()
    ChoiceRow(
        title = stringResource(R.string.settings_ui_scale),
        summary = stringResource(R.string.settings_ui_scale_summary),
        options = values.map {
            if (it == DisplayPlan.DEFAULT_UI_SCALE) stringResource(R.string.settings_ui_scale_default) else "$it%"
        },
        selected = values.indexOf(percent),
        description = stringResource(R.string.settings_ui_scale_hint),
        iconSpec = SettingsItemSpec.UI_SCALE,
    ) { index ->
        percent = values[index]
        settings.uiScalePercent = values[index]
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
        iconSpec = SettingsItemSpec.FULL_SCREEN,
    ) {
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
        iconSpec = SettingsItemSpec.DYNAMIC_LAUNCHER_ICON,
        onCheckedChange = onChange,
    )
}
