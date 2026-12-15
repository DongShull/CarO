package io.github.dongshull.caro.ui

import android.content.SharedPreferences
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import io.github.dongshull.caro.byd.BydBootRepairController
import io.github.dongshull.caro.platform.log.BydResults

@Composable
internal fun BydLastResult(feature: String) {
    val prefs = BydResults.prefs(LocalContext.current)
    var value by remember(feature) { mutableStateOf(prefs.getString(feature, null)) }
    DisposableEffect(prefs, feature) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
            if (key == feature) value = p.getString(feature, null)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        value = prefs.getString(feature, null)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    Text("$feature · 上次结果  ${value ?: "暂无记录"}")
}

@Composable
internal fun BydAdbCheck() {
    val app = LocalContext.current.applicationContext
    var checking by remember { mutableStateOf(false) }
    Text("仪表、高德、来电浮窗和开机修复共用本机网络 ADB。请先开启网络调试，点击下方检查，在车机调试授权框勾选「一律允许」并点「允许」。升级到系统密钥库后需重新授权。")
    ActionButton(
        text = if (checking) "正在检查…" else "检查本机 ADB 授权",
        kind = ActionKind.NORMAL,
        enabled = !checking,
        onClick = {
            checking = true
            BydBootRepairController.checkAccess(app, true) { checking = false }
        },
    )
    BydLastResult("本机 ADB")
}
