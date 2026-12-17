package io.github.dongshull.caro.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.core.dmsdp.audio.MicCodec
import io.github.dongshull.caro.core.dmsdp.audio.MicEvent
import io.github.dongshull.caro.core.dmsdp.audio.MicParameters
import io.github.dongshull.caro.core.dmsdp.audio.MicStreamListener
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.media.MicAacEncoder
import io.github.dongshull.caro.platform.media.MicCapture
import io.github.dongshull.caro.settings.AudioPreferences
import java.io.Closeable
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** 录音权限。 */
internal object MicPermission {
    fun granted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}

/** 缺少投屏上行时保留原车通话，并在诊断日志记录实际决定。 */
internal fun shouldIsolateHiCarHfp(context: Context, prefs: AudioPreferences, attemptId: Int): Boolean {
    if (!prefs.enabled || !prefs.dropCarBluetoothCall) return false
    val reason = when {
        !prefs.micEnabled -> "车机麦克风开关未开启"
        !MicPermission.granted(context) -> "缺少录音权限"
        else -> return true
    }
    Log.w("CarO-Mic", "[$attemptId] HFP 隔离未执行：$reason，保留原车蓝牙免提")
    return false
}

/**
 * 一次连接的车机麦克风入口：接会话的麦克风回调（在协议线程上），手机连上麦克风数据端口时开 [MicCapture]，
 * 按这次协商的格式交声音（PCM 直接交，AAC 先经 [MicAacEncoder] 编码），会话结束或手机拆除时停。日志标签 `CarO-Mic`。
 *
 * 开、关采集在自己的单线程上做（开 AudioRecord 要几十毫秒，不能卡协议线程）；采到的每块声音复制一份，经 [attach]
 * 给的投递函数交到协议线程上送出。协议线程处理不过来时（在途超过 [MAX_IN_FLIGHT] 块）丢最新的块、计数，内存有上限。
 */
internal class MicInput(
    context: Context,
    private val attemptId: Int,
    private val farEndPeak: () -> Int = { 0 },
    private val callAudioActive: () -> Boolean = { false },
    private val audioStateSummary: () -> String = { "" },
    private val onMicActiveChanged: (Boolean) -> Unit = {},
) : MicStreamListener, Closeable {
    private val app: Context = context.applicationContext ?: context
    private val workerLock = Any()
    private var worker: ScheduledThreadPoolExecutor? = null

    /** 投递函数：把一块声音交到协议线程上送出，送完调第二个参数。 */
    @Volatile
    private var submit: ((ByteArray, () -> Unit) -> Unit)? = null

    @Volatile
    private var closed = false

    // 以下只在 worker 线程上访问。
    private var capture: MicCapture? = null
    private var encoder: MicAacEncoder? = null
    private var current: MicParameters? = null
    private var retry: ScheduledFuture<*>? = null
    private var generation = 0L
    private var recovery = VoiceRecovery()
    private var retryDelay = INITIAL_RETRY_MILLIS
    private var voiceUnhealthyCount = 0
    private var sessionActive = false

    private val inFlight = AtomicInteger()
    private val sent = AtomicLong()
    private val dropped = AtomicLong()
    private val modeChangeSeq = AtomicLong()

    /** 会话建好之后交进投递函数（会话要先拿到本对象当回调，所以分两步）。 */
    fun attach(submit: (ByteArray, () -> Unit) -> Unit) {
        this.submit = submit
    }

    override fun onMicEvent(event: MicEvent) {
        Log.i(TAG, "[$attemptId] $event")
        when (event) {
            is MicEvent.Started -> post(createIfNeeded = true) {
                if (!sessionActive) {
                    sessionActive = true
                    onMicActiveChanged(true)
                }
                start(event.parameters)
            }
            is MicEvent.ParametersChanged -> post(createIfNeeded = false) { if (current != null) start(event.parameters) }
            is MicEvent.Stopped -> post(createIfNeeded = false) {
                stop("麦克风会话结束（${event.reason.label}）")
                if (sessionActive) {
                    sessionActive = false
                    onMicActiveChanged(false)
                }
            }
            else -> Unit
        }
    }

    /** 连接结束：停采集、关线程。只在调度线程上调用（执行器已经停了，不会再有回调）。没开过麦克风时不建线程。 */
    override fun close() {
        val existing = synchronized(workerLock) {
            if (closed) return
            closed = true
            worker
        } ?: return
        try {
            existing.execute {
                try {
                    stop("连接结束")
                    if (sessionActive) {
                        sessionActive = false
                        onMicActiveChanged(false)
                    }
                } catch (e: RuntimeException) {
                    Log.w(TAG, "[$attemptId] 麦克风处理出错：${e.javaClass.simpleName}：${e.message}")
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // 已经关了。
        }
        existing.shutdown()
        if (!existing.awaitTermination(CLOSE_WAIT_MILLIS, TimeUnit.MILLISECONDS)) Log.w(TAG, "[$attemptId] 麦克风线程没有按时退出")
    }

    private fun post(createIfNeeded: Boolean, task: () -> Unit) {
        val target = synchronized(workerLock) {
            if (closed) return
            worker ?: if (!createIfNeeded) {
                return
            } else {
                ScheduledThreadPoolExecutor(1) { r -> Thread(r, "CarO-Mic-$attemptId") }.also {
                    it.removeOnCancelPolicy = true
                    it.setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
                    worker = it
                }
            }
        }
        try {
            target.execute {
                try {
                    task()
                } catch (e: RuntimeException) {
                    Log.w(TAG, "[$attemptId] 麦克风处理出错：${e.javaClass.simpleName}：${e.message}")
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            // 已经关了。
        }
    }

    fun modeChanged() {
        val token = modeChangeSeq.incrementAndGet()
        post(false) {
            if (token != modeChangeSeq.get()) return@post
            current?.let {
                val state = audioStateSummary().takeIf { s -> s.isNotEmpty() }?.let { s -> "（$s）" } ?: ""
                Log.i(TAG, "[$attemptId] 模式变化，重开通话音源并重建音效$state")
                start(it)
            }
        }
    }

    private fun start(parameters: MicParameters) {
        modeChangeSeq.incrementAndGet()
        stop(null)
        recovery = VoiceRecovery()
        retryDelay = INITIAL_RETRY_MILLIS
        voiceUnhealthyCount = 0
        current = parameters
        open(parameters, preferMic = false)
    }

    private fun open(parameters: MicParameters, preferMic: Boolean) {
        if (closed) return
        if (!MicPermission.granted(app)) {
            Log.w(TAG, "[$attemptId] 没有录音权限，车机麦克风不开（手机那头会听不到）")
            return
        }
        val format = try {
            MicCapture.Format(parameters.sampleRate, parameters.channels)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "[$attemptId] 手机要的麦克风格式开不了：${e.message}")
            return
        }
        val sink: MicCapture.Sink = when (parameters.codec) {
            MicCodec.PCM -> MicCapture.Sink { data, length -> send(data.copyOf(length)) }
            MicCodec.AAC -> {
                val created = try {
                    MicAacEncoder(parameters.sampleRate, parameters.channels) { frame -> send(frame) }
                } catch (e: Exception) {
                    Log.w(TAG, "[$attemptId] 建不了 AAC 编码器（${e.javaClass.simpleName}：${e.message}），车机麦克风不开")
                    return
                }
                encoder = created
                Log.i(TAG, "[$attemptId] 手机要 AAC，建编码器：$created")
                MicCapture.Sink { data, length -> created.encode(data, length) }
            }
        }
        val token = ++generation
        var actualMic = preferMic
        var echo = false
        val created = MicCapture(format, sink, preferMic, farEndPeak = farEndPeak, strictCallEchoGate = callAudioActive) { event ->
            val state = if (event is MicCapture.Event.Opened || event is MicCapture.Event.Unhealthy) {
                audioStateSummary().takeIf { it.isNotEmpty() }?.let { " | $it" } ?: ""
            } else {
                ""
            }
            Log.i(TAG, "[$attemptId] $event$state")
            when (event) {
                is MicCapture.Event.Opened -> {
                    actualMic = event.source == "MIC"
                    echo = event.echoCanceler == true
                    if (!echo || actualMic) {
                        Log.w(TAG, "[$attemptId] AEC=${event.echoCanceler} 音源=${event.source}，禁用软件放大(上限1x)并启用强下行回声抑制防循环")
                    }
                }
                is MicCapture.Event.Level -> if (event.peak > 0 || event.rawPeak > 0) post(createIfNeeded = false) {
                    if (generation == token && recovery.healthy(actualMic, echo, maxOf(event.peak, event.rawPeak))) {
                        if (recovery.attempts > 0 || voiceUnhealthyCount > 0) {
                            Log.i(TAG, "[$attemptId] 回切成功，通话音源 VOICE_COMMUNICATION、AEC 和电平已确认")
                        }
                        recovery = VoiceRecovery()
                        retryDelay = INITIAL_RETRY_MILLIS
                        voiceUnhealthyCount = 0
                    }
                }
                is MicCapture.Event.Unhealthy -> post(createIfNeeded = false) {
                    if (generation == token) {
                        stopCapture()
                        val degradeToMic = if (!actualMic && voiceUnhealthyCount == 0) {
                            voiceUnhealthyCount++
                            Log.w(TAG, "[$attemptId] 通话音源首次异常，先重试一次 VOICE_COMMUNICATION（避免误降级到无 AEC 的 MIC）")
                            false
                        } else {
                            voiceUnhealthyCount++
                            true
                        }
                        scheduleRetry(parameters, preferMic = degradeToMic)
                    }
                }
                else -> Unit
            }
        }
        capture = created
        val started = try {
            created.start()
        } catch (e: RuntimeException) {
            Log.w(TAG, "[$attemptId] 启动录音异常：${e.message}")
            false
        }
        if (!started) {
            stopCapture()
            scheduleRetry(parameters, preferMic = true)
            return
        }
        if (actualMic || !echo) {
            val delay = recovery.delay()
            Log.w(
                TAG,
                "[$attemptId] 通话音源/AEC 未达标 MIC=$actualMic AEC=$echo 已试${recovery.attempts}次，" +
                    (delay?.let { "${it}ms 后尝试回切 VOICE_COMMUNICATION" } ?: "达到上限，保留当前录音"),
            )
            if (delay != null) retry = worker?.schedule({
                if (!closed && generation == token) {
                    recovery.attempts++
                    stopCapture()
                    open(parameters, false)
                }
            }, delay, TimeUnit.MILLISECONDS)
        }
        val stateSuffix = audioStateSummary().takeIf { it.isNotEmpty() }?.let { " | $it" } ?: ""
        Log.i(TAG, "[$attemptId] 开始采集：$format，交 ${parameters.codec.label}$stateSuffix")
    }

    private fun scheduleRetry(parameters: MicParameters, preferMic: Boolean) {
        val target = synchronized(workerLock) { if (closed) null else worker } ?: return
        val delay = retryDelay
        retryDelay = (delay * 2).coerceAtMost(MAX_RETRY_MILLIS)
        val source = if (preferMic) "MIC" else "VOICE_COMMUNICATION"
        Log.w(TAG, "[$attemptId] ${delay}ms 后重开麦克风，优先尝试 $source")
        retry = target.schedule({
            retry = null
            open(parameters, preferMic)
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun stop(why: String?) {
        generation++
        retry?.cancel(false)
        retry = null
        stopCapture()
        if (why != null && current != null) {
            Log.i(TAG, "[$attemptId] 停止采集：$why；共交出 ${sent.get()} 块，协议线程忙丢掉 ${dropped.get()} 块（$current）")
        }
        current = null
    }

    private fun stopCapture() {
        generation++
        retry?.cancel(false)
        retry = null
        val running = capture
        capture = null
        // 先停采集（等采集线程退出），再关编码器：编码只在采集线程上调用。
        running?.close()
        encoder?.let {
            Log.i(TAG, "[$attemptId] AAC 编码：送入 ${it.chunks} 块、丢 ${it.dropped} 块、交出 ${it.frames} 帧")
            it.close()
        }
        encoder = null
    }

    /** 采集线程上：投递到协议线程。在途太多就丢这一块。 */
    private fun send(bytes: ByteArray) {
        val target = submit ?: return
        if (inFlight.get() >= MAX_IN_FLIGHT) {
            if (dropped.incrementAndGet() % DROP_LOG_EVERY == 1L) Log.w(TAG, "[$attemptId] 协议线程处理不过来，丢掉麦克风声音（累计 ${dropped.get()} 块）")
            return
        }
        inFlight.incrementAndGet()
        target(bytes) { inFlight.decrementAndGet() }
        val count = sent.incrementAndGet()
        if (count % STATS_EVERY == 0L) Log.i(TAG, "[$attemptId] 已交出 $count 块麦克风声音（丢 ${dropped.get()}）")
    }

    private companion object {
        const val TAG = "CarO-Mic"

        /** 在途上限：25 块约 0.5 秒（PCM 20ms 一块）。 */
        const val MAX_IN_FLIGHT = 25
        const val DROP_LOG_EVERY = 50L

        /** 每这么多块记一行统计（PCM 约 10 秒）。 */
        const val STATS_EVERY = 500L
        const val CLOSE_WAIT_MILLIS = 2_000L
        const val INITIAL_RETRY_MILLIS = 250L
        const val MAX_RETRY_MILLIS = 4_000L
    }
}

internal class VoiceRecovery(private val maxAttempts: Int = MAX_RECOVERY_ATTEMPTS) {
    var attempts = 0

    /** 看门狗降级到 MIC 或 AEC 未生效后有限次（默认 2 次）退避回切 VOICE_COMMUNICATION；达到上限返回 null，避免无 HAL AEC 车机死循环重建录音导致周期断音。 */
    fun delay(): Long? {
        if (attempts >= maxAttempts) return null
        val shift = attempts.coerceAtMost(3)
        return (5_000L shl shift).coerceAtMost(MAX_RECOVERY_DELAY_MS)
    }

    fun healthy(mic: Boolean, echo: Boolean, peak: Int) = !mic && echo && peak > 0

    companion object {
        const val MAX_RECOVERY_ATTEMPTS = 2
        const val MAX_RECOVERY_DELAY_MS = 30_000L
    }
}
