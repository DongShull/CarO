package com.shilapi.xcertplay.network

import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CarPlayBonjourProbeTest {
    @Test fun statusLineDeadlineDoesNotResetWithEachRead() {
        var now = 0L
        var reads = 0
        val timeouts = mutableListOf<Int>()
        val socket = object : Socket() {
            override fun setSoTimeout(timeout: Int) {
                timeouts += timeout
            }

            override fun getInputStream(): InputStream = object : InputStream() {
                override fun read(): Int {
                    now += TimeUnit.MILLISECONDS.toNanos(1_000)
                    reads++
                    return 'H'.code
                }

                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    bytes[offset] = read().toByte()
                    return 1
                }
            }
        }
        try {
            readBonjourStatusLine(socket, TimeUnit.MILLISECONDS.toNanos(4_200)) { now }
            fail("Expected the total deadline to expire")
        } catch (_: SocketTimeoutException) {
            assertEquals(5, reads)
            assertEquals(3_000, timeouts.first())
            assertTrue(timeouts.last() in 200..201)
        }
    }
}
