package io.github.dongshull.caro.platform.media

import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.PlaybackParams
import android.os.Build
import android.os.Process
import io.github.dongshull.caro.platform.log.Log
import java.io.Closeable
import java.nio.ByteBuffer

/**
 * 播放手机投过来的一路声音：PCM 直接写 AudioTrack；AAC 先经 MediaCodec 解成 PCM 再写。
 *
 * - **线程**：[queuePcm] / [queueAac] 可以在任意线程调用（通常是协议线程），只复制数据、入队，不阻塞；
 *   解码和阻塞的 AudioTrack.write 都在本类自己的线程上做，[Listener] 也在那个线程上回调。
 * - **缓冲**（参数见 [AudioTuning]）：先攒够起播门槛再开始放；队列长期高于削峰目标就逐块丢最旧的，突发积压超过上限
 *   一次丢回目标；输出快放空（欠载，包括手机暂停播放）时暂停，重新攒够再放。策略在 [AudioJitterQueue]。
 * - **输出**：按 [usage] 设音轨的用途（媒体、导航、提示与语音、通话，见 [AudioUsage.attributes]），音量跟系统对应的那一档走；
 *   设置里给媒体、导航指定了声道号的按号建（[AudioTuning.streamFor]，建音轨见 [PcmTrack]）；
 *   安卓 8.0 起按 [AudioTuning.lowLatency] 向系统要低延迟的输出路径。本类不申请音频焦点（见 [AudioFocusController]），
 *   失去焦点时由调用方用 [setVolume] 压低或静音。
 * - **延迟**：播放线程每隔一会儿算一次 [latency]（队列、解码、音轨已写未播、硬件四段），日志用。
 * - 一个对象对应一次数据会话里的一路：会话结束就 [close]，之后不再出声，线程退出、AudioTrack 和解码器释放。
 */
class AudioPlayer(
    val format: Format,
    private val listener: Listener = Listener { },
    tuning: AudioTuning = AudioTuning(),
    val usage: AudioUsage = AudioUsage.MEDIA,
    /** 写音轨前乘的固定数字增益（1 原样）；只有导航那一路会大于 1，见 [AudioTuning.gainFor]。 */
    val gain: Float = 1f,
) : Closeable {
    /** 当前生效的缓冲与追赶参数；支持运行时按视频活跃度平滑切换，无需重建 AudioTrack。 */
    @Volatile
    var tuning: AudioTuning = tuning
        private set

    enum class Encoding { PCM_16, AAC }

    /** 输入的格式。PCM 是 16 位小端交错（大端的由 [queuePcm] 转换）；AAC 是逐帧的 AAC-LC（可以带 ADTS 头）。 */
    class Format(val sampleRate: Int, val channels: Int, val encoding: Encoding) {
        init {
            require(sampleRate in 8_000..192_000) { "采样率超出范围: $sampleRate" }
            require(channels in 1..2) { "只支持单声道和双声道: $channels" }
        }

        val frameBytes: Int get() = 2 * channels

        override fun toString() = "${sampleRate}Hz/${channels}声道/$encoding"
    }

    sealed class Event {
        /**
         * AudioTrack 建好了：系统最小缓冲、申请的和实际拿到的缓冲（帧数来自 `getBufferSizeInFrames`），
         * 安卓 7.0 起的缓冲容量、安卓 8.0 起实际拿到的性能模式（拿不到的为 null）。
         */
        class TrackReady(
            val sampleRate: Int,
            val frameBytes: Int,
            val minimumBytes: Int,
            val requestedBytes: Int,
            val bufferFrames: Int,
            val capacityFrames: Int?,
            val lowLatencyRequested: Boolean,
            val performanceMode: Int?,
            /** 这一路实际走了哪条路（指定的声道号、导航那一路的属性，见 [PcmTrack.Built.route]），普通情况为空。 */
            val attributesNote: String = "",
        ) : Event() {
            private fun millis(frames: Long) = AudioTuning.millisFor(sampleRate, frames)

            override fun toString(): String {
                val capacity = capacityFrames?.let { "，容量 $it 帧（${millis(it.toLong())}ms）" } ?: ""
                val mode = when (performanceMode) {
                    null -> "系统低于安卓 8.0，没有性能模式"
                    AudioTrack.PERFORMANCE_MODE_LOW_LATENCY -> "低延迟"
                    AudioTrack.PERFORMANCE_MODE_POWER_SAVING -> "省电"
                    AudioTrack.PERFORMANCE_MODE_NONE -> "普通"
                    else -> "未知（$performanceMode）"
                }
                return "音轨就绪：系统最小缓冲 $minimumBytes 字节（${millis(minimumBytes.toLong() / frameBytes)}ms），" +
                    "申请 $requestedBytes 字节（${millis(requestedBytes.toLong() / frameBytes)}ms），" +
                    "实际 $bufferFrames 帧 = ${bufferFrames.toLong() * frameBytes} 字节（${millis(bufferFrames.toLong())}ms）$capacity；" +
                    "性能模式 $mode（${if (lowLatencyRequested) "申请了低延迟" else "没申请低延迟"}）" +
                    (if (attributesNote.isNotEmpty()) "；音轨属性 $attributesNote" else "")
            }
        }


        /** 第一次开始出声：起播时攒了多少毫秒。 */
        class Started(val bufferedMillis: Long) : Event() {
            override fun toString() = "开始出声（起播缓冲 ${bufferedMillis}ms）"
        }

        /** 输出放空，暂停并重新攒数据（手机暂停播放或数据断流）。[count] 是累计次数。 */
        class Starved(val count: Int) : Event() {
            override fun toString() = "缓冲放空，暂停并重新攒数据（累计 $count 次）"
        }

        /** 放空之后重新攒够、又开始出声。 */
        class Resumed(val bufferedMillis: Long) : Event() {
            override fun toString() = "重新开始出声（起播缓冲 ${bufferedMillis}ms）"
        }

        /** 积压超限丢了数据；[totalFrames] 是累计丢掉的帧数。 */
        class Dropped(val totalFrames: Long, val totalMillis: Long) : Event() {
            override fun toString() = "积压超限丢掉旧数据（累计 $totalFrames 帧，约 ${totalMillis}ms）"
        }

        /** 缓冲高出追赶目标，微速快放平滑追回（不丢块）；[excessMillis] 是超出毫秒数，[rate] 是当前倍率。 */
        class CatchUp(val excessMillis: Long, val rate: Double) : Event() {
            override fun toString() = "缓冲高出目标 ${excessMillis}ms，快放 ${"%.2f".format(rate)}x 追赶"
        }

        /** 解码器报告的输出格式。 */
        class OutputFormat(val sampleRate: Int, val channels: Int) : Event() {
            override fun toString() = "解码输出 ${sampleRate}Hz/$channels 声道"
        }

        /** 出错：AudioTrack 或解码器建不起来、写失败等。[fatal] 为 true 时之后不再出声。 */
        class Failed(val detail: String, val fatal: Boolean) : Event() {
            override fun toString() = (if (fatal) "播放失败，之后不再出声：" else "播放出错：") + detail
        }
    }

    fun interface Listener {
        fun onAudioPlayerEvent(event: Event)
    }

    private val queue = AudioJitterQueue(
        startFrames = tuning.startFramesFor(usage, format.sampleRate),
        targetFrames = tuning.targetFramesFor(usage, format.sampleRate),
        maxFrames = tuning.maxFrames(format.sampleRate),
        trimHoldMillis = tuning.trimHoldMillis.toLong(),
        trimSpacingMillis = tuning.trimSpacingMillis.toLong(),
        trimStepFrames = tuning.trimStepFrames(format.sampleRate),
        startWindowMillis = tuning.startWindowMillis.toLong(),
        // 尾包快速排空仅用于短语音/导航/提示/通话；连续媒体必须攒足起播缓冲，防止车机扫网/开门抖动时 40～80ms 反复碎播。
        tailFlushMillis = if (usage == AudioUsage.MEDIA) 0L else TAIL_FLUSH_MILLIS,
        staleDiscardMillis = STALE_DISCARD_MILLIS,
        // 连续媒体启用突发溢出静默收敛：遇到数秒断流后 TCP 集中补包时，一次性对齐到最新实时位置，杜绝 10 倍速快进听感。
        burstSettleMillis = if (usage == AudioUsage.MEDIA) BURST_SETTLE_MILLIS else 0L,
        burstMaxHoldMillis = if (usage == AudioUsage.MEDIA) BURST_MAX_HOLD_MILLIS else 0L,
        // 常规高水位用快放追赶；音画同步时允许持续异常高水位小步削峰。
        steadyTrimEnabled = false,
        softOverflowDrop = (usage == AudioUsage.MEDIA),
        excessTrimFrames = tuning.excessTrimMillis?.let { AudioTuning.framesFor(format.sampleRate, it) },
    )

    /** 运行时平滑更新缓冲与追赶参数（例如纯听歌 9000ms 深缓冲 ↔ 视频同步 2000ms 之间自动切换）。 */
    fun updateTuning(newTuning: AudioTuning) {
        if (closed) return
        tuning = newTuning
        queue.updateThresholds(
            start = newTuning.startFramesFor(usage, format.sampleRate),
            target = newTuning.targetFramesFor(usage, format.sampleRate),
            max = newTuning.maxFrames(format.sampleRate),
            excessTrim = newTuning.excessTrimMillis?.let { AudioTuning.framesFor(format.sampleRate, it) },
            holdMillis = newTuning.trimHoldMillis.toLong(),
            spacingMillis = newTuning.trimSpacingMillis.toLong(),
            stepFrames = newTuning.trimStepFrames(format.sampleRate),
            windowMillis = newTuning.startWindowMillis.toLong(),
        )
    }

    @Volatile
    private var closed = false

    private val thread = Thread({ run() }, "CarO-AudioPlayer-${usage.name.lowercase()}")

    /** 调用方要的音量（0～1），播放线程发现变了就设到音轨上。 */
    @Volatile
    private var requestedVolume = 1f

    // ---------------- 以下只在播放线程上访问 ----------------
    private var track: AudioTrack? = null
    private var trackRate = format.sampleRate
    private var trackChannels = format.channels
    private var trackFrameBytes = format.frameBytes
    private val trackBuildRetry = TrackBuildRetry()
    private var framesWritten = 0L
    private var bufferGrowth: AudioTrackBufferGrowth? = null
    private var playing = false
    private var started = false
    private var dead = false
    private var decoder: MediaCodec? = null
    private var decoderErrors = 0
    private var trackRebuilds = 0
    private var presentationUs = 0L
    private var pcm = ByteArray(PCM_SCRATCH)
    /** 加增益的临时缓冲（只在播放线程上访问）；[gain] 为 1 时不用。 */
    private var gainBuffer = ByteArray(0)
    private val info = MediaCodec.BufferInfo()
    private var reportedDropped = 0L
    private var decoderInputDrops = 0L
    private var decoderInputBytes = AAC_INITIAL_INPUT_BYTES
    private var decoderRetryAtNanos: Long? = null
    private var appliedVolume = 1f
    private val timestamp = AudioTimestamp()
    private var latencyAt = 0L
    /** 当前快放追赶倍率（1.0 = 原速）；高于追赶目标时 >1.0，追平后回 1.0。 */
    @Volatile
    private var catchUp = 1.0
    private var pitchPreservingCatchUp = usage != AudioUsage.CALL || tuning.maxCatchUpRate > 1.0
    private var lastCatchUpUpdateNanos = 0L
    private var lastCatchUpLogNanos = 0L
    /** 上次观测到的播放头位置及卡住起始时间（解决部分车机快放空时读头停在离尾部几毫秒不动导致导航焦点不放）。 */
    private var lastHead = -1L
    private var headStuckSinceNanos = 0L

    /** 用时长保存解码积压，ADTS 核心率可与 PCM 输出率不同。 */
    private var decoderInUs = 0L
    private var decoderOutUs = 0L

    /** 最近一次算出的延迟拆分（播放线程约每 250ms 更新一次）；还没开始放时为 null。 */
    @Volatile
    var latency: AudioLatency? = null
        private set

    /** AudioTrack 自己统计的欠载次数（安卓 7.0 起才有，之前为 null）。 */
    @Volatile
    var trackUnderruns: Int? = null
        private set

    init {
        thread.isDaemon = true
        thread.start()
    }

    /** 已经入队、还没写进 AudioTrack 的毫秒数（粗略，给日志用）。 */
    val queuedMillis: Long get() = queue.bufferedFrames * 1000 / format.sampleRate

    /** 累计放空次数。 */
    val starvations: Int get() = queue.starvations

    /** 稳态削峰丢掉的块数和毫秒数（累计）。 */
    val trimmedChunks: Int get() = queue.trimmedChunks
    val trimmedMillis: Long get() = queue.trimmedFrames * 1000 / format.sampleRate

    /** 起播窗口里压回目标丢掉的毫秒数（累计）。 */
    val startTrimmedMillis: Long get() = queue.startTrimmedFrames * 1000 / format.sampleRate

    /** 当前快放追赶倍率（1.0 = 原速）。 */
    val catchUpRate: Double get() = catchUp

    /** 突发积压超过上限时丢掉的毫秒数（累计）。 */
    val droppedMillis: Long get() = queue.droppedFrames * 1000 / format.sampleRate

    /** 放一段 PCM（[bigEndian] 为 true 时按大端的 16 位采样读）。复制后入队，不阻塞。尾部不足一帧的字节丢掉。 */
    fun queuePcm(data: ByteArray, offset: Int, length: Int, bigEndian: Boolean) {
        check(format.encoding == Encoding.PCM_16) { "这个播放器不是 PCM 的" }
        if (closed) return
        queue.offerPcm(data, offset, length, format.frameBytes, bigEndian)
    }

    /** 放一个 AAC 帧（一个 RTP 包的载荷，可以带 ADTS 头）。复制后入队，不阻塞。 */
    fun queueAac(data: ByteArray, offset: Int, length: Int) {
        check(format.encoding == Encoding.AAC) { "这个播放器不是 AAC 的" }
        if (closed || length <= 0) return
        val header = AacConfig.AdtsScratch()
        val end = offset + length
        if (!AacConfig.parseAdtsInto(data, offset, length, header)) {
            queue.offerCopy(data, offset, length, AacConfig.SAMPLES_PER_FRAME)
            return
        }
        var at = offset
        do {
            val frames = AacConfig.SAMPLES_PER_FRAME * format.sampleRate / header.sampleRate
            queue.offerCopy(data, at, header.frameLength, frames.coerceAtLeast(1))
            at += header.frameLength
        } while (at < end && AacConfig.parseAdtsInto(data, at, end - at, header))
    }

    /**
     * 这一路的音量（0 静音、1 原样），用来在失去音频焦点时压低或静音。任意线程调用，不阻塞；
     * 播放线程随即或下一块数据前设到音轨上（音轨重建后也沿用）。
     */
    fun setVolume(volume: Float) {
        if (!volume.isFinite()) return
        val clamped = volume.coerceIn(0f, 1f)
        if (clamped != requestedVolume) {
            requestedVolume = clamped
            queue.wakeup()
        }
    }

    /**
     * 停止：丢掉还没写进 AudioTrack 的数据，播放线程随即停下、释放 AudioTrack 和解码器。不阻塞（可以在协议线程上调），
     * 可以重复调用。要等资源真正释放完用 [awaitReleased]。
     */
    override fun close() {
        if (closed) return
        closed = true
        queue.close()
    }

    /** 等播放线程退出（资源已释放），最多 [timeoutMillis]。返回是否已经退出。 */
    fun awaitReleased(timeoutMillis: Long): Boolean {
        if (Thread.currentThread() === thread) return false
        try {
            thread.join(timeoutMillis)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return !thread.isAlive
    }

    // ---------------- 播放线程 ----------------

    private fun run() {
        try {
            ThreadBoost.boostTopTier("CarO-AudioPlayer-${usage.name.lowercase()}")
        } catch (e: RuntimeException) {
            // 拿不到高优先级也照样放。
        }
        try {
            ensureTrack(format.sampleRate, format.channels)
            // AAC 先把解码器建起来，首包攒够时立即送解，省掉首包才开解码器的几十毫秒冷启动。
            if (format.encoding == Encoding.AAC && !dead) createDecoder(null)
            while (!closed && !dead) {
                val chunk = takeChunk(pollTimeoutMillis())
                applyVolume(false)
                reportDrops()
                if (chunk == null) {
                    // 正在放时把解码器里晚出来的帧也写进去；放空暂停期间不取，免得提前把音轨拉起来。
                    val primed = !playing && framesWritten > 0
                    if (playing || primed) decoder?.let { drainQuietly(it, 0L) }
                    if (primed && !playing && !closed && !dead) {
                        track?.takeIf { framesWritten > 0 }?.let { t ->
                            if (!startTrack(t, 0)) rebuildTrack("AudioTrack.play 预填后启动失败")
                        }
                    }
                    checkStarved()
                } else {
                    try {
                        when (format.encoding) {
                            Encoding.PCM_16 -> writePcm(chunk.data, 0, chunk.length)
                            Encoding.AAC -> decode(chunk.data, chunk.length)
                        }
                    } finally {
                        queue.recycle(chunk)
                    }
                }
                applyCatchUp()
                // 这一块处理完再算：它已经在解码器或音轨里，不会漏算。
                refreshLatency()
            }
        } catch (e: Exception) {
            emit(Event.Failed("${e.javaClass.simpleName}：${e.message}", fatal = true))
        } finally {
            release()
        }
    }

    private fun pollTimeoutMillis(): Long {
        if (!playing) return IDLE_POLL_MILLIS
        val t = track ?: return POLL_MILLIS
        val left = remainingTrackFrames(t)
        val window = trackRate.toLong() * LOW_WATER_WINDOW_MILLIS / 1000
        return if (left <= window) LOW_WATER_POLL_MILLIS else POLL_MILLIS
    }

    private fun remainingTrackFrames(t: AudioTrack): Long {
        val head = t.playbackHeadPosition.toLong() and UINT32
        return (framesWritten - head).toInt().toLong().coerceAtLeast(0L)
    }

    private fun ensureTrack(sampleRate: Int, channels: Int): AudioTrack? {
        val current = track
        if (current != null && trackRate == sampleRate && trackChannels == channels) return current
        releaseTrack()
        trackRate = sampleRate
        trackChannels = channels
        trackFrameBytes = 2 * channels
        if (dead || !trackBuildRetry.canAttempt(System.nanoTime())) return null
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val frameBytes = 2 * channels
        val minimum = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) {
            trackBuildFailed("系统不支持 ${sampleRate}Hz/$channels 声道的 16 位 PCM（getMinBufferSize=$minimum）")
            return null
        }
        // 变速时系统要求音轨缓冲大于最低缓冲乘以最高倍率，并对齐到整帧。
        val speedBuffer = ((minimum * AudioTuning.MAX_CATCH_UP).toLong() / frameBytes + 1) * frameBytes
        val normalBytes = tuning.trackBytes(sampleRate, frameBytes, minimum)
        var requested = if (pitchPreservingCatchUp) maxOf(normalBytes, speedBuffer.toInt()) else normalBytes
        val built = try {
            try {
                buildTrackWithBufferReserve(sampleRate, mask, frameBytes, requested)
            } catch (e: RuntimeException) {
                if (requested == normalBytes) throw e
                requested = normalBytes
                buildTrackWithBufferReserve(sampleRate, mask, frameBytes, requested).also {
                    pitchPreservingCatchUp = false
                    emit(Event.Failed("音轨拒绝保调所需的缓冲，改用原速和小步削峰：${e.message}", fatal = false))
                }
            }
        } catch (e: Exception) {
            trackBuildFailed("建不起 AudioTrack：${e.javaClass.simpleName}：${e.message}")
            return null
        }
        val created = built.track
        track = created
        trackBuildRetry.onSuccess()
        framesWritten = 0
        playing = false
        catchUp = 1.0
        lastCatchUpUpdateNanos = 0L
        lastCatchUpLogNanos = 0L
        lastHead = -1L
        headStuckSinceNanos = 0L
        latency = null
        applyVolume(true)
        emit(
            Event.TrackReady(
                sampleRate = sampleRate,
                frameBytes = frameBytes,
                minimumBytes = minimum,
                requestedBytes = requested,
                bufferFrames = created.bufferSizeInFrames,
                capacityFrames = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) created.bufferCapacityInFrames else null,
                lowLatencyRequested = built.lowLatencyRequested,
                performanceMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) created.performanceMode else null,
                attributesNote = built.route,
            ),
        )
        return created
    }

    private fun trackBuildFailed(detail: String) {
        if (trackBuildRetry.onFailure(System.nanoTime())) {
            fatal(detail)
        } else {
            emit(Event.Failed(detail, fatal = false))
        }
    }

    private fun buildTrackWithBufferReserve(
        sampleRate: Int,
        mask: Int,
        frameBytes: Int,
        requested: Int,
    ): PcmTrack.Built {
        fun build(bytes: Int) =
            PcmTrack.build(usage, tuning.streamFor(usage), sampleRate, mask, bytes, tuning.lowLatency)

        bufferGrowth = null
        trackUnderruns = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && usage in RESIZABLE_USAGES) {
            val initialFrames = (requested + frameBytes - 1) / frameBytes
            val capacity = initialFrames + AudioTuning.framesFor(sampleRate, 80)
            val reserved = try {
                build(capacity * frameBytes)
            } catch (e: RuntimeException) {
                Log.w(TAG, "音轨扩容预留建轨失败（${capacity * frameBytes}B），回退常规建轨：${e.javaClass.simpleName}: ${e.message}")
                null
            }
            if (reserved != null) {
                val t = reserved.track
                val actual = try {
                    t.setBufferSizeInFrames(initialFrames)
                } catch (e: RuntimeException) {
                    Log.w(TAG, "预留音轨收缩缓冲失败（target=${initialFrames}帧）：${e.javaClass.simpleName}: ${e.message}")
                    -1
                }
                if (AudioTrackBufferGrowth.acceptsReservedInitial(actual, capacity)) {
                    val limit = try {
                        t.bufferCapacityInFrames
                    } catch (e: RuntimeException) {
                        Log.w(TAG, "读取音轨缓冲容量失败：${e.javaClass.simpleName}: ${e.message}")
                        actual
                    }
                    bufferGrowth = AudioTrackBufferGrowth(actual, minOf(capacity, limit), AudioTuning.framesFor(sampleRate, 20))
                    return reserved
                }
                Log.w(TAG, "预留音轨未能缩回初始缓冲（actual=$actual, initial=$initialFrames, capacity=$capacity），释放并回退常规建轨")
                t.release()
            }
        }
        return build(requested)
    }

    /**
     * 约每 250ms 算一次延迟拆分。硬件部分用 `getTimestamp`：它给出某一时刻正在输出的帧，按经过的时间推到此刻；
     * 没在播放或拿不到时间戳就记为未知，不估。
     */
    private fun refreshLatency() {
        val now = System.nanoTime()
        if (now - latencyAt < LATENCY_REFRESH_NANOS) return
        latencyAt = now
        val t = track ?: return
        if (!started) return
        val head = t.playbackHeadPosition.toLong() and UINT32
        val stamped = playing && t.getTimestamp(timestamp)
        latency = AudioLatency.estimate(
            sampleRate = trackRate,
            queueFrames = queuedFramesAtTrackRate(),
            decoderFrames = (decoderInUs - decoderOutUs).coerceAtLeast(0) * trackRate / 1_000_000,
            framesWritten = framesWritten,
            headPosition = head,
            timestampFrame = if (stamped) timestamp.framePosition else null,
            timestampNanos = if (stamped) timestamp.nanoTime else 0L,
            nowNanos = System.nanoTime(),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val underruns = try {
                t.underrunCount
            } catch (e: RuntimeException) {
                Log.w(TAG, "读取音轨欠载计数失败：${e.javaClass.simpleName}: ${e.message}")
                return
            }
            trackUnderruns = underruns
            val growth = bufferGrowth ?: return
            val desired = growth.onUnderruns(underruns) ?: return
            val actual = try {
                t.setBufferSizeInFrames(desired)
            } catch (e: RuntimeException) {
                Log.w(TAG, "动态扩容音轨缓冲失败（desired=${desired}帧）：${e.javaClass.simpleName}: ${e.message}")
                -1
            }
            growth.onResize(actual)
        }
    }

    /** 队列里的帧按输入采样率计；解码输出的采样率和输入不同时换算到音轨的采样率。 */
    private fun queuedFramesAtTrackRate(): Long {
        val frames = queue.bufferedFrames
        return frames * trackRate / format.sampleRate
    }

    /** 写一段 16 位小端 PCM；没在放就先尽量预填再开始放（数据已经攒够了才会到这里）。遇到音轨失效（如车机开门切音频路由）自动重建。 */
    private fun writePcm(data: ByteArray, offset: Int, length: Int, allowExtraPrefill: Boolean = true) {
        var t = track ?: ensureTrack(trackRate, trackChannels) ?: return
        var source = data
        var sourceOffset = offset
        if (gain != 1f && length > 0) {
            if (gainBuffer.size < length) gainBuffer = ByteArray(length)
            PcmGain.apply(data, offset, length, gain, gainBuffer)
            source = gainBuffer
            sourceOffset = 0
        }
        var done = 0
        var noWriteSinceNs = 0L
        while (done < length && !closed && !dead) {
            if (!playing) {
                // 停着时先非阻塞预填：PCM 单块仅 ~5ms，顺带把队列里已就绪的块也尽量填满音轨缓冲再 play()，避免首拍欠载。
                val prefill = t.write(source, sourceOffset + done, length - done, AudioTrack.WRITE_NON_BLOCKING)
                if (prefill == ERROR_DEAD_OBJECT) {
                    t = rebuildTrack("AudioTrack.write（预填）返回 ERROR_DEAD_OBJECT") ?: return
                    continue
                }
                if (prefill < 0) {
                    fatal("AudioTrack.write 返回 $prefill")
                    return
                }
                done += prefill
                framesWritten += prefill / trackFrameBytes
                var leftover: AudioJitterQueue.Chunk? = null
                var leftoverOff = 0
                if (allowExtraPrefill && done >= length && format.encoding == Encoding.PCM_16) {
                    var extraChunks = 0
                    while (extraChunks < MAX_PREFILL_CHUNKS && !closed && !dead) {
                        val next = takeChunk(0) ?: break
                        val nextPcm = if (gain == 1f) next.data else {
                            if (gainBuffer.size < next.length) gainBuffer = ByteArray(next.length)
                            PcmGain.apply(next.data, 0, next.length, gain, gainBuffer)
                            gainBuffer
                        }
                        val w = t.write(nextPcm, 0, next.length, AudioTrack.WRITE_NON_BLOCKING)
                        if (w == ERROR_DEAD_OBJECT) {
                            queue.recycle(next)
                            rebuildTrack("AudioTrack.write（连续预填）返回 ERROR_DEAD_OBJECT")
                            return
                        }
                        if (w < 0) {
                            queue.recycle(next)
                            fatal("AudioTrack.write 返回 $w")
                            return
                        }
                        framesWritten += w / trackFrameBytes
                        extraChunks++
                        if (w < next.length) {
                            leftover = next
                            leftoverOff = w
                            break
                        }
                        queue.recycle(next)
                    }
                }
                if (closed || dead) {
                    leftover?.let(queue::recycle)
                    return
                }
                if (format.encoding == Encoding.AAC && done >= length &&
                    framesWritten < trackRate * AAC_PREFILL_MILLIS / 1000 && queue.bufferedFrames > 0
                ) return
                val leftoverFrames = leftover?.let { (it.length - leftoverOff) / trackFrameBytes } ?: 0
                if (!startTrack(t, (length - done) / trackFrameBytes + leftoverFrames)) {
                    leftover?.let(queue::recycle)
                    t = rebuildTrack("AudioTrack.play 启动失败") ?: return
                    continue
                }
                if (done >= length) trackRebuilds = 0
                if (leftover != null) {
                    try {
                        writePcm(leftover.data, leftoverOff, leftover.length - leftoverOff, allowExtraPrefill = false)
                    } finally {
                        queue.recycle(leftover)
                    }
                    return
                }
                if (done >= length) break
            }
            // 非阻塞写让 close 无需跨线程操作音轨。音轨缓冲写满时短暂等待，再检查关闭状态。
            val n = t.write(source, sourceOffset + done, length - done, AudioTrack.WRITE_NON_BLOCKING)
            if (closed) return
            if (n == ERROR_DEAD_OBJECT) {
                t = rebuildTrack("AudioTrack.write 返回 ERROR_DEAD_OBJECT") ?: return
                continue
            }
            if (n < 0) {
                fatal("AudioTrack.write 返回 $n")
                return
            }
            if (n == 0) {
                val nowNs = System.nanoTime()
                if (noWriteSinceNs == 0L) noWriteSinceNs = nowNs
                if (nowNs - noWriteSinceNs >= WRITE_STALL_TIMEOUT_NS) {
                    t = rebuildTrack("AudioTrack.write 连续返回 0（音轨可能被系统路由挂起）") ?: return
                    noWriteSinceNs = 0L
                    continue
                }
                if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    try {
                        t.play()
                    } catch (e: IllegalStateException) {
                        t = rebuildTrack("AudioTrack 恢复播放异常（${e.message}）") ?: return
                        noWriteSinceNs = 0L
                        continue
                    }
                }
                try {
                    Thread.sleep(ZERO_WRITE_SLEEP_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
                continue
            }
            noWriteSinceNs = 0L
            done += n
            framesWritten += n / trackFrameBytes
            if (done >= length) trackRebuilds = 0
        }
    }

    private fun startTrack(t: AudioTrack, pendingFrames: Int): Boolean {
        try {
            t.play()
        } catch (_: IllegalStateException) {
            return false
        }
        playing = true
        lastHead = -1L
        headStuckSinceNanos = 0L
        val buffered = (queuedFramesAtTrackRate() + pendingFrames + remainingTrackFrames(t)) * 1000 / trackRate
        if (!started) {
            started = true
            emit(Event.Started(buffered))
        } else {
            emit(Event.Resumed(buffered))
        }
        return true
    }

    /** 车机开门提示音或音频路由切换导致 AudioTrack 失效时，原地重建音轨继续播，不永久断流。 */
    private fun rebuildTrack(reason: String): AudioTrack? {
        if (closed) return null
        if (trackRebuilds >= MAX_TRACK_REBUILDS) {
            fatal("$reason（重建音轨已达上限 $MAX_TRACK_REBUILDS 次）")
            return null
        }
        trackRebuilds++
        emit(Event.Failed("$reason，正在重建音轨（第 $trackRebuilds 次）", fatal = false))
        releaseTrack()
        return ensureTrack(trackRate, trackChannels)
    }

    /** 调用方要的音量变了（或刚建好音轨，[force]）就设到音轨上。 */
    private fun applyVolume(force: Boolean) {
        val t = track ?: return
        val volume = requestedVolume
        if (!force && volume == appliedVolume) return
        try {
            t.setVolume(volume)
            appliedVolume = volume
        } catch (e: IllegalStateException) {
            // 音轨刚好在释放：下一块数据时再设。
        }
    }

    /**
     * 队列空了：AudioTrack 里也快放完时暂停并 flush 清残渣，等重新攒够再放；突发收敛期同步静默暂停音轨防欠载爆音。
     * 部分车机在缓冲快空时读头会停在离尾部几毫秒不动，持续 [HEAD_STUCK_NANOS] 也按放完处理，避免导航/语音焦点一直不放。
     */
    private fun checkStarved() {
        val t = track ?: return
        if (!playing) return
        if (queue.bufferedFrames > 0) {
            if (!queue.isBurstSettling) return
            if (remainingTrackFrames(t) > trackRate.toLong() * LOW_WATER_MILLIS / 1000) return
            try {
                t.pause()
            } catch (_: IllegalStateException) {
            }
            playing = false
            return
        }
        val head = t.playbackHeadPosition.toLong() and UINT32
        val left = (framesWritten - head).toInt().toLong().coerceAtLeast(0L)
        if (left <= trackRate.toLong() * LOW_WATER_MILLIS / 1000) {
            pauseAndStarve(t)
            return
        }
        if (head != lastHead) {
            lastHead = head
            headStuckSinceNanos = 0L
            return
        }
        val now = System.nanoTime()
        if (headStuckSinceNanos == 0L) headStuckSinceNanos = now
        if (now - headStuckSinceNanos >= HEAD_STUCK_NANOS) pauseAndStarve(t)
    }

    /** 暂停并清掉音轨里未播残渣，防止恢复播放时重复尾巴/抢拍。 */
    private fun pauseAndStarve(t: AudioTrack) {
        try {
            t.pause()
        } catch (_: IllegalStateException) {
        }
        try {
            t.flush()
        } catch (_: Exception) {
        }
        framesWritten = 0
        playing = false
        if (catchUp != 1.0) applyPlaybackSpeed(t, 1.0)
        lastCatchUpUpdateNanos = 0L
        lastCatchUpLogNanos = 0L
        lastHead = -1L
        headStuckSinceNanos = 0L
        queue.onStarved()
        emit(Event.Starved(queue.starvations))
    }

    private fun takeChunk(timeoutMillis: Long): AudioJitterQueue.Chunk? {
        val fallbackTrim = if (pitchPreservingCatchUp) null else {
            AudioTuning.framesFor(format.sampleRate, tuning.catchUpToleranceFor(usage))
        }
        return queue.take(timeoutMillis, fallbackTrim)
    }

    /** 优先保调快放。设备拒绝时切回原速，持续积压交给队列小步削峰。 */
    private fun applyPlaybackSpeed(track: AudioTrack, speed: Double): Boolean {
        fun setSpeed(value: Double) {
            track.playbackParams = PlaybackParams()
                .setAudioFallbackMode(PlaybackParams.AUDIO_FALLBACK_MODE_FAIL)
                .setPitch(1f)
                .setSpeed(value.toFloat())
        }
        try {
            setSpeed(speed)
        } catch (e: RuntimeException) {
            pitchPreservingCatchUp = false
            emit(Event.Failed("音轨拒绝保调追赶，改用原速和小步削峰：${e.message}", fatal = false))
            if (catchUp != 1.0) {
                try {
                    setSpeed(1.0)
                } catch (_: RuntimeException) {
                    rebuildTrack("音轨无法恢复原速")
                }
            }
            catchUp = 1.0
            return false
        }
        catchUp = speed
        return true
    }

    private fun applyCatchUp() {
        val t = track ?: return
        if (!playing || !pitchPreservingCatchUp) return
        val excess = queue.bufferedFrames - queue.target
        val raw = tuning.catchUpRateFor(usage, format.sampleRate, excess)
        val limit = if (usage == AudioUsage.MEDIA) tuning.maxCatchUpRate else AudioTuning.MAX_CATCH_UP
        val wanted = quantizeCatchUpRate(raw).coerceAtMost(limit)
        if (wanted == catchUp) return
        val now = System.nanoTime()
        if (wanted > 1.0 && catchUp > 1.0 && now - lastCatchUpUpdateNanos < CATCH_UP_MIN_UPDATE_NANOS) return
        val wasCatchingUp = catchUp > 1.0
        if (!applyPlaybackSpeed(t, wanted)) return
        lastCatchUpUpdateNanos = now
        if (wanted > 1.0 && (!wasCatchingUp || now - lastCatchUpLogNanos >= CATCH_UP_LOG_INTERVAL_NANOS)) {
            lastCatchUpLogNanos = now
            emit(Event.CatchUp(AudioTuning.millisFor(format.sampleRate, excess), wanted))
        }
    }

    private fun reportDrops() {
        val dropped = queue.droppedFrames
        if (dropped == reportedDropped) return
        reportedDropped = dropped
        emit(Event.Dropped(dropped, dropped * 1000 / format.sampleRate))
    }

    // ---------------- AAC ----------------

    private var decoderRate = 0
    private var decoderChannels = 0
    private val adtsScratch = AacConfig.AdtsScratch()

    private fun decode(unit: ByteArray, length: Int) {
        val adts = if (AacConfig.parseAdtsInto(unit, 0, length, adtsScratch)) adtsScratch else null
        val from = adts?.headerLength ?: 0
        val to = adts?.frameLength ?: length
        if (to <= from) return
        if (adts != null && decoder != null) {
            val ch = if (adts.channelConfig in 1..2) adts.channelConfig else format.channels
            if (adts.sampleRate != decoderRate || ch != decoderChannels) {
                decoder?.let { drainQuietly(it, OUTPUT_WAIT_US) }
                releaseDecoder()
            }
        }
        val payloadBytes = to - from
        if (payloadBytes > AAC_MAX_INPUT_BYTES) {
            reportDecoderInputDrop(payloadBytes)
            return
        }
        if (payloadBytes > decoderInputBytes) {
            decoderInputBytes = Integer.highestOneBit(payloadBytes - 1) shl 1
            releaseDecoder()
        }
        val codec = decoder ?: createDecoder(adts) ?: return
        try {
            var queued = false
            for (attempt in 0 until MAX_INPUT_RETRIES) {
                if (closed || dead) return
                drain(codec, 0L)
                if (closed || dead) return
                val index = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
                if (index >= 0) {
                    var size = 0
                    try {
                        val input = codec.getInputBuffer(index)
                        input?.clear()
                        val length = to - from
                        if (input != null && length <= input.remaining()) {
                            input.put(unit, from, length)
                            size = length
                        }
                    } finally {
                        codec.queueInputBuffer(index, 0, size, presentationUs, 0)
                    }
                    if (size == 0) {
                        reportDecoderInputDrop(payloadBytes)
                        return
                    }
                    val stepRate = if (decoderRate > 0) decoderRate else format.sampleRate
                    val durationUs = AacConfig.SAMPLES_PER_FRAME * 1_000_000L / stepRate
                    presentationUs += durationUs
                    decoderInUs += durationUs
                    queued = true
                    break
                }
                // 输入缓冲暂时被输出占用：先排空输出并写音轨再重试，不丢这一帧音乐。
                drain(codec, OUTPUT_WAIT_US)
            }
            if (!queued) {
                decoderFailed("AAC 解码器在有限重试内未提供输入缓冲")
                return
            }
            // 队列里还有待解包时缩短等待，尽快继续喂；无后续包时多等一会儿立刻取出。
            val waitUs = if (queue.bufferedFrames > 0) OUTPUT_WAIT_BURST_US else OUTPUT_WAIT_US
            drain(codec, waitUs)
        } catch (e: Exception) {
            decoderFailed("解码出错：${e.javaClass.simpleName}：${e.message}")
        }
    }

    private fun reportDecoderInputDrop(bytes: Int) {
        decoderInputDrops++
        if (decoderInputDrops == 1L || decoderInputDrops % 128L == 0L) {
            emit(Event.Failed("AAC 输入缓冲无法容纳 $bytes 字节，累计丢弃 $decoderInputDrops 帧", fatal = false))
        }
    }

    private fun drainQuietly(codec: MediaCodec, waitUs: Long) {
        try {
            drain(codec, waitUs)
        } catch (e: Exception) {
            decoderFailed("解码出错：${e.javaClass.simpleName}：${e.message}")
        }
    }

    private fun createDecoder(adts: AacConfig.AdtsScratch?): MediaCodec? {
        decoderRetryAtNanos?.let { retryAt ->
            if (System.nanoTime() - retryAt < 0) return null
            decoderRetryAtNanos = null
            decoderErrors = 0
        }
        val csd = adts?.audioSpecificConfig() ?: AacConfig.audioSpecificConfig(format.sampleRate, format.channels)
        val rate = adts?.sampleRate ?: format.sampleRate
        val channels = if (adts != null && adts.channelConfig in 1..2) adts.channelConfig else format.channels
        return try {
            val codec = configureAacCodec(rate, channels, csd, realtime = true)
                ?: configureAacCodec(rate, channels, csd, realtime = false)
            decoder = codec
            decoderRate = rate
            decoderChannels = channels
            codec
        } catch (e: Exception) {
            decoderFailed("建不起 AAC 解码器：${e.javaClass.simpleName}：${e.message}")
            null
        }
    }

    private fun configureAacCodec(rate: Int, channels: Int, csd: ByteArray, realtime: Boolean): MediaCodec? {
        val mediaFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels)
        mediaFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, decoderInputBytes)
        mediaFormat.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
        if (realtime) mediaFormat.setInteger(MediaFormat.KEY_PRIORITY, 0)
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        return try {
            codec.configure(mediaFormat, null, null, 0)
            codec.start()
            codec
        } catch (e: RuntimeException) {
            codec.release()
            if (realtime) null else throw e
        }
    }

    /** 取出解码器里已经解好的 PCM 写进音轨。第一次最多等 [waitUs]，拿到一块之后不再等。 */
    private fun drain(codec: MediaCodec, waitUs: Long) {
        var wait = waitUs
        while (!closed) {
            val index = codec.dequeueOutputBuffer(info, wait)
            when {
                index >= 0 -> {
                    wait = 0L
                    val size = info.size
                    var copied = false
                    try {
                        if (size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            val output = codec.getOutputBuffer(index)
                            if (output != null) {
                                if (pcm.size < size) pcm = ByteArray(size)
                                output.position(info.offset)
                                output.get(pcm, 0, size)
                                decoderOutUs += (size / trackFrameBytes) * 1_000_000L / trackRate
                                copied = true
                            }
                        }
                    } finally {
                        // 写 AudioTrack 可能阻塞，先归还解码器输出缓冲。
                        codec.releaseOutputBuffer(index, false)
                    }
                    if (copied) {
                        decoderErrors = 0
                        writePcm(pcm, 0, size)
                    }
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val out = codec.outputFormat
                    val rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    val channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    emit(Event.OutputFormat(rate, channels))
                    if (channels in 1..2) ensureTrack(rate, channels) else fatal("解码输出 $channels 声道，不支持")
                }
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                // 其余（老接口的输出缓冲变化）不用处理。
            }
        }
    }

    private fun decoderFailed(detail: String) {
        decoderErrors++
        releaseDecoder()
        if (decoderErrors >= MAX_DECODER_ERRORS) {
            decoderRetryAtNanos = System.nanoTime() + AAC_RETRY_DELAY_NANOS
            emit(Event.Failed("$detail，2 秒后收到新帧时尝试恢复 AAC 解码", fatal = false))
        } else {
            emit(Event.Failed(detail, fatal = false))
        }
    }

    // ---------------- 收尾 ----------------

    private fun fatal(detail: String) {
        dead = true
        emit(Event.Failed(detail, fatal = true))
    }

    private fun release() {
        releaseDecoder()
        releaseTrack()
    }

    private fun releaseDecoder() {
        decoderInUs = 0
        decoderOutUs = 0
        val codec = decoder ?: return
        decoder = null
        try {
            codec.stop()
        } catch (e: Exception) {
            // 已经坏掉的解码器 stop 也可能抛，照样释放。
        }
        try {
            codec.release()
        } catch (e: Exception) {
            // 忽略。
        }
    }

    private fun releaseTrack() {
        val t = track ?: return
        track = null
        playing = false
        try {
            t.pause()
            t.flush()
        } catch (e: Exception) {
            // 忽略。
        }
        t.release()
    }

    private fun emit(event: Event) {
        try {
            listener.onAudioPlayerEvent(event)
        } catch (e: Exception) {
            // 回调自己的问题不影响播放。
        }
    }

    internal companion object {
        private const val TAG = "CarO-AudioPlayer"
        private const val POLL_MILLIS = 10L
        private const val LOW_WATER_POLL_MILLIS = 3L
        private const val IDLE_POLL_MILLIS = 250L
        private const val TAIL_FLUSH_MILLIS = 80L
        private const val STALE_DISCARD_MILLIS = 2_500L
        /** 突发收敛等待须短于车机 AudioTrack 硬件缓冲（比亚迪约 80ms），避免单次轻度溢出强行把音轨抽干停顿。 */
        private const val BURST_SETTLE_MILLIS = 60L
        private const val BURST_MAX_HOLD_MILLIS = 400L
        private const val LATENCY_REFRESH_NANOS = 250_000_000L
        private const val CATCH_UP_MIN_UPDATE_NANOS = 250_000_000L
        private const val CATCH_UP_LOG_INTERVAL_NANOS = 3_000_000_000L

        /** 千分之一倍率步进配合更新节流，允许轻微积压用小倍率追赶。 */
        internal fun quantizeCatchUpRate(raw: Double): Double =
            kotlin.math.round(raw.coerceIn(1.0, AudioTuning.MAX_CATCH_UP) * 1_000) / 1_000

        /** AudioTrack 里剩下不到这么多毫秒、队列又空着，就算放空。 */
        private const val LOW_WATER_MILLIS = 2L
        /** 队列空着、播放头这么久没动，当作放完（防止导航/语音焦点卡死）。 */
        private const val HEAD_STUCK_NANOS = 250_000_000L
        private const val LOW_WATER_WINDOW_MILLIS = 12L
        private const val INPUT_TIMEOUT_US = 10_000L
        private const val MAX_INPUT_RETRIES = 5

        /** 送进一帧后等它解出来的上限；队列里还有待解包时缩短等待避免拖慢补流。 */
        private const val OUTPUT_WAIT_US = 5_000L
        private const val OUTPUT_WAIT_BURST_US = 1_000L
        private const val MAX_DECODER_ERRORS = 5
        private const val AAC_INITIAL_INPUT_BYTES = 8 * 1024
        private const val AAC_MAX_INPUT_BYTES = 64 * 1024
        private const val AAC_RETRY_DELAY_NANOS = 2_000_000_000L
        private const val MAX_TRACK_REBUILDS = 5
        private const val WRITE_STALL_TIMEOUT_NS = 500_000_000L
        private const val ZERO_WRITE_SLEEP_MS = 5L
        private const val AAC_PREFILL_MILLIS = 35L
        private const val MAX_PREFILL_CHUNKS = 64
        private val RESIZABLE_USAGES = setOf(AudioUsage.MEDIA, AudioUsage.NAVIGATION)
        /** 等同于 AudioTrack.ERROR_DEAD_OBJECT（API 24 公开，值固定为 -6，兼容 minSdk 23）。 */
        private const val ERROR_DEAD_OBJECT = -6
        private const val PCM_SCRATCH = 16 * 1024
        private const val UINT32 = 0xFFFF_FFFFL
    }
}

/** 建轨失败后由下一块 PCM 触发重试，退避期间不阻塞播放线程。 */
internal class TrackBuildRetry {
    private var failures = 0
    private var retryAt = 0L

    fun canAttempt(now: Long): Boolean = failures == 0 || now - retryAt >= 0

    /** 返回是否已达连续失败上限。 */
    fun onFailure(now: Long): Boolean {
        failures++
        retryAt = now + (100_000_000L shl (failures - 1))
        return failures >= 5
    }

    fun onSuccess() {
        failures = 0
    }
}
