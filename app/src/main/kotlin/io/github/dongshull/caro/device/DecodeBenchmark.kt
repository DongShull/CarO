package io.github.dongshull.caro.device

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.github.dongshull.caro.platform.device.PerformanceTier
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/** 按样片时间戳送入硬解，统计实际出帧数及入队到出帧的耗时。 */
internal object DecodeBenchmark {
    private const val TAG = "DecodeBenchmark"
    private const val TIMEOUT_MS = 4_000L
    private const val WARMUP_FRAMES = 6

    private data class Sample(val tier: PerformanceTier, val name: String, val frames: Int, val fps: Int)
    // 2 秒无 B 帧样片，由 FFmpeg testsrc2 合成，分别以 AVC/HEVC 编码。
    private val candidates = listOf(
        Sample(PerformanceTier.HIGH, "high", 120, 60),
        Sample(PerformanceTier.MID, "mid", 60, 30),
        Sample(PerformanceTier.LOW, "low", 60, 30),
    )

    fun run(context: Context): PerformanceTier? {
        val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && it.isHardwareDecoder() && !it.name.contains(".secure", ignoreCase = true) }
        // HiCar 播放只用 AVC；HEVC 弱不代表 HiCar 档位应被压。CarPlay 扩展另有自己的解码路径。
        return measureTier(context, decoders, "video/avc", "avc")
    }

    private fun measureTier(
        context: Context,
        decoders: List<MediaCodecInfo>,
        mime: String,
        suffix: String,
    ): PerformanceTier? {
        val matching = decoders.filter { info -> info.supportedTypes.any { it.equals(mime, ignoreCase = true) } }
        if (matching.isEmpty()) return null
        for (sample in candidates) {
            if (Thread.currentThread().isInterrupted) return null
            val bytes = context.assets.open("decode-benchmark/${sample.name}-$suffix.mp4").use { it.readBytes() }
            for (info in matching) {
                if (Thread.currentThread().isInterrupted) return null
                val passed = try {
                    measure(bytes, info.name, sample)
                } catch (e: MediaCodec.CodecException) {
                    if (e.isTransient || e.errorCode == MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE ||
                        e.errorCode == MediaCodec.CodecException.ERROR_RECLAIMED
                    ) throw e
                    Log.i(TAG, "${info.name} ${sample.name} 档不适用", e)
                    false
                } catch (e: IllegalArgumentException) {
                    Log.i(TAG, "${info.name} ${sample.name} 档解码基准未完成", e)
                    false
                }
                if (passed) return sample.tier
            }
        }
        return null
    }

    private fun measure(bytes: ByteArray, name: String, sample: Sample): Boolean {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(object : MediaDataSource() {
                override fun getSize(): Long = bytes.size.toLong()
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                    if (size == 0) return 0
                    if (position >= bytes.size) return -1
                    val start = position.toInt()
                    val count = minOf(size, bytes.size - start)
                    bytes.copyInto(buffer, offset, start, start + count)
                    return count
                }
                override fun close() = Unit
            })
            val format = extractor.getTrackFormat(0)
            extractor.selectTrack(0)
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            val codec = MediaCodec.createByCodecName(name)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                return decode(codec, extractor, sample)
            } finally {
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }

    private data class InputFrame(val number: Int, val queuedNs: Long)

    private fun decode(codec: MediaCodec, extractor: MediaExtractor, sample: Sample): Boolean {
        val pending = HashMap<Long, InputFrame>()
        val latenciesUs = ArrayList<Long>()
        val bufferInfo = MediaCodec.BufferInfo()
        val startedNs = System.nanoTime()
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        var submitted = 0
        var outputCount = 0
        var eosSent = false
        var eosReceived = false
        while (!eosReceived && !Thread.currentThread().isInterrupted && SystemClock.elapsedRealtime() < deadline) {
            val ptsUs = extractor.sampleTime
            if (!eosSent && (ptsUs < 0 || System.nanoTime() - startedNs >= ptsUs * 1000L)) {
                val index = codec.dequeueInputBuffer(0)
                if (index >= 0) {
                    val buffer = checkNotNull(codec.getInputBuffer(index))
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosSent = true
                    } else {
                        pending[ptsUs] = InputFrame(submitted++, System.nanoTime())
                        codec.queueInputBuffer(index, 0, size, ptsUs, 0)
                        extractor.advance()
                    }
                }
            }
            val output = codec.dequeueOutputBuffer(bufferInfo, 1_000)
            if (output >= 0) {
                if (bufferInfo.size > 0 && bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    pending.remove(bufferInfo.presentationTimeUs)?.let { input ->
                        outputCount++
                        if (input.number >= WARMUP_FRAMES) latenciesUs += (System.nanoTime() - input.queuedNs) / 1_000L
                    }
                }
                eosReceived = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                codec.releaseOutputBuffer(output, false)
            } else if (output == MediaCodec.INFO_TRY_AGAIN_LATER) {
                LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(250))
            }
        }
        latenciesUs.sort()
        val p95Us = latenciesUs.getOrNull((latenciesUs.size - 1).coerceAtLeast(0) * 95 / 100)
        val budgetUs = if (sample.fps == 60) 13_000L else 28_000L
        val dropped = sample.frames - outputCount
        val accepted = accepts(
            created = true, eosReceived = eosReceived, submitted = submitted, expected = sample.frames,
            outputCount = outputCount, dropped = dropped, p95Us = p95Us, budgetUs = budgetUs,
        )
        Log.i(
            TAG,
            "${codec.name} ${sample.name} ${sample.fps}fps：解码 $outputCount/${sample.frames}，丢帧 $dropped，P95 ${p95Us}µs" +
                if (accepted && p95Us != null && p95Us > budgetUs) "（合成基准含流水线深度，容差内放行）" else "",
        )
        return accepted
    }

    /**
     * 合成基准的 PASS 口径：在容差（1.5x P95）内、且所有帧都解码出来，不因解码器流水线深度把整档误杀。
     * 真机播放的帧预算仍由 FramePacer/运行时校准把关，基准只负责“不把能用的设备压到 LOW”。
     */
    internal fun accepts(
        created: Boolean,
        eosReceived: Boolean,
        submitted: Int,
        expected: Int,
        outputCount: Int,
        dropped: Int,
        p95Us: Long?,
        budgetUs: Long,
    ): Boolean = created && eosReceived && submitted == expected && dropped == 0 &&
        p95Us != null && p95Us <= budgetUs * 3 / 2

    private fun MediaCodecInfo.isHardwareDecoder(): Boolean =
        if (Build.VERSION.SDK_INT >= 29) isHardwareAccelerated && !isAlias
        else name.startsWith("OMX.", ignoreCase = true) &&
            !name.startsWith("OMX.google.", ignoreCase = true) && !name.startsWith("OMX.ffmpeg.", ignoreCase = true)
}
