package io.github.dongshull.caro.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.diagnostics.DiagnosticsLogPipeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.dongshull.caro.root.RootOptions
import io.github.dongshull.caro.root.RootBattery
import io.github.dongshull.caro.root.RootBluetooth
import io.github.dongshull.caro.root.RootWifi
import io.github.dongshull.caro.root.RootAccess

@Composable
internal fun RootSettingsSection() {
    val available by RootAccess.available.collectAsState()
    if (!settingsMatch(null, "Root 增强", "Root 状态", "Wi-Fi 5 GHz", "电池白名单 保活", "关闭 Wi-Fi 省电", "Wi-Fi 链路统计", "蓝牙连接参数 RSSI", "系统日志")) return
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
            RootDiagnosticRow("wifi_link_stats", "Wi-Fi 链路统计", "读取无线接口信号、速率及重传计数", RootWifi::linkStats)
            RootDiagnosticRow("bluetooth_link_stats", "蓝牙连接参数与 RSSI", "读取系统蓝牙服务提供的链路指标", RootBluetooth::linkStats)
            RootDiagnosticRow("system_logs", "系统日志辅助诊断", "读取系统缓冲区内无线、蓝牙和电源相关日志") {
                RootAccess.run("logcat -b system -d -t 100 -s WifiClientModeImpl WifiService BluetoothManagerService DeviceIdleController")
                    ?.takeIf { it.lineSequence().any { line -> line.isNotBlank() && !line.startsWith("---------") } }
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
): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { RootOptions.preferences(context) }
    var checked by remember(prefs, key) { mutableStateOf(prefs.getBoolean(key, false)) }
    SwitchRow(title = title, summary = summary, checked = checked) { enabled ->
        prefs.edit().putBoolean(key, enabled).apply()
        checked = enabled
        onChange(enabled)
    }
    return checked
}

@Composable
private fun RootDiagnosticRow(key: String, title: String, summary: String, read: () -> String?) {
    val enabled = RootOptionRow(key, title, summary)
    if (!enabled) return
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var snapshot by remember { mutableStateOf<String?>(null) }
    ActionSettingRow(
        title = title,
        actionText = "读取",
        iconSpec = SettingsItemSpec.DIAG_OPEN_FILES,
        enabled = !running,
        onClick = {
            running = true
            scope.launch {
                try {
                    snapshot = withContext(Dispatchers.IO) {
                        read()?.take(12_000)?.let(DiagnosticsLogPipeline::redactSensitive)
                    }
                } finally {
                    running = false
                }
            }
        },
    )
    snapshot?.let { output ->
        AlertDialog(
            onDismissRequest = { snapshot = null },
            title = { Text(title) },
            text = { Text(output, modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { snapshot = null }) { Text("关闭") } },
        )
    }
}
