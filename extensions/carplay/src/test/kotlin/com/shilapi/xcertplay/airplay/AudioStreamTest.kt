package com.shilapi.xcertplay.airplay

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioStreamTest {
    private val key = ByteArray(32) { (it + 7).toByte() }
    private val loopback = InetAddress.getLoopbackAddress()

    @Test fun replayWindowTracksDuplicatesReorderingWraparoundAndStaleNonces() {
        val window = AudioReplayWindow()
        assertTrue(window.isAcceptable(0L))
        window.record(0L)
        assertFalse(window.isAcceptable(0L))

        // Out-of-order across word boundaries (64, 128)
        assertTrue(window.isAcceptable(64L))
        window.record(64L)
        assertFalse(window.isAcceptable(0L))
        assertTrue(window.isAcceptable(1L))
        window.record(1L)
        assertFalse(window.isAcceptable(1L))

        assertTrue(window.isAcceptable(128L))
        window.record(128L)
        assertFalse(window.isAcceptable(0L))
        assertFalse(window.isAcceptable(1L))
        assertFalse(window.isAcceptable(64L))
        assertTrue(window.isAcceptable(63L))
        window.record(63L)
        assertFalse(window.isAcceptable(63L))

        // Advance past full window size (1024): nonce 0 falls out and is stale.
        window.record(1024L)
        assertFalse(window.isAcceptable(0L))
        assertFalse(window.isAcceptable(1L))
        assertFalse(window.isAcceptable(64L))
        assertTrue(window.isAcceptable(2L))

        // 64-bit wraparound near -1L -> 0L
        val wrapping = AudioReplayWindow()
        wrapping.record(-2L)
        assertTrue(wrapping.isAcceptable(-1L))
        wrapping.record(-1L)
        assertTrue(wrapping.isAcceptable(0L))
        wrapping.record(0L)
        assertFalse(wrapping.isAcceptable(-2L))
        assertFalse(wrapping.isAcceptable(-1L))
        assertFalse(wrapping.isAcceptable(0L))
        assertFalse(wrapping.isAcceptable(Long.MIN_VALUE))
    }

    @Test fun dropsPacketsFromUnexpectedPeerBeforeDecryptOrCapture() {
        val otherPeer = InetAddress.getByName("192.0.2.99")
        val packets = AtomicInteger()
        val started = AtomicInteger()
        val rtpCount = AtomicInteger()
        lateinit var receiver: Thread
        val rejectedLogged = CountDownLatch(1)

        val stream = AudioStream(
            key = key,
            expectedPeer = otherPeer,
            streamType = 100,
            onDiagnostic = {
                if (it.contains("rejected sender")) {
                    receiver = Thread.currentThread()
                    rejectedLogged.countDown()
                }
            },
        )
        try {
            val (dataPort, _) = stream.listen(
                object : AudioStream.Listener {
                    override fun onStarted(firstSample: Int) {
                        started.incrementAndGet()
                    }

                    override fun onRtp(rtp: ByteArray, sample: Int) {
                        rtpCount.incrementAndGet()
                    }

                    override fun onPacket(wire: ByteArray, rtp: ByteArray?, sample: Int?, error: Throwable?) {
                        packets.incrementAndGet()
                    }
                },
            )

            val counters = MicrophoneCounters(sequence = 1, timestamp = 100, nonce = 0L)
            val validWire = MicrophonePacketizer.sealPacket(key, 100, counters, byteArrayOf(1, 2, 3, 4), 480)
            DatagramSocket().use { sender ->
                sender.send(DatagramPacket(validWire, validWire.size, loopback, dataPort))
            }
            assertTrue("expected peer-rejection diagnostic", rejectedLogged.await(2, TimeUnit.SECONDS))
            stream.close()
            receiver.join(2_000)
            assertFalse("receiver should stop", receiver.isAlive)
            assertEquals(0, packets.get())
            assertEquals(0, started.get())
            assertEquals(0, rtpCount.get())
        } finally {
            stream.close()
        }
    }

    @Test fun rejectsReplayedPacketsAndIgnoresForgedHighNonceAndRateLimitsFailures() {
        val clockNs = AtomicLong(10_000_000_000L)
        val started = AtomicInteger()
        val rtpSamples = CopyOnWriteArrayList<Int>()
        val failureCallbacks = AtomicInteger()
        val firstBatchDone = CountDownLatch(1)
        val secondBatchDone = CountDownLatch(1)

        val stream = AudioStream(
            key = key,
            expectedPeer = loopback,
            streamType = 100,
            nanoTime = { clockNs.get() },
        )
        try {
            val (dataPort, _) = stream.listen(
                object : AudioStream.Listener {
                    override fun onStarted(firstSample: Int) {
                        started.incrementAndGet()
                    }

                    override fun onRtp(rtp: ByteArray, sample: Int) {
                        rtpSamples.add(sample)
                        if (sample == 2440) firstBatchDone.countDown()
                        if (sample == 2920) secondBatchDone.countDown()
                    }

                    override fun onPacket(wire: ByteArray, rtp: ByteArray?, sample: Int?, error: Throwable?) {
                        if (error != null) failureCallbacks.incrementAndGet()
                    }
                },
            )

            val counters = MicrophoneCounters(sequence = 1, timestamp = 1000, nonce = 10L)
            val pkt10 = MicrophonePacketizer.sealPacket(key, 100, counters, byteArrayOf(10, 11), 480)
            val pkt11 = MicrophonePacketizer.sealPacket(key, 100, counters, byteArrayOf(12, 13), 480)
            val pkt12 = MicrophonePacketizer.sealPacket(key, 100, counters, byteArrayOf(14, 15), 480)

            val pkt13 = MicrophonePacketizer.sealPacket(key, 100, counters, byteArrayOf(16, 17), 480)
            val pkt14 = MicrophonePacketizer.sealPacket(key, 100, counters, byteArrayOf(18, 19), 480)

            // Forged bad-tag packet with huge nonce (must NOT advance replay window!).
            val forged = pkt12.copyOf().apply {
                this[12] = (this[12].toInt() xor 0xff).toByte()
                // Put nonce = 999999 in the last 8 bytes (LE)
                var huge = 999_999L
                for (i in 0 until 8) {
                    this[size - 8 + i] = huge.toByte()
                    huge = huge ushr 8
                }
            }

            DatagramSocket().use { sender ->
                fun send(bytes: ByteArray) = sender.send(DatagramPacket(bytes, bytes.size, loopback, dataPort))

                // Send 20 forged/bad packets at the same timestamp -> failure callbacks capped at burst (4).
                repeat(20) { send(forged) }

                // Send pkt10, replay pkt10 twice, send pkt12, then out-of-order pkt11, then replay pkt11.
                send(pkt10)
                send(pkt10)
                send(pkt10)
                send(pkt12)
                send(pkt11)
                send(pkt11)

                // A fresh packet on the same socket marks the end of each batch.
                send(pkt13)
                assertTrue("first batch processed", firstBatchDone.await(2, TimeUnit.SECONDS))
                assertEquals(1, started.get())
                assertEquals(listOf(1000, 1960, 1480, 2440), rtpSamples.toList())
                assertEquals("failure callbacks should be capped at initial burst", 4, failureCallbacks.get())

                // Advance clock by 1 second and send another bad packet -> allows 1 more failure callback.
                clockNs.addAndGet(1_000_000_000L)
                send(forged)
                send(forged)
                send(pkt14)
                assertTrue("second batch processed", secondBatchDone.await(2, TimeUnit.SECONDS))
                assertEquals(5, failureCallbacks.get())
            }
        } finally {
            stream.close()
        }
    }
}
