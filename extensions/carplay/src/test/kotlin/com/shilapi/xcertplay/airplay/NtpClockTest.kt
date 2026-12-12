package com.shilapi.xcertplay.airplay

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NtpClockTest {
    @Test fun listenIsIdempotentAndReturnsSamePort() {
        NtpClock().use { ntp ->
            val first = ntp.listen()
            val second = ntp.listen()
            assertTrue(first in 1..65535)
            assertEquals(first, second)
        }
    }

    @Test fun startRejectsOutOfRangePorts() {
        val peer = InetAddress.getLoopbackAddress()
        NtpClock().use { ntp ->
            ntp.listen()
            for (badPort in listOf(-1, 0, 65536, 70000)) {
                try {
                    ntp.start(peer, badPort)
                    fail("expected IllegalArgumentException for port $badPort")
                } catch (_: IllegalArgumentException) {
                    // Expected
                }
            }
        }
    }

    @Test fun repeatedStartDoesNotSpawnExtraSenderThreads() {
        val peer = InetAddress.getLoopbackAddress()
        NtpClock().use { ntp ->
            ntp.listen()
            val before = countSenderThreads()
            ntp.start(peer, 12345)
            val afterFirst = countSenderThreads()
            ntp.start(peer, 12346)
            ntp.start(peer, 12347)
            val afterMore = countSenderThreads()
            assertEquals(before + 1, afterFirst)
            assertEquals(afterFirst, afterMore)
        }
    }

    private fun countSenderThreads(): Int =
        Thread.getAllStackTraces().keys.count { it.name == "airplay-ntp-tx" && it.isAlive }
}
