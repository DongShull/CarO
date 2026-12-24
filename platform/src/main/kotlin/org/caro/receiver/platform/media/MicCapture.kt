package org.caro.receiver.platform.media

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import java.io.Closeable

/**
 * 车机麦克风采集：AudioRecord 单声道 16 位。音源优先 `VOICE_COMMUNICATION`（系统按通话处理，常自带回声消除），
 * 开不了退到 `MIC`；系统有回声消除（AcousticEchoCanceler）、降噪（NoiseSuppressor）就打开。
 *
 * 每 20ms 经 [Sink] 交出一块 [Format] 格式的 PCM（16 位小端交错）。设备开不了要的采样率时，按 [CAPTURE_RATES]
 * 依次试，用能开的采、重采样到要的（[PcmResampler]）；要双声道时把单声道复制成两个声道。
 *
 * 线程：[start] 在调用线程上开 AudioRecord（要几十毫秒，别在协议线程上调），之后在自己的线程上阻塞读；
 * [Sink] 和 [Listener] 都在采集线程上回调，交出的数组会复用，要留就复制。[close] 可以在任意线程调用，等采集线程退出。
 * 要有录音权限（调用方先检查）；没有时 [start] 返回 false。
 */
class MicCapture(
    val format: Format,
    private val sink: Sink,
    private val preferMic: Boolean = false,
    private val farEndPeak: () -> Int = { 0 },
    /** 通话中启用半双工强回声门控：远端说话时压低车机麦克风，优先消除对方听到的回音。 */
    private val strictCallEchoGate: () -> Boolean = { false },
    private val listener: Listener = Listener { },
) : Closeable {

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

    /** 一块 20ms 的 PCM：`data[0, length)`，数组会复用。 */
    fun interface Sink {
        fun onPcm(data: ByteArray, length: Int)
    }

    sealed class Event {
        class Unhealthy(val reason: String) : Event() {
            override fun toString() = "麦克风看门狗：$reason"
        }

        /**
         * 开好了：实际音源、实际采样率（与 [Format] 不同时要重采样）、AudioRecord 缓冲；
         * 回声消除、降噪：null 表示系统没有，true 读回已打开，false 有但没打开。
         */
        class Opened(
            val source: String,
            val captureRate: Int,
            val bufferBytes: Int,
            val echoCanceler: Boolean?,
            val noiseSuppressor: Boolean?,
            val automaticGainControl: Boolean?,
            val audioSessionId: Int = 0,
        ) : Event() {
            override fun toString(): String {
                val gainDesc = when {
                    automaticGainControl == true -> ""
                    source == "MIC" || echoCanceler != true -> "，软件增益上限 1x（无有效 AEC 禁止放大，防回声循环）"
                    else -> "，启用保守软件增益（上限 2x，峰值限幅 -6 dBFS）"
                }
                return "麦克风开好：sessionId=$audioSessionId，音源 $source，采 ${captureRate}Hz 单声道，缓冲 $bufferBytes 字节，" +
                    "AEC ${effect(echoCanceler)}，NS ${effect(noiseSuppressor)}，AGC ${effect(automaticGainControl)}" +
                    gainDesc +
                    (if (source == "MIC") "，当前使用 MIC 而非通话音源" else "")
            }
        }

        class OpenFailed(val reason: String) : Event() {
            override fun toString() = "麦克风开不了：$reason"
        }

        class ReadFailed(val code: Int) : Event() {
            override fun toString() = "读麦克风出错（$code）"
        }

        /**
         * 一段时间里的电平：最大的采样绝对值（0～32768）和全零的块数。开头 1 秒报一次，之后每 10 秒一次。
         * 一直是全零多半是被系统静音（例如应用不在前台）或麦克风被别的应用占着。
         */
        class Level(
            val chunks: Long,
            val peak: Int,
            val silentChunks: Long,
            val rawPeak: Int = peak,
            val farEndPeak: Int = 0,
            val duckedChunks: Long = 0L,
            val softwareGain: Boolean = false,
        ) : Event() {
            override fun toString() = "麦克风电平：最近 ${chunks * 1000 / CHUNKS_PER_SECOND}ms " +
                "原始峰值 ${describePeak(rawPeak)} -> 送出峰值 ${describePeak(peak)}，" +
                "软件 AGC=$softwareGain，峰值限幅开启，下行参考峰值 $farEndPeak，回声抑制触发 $duckedChunks/$chunks 块，全零的块 $silentChunks/$chunks"
        }

        class Stopped(
            val chunks: Long,
            val readErrors: Long,
            val sinkErrors: Long,
            val peak: Int,
            val silentChunks: Long,
        ) : Event() {
            override fun toString() = "麦克风停止：交出 $chunks 块（${chunks * 1000 / CHUNKS_PER_SECOND}ms），读错 $readErrors 次，" +
                "下游出错 $sinkErrors 次；全程峰值 ${describePeak(peak)}，全零的块 $silentChunks"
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
    private var record: AudioRecord? = null
    private var echo: AcousticEchoCanceler? = null
    private var noise: NoiseSuppressor? = null
    private var gainControl: AutomaticGainControl? = null
    private var thread: Thread? = null
    private var started = false
    private var closed = false
    private var loopActive = false

    /** 开 AudioRecord、开始采集。只能调用一次；开不了返回 false（原因经 [Listener] 报出）。 */
    fun start(): Boolean {
        synchronized(lock) {
            check(!started) { "start 只能调用一次" }
            started = true
            if (closed) return false
        }
        val hasEcho = AcousticEchoCanceler.isAvailable()
        val hasNoise = NoiseSuppressor.isAvailable()
        val hasGain = AutomaticGainControl.isAvailable()
        val opened = openWithEffects(::open) { input ->
            val session = input.record.audioSessionId
            echo = createEffect(hasEcho) { AcousticEchoCanceler.create(session) }
            noise = createEffect(hasNoise) { NoiseSuppressor.create(session) }
            gainControl = createEffect(hasGain) { AutomaticGainControl.create(session) }
        } ?: return false
        val rec = opened.record
        try {
            rec.startRecording()
        } catch (e: RuntimeException) {
            releaseAll(rec)
            listener.onEvent(Event.OpenFailed("开始录音失败：${e.javaClass.simpleName}：${e.message}"))
            return false
        }
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            releaseAll(rec)
            listener.onEvent(Event.OpenFailed("开始录音后状态不对（多半被别的应用占着）"))
            return false
        }
        val echoState = effectEnabled(hasEcho, echo)
        val noiseState = effectEnabled(hasNoise, noise)
        val gainState = effectEnabled(hasGain, gainControl)
        val worker = Thread({ loop(rec, opened.rate, opened.source == "MIC", echoState == true, softwareGain = gainState != true) }, "CarO-MicCapture")
        val cancelled = synchronized(lock) {
            if (closed) {
                true
            } else {
                record = rec
                running = true
                loopActive = true
                thread = worker
                false
            }
        }
        if (cancelled) {
            try {
                rec.stop()
            } catch (e: IllegalStateException) {
                // 忽略。
            }
            releaseAll(rec)
            return false
        }
        listener.onEvent(
            Event.Opened(
                opened.source,
                opened.rate,
                opened.bufferBytes,
                echoState,
                noiseState,
                gainState,
                rec.audioSessionId,
            ),
        )
        worker.start()
        return true
    }

    /** 停止采集、释放 AudioRecord 和音效，等采集线程退出（最多 [JOIN_MILLIS]）。可以重复调用。 */
    override fun close() {
        val rec: AudioRecord?
        val worker: Thread?
        synchronized(lock) {
            closed = true
            running = false
            rec = record
            worker = thread
        }
        try {
            rec?.stop()
        } catch (e: IllegalStateException) {
            // 没在录音也没关系。
        }
        if (worker != null && worker !== Thread.currentThread()) {
            try {
                worker.join(JOIN_MILLIS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        var toRelease: AudioRecord? = null
        synchronized(lock) {
            if (!loopActive && record != null) {
                toRelease = record
                record = null
            }
        }
        toRelease?.let { releaseAll(it) }
    }

    // 权限由调用方事先检查；没有权限时构造或开始录音会抛异常，下面按开不了处理。
    @SuppressLint("MissingPermission")
    private fun open(): Opened? {
        val failures = ArrayList<String>()
        val sources = if (preferMic) SOURCES.asReversed() else SOURCES
        for ((source, sourceName) in sources) {
            for (rate in (listOf(format.sampleRate) + CAPTURE_RATES).distinct()) {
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
                    listener.onEvent(Event.OpenFailed("没有录音权限"))
                    return null
                }
                if (rec.state == AudioRecord.STATE_INITIALIZED) return Opened(rec, sourceName, rate, bufferBytes)
                rec.release()
                failures += "$sourceName ${rate}Hz 初始化失败"
            }
        }
        listener.onEvent(Event.OpenFailed(failures.joinToString("；")))
        return null
    }

    private inline fun <T : AudioEffect> createEffect(available: Boolean, create: () -> T?): T? {
        if (!available) return null
        val effect = runCatching(create).getOrNull() ?: return null
        runCatching { effect.setEnabled(true) }
        return effect
    }

    private fun effectEnabled(available: Boolean, effect: AudioEffect?): Boolean? =
        if (available) runCatching { effect?.enabled == true }.getOrDefault(false) else null

    private fun releaseAll(rec: AudioRecord) {
        echo?.release()
        echo = null
        noise?.release()
        noise = null
        gainControl?.release()
        gainControl = null
        rec.release()
    }

    private fun loop(rec: AudioRecord, captureRate: Int, fallback: Boolean, echoActive: Boolean, softwareGain: Boolean) {
        ThreadBoost.boostSecondaryTier("CarO-MicCapture")
        val inputFrames = captureRate / CHUNKS_PER_SECOND
        val input = ShortArray(inputFrames)
        val resampler = if (captureRate != format.sampleRate) PcmResampler(captureRate, format.sampleRate) else null
        val converted = ShortArray(resampler?.maxOutputFrames(inputFrames) ?: inputFrames)
        val chunkFrames = format.chunkFrames
        // 重采样后每次产出的帧数不固定，攒够 20ms 再交出。
        val pending = ShortArray(chunkFrames + converted.size)
        var pendingFrames = 0
        val out = ByteArray(format.chunkBytes)
        var chunks = 0L
        var readErrors = 0L
        var sinkErrors = 0L
        var peak = 0
        var silent = 0L
        var windowChunks = 0L
        var windowPeak = 0
        var windowRawPeak = 0
        var windowFarEndPeak = 0
        var windowDucked = 0L
        var windowSilent = 0L
        var smoothedGain = 1f
        var smoothedEchoScale = 1f
        var badReads = 0
        var zeroFrames = 0
        var unhealthy: String? = null
        try {
            while (running) {
                val n = rec.read(input, 0, inputFrames)
                if (!running) break
                if (n <= 0) {
                    readErrors++
                    if (readErrors <= MAX_READ_ERROR_EVENTS) listener.onEvent(Event.ReadFailed(n))
                    badReads++
                    if (n == AudioRecord.ERROR_INVALID_OPERATION || n == ERROR_DEAD_OBJECT || badReads >= MAX_BAD_READS) {
                        unhealthy = "读录音失败（$n），连续 $badReads 次"
                        break
                    }
                    Thread.sleep(READ_ERROR_PAUSE_MILLIS)
                    continue
                }
                badReads = 0
                zeroFrames = if (peakOf(input, n) == 0) zeroFrames + n else 0
                if (!fallback && zeroFrames >= captureRate * MAX_SILENT_SECONDS) {
                    unhealthy = "原始录音连续 ${MAX_SILENT_SECONDS} 秒全零"
                    break
                }
                val produced = resampler?.process(input, n, converted) ?: n
                System.arraycopy(if (resampler != null) converted else input, 0, pending, pendingFrames, produced)
                pendingFrames += produced
                while (pendingFrames >= chunkFrames) {
                    val chunkPeak = peakOf(pending, chunkFrames)
                    val downPeak = farEndPeak().coerceAtLeast(0)
                    if (downPeak > windowFarEndPeak) windowFarEndPeak = downPeak
                    if (chunkPeak > windowRawPeak) windowRawPeak = chunkPeak
                    if (chunkPeak == 0) {
                        silent++
                        windowSilent++
                    }
                    windowChunks++
                    PcmResampler.toLittleEndian(pending, chunkFrames, format.channels, out, 0)
                    val strictCall = strictCallEchoGate()
                    val strictDuck = strictCall && downPeak >= FAR_END_ACTIVE_PEAK
                    val targetEchoScale = echoSuppressionScale(chunkPeak, downPeak, echoActive, fallback, strictCall = strictCall)
                    if (strictDuck) {
                        // 通话中远端一出声立即硬静音车机麦克风，不等渐变，彻底压掉通话回音。
                        smoothedEchoScale = 0f
                    } else {
                        val echoAlpha = if (targetEchoScale < smoothedEchoScale) {
                            ECHO_ATTACK_ALPHA
                        } else {
                            ECHO_RELEASE_ALPHA
                        }
                        smoothedEchoScale += (targetEchoScale - smoothedEchoScale) * echoAlpha
                    }
                    val ducking = targetEchoScale < 0.99f || smoothedEchoScale < 0.95f
                    if (ducking) windowDucked++
                    if (softwareGain && chunkPeak > 0) {
                        if (ducking) {
                            // 远端正在扬声器发声时冻结增益，防止把残留回声放大成正反馈循环。
                            smoothedGain += (1f - smoothedGain) * 0.5f
                        } else if (!fallback && echoActive) {
                            val target = minOf((GAIN_TARGET_PEAK / chunkPeak).coerceIn(1f, MAX_GAIN_WITH_AEC), 16384f / chunkPeak)
                            if (chunkPeak >= GAIN_NOISE_FLOOR) {
                                smoothedGain += (target - smoothedGain) * if (target < smoothedGain) 0.35f else 0.08f
                            }
                        } else {
                            smoothedGain = 1f
                        }
                    }
                    if (chunkPeak > 0) {
                        val baseGain = micGain(chunkPeak, smoothedGain, echoActive, fallback)
                        val totalGain = (baseGain * smoothedEchoScale).coerceAtLeast(0f)
                        if (kotlin.math.abs(totalGain - 1f) > 0.005f) PcmGain.apply(out, 0, out.size, totalGain, out)
                        val sentPeak = kotlin.math.round(chunkPeak * totalGain).toInt()
                        peak = maxOf(peak, sentPeak)
                        windowPeak = maxOf(windowPeak, sentPeak)
                    }
                    try {
                        sink.onPcm(out, format.chunkBytes)
                    } catch (e: RuntimeException) {
                        sinkErrors++
                    }
                    System.arraycopy(pending, chunkFrames, pending, 0, pendingFrames - chunkFrames)
                    pendingFrames -= chunkFrames
                    chunks++
                    // 开头 1 秒报一次电平，之后每 10 秒一次：分得清「采到的是静音」「原始回声」和「抑制后送出电平」。
                    if (chunks == LEVEL_FIRST_CHUNKS || windowChunks >= LEVEL_EVERY_CHUNKS) {
                        listener.onEvent(
                            Event.Level(
                                chunks = windowChunks,
                                peak = windowPeak,
                                silentChunks = windowSilent,
                                rawPeak = windowRawPeak,
                                farEndPeak = windowFarEndPeak,
                                duckedChunks = windowDucked,
                                softwareGain = softwareGain,
                            ),
                        )
                        windowChunks = 0
                        windowPeak = 0
                        windowRawPeak = 0
                        windowFarEndPeak = 0
                        windowDucked = 0
                        windowSilent = 0
                    }
                }
            }
        } catch (e: RuntimeException) {
            unhealthy = "采集异常：${e.javaClass.simpleName}：${e.message}"
        } finally {
            var toRelease: AudioRecord? = null
            synchronized(lock) {
                loopActive = false
                if (closed && record === rec) {
                    toRelease = rec
                    record = null
                }
            }
            toRelease?.let { releaseAll(it) }
            listener.onEvent(Event.Stopped(chunks, readErrors, sinkErrors, peak, silent))
            if (running) unhealthy?.let { listener.onEvent(Event.Unhealthy(it)) }
        }
    }

    private fun peakOf(samples: ShortArray, frames: Int): Int {
        var max = 0
        for (i in 0 until frames) {
            val v = samples[i].toInt()
            val a = if (v < 0) -v else v
            if (a > max) max = a
        }
        return max
    }

    companion object {
        fun <T : Any> openWithEffects(open: () -> T?, attach: (T) -> Unit): T? =
            open()?.also(attach)

        const val CHUNKS_PER_SECOND = 50
        private const val BYTES_PER_SAMPLE = 2
        private const val GAIN_TARGET_PEAK = 8_192f // -12 dBFS
        private const val GAIN_NOISE_FLOOR = 512 // 约 -36 dBFS：低电平底噪与残留回声不提增益
        internal const val MAX_GAIN_WITH_AEC = 2f // +6 dB（原 8x/+18dB 会把 AEC 残留回声重新放大成正反馈循环）
        internal const val FAR_END_ACTIVE_PEAK = 384 // 约 -38 dBFS：下行扬声器有语音输出门槛
        private const val ECHO_ATTACK_ALPHA = 0.65f
        private const val ECHO_RELEASE_ALPHA = 0.14f

        /** 开不了要的采样率时依次试的采样率。 */
        val CAPTURE_RATES = listOf(48_000, 16_000, 44_100, 32_000, 8_000)

        private val SOURCES = listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION to "VOICE_COMMUNICATION",
            MediaRecorder.AudioSource.MIC to "MIC",
        )

        /** AudioRecord 缓冲至少放得下这么多块（20ms 一块）。 */
        private const val BUFFER_CHUNKS = 4
        private const val MAX_READ_ERROR_EVENTS = 3
        private const val MAX_BAD_READS = 20
        private const val MAX_SILENT_SECONDS = 3
        private const val READ_ERROR_PAUSE_MILLIS = 10L
        private const val JOIN_MILLIS = 1_000L

        /** 电平统计：第一次在 1 秒（50 块）时报，之后每 10 秒（500 块）。 */
        private const val LEVEL_FIRST_CHUNKS = 50L
        private const val LEVEL_EVERY_CHUNKS = 500L

        /** `AudioRecord.ERROR_DEAD_OBJECT`（安卓 7.0 才有这个名字，值在老系统上一样）：录音服务没了，不用再读。 */
        private const val ERROR_DEAD_OBJECT = -6
    }
}

/**
 * 软件增益计算：
 * - 仅在 `VOICE_COMMUNICATION` 且硬件 AEC 生效时允许最多 2x（+6 dB）保守提增益，峰值限幅 -6 dBFS；
 * - 无 AEC 或退回 MIC 音源时严禁放大（上限 1x），防止正反馈回声循环。
 */
internal fun micGain(peak: Int, requested: Float, echo: Boolean, fallback: Boolean = false): Float {
    val maxGain = if (echo && !fallback) MicCapture.MAX_GAIN_WITH_AEC else 1f
    return minOf(requested, maxGain, 16384f / peak)
}

/**
 * 下行感知残留回声抑制（防扬声器→麦克风回采循环）：
 * - 下行静默时全双工透传（1.0）；
 * - 下行通话/语音发声时，若麦克风电平未超过近端插话门槛，则将残留回声压低（有 AEC 压 -20 dB，无 AEC/MIC 压 -28 dB）；
 * - 若车内用户大声插话（超过双讲门槛），立即恢复 1.0 保留双讲能力。
 */
internal fun echoSuppressionScale(
    rawPeak: Int,
    farEndPeak: Int,
    echoActive: Boolean,
    fallback: Boolean,
    strictCall: Boolean = false,
): Float {
    if (farEndPeak < MicCapture.FAR_END_ACTIVE_PEAK) return 1f
    // 通话场景下硬件 AEC 可能失效且麦克风峰值被回声顶满，不再用双讲门槛放行，改为半双工强抑制。
    if (strictCall) return 0f
    val hasValidAec = echoActive && !fallback
    val bargeInThreshold = if (hasValidAec) {
        maxOf(2_200, (farEndPeak * 0.45f).toInt())
    } else {
        maxOf(4_000, (farEndPeak * 0.75f).toInt())
    }
    if (rawPeak >= bargeInThreshold) return 1f
    return if (hasValidAec) 0.10f else 0.04f
}
