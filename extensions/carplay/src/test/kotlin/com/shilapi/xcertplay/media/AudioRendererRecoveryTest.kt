package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import kotlin.test.assertEquals

class AudioRendererRecoveryTest {
    @Test
    fun ongoingRtpRestartsFailedRendererWithoutNewStartEvent() {
        // The JVM Android stub returns an invalid minimum buffer size.
        val starts = CountDownLatch(2)
        val sink = AndroidMediaSink(onAudioDiagnostic = {
            if (it.startsWith("Audio: starting ")) starts.countDown()
        })
        try {
            val id = AudioStreamId(96, "media")
            val format = AudioFormat(AudioCodecKind.LPCM, 48_000, 2, 96)
            sink.onAudioStarted(id, format, 0)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (starts.count > 0 && System.nanoTime() < deadline) {
                sink.onAudioRtp(id, format, ByteArray(12), 0)
                starts.await(20, TimeUnit.MILLISECONDS)
            }
            assertEquals(0L, starts.count)
        } finally {
            sink.close()
        }
    }
}
