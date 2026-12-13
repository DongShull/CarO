package io.github.dongshull.caro.platform.media

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.os.SystemClock
import io.github.dongshull.caro.platform.log.Log
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 车机麦克风采集：AudioRecord 单声道 16 位。音源优先 `VOICE_COMMUNICATION`（系统按通话处理，常自带回声消除），
 * 开不了退到 `MIC`；系统有回声消除（AcousticEchoCanceler）、降噪（NoiseSuppressor）就打开。
 *
 * 每 20ms 经 [Sink] 交出一块 [Format] 格式的 PCM（16 位小端交错）。设备开不了要的采样率时，按 [CAPTURE_RATES]
 * 依次试，用能开的采、重采样到要的（[PcmResampler]）；要双声道时把单声道复制成两个声道。
 *
 * 线程：[start] 有界等待后台线程打开 AudioRecord，随后由该线程阻塞读；
 * [Sink] 由独立线程顺序调用。采集线程交付给有界队列，积压时丢最旧的 PCM。
 * [close] 可以在任意线程调用，有界等待退出并报告清理超时。
 * 要有录音权限（调用方先检查）；没有时 [start] 返回 false。
 */
class MicCapture(
    val format: Format,
    private val sink: Sink,
    private val callCapture: Boolean = false,
    sourceRotation: Int = 0,
    private val listener: Listener = Listener { },
) : Closeable {
    // 音源轮换：持续全零时优先换到下一个候选源，而不是在同一条被系统静音的源上反复重建。
    private val sources: List<Pair<Int, String>> =
        if (SOURCES.isEmpty()) SOURCES else SOURCES.drop(sourceRotation % SOURCES.size) + SOURCES.take(sourceRotation % SOURCES.size)

    /** 交出的格式：采样率和声道（16 位）。 */
    class Format(val sampleRate: Int, val channels: Int) {
        init {
            require(sampleRate in 8_000..48_000) { "麦克风采样率超出范围: $sampleRate" }
            require(channels in 1..2) { "只支持单声道和双声道: $channels" }
        }

        /** 20ms 一块的帧数和字节数。 */
        val chunkFrames: Int get() = sampleRate / CHUNKS_PER_SECOND
        val chunkBytes: Int get() = chunkFrames * channels * BYTES_PER_SAMPLE

        override fun toString() = "${sampleRate}Hz/${channels}声道/16位"
    }

    /** 一块 20ms 的 PCM：`data[0, length)`。 */
    fun interface Sink {
        fun onPcm(data: ByteArray, length: Int)
    }

    sealed class Event {
        /**
         * 开好了：实际音源、实际采样率（与 [Format] 不同时要重采样）、AudioRecord 缓冲；
         * 回声消除、降噪：null 表示系统没有，true 已打开，false 有但没打开。
         */
        class Opened(
            val source: String,
            val captureRate: Int,
            val bufferBytes: Int,
            val echoCanceler: Boolean?,
            val noiseSuppressor: Boolean?,
            val automaticGain: Boolean?,
            val callGainPath: String = "",
        ) : Event() {
            override fun toString() = "麦克风开好：音源 $source，采 ${captureRate}Hz 单声道，缓冲 $bufferBytes 字节，" +
                "回声消除 ${effect(echoCanceler)}，降噪 ${effect(noiseSuppressor)}" +
                if (callGainPath.isEmpty()) "" else "，AGC $callGainPath"
        }

        class OpenFailed(val reason: String) : Event() {
            override fun toString() = "麦克风开不了：$reason"
        }

        class SinkFailed(val consecutiveErrors: Int, val reason: String) : Event() {
            override fun toString() = "麦克风下游连续出错 $consecutiveErrors 次，停止采集：$reason"
        }

        class ReadFailed(val code: Int) : Event() {
            override fun toString() = "读麦克风出错（$code）"
        }

        /**
         * 一段时间里的电平：最大的采样绝对值（0～32767）和全零的块数。开头 1 秒报一次，之后每 10 秒一次。
         * 一直是全零多半是被系统静音（例如应用不在前台）或麦克风被别的应用占着。
         */
        class Level(
            val chunks: Long,
            val peak: Int,
            val silentChunks: Long,
            val rms: Double,
            val min: Int,
            val max: Int,
            val dc: Double,
        ) : Event() {
            override fun toString() = "麦克风电平：最近 ${chunks * 1000 / CHUNKS_PER_SECOND}ms 峰值 ${describePeak(peak)}，" +
                "全零的块 $silentChunks/$chunks，" +
                String.format(java.util.Locale.ROOT, "RMS=%.1f min=%d max=%d DC=%+.1f", rms, min, max, dc)
        }

        class CloseTimedOut(val recordingReleased: Boolean) : Event() {
            override fun toString() = if (recordingReleased) "麦克风已释放，等待工作线程退出超时"
                else "关闭麦克风超时，录音资源尚未释放"
        }

        class Stopped(
            val chunks: Long,
            val readErrors: Long,
            val sinkErrors: Long,
            val peak: Int,
            val silentChunks: Long,
            val droppedChunks: Long = 0,
        ) : Event() {
            override fun toString() = "麦克风停止：交出 $chunks 块（${chunks * 1000 / CHUNKS_PER_SECOND}ms），读错 $readErrors 次，" +
                "队列溢出丢弃 $droppedChunks 块，下游出错 $sinkErrors 次；全程峰值 ${describePeak(peak)}，全零的块 $silentChunks"
        }

        internal fun effect(state: Boolean?) = when (state) {
            null -> "系统没有"
            true -> "已开"
            false -> "没开成"
        }

        internal fun describePeak(peak: Int): String =
            if (peak == 0) "0（全是静音）" else "$peak（${"%.1f".format(java.util.Locale.ROOT, 20 * Math.log10(peak / 32768.0))} dBFS）"
    }

    fun interface Listener {
        fun onEvent(event: Event)
    }

    private class Opened(val record: AudioRecord, val source: String, val rate: Int, val bufferBytes: Int)

    private val lock = Any()

    @Volatile
    private var running = false
    val isRunning: Boolean get() = running

    @Volatile
    var lastReadAtMillis = 0L
        private set

    @Volatile
    var lastSignalAtMillis = 0L
        private set

    private var record: AudioRecord? = null
    private var cleanupClaimed = false
    private var echo: AudioEffect? = null
    private var noise: AudioEffect? = null
    private var agc: AudioEffect? = null
    @Volatile
    private var thread: Thread? = null

    private val ownsRecord: Boolean get() = recordOwner.get() === this
    private val pendingPcm = LinkedBlockingDeque<ByteArray>(SINK_QUEUE_CHUNKS)
    private val sentChunks = AtomicLong()
    private val sinkErrors = AtomicLong()
    private var droppedChunks = 0L
    private val sender = Thread(::sendLoop, "CarO-MicSink")
    private val stopRequested = AtomicBoolean()
    private val stopper = Thread({ releaseRecord(stop = true) }, "CarO-MicStop")
    private val started = AtomicBoolean()
    @Volatile
    private var closed = false

    /** 开 AudioRecord、开始采集。只能调用一次；开不了返回 false（原因经 [Listener] 报出）。 */
    fun start(): Boolean {
        check(started.compareAndSet(false, true)) { "start 只能调用一次" }
        if (closed) return false
        if (!recordOwner.compareAndSet(null, this)) {
            emit(Event.OpenFailed("上一次录音尚未释放"))
            return false
        }
        val ready = CountDownLatch(1)
        val worker = Thread({ openAndCapture(ready) }, "CarO-MicCapture")
        thread = worker
        worker.start()
        try {
            if (ready.await(OPEN_MILLIS, TimeUnit.MILLISECONDS)) return running && !closed
            requestStop()
            recordOwner.compareAndSet(this, null)
            emit(Event.OpenFailed("麦克风启动超时，已取消本次采集"))
            return false
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "等待麦克风启动时被中断", e)
        }
        requestStop()
        recordOwner.compareAndSet(this, null)
        return false
    }

    private fun openAndCapture(ready: CountDownLatch) {
        try {
            val failures = ArrayList<String>()
            val opened = open(failures)
            if (opened == null) {
                if (!closed) emit(Event.OpenFailed(failures.joinToString("；")))
                return
            }
            val rec = opened.record
            // 启动阶段资源只归本线程。取消后，迟到的 HAL 调用返回时仍由本线程释放。
            record = rec
            if (closed) return
            echo = createEffect("AEC", AcousticEchoCanceler.isAvailable(), rec.audioSessionId, AcousticEchoCanceler::create)
            noise = createEffect("NS", NoiseSuppressor.isAvailable(), rec.audioSessionId, NoiseSuppressor::create)
            val requestAgc = callCapture && readEffect("AEC", echo, rec.audioSessionId, report = false)
            if (requestAgc) {
                agc = createEffect("AGC", AutomaticGainControl.isAvailable(), rec.audioSessionId, AutomaticGainControl::create)
            }
            if (closed) return
            rec.startRecording()
            check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "开始录音后状态不对（多半被别的应用占着）"
            }
            val aecEnabled = readEffect("AEC", echo, rec.audioSessionId)
            val agcEnabled = if (requestAgc) readEffect("AGC", agc, rec.audioSessionId, report = false) else null
            val event = Event.Opened(
                opened.source, opened.rate, opened.bufferBytes, aecEnabled,
                readEffect("NS", noise, rec.audioSessionId), agcEnabled,
                callGainPath = when {
                    !callCapture -> ""
                    agcEnabled == true -> "硬件（getEnabled=true），软件仅做 -3dBFS 峰值保护"
                    aecEnabled -> "软件（硬件未启用），目标 -20dBFS RMS，峰值 -3dBFS"
                    else -> "软件（无硬件回声消除，增益上限 1.6×），峰值 -3dBFS"
                },
            )
            synchronized(lock) {
                if (closed) return
                val now = SystemClock.elapsedRealtime()
                lastReadAtMillis = now
                lastSignalAtMillis = now
                running = true
                sender.start()
            }
            ready.countDown()
            loop(rec, opened.rate, event)
        } catch (e: RuntimeException) {
            Log.w(TAG, "开麦克风失败", e)
            if (!closed) emit(Event.OpenFailed("开麦克风失败：${e.javaClass.simpleName}：${e.message}"))
        } finally {
            ready.countDown()
            releaseRecord()
            thread = null
            sender.interrupt()
        }
    }

    private fun requestStop() {
        closed = true
        if (stopRequested.compareAndSet(false, true)) stopper.start()
    }

    /** 停止采集并有界等待清理。可以重复调用，也可以从采集或投递回调调用。 */
    override fun close() {
        requestStop()
        val caller = Thread.currentThread()
        if (sender !== caller) sender.interrupt()
        if (thread === caller || sender === caller) return

        val deadline = SystemClock.elapsedRealtime() + JOIN_MILLIS
        fun waitFor(worker: Thread?) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (worker != null && remaining > 0) worker.join(remaining)
        }
        try {
            waitFor(stopper)
            waitFor(thread)
            waitFor(sender)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (ownsRecord || stopper.isAlive || thread?.isAlive == true || sender.isAlive) {
            val recordingReleased = !ownsRecord && !stopper.isAlive && thread?.isAlive != true
            recordOwner.compareAndSet(this, null)
            emit(Event.CloseTimedOut(recordingReleased))
        }
    }

    // 权限由调用方事先检查；没有权限时构造或开始录音会抛异常，下面按开不了处理。
    @SuppressLint("MissingPermission")
    private fun open(failures: MutableList<String>): Opened? {
        for ((source, sourceName) in sources) {
            for (rate in (listOf(format.sampleRate) + CAPTURE_RATES).distinct()) {
                if (closed) return null
                val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (minimum <= 0) {
                    failures += "${rate}Hz 不支持"
                    continue
                }
                val bufferBytes = maxOf(minimum, rate / CHUNKS_PER_SECOND * BYTES_PER_SAMPLE * BUFFER_CHUNKS)
                val rec = try {
                    AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes)
                } catch (e: IllegalArgumentException) {
                    failures += "$sourceName ${rate}Hz：${e.message}"
                    continue
                } catch (e: SecurityException) {
                    failures.clear()
                    failures += "没有录音权限"
                    return null
                }
                var initialized = false
                try {
                    initialized = rec.state == AudioRecord.STATE_INITIALIZED
                    if (initialized) return Opened(rec, sourceName, rate, bufferBytes)
                } finally {
                    if (!initialized) cleanup("释放未初始化的麦克风") { rec.release() }
                }
                failures += "$sourceName ${rate}Hz 初始化失败"
            }
        }
        return null
    }

    private fun createEffect(name: String, available: Boolean, session: Int, create: (Int) -> AudioEffect?): AudioEffect? {
        if (!available) {
            Log.w(TAG, "$name 不可用，session=$session")
            return null
        }
        val effect = try {
            create(session)
        } catch (e: RuntimeException) {
            Log.w(TAG, "$name 创建失败，session=$session", e)
            return null
        }
        if (effect == null) {
            Log.w(TAG, "$name 创建返回空，session=$session")
            return null
        }
        try {
            val status = effect.setEnabled(true)
            if (status != AudioEffect.SUCCESS) Log.w(TAG, "$name 请求启用失败，session=$session，status=$status")
        } catch (e: RuntimeException) {
            Log.w(TAG, "$name 启用异常，session=$session", e)
        }
        return effect
    }

    private fun readEffect(name: String, effect: AudioEffect?, session: Int, report: Boolean = true): Boolean {
        val enabled = try {
            effect?.enabled == true
        } catch (e: RuntimeException) {
            Log.w(TAG, "$name 读取启用状态失败，session=$session", e)
            false
        }
        if (report) {
            if (enabled) Log.i(TAG, "$name getEnabled=true，session=$session")
            else Log.w(TAG, "$name 未生效，session=$session")
        }
        return enabled
    }

    private fun releaseRecord(stop: Boolean = false) {
        val rec = synchronized(lock) {
            if (cleanupClaimed || (stop && !running)) return
            cleanupClaimed = true
            running = false
            val current = record
            record = null
            current
        }
        // 只有取走 AudioRecord 的线程负责释放其效果器和归还占用。
        try {
            if (stop) cleanup("停止录音") { rec?.stop() }
            cleanup("释放回声消除") { echo?.release() }
            cleanup("释放降噪") { noise?.release() }
            cleanup("释放自动增益") { agc?.release() }
            cleanup("释放麦克风") { rec?.release() }
        } finally {
            recordOwner.compareAndSet(this, null)
        }
    }

    private inline fun cleanup(action: String, block: () -> Unit) {
        try {
            block()
        } catch (e: RuntimeException) {
            Log.w(TAG, action, e)
        }
    }

    private fun emit(event: Event) {
        try {
            listener.onEvent(event)
        } catch (e: Exception) {
            Log.w(TAG, "麦克风事件回调出错", e)
        }
    }

    private fun loop(rec: AudioRecord, captureRate: Int, opened: Event.Opened) {
        var chunks = 0L
        var readErrors = 0L
        var consecutiveReadErrors = 0
        var peak = 0
        var silent = 0L
        var windowChunks = 0L
        val window = MicPcmLevels()
        var windowSilent = 0L
        try {
            ThreadBoost.boostSecondaryTier("CarO-MicCapture")
            val inputFrames = captureRate / CHUNKS_PER_SECOND
            val input = ShortArray(inputFrames)
            val resampler = if (captureRate != format.sampleRate) PcmResampler(captureRate, format.sampleRate) else null
            val converted = ShortArray(resampler?.maxOutputFrames(inputFrames) ?: inputFrames)
            val chunkFrames = format.chunkFrames
            // 重采样后每次产出的帧数不固定，攒够 20ms 再交出。
            val pending = ShortArray(chunkFrames + converted.size)
            var pendingFrames = 0
            val gain = if (callCapture) CallMicGain(opened.automaticGain == true, opened.echoCanceler == true) else null
            if (!closed) emit(opened)
            while (running && !closed) {
                val n = rec.read(input, 0, inputFrames)
                if (n < 0) {
                    readErrors++
                    consecutiveReadErrors++
                    val fatal = n == AudioRecord.ERROR_INVALID_OPERATION || n == ERROR_DEAD_OBJECT ||
                        consecutiveReadErrors >= MAX_CONSECUTIVE_READ_ERRORS
                    if (fatal || readErrors <= MAX_READ_ERROR_EVENTS) emit(Event.ReadFailed(n))
                    if (fatal) break
                    Thread.sleep(READ_ERROR_PAUSE_MILLIS)
                    continue
                }
                if (n == 0) {
                    Thread.sleep(EMPTY_READ_PAUSE_MILLIS)
                    continue
                }
                consecutiveReadErrors = 0
                val now = SystemClock.elapsedRealtime()
                lastReadAtMillis = now
                if (window.add(input, n)) lastSignalAtMillis = now
                val produced = resampler?.process(input, n, converted) ?: n
                System.arraycopy(if (resampler != null) converted else input, 0, pending, pendingFrames, produced)
                pendingFrames += produced
                while (running && !closed && pendingFrames >= chunkFrames) {
                    val chunkPeak = peakOf(pending, chunkFrames)
                    if (chunkPeak == 0) {
                        silent++
                        windowSilent++
                    }
                    if (chunkPeak > peak) peak = chunkPeak
                    windowChunks++
                    gain?.apply(pending, chunkFrames)
                    val out = ByteArray(format.chunkBytes)
                    PcmResampler.toLittleEndian(pending, chunkFrames, format.channels, out, 0)
                    if (!pendingPcm.offerLast(out)) {
                        if (pendingPcm.pollFirst() != null) droppedChunks++
                        pendingPcm.addLast(out)
                    }
                    System.arraycopy(pending, chunkFrames, pending, 0, pendingFrames - chunkFrames)
                    pendingFrames -= chunkFrames
                    chunks++
                    // 开头 1 秒报一次电平，之后每 10 秒一次：分得清「采到的是静音」和「送出去了对方没收」。
                    if (chunks == LEVEL_FIRST_CHUNKS || windowChunks >= LEVEL_EVERY_CHUNKS) {
                        emit(Event.Level(windowChunks, window.peak, windowSilent, window.rms, window.min, window.max, window.dc))
                        windowChunks = 0
                        window.reset()
                        windowSilent = 0
                    }
                }
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "麦克风采集异常", e)
            emit(Event.ReadFailed(AudioRecord.ERROR))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            releaseRecord()
            sender.interrupt()
            pendingPcm.clear()
            emit(Event.Stopped(sentChunks.get(), readErrors, sinkErrors.get(), peak, silent, droppedChunks))
        }
    }

    private fun sendLoop() {
        var consecutiveErrors = 0
        try {
            while (running && !closed) {
                val pcm = pendingPcm.takeFirst()
                if (!running || closed) break
                try {
                    sink.onPcm(pcm, pcm.size)
                    sentChunks.incrementAndGet()
                    consecutiveErrors = 0
                } catch (e: RuntimeException) {
                    sinkErrors.incrementAndGet()
                    if (++consecutiveErrors >= MAX_CONSECUTIVE_SINK_ERRORS) {
                        close()
                        emit(Event.SinkFailed(consecutiveErrors, "${e.javaClass.simpleName}：${e.message}"))
                        return
                    }
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun peakOf(samples: ShortArray, frames: Int): Int {
        var max = 0
        for (i in 0 until frames) {
            val v = samples[i].toInt()
            val a = if (v < 0) -v else v
            if (a > max) max = a
        }
        return minOf(max, Short.MAX_VALUE.toInt())
    }

    companion object {
        const val CHUNKS_PER_SECOND = 50
        private const val BYTES_PER_SAMPLE = 2

        /** 开不了要的采样率时依次试的采样率。 */
        val CAPTURE_RATES = listOf(48_000, 16_000, 44_100, 32_000, 8_000)

        private val SOURCES = listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION to "VOICE_COMMUNICATION",
            MediaRecorder.AudioSource.MIC to "MIC",
        )

        /** AudioRecord 缓冲至少放得下这么多块（20ms 一块）。 */
        private const val BUFFER_CHUNKS = 10
        private const val SINK_QUEUE_CHUNKS = 5
        private val recordOwner = AtomicReference<MicCapture?>()
        private const val TAG = "CarO-MicCapture"
        private const val MAX_CONSECUTIVE_SINK_ERRORS = 5
        private const val MAX_CONSECUTIVE_READ_ERRORS = 50
        private const val EMPTY_READ_PAUSE_MILLIS = 5L
        private const val MAX_READ_ERROR_EVENTS = 3
        private const val READ_ERROR_PAUSE_MILLIS = 10L
        private const val OPEN_MILLIS = 3_000L
        private const val JOIN_MILLIS = 1_000L

        /** 电平统计：第一次在 1 秒（50 块）时报，之后每 10 秒（500 块）。 */
        private const val LEVEL_FIRST_CHUNKS = 50L
        private const val LEVEL_EVERY_CHUNKS = 500L

        /** `AudioRecord.ERROR_DEAD_OBJECT`（安卓 7.0 才有这个名字，值在老系统上一样）：录音服务没了，不用再读。 */
        private const val ERROR_DEAD_OBJECT = -6
    }
}
