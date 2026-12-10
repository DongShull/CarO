package io.github.dongshull.caro.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import io.github.dongshull.caro.connection.ScreenSpec
import io.github.dongshull.caro.settings.AppSettings

@Preview(name = "设置 · 横屏", widthDp = 1024, heightDp = 600, locale = "zh-rCN")
@Composable
private fun CockpitSettingsPreview() {
    val context = LocalContext.current
    CaroTheme {
        SettingsScreen(
            settings = remember(context) { AppSettings(context) },
            screen = ScreenSpec(width = 1024, height = 600, densityDpi = 160, autoFps = 60),
            systemBluetoothAddress = null,
            onBack = {},
        )
    }
}
