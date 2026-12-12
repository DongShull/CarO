package io.github.dongshull.caro.platform.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build

/**
 * 建 16 位 PCM 的流模式音轨。正式播放（[AudioPlayer]）和设置页的试听（[AudioPreview]）都用它，
 * 试听听到的就是连上以后实际走的路。
 *
 * - 声道 [AudioStreamChoice.AUTO]：按 [AudioUsage] 的属性建（[trackAttributes]），安卓 8.0 起可以要低延迟输出。
 * - 声道 1～20：用按声道号建音轨的老接口，车机厂商自己加的声道号要靠它。老接口没有低延迟输出。
 *   系统不认的号多半照样建成、当媒体放（标准安卓只直接拒绝 10 号），所以建成不代表车机认了这个号，
 *   以车机上实际听到的为准；只有抛异常或没初始化成功才算被拒，这时退回按用途建。
 */
object PcmTrack {

    class Built(
        val track: AudioTrack,
        /** 这一路实际走了哪条路，给日志和试听结果看；按用途建、属性也没有特别之处时为空。 */
        val route: String,
        /** 向系统要了低延迟输出。 */
        val lowLatencyRequested: Boolean,
        /** 指定的声道号被系统拒绝，退回了按用途建。 */
        val streamRejected: Boolean,
    )

    /**
     * 建一条音轨。[stream] 是 [AudioStreamChoice] 的值；[bufferBytes] 是申请的缓冲。
     * 按用途也建不起来时抛异常，消息给日志看。
     */
    fun build(
        usage: AudioUsage,
        stream: Int,
        sampleRate: Int,
        channelMask: Int,
        bufferBytes: Int,
        lowLatency: Boolean,
    ): Built {
        val choice = AudioStreamChoice.normalize(stream)
        var rejection: String? = null
        if (choice != AudioStreamChoice.AUTO) {
            val byNumber = byStreamNumber(choice, sampleRate, channelMask, bufferBytes)
            byNumber.getOrNull()?.let { track ->
                return Built(track, "声道 $choice 号（按号建，没有低延迟输出）", lowLatencyRequested = false, streamRejected = false)
            }
            val why = byNumber.exceptionOrNull()
            rejection = "声道 $choice 号被系统拒绝（${why?.javaClass?.simpleName}：${why?.message}），改按用途建"
        }
        val attrs = usage.trackAttributes()
        val (track, mode) = buildWithFallback(
            lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O,
            attrs.usesCarNavigation,
        ) { mode ->
            val attributes = if (mode == Mode.STANDARD) usage.attributes() else attrs.attributes
            byUsage(attributes, sampleRate, channelMask, bufferBytes, mode == Mode.LOW_LATENCY)
        }
        val note = if (mode == Mode.STANDARD) "扩展属性建轨失败，改用标准导航用途" else attrs.note
        val fallback = if (lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && mode != Mode.LOW_LATENCY) {
            "低延迟建轨失败，改用默认性能模式"
        } else {
            null
        }
        val route = listOfNotNull(rejection, fallback, note.ifEmpty { null }).joinToString("；")
        return Built(track, route, mode == Mode.LOW_LATENCY, streamRejected = rejection != null)
    }

    internal enum class Mode { LOW_LATENCY, DEFAULT, STANDARD }

    internal fun <T> buildWithFallback(
        lowLatency: Boolean,
        extended: Boolean,
        build: (Mode) -> T,
    ): Pair<T, Mode> {
        val modes = listOfNotNull(
            Mode.LOW_LATENCY.takeIf { lowLatency },
            Mode.DEFAULT,
            Mode.STANDARD.takeIf { extended },
        )
        for (mode in modes) {
            try {
                return build(mode) to mode
            } catch (e: RuntimeException) {
                if (mode == modes.last()) throw e
            }
        }
        error("没有可用的建轨模式")
    }

    private fun byUsage(
        attributes: AudioAttributes,
        sampleRate: Int,
        channelMask: Int,
        bufferBytes: Int,
        lowLatency: Boolean,
    ): AudioTrack {
        val builder = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        val track = builder.build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            throw IllegalStateException("AudioTrack 没有初始化成功")
        }
        return track
    }

    /** 按声道号建：抛异常或没初始化成功都算被拒（没初始化成功的当场释放）。 */
    private fun byStreamNumber(stream: Int, sampleRate: Int, channelMask: Int, bufferBytes: Int): Result<AudioTrack> {
        val track = try {
            // 故意用老接口：厂商加的声道号只有它认，新的属性写法只认标准用途。
            @Suppress("DEPRECATION")
            AudioTrack(stream, sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT, bufferBytes, AudioTrack.MODE_STREAM)
        } catch (e: Exception) {
            return Result.failure(e)
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return Result.failure(IllegalStateException("没有初始化成功"))
        }
        return Result.success(track)
    }
}
