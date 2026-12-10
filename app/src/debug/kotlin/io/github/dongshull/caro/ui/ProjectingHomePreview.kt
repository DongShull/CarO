package io.github.dongshull.caro.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessUiState

@Preview(name = "首页 · 投屏中", widthDp = 1024, heightDp = 600, locale = "zh-rCN")
@Composable
private fun ProjectingHomePreview() {
    HomePreview(
        WirelessUiState(
            phase = WirelessPhase.PROJECTING,
            active = true,
            projection = ConnectionUiState(phase = Phase.PROJECTING, firstFrame = true),
        ),
    )
}
