package org.caro.receiver.byd

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import org.caro.receiver.platform.log.BroadcastSummary
import org.caro.receiver.platform.log.Log

object BydBroadcastProbe : BroadcastReceiver() {
    private const val TAG = "CarO-BydKeys"
    private val summaries = BroadcastSummary()
    private val registered = mutableSetOf<String>()
    private var appRef: Context? = null

    @Synchronized
    fun register(app: Context, action: String) {
        val appContext = app.applicationContext ?: app
        appRef = appContext
        if (action in registered) return
        runCatching {
            ContextCompat.registerReceiver(appContext, this, IntentFilter(action), ContextCompat.RECEIVER_EXPORTED)
            registered.add(action)
            Log.i(TAG, "只读探针已注册 $action")
        }.onFailure { Log.w(TAG, "注册失败 $action ${it.javaClass.name}") }
    }

    /** 车型切换/停止时撤销全部探针注册，避免旧车型的广播接收器继续挂在进程上。 */
    @Synchronized
    fun unregisterAll() {
        if (registered.isEmpty()) return
        val appContext = appRef
        if (appContext != null) {
            runCatching { appContext.unregisterReceiver(this) }
                .onFailure { Log.w(TAG, "撤销探针注册失败 ${it.javaClass.name}") }
        }
        registered.clear()
        appRef = null
    }

    override fun onReceive(context: Context, intent: Intent) = trace(intent)

    @Suppress("DEPRECATION")
    fun trace(intent: Intent) {
        runCatching {
            val extras = intent.extras
            val fields = extras?.keySet()?.sorted()?.joinToString { key ->
                val value = runCatching { extras.get(key) }.getOrNull()
                val summary = when (value) {
                    is KeyEvent -> "KeyEvent code=${value.keyCode} action=${value.action} repeat=${value.repeatCount} scan=${value.scanCode} source=${value.source}"
                    is Boolean -> value.toString()
                    is Int, is Short, is Byte, is Long -> value.toString()
                    is String -> "\"${value.replace("\r", "\\r").replace("\n", "\\n")}\""
                    null -> "null/不可读"
                    else -> "${value.javaClass.simpleName}(${value.toString().replace("\r", "\\r").replace("\n", "\\n").take(120)})"
                }
                "$key=$summary"
            }.orEmpty()
            summaries.record(intent.action.orEmpty(), fields, android.os.SystemClock.elapsedRealtime())?.let {
                Log.i(TAG, it)
            }
        }.onFailure { Log.w(TAG, "广播解析失败 ${it.javaClass.name}") }
    }
}

/**
 * 清单静态注册的媒体键广播接收器（`android.intent.action.MEDIA_BUTTON` 与比亚迪私有 `byd.intent.action.MEDIA_BUTTON`）。
 *
 * 现已把 `EXTRA_KEY_EVENT` 里的按键转发给 [MediaKeys.onBroadcastKey]（去重用现成的 MediaKeyForwarder，
 * 不新造过滤规则）：这是无障碍假绑定期间切歌/播放暂停的独立冗余通道——方向盘特殊键靠无障碍，
 * 标准媒体键靠这条广播，两条路互不依赖。只转 ACTION_DOWN 一次，UP 忽略防双触发；未知键码由
 * MediaKeyForwarder 现有映射自然过滤。探针日志全量保留。
 */
class BydStaticMediaProbe : BroadcastReceiver() {
    private companion object {
        const val TAG = "CarO-BydKeys"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MEDIA_BUTTON && intent.action != "byd.intent.action.MEDIA_BUTTON") return
        BydBroadcastProbe.trace(intent)
        // 清单静态注册的 receiver，onReceive 就在主线程，MediaKeys 要求的主线程天然满足。
        val event = intent.getParcelableExtraCompat(Intent.EXTRA_KEY_EVENT) ?: run {
            Log.w(TAG, "媒体键广播无 EXTRA_KEY_EVENT（action=${intent.action}），只记不转")
            return
        }
        if (event.action != KeyEvent.ACTION_DOWN) {
            Log.i(TAG, "媒体键广播 ${event.keyCode} 非 ACTION_DOWN，忽略（防双触发）")
            return
        }
        org.caro.receiver.input.MediaKeys.onBroadcastKey(event.keyCode, "媒体键广播")
    }
}

/** {@link Intent#getParcelableExtra} 在 API 33 起废弃，新旧两个版本取同一个 Extra。 */
@Suppress("DEPRECATION")
private fun Intent.getParcelableExtraCompat(name: String): KeyEvent? =
    if (android.os.Build.VERSION.SDK_INT >= 33) {
        getParcelableExtra(name, KeyEvent::class.java)
    } else {
        getParcelableExtra(name) as? KeyEvent
    }

