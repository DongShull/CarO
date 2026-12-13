package io.github.dongshull.caro.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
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
import io.github.dongshull.caro.platform.wifi.WifiFiveGhzProbe

@Composable
internal fun RootSettingsSection() {
    if (!settingsMatch("Root 增强", "Root 状态", "Wi-Fi 5 GHz", "电池白名单 保活", "关闭 Wi-Fi 省电", "Wi-Fi 链路统计", "蓝牙连接参数 RSSI", "系统日志")) return
    val available by RootAccess.available.collectAsState()
    val context = LocalContext.current
    // 冷启动不主动探测（避免每次开机弹授权框）；用户进到 Root 设置区时再测一次。
    val browsing = LocalSettingsQuery.current.isBlank()
    LaunchedEffect(browsing) {
        if (browsing && available == null) {
            RootAccess.start {
                RootBattery.reconcile(context)
                RootWifi.reconcile(context)
                LauncherIconController.syncForTheme(context, Palette.dark)
            }
        }
    }
    SettingsGroup("Root 增强") {
        Text(
            when {
                available == true -> "Root 可用"
                available == false -> "Root 不可用"
                browsing -> "正在检测 Root"
                else -> "尚未检测 Root"
            },
        )
        if (available == false || (!browsing && available == null)) {
            TextButton(onClick = {
                RootAccess.retry {
                    RootBattery.reconcile(context)
                    RootWifi.reconcile(context)
                    LauncherIconController.syncForTheme(context, Palette.dark)
                }
            }) {
                Text(if (available == null) "检测 Root" else "重新检测 Root")
            }
        }
        if (available == true) {
            val iwAvailable by produceState<Boolean?>(null, browsing) {
                if (browsing) value = withContext(Dispatchers.IO) { RootWifi.iwAvailable() }
            }
            RootOptionRow(RootOptions.WIFI_5_GHZ, "投屏优先 5 GHz", "强制 5 GHz 并清除劣化回退；硬件不支持时仍回退 2.4 GHz") { enabled ->
                if (enabled) WifiFiveGhzProbe.clearDegradation()
            }
            RootOptionRow(
                RootWifi.POWER_OPTION,
                "关闭 Wi-Fi 省电",
                when (iwAvailable) {
                    true -> "对 managed / AP / P2P 接口生效"
                    false -> "本机没有 iw，开关会保存但无法实际关闭省电（已检测）"
                    null -> if (browsing) "正在检测 iw 是否可用…" else "打开 Root 设置可检测 iw 支持"
                },
            ) {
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
    var revision by remember(prefs, key) { androidx.compose.runtime.mutableIntStateOf(0) }
    androidx.compose.runtime.DisposableEffect(prefs, key) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == key || changed == null) revision++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        revision++
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val checked = remember(prefs, key, revision) { prefs.getBoolean(key, false) }
    SwitchRow(title = title, summary = summary, checked = checked) { enabled ->
        prefs.edit().putBoolean(key, enabled).apply()
        onChange(enabled)
    }
    return checked
}

@Composable
private fun RootDiagnosticRow(key: String, title: String, summary: String, read: () -> String?) {
    val enabled = RootOptionRow(key, title, summary)
    if (!enabled) return
    val scope = rememberCoroutineScope()
    var running by remember(key) { mutableStateOf(false) }
    var snapshot by remember(key) { mutableStateOf<String?>(null) }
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
                            ?: "未读到数据：设备可能没有 iw / 系统未提供该信息 / 命令被拒绝或超时。"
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
