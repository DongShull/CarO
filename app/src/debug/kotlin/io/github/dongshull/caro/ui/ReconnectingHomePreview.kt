package io.github.dongshull.caro.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessUiState

@Preview(name = "首页 · 回连中", widthDp = 1024, heightDp = 600, locale = "zh-rCN")
@Composable
private fun ReconnectingHomePreview() {
    HomePreview(WirelessUiState(phase = WirelessPhase.CONNECTING, active = true, autoReconnect = true))
}
