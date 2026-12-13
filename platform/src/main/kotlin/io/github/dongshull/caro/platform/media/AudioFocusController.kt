package io.github.dongshull.caro.platform.media

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import java.util.EnumMap

/**
 * 按 [AudioFocusPolicy] 的决定向系统申请、放弃音频焦点，把系统的焦点变化交回给它。
 *
 * - 线程：所有方法任意线程调用、不阻塞；决策和安卓调用都在自己的线程上串行做，[Listener] 也在那个线程上回调。
 * - 安卓 8.0 起每个用途保留当前获准的 `AudioFocusRequest`（带音轨同样的 AudioAttributes；媒体允许「稍后给」，
 *   压低交给系统做）；更低的版本用老接口按流类型申请，压低由我们自己做。
 * - [close] 放掉全部焦点、停线程；之后的调用都不再生效。
 */
class AudioFocusController(context: Context, private val listener: Listener) : Closeable {

    interface Listener {
        /** 这个用途的播放器该用的音量（0～1）。 */
        fun onVolume(usage: AudioUsage, volume: Float)

        /** 要告诉手机的焦点变化。 */
        fun onPhoneChange(change: AudioFocusPolicy.PhoneChange)

        /** 一行中文日志。 */
        fun onLog(message: String)

        /**
         * 媒体焦点是不是由我们替手机拿着（见 [AudioFocusPolicy.holds]），变化时回调一次；[close] 时报 false。
         * 例如媒体按钮会话只在拿着时存在，免得车机收音机在放时方向盘键被我们拿走。
         */
        fun onMediaFocus(held: Boolean) {}
    }

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val thread = HandlerThread("CarO-AudioFocus").also { it.start() }
    private val handler = Handler(thread.looper)
    private val policy = AudioFocusPolicy(systemDucks = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)

    // 以下只在自己的线程上访问。
    private val listeners = EnumMap<AudioUsage, AudioManager.OnAudioFocusChangeListener>(AudioUsage::class.java)
    private val requests = EnumMap<AudioUsage, Any>(AudioUsage::class.java)
    private var closed = false
    private var mediaHeld = false
    private val tick = Runnable { step { policy.onTick(now()) } }

    /** 手机要这个用途的焦点；[gain] 是它要的类型（null 按用途的默认）。 */
    fun phoneRequested(usage: AudioUsage, gain: AudioFocusPolicy.Gain? = null) = post { policy.phoneRequested(usage, now(), gain) }

    fun phoneAbandoned(usage: AudioUsage, transientOnly: Boolean = false) =
        post { policy.phoneAbandoned(usage, now(), transientOnly) }

    fun phoneAbandonedAll() = post { policy.phoneAbandonedAll(now()) }

    fun soundStarted(usage: AudioUsage) = post { policy.soundStarted(usage, now()) }

    fun soundStopped(usage: AudioUsage) = post { policy.soundStopped(usage, now()) }

    /** 一次数据会话被手机拆掉：放掉焦点（通话中钉住的通话焦点除外，手机重新出声时会再要）。 */
    fun dataSessionEnded() = post { policy.dataSessionEnded() }

    /** 手机报通话状态（来电、通话中、挂断）。 */
    fun callStateChanged(phase: AudioFocusPolicy.CallPhase) = post { policy.callStateChanged(phase, now()) }

    /**
     * 手机报语音助手在用 / 空闲。[separate] 表示助手的声音是不是单独走了一路：只有分流时才压低媒体，
     * 不分流时回答混在媒体里，压低它等于把回答自己也变小。
     */
    fun assistantStateChanged(active: Boolean, separate: Boolean = false) =
        post { policy.assistantStateChanged(active, now(), separate) }

    override fun close() {
        handler.post {
            try {
                if (!closed) {
                    execute(policy.releaseAll())
                    reportMediaFocus()
                }
            } finally {
                closed = true
                thread.quitSafely()
            }
        }
    }

    // ---------------- 自己的线程 ----------------

    private fun post(block: () -> List<AudioFocusPolicy.Command>) {
        handler.post { step(block) }
    }

    /** 跑一步决策、执行它给出的动作，再按下一次到期时间排好定时。 */
    private fun step(block: () -> List<AudioFocusPolicy.Command>) {
        if (closed) return
        execute(block())
        reportMediaFocus()
        handler.removeCallbacks(tick)
        policy.nextDeadlineMillis?.let { at -> handler.postDelayed(tick, (at - now()).coerceAtLeast(0)) }
    }

    private fun reportMediaFocus() {
        val held = policy.holds(AudioUsage.MEDIA)
        if (held == mediaHeld) return
        mediaHeld = held
        notifyListener { onMediaFocus(held) }
    }

    private fun execute(commands: List<AudioFocusPolicy.Command>) {
        for (command in commands) {
            when (command) {
                is AudioFocusPolicy.Command.Request -> {
                    val result = request(command.usage, command.gain)
                    notifyListener { onLog("音频焦点：$command → ${result.label()}") }
                    execute(policy.requestResult(command.usage, result, now()))
                }
                is AudioFocusPolicy.Command.Abandon -> {
                    abandon(command.usage)
                    notifyListener { onLog("音频焦点：$command") }
                }
                is AudioFocusPolicy.Command.Volume -> {
                    notifyListener { onLog("音频焦点：$command") }
                    notifyListener { onVolume(command.usage, command.level.volume) }
                }
                is AudioFocusPolicy.Command.NotifyPhone -> {
                    notifyListener { onLog("音频焦点：$command") }
                    notifyListener { onPhoneChange(command.change) }
                }
            }
        }
    }

    private inline fun notifyListener(call: Listener.() -> Unit) {
        try {
            listener.call()
        } catch (e: RuntimeException) {
            Log.w(TAG, "音频焦点回调出错", e)
        }
    }

    private fun request(usage: AudioUsage, gain: AudioFocusPolicy.Gain): AudioFocusPolicy.Result {
        val manager = audioManager ?: return AudioFocusPolicy.Result.FAILED
        val androidGain = when (gain) {
            AudioFocusPolicy.Gain.GAIN -> AudioManager.AUDIOFOCUS_GAIN
            AudioFocusPolicy.Gain.TRANSIENT -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            AudioFocusPolicy.Gain.TRANSIENT_EXCLUSIVE -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
            AudioFocusPolicy.Gain.TRANSIENT_MAY_DUCK -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        }
        val code = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val callback = newListener(usage)
                val request = AudioFocusRequest.Builder(androidGain)
                    .setAudioAttributes(usage.attributes())
                    .setAcceptsDelayedFocusGain(usage == AudioUsage.MEDIA)
                    .setWillPauseWhenDucked(false)
                    // 在系统默认回调线程接收，再转入焦点线程，避免排队时间影响回调时间戳。
                    .setOnAudioFocusChangeListener(callback)
                    .build()
                val result = manager.requestAudioFocus(request)
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ||
                    result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
                ) {
                    listeners[usage] = callback
                    (requests.put(usage, request) as? AudioFocusRequest)?.let {
                        abandonRequest(manager, usage, it)
                    }
                }
                result
            } else {
                @Suppress("DEPRECATION")
                manager.requestAudioFocus(listeners.getOrPut(usage) { newListener(usage) }, streamOf(usage), androidGain)
            }
        } catch (e: RuntimeException) {
            notifyListener { onLog("音频焦点：申请${usage.label}出错（${e.javaClass.simpleName}：${e.message}），按被拒绝处理") }
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
        return when (code) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> AudioFocusPolicy.Result.GRANTED
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> AudioFocusPolicy.Result.DELAYED
            else -> AudioFocusPolicy.Result.FAILED
        }
    }

    private fun abandon(usage: AudioUsage) {
        val manager = audioManager ?: return
        val callback = listeners.remove(usage)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                (requests.remove(usage) as? AudioFocusRequest)?.let { abandonRequest(manager, usage, it) }
            } else {
                @Suppress("DEPRECATION")
                callback?.let { manager.abandonAudioFocus(it) }
            }
        } catch (e: RuntimeException) {
            notifyListener { onLog("音频焦点：放弃${usage.label}出错（${e.javaClass.simpleName}：${e.message}）") }
        }
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.O)
    private fun abandonRequest(manager: AudioManager, usage: AudioUsage, request: AudioFocusRequest) {
        try {
            manager.abandonAudioFocusRequest(request)
        } catch (e: RuntimeException) {
            Log.w(TAG, "放弃旧的 ${usage.label} 焦点请求失败", e)
        }
    }

    private fun newListener(usage: AudioUsage): AudioManager.OnAudioFocusChangeListener {
        lateinit var callback: AudioManager.OnAudioFocusChangeListener
        callback = AudioManager.OnAudioFocusChangeListener { change ->
            val callbackMillis = now()
            handler.post {
                if (listeners[usage] !== callback) return@post
                val mapped = changeOf(change)
                notifyListener { onLog("音频焦点：系统通知${usage.label} ${describe(change)}") }
                if (mapped != null) step { policy.focusChanged(usage, mapped, now(), callbackMillis) }
            }
        }
        return callback
    }

    private fun now(): Long = SystemClock.elapsedRealtime()

    private companion object {
        const val TAG = "CarO-AudioFocus"
        fun streamOf(usage: AudioUsage): Int = when (usage) {
            AudioUsage.CALL -> AudioManager.STREAM_VOICE_CALL
            AudioUsage.RINGTONE -> AudioManager.STREAM_RING
            else -> AudioManager.STREAM_MUSIC
        }

        fun changeOf(change: Int): AudioFocusPolicy.Change? = when (change) {
            AudioManager.AUDIOFOCUS_GAIN, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE,
            -> AudioFocusPolicy.Change.GAIN
            AudioManager.AUDIOFOCUS_LOSS -> AudioFocusPolicy.Change.LOSS
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> AudioFocusPolicy.Change.LOSS_TRANSIENT
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> AudioFocusPolicy.Change.LOSS_TRANSIENT_CAN_DUCK
            else -> null
        }

        fun describe(change: Int): String = when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> "长期失去焦点"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "暂时失去焦点"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "暂时失去焦点（可压低）"
            else -> if (change > 0) "拿回焦点" else "焦点变化 $change"
        }

        fun AudioFocusPolicy.Result.label(): String = when (this) {
            AudioFocusPolicy.Result.GRANTED -> "拿到"
            AudioFocusPolicy.Result.DELAYED -> "要等（稍后给）"
            AudioFocusPolicy.Result.FAILED -> "被拒绝"
        }
    }
}
