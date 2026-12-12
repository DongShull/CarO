package io.github.dongshull.caro.demo

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.ScreenSpec
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.connection.Step
import io.github.dongshull.caro.connection.VideoInfo
import io.github.dongshull.caro.projection.api.ProjectionViewState
import io.github.dongshull.caro.ui.ActionButton
import io.github.dongshull.caro.ui.ActionKind
import io.github.dongshull.caro.ui.CaroTheme
import io.github.dongshull.caro.ui.HomePreview
import io.github.dongshull.caro.ui.Palette
import io.github.dongshull.caro.ui.ProjectionScreen
import io.github.dongshull.caro.ui.SettingsCategory
import io.github.dongshull.caro.ui.SettingsScreen
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.update.AppUpdateLogic
import io.github.dongshull.caro.update.UpdateState
import io.github.dongshull.caro.ui.cockpitBackground
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessRecoveryStatus
import io.github.dongshull.caro.wireless.WirelessStep
import io.github.dongshull.caro.wireless.WirelessUiState

/**
 * 主题与首页全 14 状态调试入口（纯界面状态，不启动蓝牙、配对或投屏会话）。
 * 支持 Intent 启动参数：
 * - `stage`: idle / preparing / scan / connecting / projecting / disconnecting / recovering /
 *            wired_wait / wired_perm / wired_trust / wired_pin / wired_proj / warn_adb / warn_replug /
 *            wait / recover / failed
 * - `settings`: common / conn / car / tools / logs / update（直接打开设置分类）
 * - `updateAvailable`: true（用调试发布数据演示新版本状态）
 * - `step`: 0..3（连接中四站阶段）
 * - `dark`: true / false
 * - `chrome`: true / false（关闭调试控制条并隐藏系统栏，用于直出验收截图）
 * - `density`: Float（覆盖屏幕密度，如 1.0f 以 1:1 匹配物理分辨率 dp）
 */
class CockpitThemeDemoActivity : ComponentActivity() {
    private enum class Stage(val key: String, val title: String) {
        // 无线 7 态
        IDLE("idle", "空闲"),
        PREPARING("preparing", "准备中"),
        SCAN("scan", "等待扫码"),
        CONNECTING("connecting", "连接中"),
        PROJECTING("projecting", "投屏中"),
        DISCONNECTING("disconnecting", "断开中"),
        RECOVERING("recovering", "恢复中"),

        // 有线 7 态
        WIRED_WAIT("wired_wait", "等待插线"),
        WIRED_PERM("wired_perm", "等USB授权"),
        WIRED_TRUST("wired_trust", "手机确认"),
        WIRED_PIN("wired_pin", "配对中"),
        WIRED_PROJ("wired_proj", "有线投屏"),
        WARN_ADB("warn_adb", "关USB调试"),
        WARN_REPLUG("warn_replug", "拔线重插"),

        // 投屏页预览 3 态
        WAIT("wait", "等待首帧"),
        RECOVER("recover", "断线恢复"),
        FAILED("failed", "恢复失败"),
        ;

        companion object {
            fun fromExtra(raw: String?): Stage = when (raw?.trim()?.lowercase()?.replace('-', '_')) {
                "preparing" -> PREPARING
                "scan", "waiting_for_scan" -> SCAN
                "connecting" -> CONNECTING
                "projecting", "connected" -> PROJECTING
                "disconnecting", "stopping" -> DISCONNECTING
                "recovering" -> RECOVERING
                "wired_wait", "waitplug" -> WIRED_WAIT
                "wired_perm", "usbperm" -> WIRED_PERM
                "wired_trust", "confirm" -> WIRED_TRUST
                "wired_pin", "pairing" -> WIRED_PIN
                "wired_proj", "wiredproj" -> WIRED_PROJ
                "warn_adb", "warndebug" -> WARN_ADB
                "warn_replug", "warnreplug" -> WARN_REPLUG
                "wait" -> WAIT
                "recover" -> RECOVER
                "failed" -> FAILED
                else -> IDLE
            }
        }
    }

    private var stage by mutableStateOf(Stage.IDLE)
    private var connectStage by mutableIntStateOf(1)
    private var showChrome by mutableStateOf(true)
    private var densityOverride by mutableStateOf(0f)
    private var initialDarkSnapshot: Boolean? = null

    private fun applyIntentParams(intent: Intent?) {
        stage = Stage.fromExtra(intent?.getStringExtra("stage"))
        connectStage = intent?.getIntExtra("step", 1)?.coerceIn(0, 3) ?: 1
        val chrome = intent?.getBooleanExtra("chrome", true) ?: true
        showChrome = chrome
        if (intent?.hasExtra("dark") == true) {
            Palette.dark = intent.getBooleanExtra("dark", true)
        }
        densityOverride = intent?.getFloatExtra("density", if (chrome) 1.7f else 0f) ?: 0f
        if (!chrome) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            WindowInsetsControllerCompat(window, window.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntentParams(intent)
    }

    @OptIn(ExperimentalLayoutApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialDarkSnapshot = Palette.dark
        applyIntentParams(intent)

        val settingsCategory = intent.getStringExtra("settings")
        val previewUpdate = if (intent.getBooleanExtra("updateAvailable", false)) {
            UpdateState.Available(
                release = AppUpdateLogic.ReleaseInfo(
                    version = AppUpdateLogic.SemanticVersion(99, 0, 0),
                    versionName = "99.0.0",
                    tagName = "v99.0.0",
                    title = "CarO 99.0.0",
                    notes = "",
                    htmlUrl = "",
                    apkName = "",
                    apkUrl = "",
                    apkSizeBytes = 0L,
                    checksumUrl = null,
                    prerelease = false,
                ),
                route = AppUpdateLogic.DownloadRoute.DIRECT,
            )
        } else {
            null
        }
        setContent {
            DisposableEffect(Unit) {
                onDispose {
                    initialDarkSnapshot?.let { Palette.dark = it }
                }
            }
            val currentDensity = LocalDensity.current
            val effectiveDensity = if (densityOverride > 0f) {
                Density(densityOverride, currentDensity.fontScale)
            } else {
                currentDensity
            }
            CompositionLocalProvider(LocalDensity provides effectiveDensity) {
                CaroTheme {
                    if (settingsCategory != null) {
                        BoxWithConstraints(Modifier.fillMaxSize()) {
                            SettingsScreen(
                                settings = remember { AppSettings(this@CockpitThemeDemoActivity) },
                                screen = ScreenSpec(
                                    width = with(effectiveDensity) { maxWidth.roundToPx() },
                                    height = with(effectiveDensity) { maxHeight.roundToPx() },
                                    densityDpi = resources.displayMetrics.densityDpi,
                                    autoFps = 60,
                                ),
                                systemBluetoothAddress = null,
                                onBack = ::finish,
                                initialCategory = SettingsCategory.fromKey(settingsCategory),
                                updateStateOverride = previewUpdate,
                                forceShowBydForPreview = intent.getBooleanExtra("showByd", false),
                            )
                        }
                        return@CaroTheme
                    }
                    Column(
                        Modifier
                            .fillMaxSize()
                            .cockpitBackground()
                            .then(if (showChrome) Modifier.systemBarsPadding() else Modifier),
                    ) {
                        if (showChrome) {
                            FlowRow(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Stage.entries.forEach { option ->
                                    ActionButton(
                                        text = option.title,
                                        kind = if (stage == option) ActionKind.ACTIVE else ActionKind.NORMAL,
                                        onClick = { stage = option },
                                    )
                                }
                                if (stage == Stage.CONNECTING) {
                                    ActionButton(
                                        text = "阶段 ${connectStage + 1}/4",
                                        kind = ActionKind.NORMAL,
                                        onClick = { connectStage = (connectStage + 1) % 4 },
                                    )
                                }
                                ActionButton(
                                    text = if (Palette.dark) "切换日间" else "切换夜间",
                                    onClick = { Palette.dark = !Palette.dark },
                                )
                            }
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when (stage) {
                                Stage.IDLE -> HomePreview(wireless = WirelessUiState())
                                Stage.PREPARING -> HomePreview(
                                    wireless = WirelessUiState(
                                        phase = WirelessPhase.PREPARING,
                                        active = true,
                                    ),
                                )
                                Stage.SCAN -> HomePreview(
                                    wireless = WirelessUiState(
                                        phase = WirelessPhase.WAITING_FOR_SCAN,
                                        qrCode = "HICAR://CARO?mac=AA:BB:CC:DD:EE:FF&pin=482915",
                                        pinCode = "482915",
                                        active = true,
                                    ),
                                )
                                Stage.CONNECTING -> {
                                    val step = when (connectStage) {
                                        0 -> WirelessStep.BLUETOOTH_HANDSHAKE
                                        1 -> WirelessStep.SENDING_NETWORK
                                        2 -> WirelessStep.NEGOTIATING_PROJECTION
                                        else -> WirelessStep.WAITING_FIRST_FRAME
                                    }
                                    HomePreview(
                                        wireless = WirelessUiState(
                                            phase = WirelessPhase.CONNECTING,
                                            step = step,
                                            active = true,
                                        ),
                                    )
                                }
                                Stage.PROJECTING -> HomePreview(
                                    wireless = WirelessUiState(
                                        phase = WirelessPhase.PROJECTING,
                                        active = true,
                                        projection = ConnectionUiState(
                                            phase = Phase.PROJECTING,
                                            firstFrame = true,
                                            video = VideoInfo(width = 1920, height = 1080, fps = 60, touchInput = true),
                                        ),
                                    ),
                                )
                                Stage.DISCONNECTING -> HomePreview(
                                    wireless = WirelessUiState(
                                        phase = WirelessPhase.STOPPING,
                                        active = true,
                                    ),
                                )
                                Stage.RECOVERING -> HomePreview(
                                    wireless = WirelessUiState(
                                        phase = WirelessPhase.IDLE,
                                        recoveryStatus = WirelessRecoveryStatus.RECOVERING,
                                    ),
                                )
                                Stage.WIRED_WAIT -> HomePreview(
                                    wired = ConnectionUiState(
                                        phase = Phase.WAITING_FOR_PHONE,
                                        active = true,
                                    ),
                                )
                                Stage.WIRED_PERM -> HomePreview(
                                    wired = ConnectionUiState(
                                        phase = Phase.WAITING_USB_PERMISSION,
                                        step = Step.USB_PERMISSION_PHONE,
                                        active = true,
                                    ),
                                    plugged = true,
                                )
                                Stage.WIRED_TRUST -> HomePreview(
                                    wired = ConnectionUiState(
                                        phase = Phase.CONFIRM_ON_PHONE,
                                        step = Step.PHONE_SWITCH,
                                        active = true,
                                    ),
                                    plugged = true,
                                )
                                Stage.WIRED_PIN -> HomePreview(
                                    wired = ConnectionUiState(
                                        phase = Phase.PAIRING,
                                        pinCode = "482915",
                                        active = true,
                                    ),
                                    plugged = true,
                                )
                                Stage.WIRED_PROJ -> HomePreview(
                                    wired = ConnectionUiState(
                                        phase = Phase.PROJECTING,
                                        firstFrame = true,
                                        active = true,
                                        video = VideoInfo(width = 1920, height = 1080, fps = 60, touchInput = true),
                                    ),
                                    plugged = true,
                                )
                                Stage.WARN_ADB -> HomePreview(
                                    wired = ConnectionUiState(
                                        phase = Phase.USB_DEBUGGING_ON,
                                        active = true,
                                    ),
                                    plugged = true,
                                )
                                Stage.WARN_REPLUG -> HomePreview(
                                    wired = ConnectionUiState(
                                        phase = Phase.REPLUG_REQUIRED,
                                        step = Step.REPLUG_UNPLUG,
                                        active = true,
                                    ),
                                    plugged = true,
                                )
                                Stage.WAIT, Stage.RECOVER, Stage.FAILED -> ProjectionScreen(
                                    state = ProjectionViewState(),
                                    decoder = null,
                                    touchResets = 0,
                                    onInput = {},
                                    onBackHome = { stage = Stage.IDLE },
                                    onStopProjection = { stage = Stage.IDLE },
                                    recovering = stage == Stage.RECOVER,
                                    onRetryProjection = if (stage == Stage.FAILED) {
                                        { stage = Stage.RECOVER }
                                    } else {
                                        null
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
