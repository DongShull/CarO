package com.shilapi.xcertplay.media

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MicrophoneRecoveryTest {
    @Test
    fun successfulSendRestartsFailureWindow() {
        val failures = MicrophoneSendFailures()
        assertFalse(failures.failed(0))
        assertFalse(failures.failed(4_000_000_000))
        failures.sent()
        assertFalse(failures.failed(6_000_000_000))
        assertTrue(failures.failed(11_000_000_000))
    }

    @Test
    fun failedPlatformEncoderSwitchesToSoftwareOnTheSameFrame() {
        val platform = FakeEncoder(fail = true)
        val software = FakeEncoder(fail = false)
        var softwareBuilds = 0
        val encoder = checkNotNull(MicrophoneOpusEncoders.create(48_000, { platform }, {
            softwareBuilds++
            software
        }))
        encoder.use {
            assertEquals(0, softwareBuilds)
            repeat(2) { assertEquals(1, encoder.encode(byteArrayOf(1)).size) }
            assertEquals(1, softwareBuilds)
            assertFalse(platform.available)
        }
        assertFalse(software.available)
    }

    private class FakeEncoder(private val fail: Boolean) : MicrophoneOpusEncoder {
        override val implementation = "test"
        override var available = true
        override fun encode(pcm: ByteArray): List<ByteArray> {
            if (!fail) return listOf(pcm)
            available = false
            return emptyList()
        }
        override fun close() { available = false }
    }
}
