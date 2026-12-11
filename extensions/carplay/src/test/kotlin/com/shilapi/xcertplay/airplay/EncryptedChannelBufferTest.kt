package com.shilapi.xcertplay.airplay

import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EncryptedChannelBufferTest {
    private val readKey = ByteArray(32) { (it + 7).toByte() }
    private val writeKey = ByteArray(32) { (it + 41).toByte() }
    private val loopback = InetAddress.getLoopbackAddress()

    @Test fun growableBufferAvoidsQuadraticCopyingOnDripAndSlidingWindow() {
        val drip = GrowableByteBuffer(initialCapacity = 1024)
        val total = 512 * 1024
        val chunk = ByteArray(32) { it.toByte() }
        var written = 0
        while (written < total) {
            drip.append(chunk)
            written += chunk.size
        }
        assertEquals(total, drip.size)
        // Geometric growth copies strictly O(N) bytes (< 2N), whereas O(N^2) would copy ~4 GiB.
        assertTrue("copiedBytes=${drip.copiedBytes} should be linear in $total", drip.copiedBytes < total * 3L)
        drip.consume(total)
        assertEquals(0, drip.size)

        // Sliding steady-state window: 16 KiB buffered while consuming & appending 16 bytes repeatedly.
        val sliding = GrowableByteBuffer(initialCapacity = 16 * 1024)
        val seed = ByteArray(16 * 1024 - 16)
        sliding.append(seed)
        val step = ByteArray(16) { 0x5a }
        val iterations = 4096
        repeat(iterations) {
            sliding.consume(step.size)
            sliding.append(step)
        }
        val moved = iterations.toLong() * step.size
        assertTrue(
            "sliding copiedBytes=${sliding.copiedBytes} should stay linear in moved=$moved",
            sliding.copiedBytes < moved * 4L + seed.size * 2L,
        )
    }

    @Test fun controlCipherDecryptBufferedReassemblesSmallChunkDripsLinearly() {
        val sender = ControlCipher(writeKey, readKey)
        val receiver = ControlCipher(readKey, writeKey)
        val payload = ByteArray(64 * 1024) { (it * 31).toByte() }
        val wire = sender.encrypt(payload)

        val encrypted = GrowableByteBuffer(initialCapacity = 1024)
        val received = GrowableByteBuffer(initialCapacity = 1024)
        var offset = 0
        while (offset < wire.size) {
            val step = minOf(19, wire.size - offset)
            encrypted.append(wire, offset, step)
            receiver.decryptBuffered(encrypted) { plain -> received.append(plain) }
            offset += step
        }
        assertEquals(0, encrypted.size)
        assertEquals(payload.size, received.size)
        assertArrayEquals(payload, received.copyRange(0, received.size))
        assertTrue("ciphertext copiedBytes=${encrypted.copiedBytes} should be O(N)", encrypted.copiedBytes < wire.size * 4L)
        assertTrue("plaintext copiedBytes=${received.copiedBytes} should be O(N)", received.copiedBytes < payload.size * 4L)
    }

    @Test fun iapTunnelReassemblesDrippedMultiFramePackageAndRejectsOversizedHeader() {
        val received = CopyOnWriteArrayList<ByteArray>()
        val delivered = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val tunnel = IapTunnel(readKey, expectedPeer = loopback, bindAddress = loopback)
        try {
            val port = tunnel.listen(
                object : IapTunnel.Listener {
                    override fun onIap(bytes: ByteArray) {
                        received.add(bytes)
                        delivered.countDown()
                    }

                    override fun onClosed(cause: Throwable?) {
                        if (cause != null) failed.countDown()
                    }
                },
            )
            Socket(loopback, port).use { sock ->
                assertTrue(tunnel.awaitPeerConnection(2_000))
                val out = sock.getOutputStream()
                val body = ByteArray(128 * 1024) { (it and 0xff).toByte() }
                val pkg = buildPackage(typeOffset = 16, typeAscii = "comm", body = body)
                var counter = 0L
                var offset = 0
                while (offset < pkg.size) {
                    val step = minOf(1024, pkg.size - offset)
                    out.write(sealFrame(readKey, counter++, pkg.copyOfRange(offset, offset + step)))
                    offset += step
                }
                out.flush()
                assertTrue("expected dripped iAP package", delivered.await(5, TimeUnit.SECONDS))
                assertEquals(1, received.size)
                assertArrayEquals(body, received[0])

                // Header declaring size > IapTunnel.MAX_PACKAGE (1 MiB) must fail immediately on header.
                val badHeader = ByteArray(IapTunnel.PACKAGE_HEADER_LEN)
                putU32Be(badHeader, 0, IapTunnel.MAX_PACKAGE + 1)
                "comm".asciiBytes().copyInto(badHeader, IapTunnel.MESSAGE_TYPE_OFFSET)
                out.write(sealFrame(readKey, counter, badHeader))
                out.flush()
                assertTrue("oversized package header should fail tunnel", failed.await(2, TimeUnit.SECONDS))
            }
        } finally {
            tunnel.close()
        }
    }

    @Test fun videoSettingsChannelRepliesAfterDrippedBodyAndRejectsOversizedHeader() {
        val logs = CopyOnWriteArrayList<String>()
        val channel = VideoSettingsChannel(readKey, writeKey, loopback) { logs.add(it) }
        try {
            val port = channel.listen(loopback)
            Socket(loopback, port).use { sock ->
                sock.soTimeout = 3_000
                val out = sock.getOutputStream()
                val input = sock.getInputStream()

                val seq = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
                val body = ByteArray(128 * 1024) { 0x42 }
                val pkg = buildPackage(typeOffset = 4, typeAscii = "sync", body = body, seq = seq)
                var counter = 0L
                var offset = 0
                while (offset < pkg.size) {
                    val step = minOf(1024, pkg.size - offset)
                    out.write(sealFrame(readKey, counter++, pkg.copyOfRange(offset, offset + step)))
                    offset += step
                }
                out.flush()

                // Reply is a single ChaCha20 frame carrying a 32-byte "rply" header with the same seq.
                val replyFrame = ByteArray(2 + VideoSettingsChannel.HEADER + 16)
                var readTotal = 0
                while (readTotal < replyFrame.size) {
                    val n = input.read(replyFrame, readTotal, replyFrame.size - readTotal)
                    assertTrue("unexpected EOF waiting for rply", n > 0)
                    readTotal += n
                }
                val aad = replyFrame.copyOfRange(0, 2)
                val plain = AirPlayCrypto.chachaOpen(
                    writeKey,
                    AirPlayCrypto.nonce64(0L),
                    replyFrame.copyOfRange(2, replyFrame.size),
                    aad,
                )
                assertEquals(VideoSettingsChannel.HEADER, plain.size)
                assertEquals("rply", String(plain, 4, 4, Charsets.US_ASCII))
                assertArrayEquals(seq, plain.copyOfRange(20, 28))

                // Now send a header exceeding VideoSettingsChannel.MAX_PACKAGE (1 MiB) and verify disconnect.
                val oversizedHeader = ByteArray(VideoSettingsChannel.HEADER)
                putU32Be(oversizedHeader, 0, VideoSettingsChannel.MAX_PACKAGE + 1)
                "sync".asciiBytes().copyInto(oversizedHeader, 4)
                out.write(sealFrame(readKey, counter, oversizedHeader))
                out.flush()

                val eof = try {
                    input.read() < 0
                } catch (_: Exception) {
                    true
                }
                assertTrue("oversized header should close video settings channel", eof)
            }
        } finally {
            channel.close()
        }
    }

    private fun buildPackage(
        typeOffset: Int,
        typeAscii: String,
        body: ByteArray,
        seq: ByteArray? = null,
    ): ByteArray {
        val total = 32 + body.size
        val pkg = ByteArray(total)
        putU32Be(pkg, 0, total)
        typeAscii.asciiBytes().copyInto(pkg, typeOffset)
        seq?.copyInto(pkg, 20)
        body.copyInto(pkg, 32)
        return pkg
    }

    private fun sealFrame(key: ByteArray, counter: Long, payload: ByteArray): ByteArray {
        val aad = byteArrayOf((payload.size and 0xff).toByte(), ((payload.size ushr 8) and 0xff).toByte())
        val sealed = AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonce64(counter), payload, aad)
        return aad + sealed
    }

    private fun putU32Be(target: ByteArray, offset: Int, value: Int) {
        target[offset] = ((value ushr 24) and 0xff).toByte()
        target[offset + 1] = ((value ushr 16) and 0xff).toByte()
        target[offset + 2] = ((value ushr 8) and 0xff).toByte()
        target[offset + 3] = (value and 0xff).toByte()
    }
}
