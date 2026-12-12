package io.github.dongshull.caro.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.core.dmsdp.audio.MicCodec
import io.github.dongshull.caro.core.dmsdp.audio.MicEvent
import io.github.dongshull.caro.core.dmsdp.audio.MicParameters
import io.github.dongshull.caro.core.dmsdp.audio.MicStreamListener
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.media.MicAacEncoder
import io.github.dongshull.caro.platform.media.MicCapture
import java.io.Closeable
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** 录音权限。 */
internal object MicPermission {
    fun granted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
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
    private val callActive: () -> Boolean = { false },
) : MicStreamListener, Closeable {
    private val app: Context = context.applicationContext ?: context
    private val workerLock = Any()
    private var worker: ScheduledExecutorService? = null

    /** 投递函数：把一块声音交到协议线程上送出，送完调第二个参数。 */
    @Volatile
    private var submit: ((ByteArray, () -> Unit, () -> Boolean) -> Unit)? = null

    @Volatile
    private var closed = false

    // 以下只在 worker 线程上访问。
    private val pipeline = MicCapturePipeline<MicCapture, MicAacEncoder>()
    private var current: MicParameters? = null
    private var recovery: ScheduledFuture<*>? = null
    private var recoveryAttempts = 0
    private var lastRecoveryAt = 0L
    private var nextRecoveryAt = 0L
    // 持续全零时轮换音源（VOICE_COMMUNICATION / MIC），避免被系统静音的源重建多少次都全零。
    private var sourceRotation = 0
    private var captureStartedAt = 0L
    private var capturingCall = false

    @Volatile
    private var captureGeneration = 0L

    @Volatile
    private var requestGeneration = 0L
    private var activeRequest = 0L

    // 在协议线程上更新，防止过期采集块进入切换后的编码通路。
    private var captureRequested = false

    private val inFlight = AtomicInteger()
    private val sent = AtomicLong()
    private val dropped = AtomicLong()

    /** 会话建好之后交进投递函数（会话要先拿到本对象当回调，所以分两步）。 */
    fun attach(submit: (ByteArray, () -> Unit, () -> Boolean) -> Unit) {
        this.submit = submit
    }

    override fun onMicEvent(event: MicEvent) {
        Log.i(TAG, "[$attemptId] $event")
        when (event) {
            is MicEvent.Started -> {
                captureRequested = true
                val request = ++requestGeneration
                post(createIfNeeded = true) { begin(event.parameters, request) }
            }
            is MicEvent.ParametersChanged -> {
                if (!captureRequested) return
                val request = ++requestGeneration
                post(createIfNeeded = true) { begin(event.parameters, request) }
            }
            is MicEvent.Stopped -> {
                captureRequested = false
                requestGeneration++
                if (callActive()) Log.w(TAG, "[$attemptId] 通话中麦克风会话被拆除，原因=${event.reason.label}")
                post(createIfNeeded = false) { stop("麦克风会话结束（${event.reason.label}）") }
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
                Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "CarO-Mic-$attemptId") }.also { worker = it }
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

    private fun begin(parameters: MicParameters, request: Long) {
        if (closed || request != requestGeneration) return
        activeRequest = request
        current = parameters
        recoveryAttempts = 0
        start(parameters)
        if (recovery == null) {
            recovery = synchronized(workerLock) {
                if (closed) null else worker?.scheduleWithFixedDelay(
                    ::checkCapture, WATCHDOG_INTERVAL_MILLIS, WATCHDOG_INTERVAL_MILLIS, TimeUnit.MILLISECONDS,
                )
            }
        }
    }

    private fun checkCapture() {
        // 看门狗自身绝不能因一次异常永久停摆：否则长通话中途 mic 死透就再没人拉起来。
        try {
            checkCaptureInner()
        } catch (e: Throwable) {
            Log.w(TAG, "[$attemptId] 麦克风看门狗本轮检查异常（${e.javaClass.simpleName}：${e.message}），下一轮继续")
        }
    }

    private fun checkCaptureInner() {
        val parameters = current ?: return
        if (closed || activeRequest != requestGeneration || !MicPermission.granted(app)) return
        if (capturingCall != (parameters.callAudio || callActive())) {
            recoveryAttempts = 0
            nextRecoveryAt = 0L
            start(parameters)
            return
        }
        val capture = pipeline.capture
        val now = SystemClock.elapsedRealtime()
        val reason = when {
            capture == null || !capture.isRunning -> "采集已退出"
            now - capture.lastReadAtMillis >= WATCHDOG_TIMEOUT_MILLIS -> "录音无数据超时"
            now - capture.lastSignalAtMillis >= WATCHDOG_TIMEOUT_MILLIS -> "录音持续全零"
            else -> {
                if (capture.lastSignalAtMillis - captureStartedAt >= WATCHDOG_TIMEOUT_MILLIS) {
                    recoveryAttempts = 0
                    nextRecoveryAt = 0L
                }
                return
            }
        }
        // 成功采集一段时间后重新给满重试额度；封顶只限制“同一故障连续重试”，不能让一次长通话永久放弃。
        if (lastRecoveryAt > 0L && now - lastRecoveryAt > RECOVERY_RESET_MILLIS) recoveryAttempts = 0
        if (now < nextRecoveryAt) return
        if (recoveryAttempts >= MAX_RECOVERY_ATTEMPTS) return
        recoveryAttempts++
        lastRecoveryAt = now
        nextRecoveryAt = now + MicWatchdogPolicy.recoveryBackoffMillis(recoveryAttempts)
        if (reason == "录音持续全零") sourceRotation = MicWatchdogPolicy.nextSourceRotation(sourceRotation)
        Log.w(
            TAG,
            "[$attemptId] $reason，重建本地麦克风采集 $recoveryAttempts/$MAX_RECOVERY_ATTEMPTS（音源轮换=$sourceRotation，下次最早 ${nextRecoveryAt - now}ms 后）",
        )
        start(parameters)
    }

    private fun start(parameters: MicParameters) {
        val generation = ++captureGeneration
        val request = activeRequest
        val isCurrent = { !closed && generation == captureGeneration && request == requestGeneration }
        pipeline.stop()
        captureStartedAt = SystemClock.elapsedRealtime()
        capturingCall = parameters.callAudio || callActive()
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
        val started = pipeline.start(
            createEncoder = {
                when (parameters.codec) {
                    MicCodec.PCM -> null
                    MicCodec.AAC -> MicAacEncoder(parameters.sampleRate, parameters.channels) { frame -> if (isCurrent()) send(frame, isCurrent) }.also {
                        Log.i(TAG, "[$attemptId] 手机要 AAC，建编码器：$it")
                    }
                }
            },
            createCapture = { enc ->
                val sink: MicCapture.Sink = if (enc != null) {
                    MicCapture.Sink { data, length -> if (isCurrent()) enc.encode(data, length) }
                } else {
                    MicCapture.Sink { data, length -> if (isCurrent()) send(data.copyOf(length), isCurrent) }
                }
                MicCapture(format, sink, callCapture = capturingCall, sourceRotation = sourceRotation) { event ->
                    Log.i(TAG, "[$attemptId] $event")
                }
            },
            startCapture = { it.start() },
            onError = { stage, e ->
                when (stage) {
                    "encoder" -> Log.w(TAG, "[$attemptId] 建不了 AAC 编码器（${e.javaClass.simpleName}：${e.message}），车机麦克风不开")
                    "capture-create" -> Log.w(TAG, "[$attemptId] 建不了麦克风采集器（${e.javaClass.simpleName}：${e.message}），已释放编码器")
                    else -> Log.w(TAG, "[$attemptId] 启动麦克风采集器出错（${e.javaClass.simpleName}：${e.message}），已释放资源")
                }
            },
        )
        if (!started) return
        Log.i(TAG, "[$attemptId] 开始采集：$format，交 ${parameters.codec.label}")
    }

    private fun stop(why: String?) {
        recovery?.cancel(false)
        recovery = null
        captureGeneration++
        val activeParams = current
        current = null
        pipeline.stop(
            beforeCloseEncoder = {
                Log.i(TAG, "[$attemptId] AAC 编码：送入 ${it.chunks} 块、丢 ${it.dropped} 块、交出 ${it.frames} 帧")
            },
            afterStopCapture = {
                if (why != null) {
                    Log.i(TAG, "[$attemptId] 停止采集：$why；共交出 ${sent.get()} 块，协议线程忙丢掉 ${dropped.get()} 块（${activeParams ?: ""}）")
                }
            },
        )
    }

    /** 采集线程上：投递到协议线程。在途太多就丢这一块。 */
    private fun send(bytes: ByteArray, isCurrent: () -> Boolean) {
        val target = submit ?: return
        if (inFlight.get() >= MAX_IN_FLIGHT) {
            if (dropped.incrementAndGet() % DROP_LOG_EVERY == 1L) Log.w(TAG, "[$attemptId] 协议线程处理不过来，丢掉麦克风声音（累计 ${dropped.get()} 块）")
            return
        }
        inFlight.incrementAndGet()
        target(bytes, { inFlight.decrementAndGet() }, isCurrent)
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
        const val WATCHDOG_TIMEOUT_MILLIS = 2_500L
        const val WATCHDOG_INTERVAL_MILLIS = 500L
        const val MAX_RECOVERY_ATTEMPTS = 3
        const val RECOVERY_BACKOFF_BASE_MILLIS = 500L
        const val RECOVERY_BACKOFF_MAX_MILLIS = 8_000L
        const val RECOVERY_RESET_MILLIS = 30_000L

        const val CLOSE_WAIT_MILLIS = 2_000L
    }
}

/**
 * 麦克风采集器与可选 AAC 编码器的配对生命周期管理器：
 * - 构造或启动采集器抛异常/返回 false 时立即关闭并清空已建编码器，防止 MediaCodec 与线程泄漏；
 * - [stop] 在采集器为 null 时仍会关闭并清空编码器，并保证采集器先于编码器关闭。
 */
internal class MicCapturePipeline<C : Closeable, E : Closeable> {
    var capture: C? = null
        private set
    var encoder: E? = null
        private set

    fun start(
        createEncoder: () -> E?,
        createCapture: (E?) -> C,
        startCapture: (C) -> Boolean,
        onError: (stage: String, Throwable) -> Unit = { _, _ -> },
    ): Boolean {
        stop()
        val enc = try {
            createEncoder()
        } catch (e: Exception) {
            onError("encoder", e)
            return false
        }
        encoder = enc
        val cap = try {
            createCapture(enc)
        } catch (e: Exception) {
            onError("capture-create", e)
            stop()
            return false
        }
        val started = try {
            startCapture(cap)
        } catch (e: Exception) {
            onError("capture-start", e)
            runCatching { cap.close() }
            stop()
            return false
        }
        if (!started) {
            runCatching { cap.close() }
            stop()
            return false
        }
        capture = cap
        return true
    }

    fun stop(
        beforeCloseEncoder: (E) -> Unit = {},
        afterStopCapture: () -> Unit = {},
    ) {
        val runningCapture = capture
        capture = null
        val runningEncoder = encoder
        encoder = null
        if (runningCapture == null && runningEncoder == null) return
        try {
            runningCapture?.close()
        } finally {
            runningEncoder?.let { enc ->
                runCatching { beforeCloseEncoder(enc) }
                runCatching { enc.close() }
            }
        }
        if (runningCapture != null) afterStopCapture()
    }
}

/** 麦克风看门狗可单测的纯策略（退避与音源轮换）。 */
internal object MicWatchdogPolicy {
    /** 第 attempt 次重建前的退避（500ms 起翻倍，封顶 8s）。 */
    fun recoveryBackoffMillis(attempt: Int): Long =
        if (attempt <= 0) 0L else (500L shl (attempt - 1)).coerceAtMost(8_000L)

    /** 两个候选音源之间轮换。 */
    fun nextSourceRotation(current: Int): Int = (current + 1) % 2
}
