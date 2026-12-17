package io.github.dongshull.caro.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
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
    GroupRow {
        RowDescription(
            "$feature · 上次结果  ${value ?: "暂无记录"}",
            Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun BydAdbCheck() {
    val app = LocalContext.current.applicationContext
    var checking by remember { mutableStateOf(false) }
    GroupRow {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RowHeader(
                title = "检查本机 ADB 授权",
                summary = "仪表、高德、来电浮窗和开机修复共用本机网络 ADB 授权",
                help = "请先开启车机开发者选项里的网络调试，点击右侧按钮检查，并在车机弹出的调试授权框勾选「一律允许」再点「允许」。升级到系统密钥库后需要重新授权。",
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            ActionButton(
                text = if (checking) "正在检查…" else "检查本机 ADB 授权",
                kind = ActionKind.NORMAL,
                enabled = !checking,
                onClick = {
                    checking = true
                    BydBootRepairController.checkAccess(app, true) { checking = false }
                },
            )
        }
    }
    BydLastResult("本机 ADB")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConnectionDocuments() {
    val context = LocalContext.current
    var message by remember { mutableStateOf<String?>(null) }
    GroupRow(spacing = 8.dp) {
        RowHeader(
            title = "连接资料",
            help = "HiCar 需要选择 caro-identity.json；CarPlay 需同时提供证书 certificate.p7b 和私钥 identity.pk8。文件只保留在本次运行内存中，每次连接时校验。",
            summary = "连接资料仅本次运行有效，请从可信介质选择文件",
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("HiCar · caro-identity.json", "CarPlay · certificate.p7b", "CarPlay · identity.pk8").forEachIndexed { index, label ->
                val picker = androidx.activity.compose.rememberLauncherForActivityResult(
                    androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
                ) { uri ->
                    if (uri != null) {
                        runCatching {
                            fun readDocument() = (context.contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException()).use {
                                io.github.dongshull.caro.identity.IdentityJson.readLimited(it)
                            }
                            when (index) {
                                0 -> io.github.dongshull.caro.IdentityLoader.select(::readDocument)
                                1 -> SessionCredentials.certificate = readDocument().also { require(it.isNotEmpty()) }
                                else -> SessionCredentials.mfiKey = readDocument().also { require(it.isNotEmpty()) }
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
        message?.let { RowDescription(it, Modifier.fillMaxWidth()) }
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
    GroupRow {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RowHeader(
                title = "打开比亚迪车机设置",
                help = null,
                summary = "调整均衡器、声场等原车车机设置",
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            ActionButton(text = "打开比亚迪车机设置", kind = ActionKind.NORMAL, onClick = {
                runCatching { context.startActivity(intent) }
                    .onSuccess { Log.i("CarO-BydSettings", "已请求打开 ${intent.component}") }
                    .onFailure {
                        Log.w("CarO-BydSettings", "打开失败 ${it.javaClass.name}")
                        android.widget.Toast.makeText(context, "无法打开车机设置，请从系统桌面进入", android.widget.Toast.LENGTH_LONG).show()
                    }
            })
        }
    }
}

/** DiPlay BydClusterSong.ensureGateOpen. Only a deliberate tap may cover the projection. */
@Composable
internal fun BydMusicCard() {
    val context = LocalContext.current
    val activity = generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
        .filterIsInstance<android.app.Activity>().firstOrNull() ?: return
    val intent = remember(context) {
        val target = android.content.Intent().setClassName("com.byd.mediacenter", "com.byd.mediacenter.main.MediaActivity")
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        val info = runCatching { context.packageManager.resolveActivity(target, 0)?.activityInfo }.getOrNull()
        Log.i("CarO-BydSong", "原车媒体中心可用=${info?.exported == true}")
        target.takeIf { info?.exported == true }
    } ?: return
    GroupRow {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RowHeader(
                title = "打开原车媒体中心",
                summary = "仪表有写入回执但没显示音乐卡片时，手动刷新原车媒体卡片",
                help = "若仪表有写入回执但没有音乐卡片，可停车后打开一次原车媒体中心。约一秒后尝试返回 CarO，再切歌核实。",
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            ActionButton(text = "打开原车媒体中心", kind = ActionKind.NORMAL, onClick = {
                val app = context.applicationContext
                runCatching {
                    val manager = context.getSystemService(android.app.ActivityManager::class.java)
                    val task = manager.appTasks.first { it.taskInfo.id == activity.taskId }
                    activity.startActivity(intent)
                    BydResults.record(app, "音乐卡片", "已请求打开原车媒体中心")
                    android.os.Handler(app.mainLooper).postDelayed({
                        runCatching { task.moveToFront() }
                            .onSuccess { BydResults.record(app, "音乐卡片", "已请求返回 CarO，请切歌核实") }
                            .onFailure { BydResults.record(app, "音乐卡片", "返回失败 ${it.javaClass.simpleName}") }
                    }, 1000L)
                }.onFailure {
                    BydResults.record(app, "音乐卡片", "打开失败 ${it.javaClass.simpleName}")
                    android.widget.Toast.makeText(context, "请手动打开原车媒体中心后返回", android.widget.Toast.LENGTH_LONG).show()
                }
            })
        }
    }
    BydLastResult("音乐卡片")
}
