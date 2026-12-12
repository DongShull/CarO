package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import java.net.InetAddress
import org.junit.Test
import kotlin.test.assertTrue

class AndroidMediaSinkCloseTest {
    @Test
    fun closedSinkIgnoresLateAudioAndMicrophoneCallbacks() {
        val mediaChanges = mutableListOf<Boolean>()
        val diagnostics = mutableListOf<String>()
        val sink = AndroidMediaSink(
            onMediaAudioChanged = { mediaChanges += it },
            onAudioDiagnostic = { diagnostics += it },
        )
        sink.close()

        val media = AudioStreamId(96, "media")
        val format = AudioFormat(AudioCodecKind.LPCM, 48_000, 2, 96)
        sink.onAudioRtp(media, format, ByteArray(12), 0)
        sink.onAudioStarted(media, format, 0)
        sink.onMicrophoneStarted(
            AudioStreamId(96, "speechrecognition"),
            MicrophoneConfig("speechrecognition", 16_000, 1, 96, 20, InetAddress.getLoopbackAddress(), 7000, ByteArray(32)),
        )

        assertTrue(mediaChanges.isEmpty())
        assertTrue(diagnostics.isEmpty())
    }
}
