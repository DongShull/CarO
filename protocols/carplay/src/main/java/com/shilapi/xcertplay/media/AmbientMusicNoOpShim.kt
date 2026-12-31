package com.shilapi.xcertplay.media

import android.content.Context

/** 裁剪掉比亚迪氛围灯律动模块后的零开销空垫片。 */
internal object AmbientMusicActivityPolicy {
    fun acceptsAudio(audioType: String, payloadType: Int): Boolean = false
}

internal class AmbientMusicEnvelope {
    fun append(
        startFrame: Long,
        frameCount: Long,
        rms: Double,
        bassRms: Double,
        bands: Any? = null,
    ) {}

    companion object {
        fun pcmRms(data: ByteArray, offset: Int, length: Int): Double = 0.0
    }
}

internal class AmbientMusicBassAnalyzer(sampleRate: Int, channels: Int) {
    fun rms(data: ByteArray, offset: Int, length: Int): Double = 0.0
}

internal class AmbientMusicBandAnalyzer(sampleRate: Int, channels: Int) {
    fun analyze(data: ByteArray, offset: Int, length: Int): Any? = null
}

internal object AmbientMusicController {
    fun openSink(context: Context?, log: (String) -> Unit = {}): Long = 0L
    fun closeSink(token: Long) {}
    fun openRenderer(
        sinkToken: Long,
        envelope: AmbientMusicEnvelope,
        playback: () -> Pair<Int, Boolean>,
    ): Long = 0L

    fun reopenRenderer(
        sinkToken: Long,
        previousToken: Long,
        envelope: AmbientMusicEnvelope,
        playback: () -> Pair<Int, Boolean>,
    ): Long = 0L

    fun closeRenderer(token: Long) {}
    fun wantsPcm(token: Long): Boolean = false
    fun wantsBands(token: Long): Boolean = false
}
