package org.caro.receiver.ui

import org.caro.receiver.startup.BootStart
import org.caro.receiver.core.dmsdp.IndependentLayout
import org.caro.receiver.protocolhost.ProtocolCapabilityRegistry

import androidx.compose.runtime.Composable
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.connection.DisplayPlan
import org.caro.receiver.connection.ScreenSpec
import org.caro.receiver.core.session.DesktopMode
import org.caro.receiver.diagnostics.DiagnosticDecisionLog
import org.caro.receiver.settings.AppSettings

/**
 * 设置页「画面」一组：帧率、界面大小、清晰度、全屏显示。分辨率不给选，一律按屏幕实际尺寸。改动在下次连接时生效。
 * 新的画面设置做成一行（[ChoiceRow] / [SwitchRow]）放进这一组。
 */
@Composable
fun PictureSettingsSection(settings: AppSettings, screen: ScreenSpec) {
    var fps by remember { mutableIntStateOf(settings.fps) }
    val fpsLabel = if (fps == 0) stringResource(R.string.settings_choice_auto) else stringResource(R.string.settings_fps_fixed, fps)

    SettingsGroup(stringResource(R.string.settings_group_picture)) {
        var desktopMode by remember { mutableStateOf(settings.desktopMode) }
        var enableIntegration by remember { mutableStateOf(settings.fusionEnableIntegration) }
        var fusionOnly by remember { mutableStateOf(settings.fusionOnly) }
        var classic528Probe by remember { mutableStateOf(settings.classicAppsListProbe) }
        val modes = DesktopMode.entries
        val context = LocalContext.current
        var granted by remember(context) { mutableStateOf(BootStart.canDrawOverlays(context)) }
        val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            granted = BootStart.canDrawOverlays(context)
        }
        fun requestOverlay() {
            val pages = listOf(BootStart.overlaySettingsIntent(context), BootStart.appDetailsIntent(context))
            if (pages.none { runCatching { permission.launch(it) }.isSuccess }) {
                android.widget.Toast.makeText(context, "请在系统设置中允许 CarO 显示悬浮窗", android.widget.Toast.LENGTH_LONG).show()
            }
        }
        DisposableEffect(context) {
            val owner = findLifecycleOwner(context)
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) granted = BootStart.canDrawOverlays(context)
            }
            owner?.lifecycle?.addObserver(observer)
            onDispose { owner?.lifecycle?.removeObserver(observer) }
        }
        ChoiceRow(
            title = "HiCar 桌面模式",
            options = modes.map { it.label },
            selected = modes.indexOf(desktopMode).coerceAtLeast(0),
            description = "下次连接生效（用户档位优先于历史记忆）。有线请拔线重连。协商为融合桌面后直接显示手机应用列表，可点 HiCar 进入投屏。手机不支持所选桌面时回退经典桌面。",
        ) { index ->
            val next = modes[index]
            DiagnosticDecisionLog.decision(
                "HiCar 桌面模式点击=${next.label}(${next.key}) 原值=${desktopMode.label}(${desktopMode.key})，" +
                    "ENABLE_INTEGRATION=${enableIntegration} 经典528探针=${classic528Probe}，下次连接生效，有线需拔线重连",
            )
            desktopMode = next
            settings.desktopMode = next
            if (next == DesktopMode.MIRROR && !granted) requestOverlay()
        }
        if (desktopMode == DesktopMode.MIRROR) {
            if (!granted) GroupRow {
                RowNote("手机镜像需要悬浮窗权限。点此授权后重新连接，未授权时使用经典桌面。", onClick = ::requestOverlay)
            }
            if (!ProtocolCapabilityRegistry.isPlugged(546)) GroupRow {
                RowNote("镜像窗口控制已关闭。请在 HiCar 协议设置中接通 546 后重新连接。")
            }
            MirrorGuide()
            var expand by remember(settings) { mutableStateOf(settings.expandIndependent) }
            var layout by remember(settings) { mutableStateOf(settings.independentLayout) }
            SwitchRow(
                title = "独立投屏自动放大",
                checked = expand,
                description = "关闭后使用上次保存的小窗大小。下次连接生效。",
            ) {
                expand = it
                settings.expandIndependent = it
            }
            ChoiceRow(
                title = "独立投屏布局",
                options = listOf("大字", "标准", "紧凑"),
                selected = layout.ordinal,
                description = "紧凑布局显示更多内容，对解码性能要求更高。下次连接生效。",
            ) {
                layout = IndependentLayout.entries[it]
                settings.independentLayout = layout
            }
        }
        ExpandableAdvancedSection(
            title = "融合协议与经典探针",
            summary = "ENABLE_INTEGRATION=${if (enableIntegration) "开" else "关"} · 经典528探针=${if (classic528Probe) "开" else "关"}",
        ) {
            SwitchRow(
                title = "融合档 ENABLE_INTEGRATION",
                summary = "默认开启，仅融合档生效，下次连接应用",
                checked = enableIntegration,
                description = "融合档选中桌面 2 时，开关决定发送 true 或 false。经典和镜像不发送。下次连接生效。",
            ) { next ->
                DiagnosticDecisionLog.decision(
                    "融合探针开关点击：ENABLE_INTEGRATION $enableIntegration -> $next（当前桌面模式=${desktopMode.label}，下次连接生效）",
                )
                enableIntegration = next
                settings.fusionEnableIntegration = next
            }
            if (desktopMode == DesktopMode.FUSION && enableIntegration) {
                SwitchRow(
                    title = "仅声明融合桌面",
                    summary = "跳过多桌面协商，下次连接生效",
                    checked = fusionOnly,
                    description = "按 HiCar 单桌面方式连接。手机未声明融合能力时使用经典桌面。关闭后恢复多桌面协商。",
                ) { next ->
                    fusionOnly = next
                    settings.fusionOnly = next
                }
            }
            SwitchRow(
                title = "经典档 528 应用列表探针",
                summary = "验证经典档下手机是否回复 528（仅经典档生效，默认关）",
                checked = classic528Probe,
                description = "打开后，经典档连接就绪时会额外发送一包 528 应用列表请求并将回包全文记入诊断日志；关闭时经典档行为与现状完全一致。下次连接生效。",
            ) { next ->
                DiagnosticDecisionLog.decision(
                    "融合探针开关点击：经典档528探针 $classic528Probe -> $next（当前桌面模式=${desktopMode.label}，下次连接生效）",
                )
                classic528Probe = next
                settings.classicAppsListProbe = next
            }
        }
        ClaritySettingsSection()
        if (desktopMode == DesktopMode.MIRROR) UiScaleSetting(settings)
        else GroupRow { ProjectionDpiSlider(settings) }
        FullScreenSetting(settings)
        ExpandableAdvancedSection(
            title = stringResource(R.string.settings_picture_advanced_title),
            summary = stringResource(R.string.settings_picture_advanced_summary, fpsLabel),
        ) {
            FpsSetting(screen, fps) {
                if (it != fps) DiagnosticDecisionLog.decision("帧率档位变更：${if (fps == 0) "自动" else "${fps}fps"} -> ${if (it == 0) "自动" else "${it}fps"}")
                fps = it
                settings.fps = it
            }
            FramePacingSetting()
            val context = LocalContext.current
            var icon by remember { mutableStateOf(LauncherIconController.selected(context)) }
            ChoiceRow(
                title = "更换桌面图标",
                options = LauncherIconController.Icon.entries.map { it.label },
                selected = icon.ordinal,
                description = "手动选择后固定使用，不随主题或 Root 状态变化。部分车机桌面需要刷新后生效。",
            ) { index ->
                if (!LauncherIconController.select(context, LauncherIconController.Icon.entries[index])) {
                    android.widget.Toast.makeText(context, "图标切换失败，请检查桌面入口", android.widget.Toast.LENGTH_LONG).show()
                }
                icon = LauncherIconController.selected(context)
            }
        }
    }
}

/** 帧率：自动（按屏幕刷新率）或固定几档。 */
@Composable
fun FpsSetting(screen: ScreenSpec, fps: Int, onChange: (Int) -> Unit) {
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
fun UiScaleSetting(settings: AppSettings) {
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
fun FullScreenSetting(settings: AppSettings) {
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
