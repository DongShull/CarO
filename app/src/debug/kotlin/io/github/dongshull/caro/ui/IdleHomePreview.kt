package io.github.dongshull.caro.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import io.github.dongshull.caro.wireless.WirelessUiState

@Preview(name = "首页 · 待连接", widthDp = 1024, heightDp = 600, locale = "zh-rCN")
@Composable
private fun IdleHomePreview() {
    HomePreview(WirelessUiState())
}
