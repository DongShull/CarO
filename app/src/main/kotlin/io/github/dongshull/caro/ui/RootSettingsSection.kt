package io.github.dongshull.caro.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.dongshull.caro.root.RootOptions
import io.github.dongshull.caro.root.RootBattery
import io.github.dongshull.caro.root.RootWifi
import io.github.dongshull.caro.root.RootAccess

@Composable
internal fun RootSettingsSection() {
    val available by RootAccess.available.collectAsState()
    if (!settingsMatch(null, "Root 增强", "Root 状态", "Wi-Fi 5 GHz", "电池白名单 保活", "关闭 Wi-Fi 省电")) return
    SettingsGroup("Root 增强") {
        Text(
            when (available) {
                true -> "Root 可用"
                false -> "Root 不可用"
                null -> "正在检测 Root"
            },
        )
        if (available == true) {
            RootOptionRow(RootOptions.WIFI_5_GHZ, "投屏优先 5 GHz", "下次建立投屏热点或直连时生效，设备不支持时自动回退")
            val context = LocalContext.current
            RootOptionRow(RootWifi.POWER_OPTION, "关闭 Wi-Fi 省电", "支持 iw 的车机可使用，关闭开关后恢复原设置") {
                RootWifi.reconcile(context)
            }
            RootOptionRow(RootBattery.OPTION, "电池白名单保活", "关闭时撤销由 CarO 添加的电池白名单") {
                RootBattery.reconcile(context)
            }
        }
    }
}

@Composable
private fun RootOptionRow(
    key: String,
    title: String,
    summary: String,
    onChange: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val prefs = remember(context) { RootOptions.preferences(context) }
    var checked by remember(prefs, key) { mutableStateOf(prefs.getBoolean(key, false)) }
    SwitchRow(title = title, summary = summary, checked = checked) { enabled ->
        prefs.edit().putBoolean(key, enabled).apply()
        checked = enabled
        onChange(enabled)
    }
}
