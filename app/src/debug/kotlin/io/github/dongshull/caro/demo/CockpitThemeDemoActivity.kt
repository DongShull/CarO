package io.github.dongshull.caro.demo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.connection.VideoInfo
import io.github.dongshull.caro.projection.api.ProjectionViewState
import io.github.dongshull.caro.ui.ActionButton
import io.github.dongshull.caro.ui.ActionKind
import io.github.dongshull.caro.ui.CaroTheme
import io.github.dongshull.caro.ui.HomePreview
import io.github.dongshull.caro.ui.Palette
import io.github.dongshull.caro.ui.ProjectionScreen
import io.github.dongshull.caro.ui.cockpitBackground
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessStep
import io.github.dongshull.caro.wireless.WirelessUiState

/** 主题与首页四态调试入口。纯界面状态，不启动蓝牙、配对或投屏会话。 */
class CockpitThemeDemoActivity : ComponentActivity() {
    private enum class Stage(val title: String) {
        IDLE("待连接"),
        SCAN("等待扫码"),
        CONNECTING("连接中"),
        PROJECTING("投屏中"),
        WAIT("等待首帧"),
        RECOVER("断线恢复"),
        FAILED("恢复失败"),
    }

    @OptIn(ExperimentalLayoutApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val initialStage = when (intent?.getStringExtra("stage")?.lowercase()) {
            "scan" -> Stage.SCAN
            "connecting" -> Stage.CONNECTING
            "projecting" -> Stage.PROJECTING
            "wait" -> Stage.WAIT
            "recover" -> Stage.RECOVER
            "failed" -> Stage.FAILED
            else -> Stage.IDLE
        }
        val initialStep = intent?.getIntExtra("step", 1)?.coerceIn(0, 3) ?: 1
        val showChrome = intent?.getBooleanExtra("chrome", true) ?: true
        val hasDarkExtra = intent?.hasExtra("dark") == true
        val forcedDark = intent?.getBooleanExtra("dark", true) ?: true
        val densityOverride = intent?.getFloatExtra("density", if (showChrome) 1.7f else 0f) ?: 0f

        setContent {
            val initialDark = rememberSaveable { Palette.dark }
            if (hasDarkExtra) {
                Palette.dark = forcedDark
            }
            var stage by rememberSaveable { mutableStateOf(initialStage) }
            var connectStage by rememberSaveable { mutableIntStateOf(initialStep) }
            DisposableEffect(Unit) {
                onDispose { Palette.dark = initialDark }
            }
            val currentDensity = LocalDensity.current
            val effectiveDensity = if (densityOverride > 0f) {
                Density(densityOverride, currentDensity.fontScale)
            } else {
                currentDensity
            }
            CompositionLocalProvider(LocalDensity provides effectiveDensity) {
                CaroTheme {
                    Column(Modifier.fillMaxSize().cockpitBackground().then(if (showChrome) Modifier.systemBarsPadding() else Modifier)) {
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
                                Stage.IDLE -> HomePreview(WirelessUiState())
                                Stage.SCAN -> HomePreview(
                                    WirelessUiState(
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
                                        WirelessUiState(
                                            phase = WirelessPhase.CONNECTING,
                                            step = step,
                                            active = true,
                                        ),
                                    )
                                }
                                Stage.PROJECTING -> HomePreview(
                                    WirelessUiState(
                                        phase = WirelessPhase.PROJECTING,
                                        active = true,
                                        projection = ConnectionUiState(
                                            phase = Phase.PROJECTING,
                                            firstFrame = true,
                                            video = VideoInfo(width = 1920, height = 1080, fps = 60, touchInput = true),
                                        ),
                                    ),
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
                                    } else null,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
