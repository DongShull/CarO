package io.github.dongshull.caro.ui

import android.content.SharedPreferences
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import io.github.dongshull.caro.byd.BydBootRepairController
import io.github.dongshull.caro.platform.log.BydResults
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.log.SessionCredentials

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

@Composable
internal fun ConnectionDocuments() {
    val context = LocalContext.current
    var message by remember { mutableStateOf("连接资料仅本次运行有效。请从可信介质选择文件，CarPlay 需同时提供证书和私钥。") }
    Text(message)
    listOf("HiCar · caro-identity.json", "CarPlay · certificate.p7b", "CarPlay · identity.pk8").forEachIndexed { index, label ->
        val picker = androidx.activity.compose.rememberLauncherForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
        ) { uri ->
            if (uri != null) {
                runCatching {
                    val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use {
                        io.github.dongshull.caro.identity.IdentityJson.readLimited(it)
                    }
                    require(bytes.isNotEmpty())
                    when (index) {
                        0 -> io.github.dongshull.caro.IdentityLoader.select(bytes)
                        1 -> SessionCredentials.certificate = bytes
                        else -> SessionCredentials.mfiKey = bytes
                    }
                    message = "$label 已读取，连接时校验"
                    if (index == 0) (context as? android.app.Activity)?.recreate()
                }.onFailure { message = "$label 读取失败，请检查文件和读取权限" }
            }
        }
        ActionButton(text = label, kind = ActionKind.NORMAL, onClick = {
            runCatching { picker.launch(arrayOf("*/*")) }.onFailure { message = "系统没有可用的文档选择器" }
        })
    }
}

@Composable
internal fun BydCarSettings() {
    val context = LocalContext.current
    val intent = remember(context) {
        runCatching {
            val pm = context.packageManager
            pm.getLaunchIntentForPackage("com.byd.carsettings")?.takeIf {
                it.resolveActivity(pm)?.packageName == "com.byd.carsettings"
            }
        }.getOrNull().also {
            Log.i("CarO-BydSettings", "车机设置主入口=${it?.component}，均衡器/声场缺少已核实 action，跳过")
        }
    } ?: return
    ActionButton(text = "打开比亚迪车机设置", kind = ActionKind.NORMAL, onClick = {
        runCatching { context.startActivity(intent) }
            .onSuccess { Log.i("CarO-BydSettings", "已请求打开 ${intent.component}") }
            .onFailure {
                Log.w("CarO-BydSettings", "打开失败 ${it.javaClass.name}")
                android.widget.Toast.makeText(context, "无法打开车机设置，请从系统桌面进入", android.widget.Toast.LENGTH_LONG).show()
            }
    })
}
