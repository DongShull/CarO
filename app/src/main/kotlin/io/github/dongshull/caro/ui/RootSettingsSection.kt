package io.github.dongshull.caro.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import io.github.dongshull.caro.root.RootAccess

@Composable
internal fun RootSettingsSection() {
    val available by RootAccess.available.collectAsState()
    if (!settingsMatch(null, "Root 增强", "Root 状态")) return
    SettingsGroup("Root 增强") {
        Text(
            when (available) {
                true -> "Root 可用"
                false -> "Root 不可用"
                null -> "正在检测 Root"
            },
        )
    }
}
