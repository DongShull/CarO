package io.github.dongshull.caro.byd

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.platform.log.Log

internal object BydBroadcastProbe : BroadcastReceiver() {
    private const val TAG = "CarO-BydKeys"
    private val registered = mutableSetOf<String>()

    @Synchronized
    fun register(app: Context, action: String) {
        if (action in registered) return
        runCatching {
            ContextCompat.registerReceiver(app, this, IntentFilter(action), ContextCompat.RECEIVER_EXPORTED)
            registered.add(action)
            Log.i(TAG, "只读探针已注册 $action")
        }.onFailure { Log.w(TAG, "注册失败 $action ${it.javaClass.name}") }
    }

    override fun onReceive(context: Context, intent: Intent) = trace(intent)

    @Suppress("DEPRECATION")
    fun trace(intent: Intent) {
        runCatching {
            val extras = intent.extras
            Log.i(TAG, "action=${intent.action} extras=${extras?.size() ?: 0}")
            extras?.keySet()?.forEach { key ->
                val label = key.takeIf { it.matches(Regex("[A-Za-z_][A-Za-z_.0-9-]{0,95}")) && !it.contains(Regex("[0-9]{6}")) } ?: "<隐藏>"
                val value = runCatching { extras.get(key) }.getOrNull()
                val summary = when (value) {
                    is KeyEvent -> "KeyEvent code=${value.keyCode} action=${value.action} repeat=${value.repeatCount} scan=${value.scanCode} source=${value.source}"
                    is Boolean -> value.toString()
                    is Int, is Short, is Byte, is Long -> if ((value as Number).toLong() in -1L..65535L) value.toString() else "<数字已隐藏>"
                    is String -> "String(length=${value.length})"
                    null -> "null/不可读"
                    else -> "${value.javaClass.simpleName}(内容已隐藏)"
                }
                Log.i(TAG, "${intent.action} extra $label=$summary")
            }
        }.onFailure { Log.w(TAG, "广播解析失败 ${it.javaClass.name}") }
    }
}

/** An optional media receiver may be started cold by the system. Never consume or forward. */
class BydStaticMediaProbe : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MEDIA_BUTTON || intent.action == "byd.intent.action.MEDIA_BUTTON") {
            BydBroadcastProbe.trace(intent)
        }
    }
}
