package org.caro.receiver.ui

import org.caro.receiver.platform.log.BydResults

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.caro.receiver.byd.BydBootRepairController
import org.caro.receiver.platform.log.Log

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
