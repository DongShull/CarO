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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.projection.api.ProjectionViewState
import io.github.dongshull.caro.ui.ActionButton
import io.github.dongshull.caro.ui.ActionKind
import io.github.dongshull.caro.ui.CaroTheme
import io.github.dongshull.caro.ui.HomePreview
import io.github.dongshull.caro.ui.Palette
import io.github.dongshull.caro.ui.ProjectionScreen
import io.github.dongshull.caro.ui.cockpitBackground
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessUiState

/** 主题调试入口。纯界面状态，不启动蓝牙、配对或投屏会话。 */
class CockpitThemeDemoActivity : ComponentActivity() {
    private enum class Stage(val title: String) {
        IDLE("待连接"), SCAN("扫码"), WAIT("等待首帧"), RECOVER("断线恢复"), FAILED("恢复失败"),
    }

    @OptIn(ExperimentalLayoutApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val initialDark = rememberSaveable { Palette.dark }
            var stage by rememberSaveable { mutableStateOf(Stage.IDLE) }
            DisposableEffect(Unit) {
                onDispose { Palette.dark = initialDark }
            }
            // Preserve the simulator font scale while matching the target's wide layout in dp.
            val demoDensity = Density(1.7f, LocalDensity.current.fontScale)
            CompositionLocalProvider(LocalDensity provides demoDensity) {
                CaroTheme {
                    Column(Modifier.fillMaxSize().cockpitBackground().systemBarsPadding()) {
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
                            ActionButton(
                                text = if (Palette.dark) "切换日间" else "切换夜间",
                                onClick = { Palette.dark = !Palette.dark },
                            )
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when (stage) {
                                Stage.IDLE -> HomePreview(WirelessUiState())
                                Stage.SCAN -> HomePreview(
                                    WirelessUiState(
                                        phase = WirelessPhase.WAITING_FOR_SCAN,
                                        qrCode = "CarO theme demo",
                                        pinCode = "482631",
                                        active = true,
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
