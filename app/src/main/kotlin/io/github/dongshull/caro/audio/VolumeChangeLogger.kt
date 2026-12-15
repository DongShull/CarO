package io.github.dongshull.caro.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.platform.log.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 全程记录车机音频流音量变化（旧值 → 新值 → 推断来源 → 时间），便于区分系统/车机旋钮、手机同步与 CarO 自身行为。
 * CarO 本体从不调用 setStreamVolume / adjustStreamVolume。
 */
internal object VolumeChangeLogger {
    private const val TAG = "CarO-Volume"
    private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
    private const val EXTRA_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
    private const val EXTRA_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
    private const val EXTRA_PREV_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"
    private const val EXTRA_SHOW_UI = "android.media.EXTRA_VOLUME_SHOW_UI"

    @Volatile private var started = false
    private val lastValues = HashMap<Int, Int>()

    fun start(app: Context) {
        if (started) return
        started = true
        val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null) {
            val snapshot = listOf(
                AudioManager.STREAM_MUSIC,
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.STREAM_RING,
                AudioManager.STREAM_NOTIFICATION,
            ).joinToString("，") { s ->
                val cur = runCatching { am.getStreamVolume(s) }.getOrDefault(-1)
                val max = runCatching { am.getStreamMaxVolume(s) }.getOrDefault(-1)
                synchronized(lastValues) { lastValues[s] = cur }
                "${streamName(s)}=$cur/$max"
            }
            Log.i(TAG, "启动音量快照：mode=${am.mode}，$snapshot（CarO 本体不修改系统音量）")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != ACTION_VOLUME_CHANGED) return
                val stream = intent.getIntExtra(EXTRA_STREAM_TYPE, -1)
                val newVal = intent.getIntExtra(EXTRA_STREAM_VALUE, -1)
                val extraPrev = intent.getIntExtra(EXTRA_PREV_VALUE, -1)
                val prevVal = synchronized(lastValues) {
                    val prev = if (extraPrev >= 0) extraPrev else (lastValues[stream] ?: -1)
                    if (newVal >= 0) lastValues[stream] = newVal
                    prev
                }
                if (prevVal == newVal) return
                val max = am?.let { runCatching { it.getStreamMaxVolume(stream) }.getOrDefault(-1) } ?: -1
                val mode = am?.mode ?: -1
                val showUi = intent.extras?.get(EXTRA_SHOW_UI)
                val source = if (showUi == true || showUi == 1) {
                    "系统/物理按键或旋钮(SHOW_UI，非CarO)"
                } else {
                    "系统/外部应用或ADB(非CarO)"
                }
                val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(Date())
                Log.i(
                    TAG,
                    "音量变化 [$time] ${streamName(stream)}(stream=$stream) 旧值=$prevVal -> 新值=$newVal/$max，来源=$source，audioMode=$mode",
                )
            }
        }
        runCatching {
            ContextCompat.registerReceiver(app, receiver, IntentFilter(ACTION_VOLUME_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        }.onFailure {
            Log.w(TAG, "注册音量变化监听失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    internal fun streamName(stream: Int): String = when (stream) {
        AudioManager.STREAM_VOICE_CALL -> "STREAM_VOICE_CALL"
        AudioManager.STREAM_SYSTEM -> "STREAM_SYSTEM"
        AudioManager.STREAM_RING -> "STREAM_RING"
        AudioManager.STREAM_MUSIC -> "STREAM_MUSIC"
        AudioManager.STREAM_ALARM -> "STREAM_ALARM"
        AudioManager.STREAM_NOTIFICATION -> "STREAM_NOTIFICATION"
        AudioManager.STREAM_DTMF -> "STREAM_DTMF"
        AudioManager.STREAM_ACCESSIBILITY -> "STREAM_ACCESSIBILITY"
        else -> "STREAM_$stream"
    }
}
