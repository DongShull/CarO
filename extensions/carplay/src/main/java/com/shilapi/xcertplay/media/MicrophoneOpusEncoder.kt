package com.shilapi.xcertplay.media

import java.io.Closeable

/** Encodes 20 ms chunks of 48 kHz mono PCM into raw Opus access units for the CarPlay microphone uplink. */
internal interface MicrophoneOpusEncoder : Closeable {
    /** Short implementation name for diagnostic reports. */
    val implementation: String

    val available: Boolean

    /** Encodes one 20 ms little-endian 16-bit PCM frame and returns the Opus access units it produced. */
    fun encode(pcm: ByteArray): List<ByteArray>
}

internal object MicrophoneOpusEncoders {
    /**
     * Android's MediaCodec Opus encoder exists only from Android 10 (API 29). Wireless CarPlay sends
     * calls and Siri as Opus, so older head units fall back to the bundled software encoder.
     */
    fun create(
        bitrate: Int,
        platform: (Int) -> MicrophoneOpusEncoder = { OpusEncoder(it) },
        software: (Int) -> MicrophoneOpusEncoder = { SoftwareOpusEncoder(it) },
    ): MicrophoneOpusEncoder? {
        val platformEncoder = platform(bitrate)
        if (!platformEncoder.available) {
            platformEncoder.close()
            return availableSoftware(bitrate, software)
        }
        return object : MicrophoneOpusEncoder {
            private var encoder: MicrophoneOpusEncoder? = platformEncoder
            private var canFallBack = true

            override val implementation: String get() = encoder?.implementation ?: "unavailable"
            override val available: Boolean get() = encoder?.available == true

            @Synchronized
            override fun encode(pcm: ByteArray): List<ByteArray> {
                val current = encoder ?: return emptyList()
                val packets = current.encode(pcm)
                if (current.available || !canFallBack) return packets
                canFallBack = false
                current.close()
                val replacement = availableSoftware(bitrate, software)
                encoder = replacement
                return replacement?.encode(pcm).orEmpty()
            }

            @Synchronized
            override fun close() {
                val current = encoder
                encoder = null
                current?.close()
            }
        }
    }

    private fun availableSoftware(
        bitrate: Int,
        software: (Int) -> MicrophoneOpusEncoder,
    ): MicrophoneOpusEncoder? {
        val encoder = software(bitrate)
        if (encoder.available) return encoder
        encoder.close()
        return null
    }
}
