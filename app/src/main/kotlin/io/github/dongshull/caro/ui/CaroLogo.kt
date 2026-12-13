package io.github.dongshull.caro.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import io.github.dongshull.caro.R
import io.github.dongshull.caro.startup.RootLogoStatus

internal val RootLogoGreen = Color(0xFF30D158)

@Composable
internal fun caroLogoResource(): Int {
    val detected by RootLogoStatus.detected.collectAsState()
    return when {
        detected == true && Palette.dark -> R.drawable.ic_launcher_symbol_dark_root
        detected == true -> R.drawable.ic_launcher_symbol_root
        Palette.dark -> R.drawable.ic_launcher_symbol_dark
        else -> R.drawable.ic_launcher_symbol
    }
}
